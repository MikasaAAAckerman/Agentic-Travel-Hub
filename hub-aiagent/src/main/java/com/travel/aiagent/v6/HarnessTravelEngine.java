package com.travel.aiagent.v6;

import com.travel.aiagent.common.constant.AgentEventType;
import com.travel.aiagent.common.domain.ChatHistoryDO;
import com.travel.aiagent.common.metrics.AgentMetrics;
import com.travel.aiagent.common.repository.ChatHistoryRepository;
import com.travel.aiagent.common.service.LlmCallLogService;
import com.travel.aiagent.common.session.AgentSessionRegistry;
import com.travel.aiagent.v6.agent.TravelSubagentCatalog;
import com.travel.aiagent.v6.config.AgentScopeModelFactory;
import com.travel.aiagent.v6.hook.ObservabilityHook;
import com.travel.aiagent.v6.hook.ObservabilityRunState;
import com.travel.aiagent.v6.hook.V6MdcScope;
import com.travel.aiagent.v6.tool.TravelRunScope;
import com.travel.aiagent.v6.tool.TravelTaskToolAdapter;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ExceedMaxItersEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.memory.MemoryConfig;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.tool.AgentSpawnTool;
import io.micrometer.tracing.Tracer;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.TextStyle;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 基于 AgentScope {@link HarnessAgent} 的 v6 旅行规划引擎。
 *
 * <p>用框架原生能力替代手工编写的 {@code StateGraph} 与 {@code ThreadLocal AgentMDC} 样板代码：
 * <ul>
 *   <li>使用 {@link HarnessAgent} 并禁用内置文件/Shell/联网危险工具，确保服务端受控运行</li>
 *   <li>通过显式请求级 {@link RuntimeContext} 透传 {@link TravelRunScope} 与 {@link ObservabilityRunState}</li>
 *   <li>挂载统一的 {@link ObservabilityHook} 负责链路追踪、指标统计、SSE 进度推送与行程变更感知</li>
 *   <li>通过 {@link TravelTaskToolAdapter} 实现按用户与会话窗口隔离的行程清单读写</li>
 * </ul>
 */
@Slf4j
@Service
public class HarnessTravelEngine {

    /** SSE 控制信号：通知前端刷新并展示右侧行程清单面板。 */
    public static final String SSE_TASKS_UPDATED_SIGNAL = "__EVENT__:TASKS_UPDATED";
    public static final String FINAL_BANNER = "\n🎉 最终规划完成：\n";
    public static final String ROOT_AGENT_NAME = "travel-harness-v6";

    private static final int DEFAULT_MAX_ITERS = 12;
    private static final String SYSTEM_PROMPT = """
            你是红豆旅行规划总控专家（v6 AgentScope Harness 引擎）。用清晰友好的中文回答，最终行程建议采用结构化 Markdown 输出。

            你旗下挂载了 6 位垂直领域子专家（通过 subagent 工具按需指派；互不依赖的维度可以并行委派以提升速度）：
            - WeatherAgent：实时天气与穿衣/雨具/防晒建议
            - FoodAgent：地道美食、附近餐厅与饮食禁忌核实
            - HotelAgent：住宿搜索、交通便利性与设施政策
            - RouteAgent：路线规划、路况、机票航班与无障碍接驳
            - EntertainmentAgent：景点攻略、预约政策、演出与室内备选
            - UserTravelTaskAgent：当前对话窗口（session_id）的行程清单专家。支持查询 v_travel_task_detail_safe（可结合请求上下文中的 current_chat_id 用 chat_id < current_chat_id 回溯历史轮次）、整稿替换 PENDING 草案、修改状态及删除行程。

            调度纪律：
            1. 涉及具体天气、美食、酒店、交通或景点核实时，优先在同一轮对互不依赖的专家并行发起多个 agent_spawn 查证后再汇总回复，严禁编造信息。发起工具调用的思考轮次请直接调用工具，不要先输出“好的，我先派专家/后台查证中/请稍等”等过渡废话。
            2. 所有 agent_spawn 都会同步等待子专家完成并返回结果，委派时请明确附带根据当前系统时间推算的具体目标日期（YYYY-MM-DD）及星期。
            3. 如果只是普通旅行问答或纯规划讨论且用户未要求保存清单，不要擅自派发 UserTravelTaskAgent 修改写库。
            4. 需要把最终定稿写入行程清单时，务必等其他领域专家结果汇总齐全后，再把完整定稿明细交给 UserTravelTaskAgent 落库。
            """;

    private final AgentScopeModelFactory modelFactory;
    private final Model explicitStreamingModel;
    private final Model explicitCompactionModel;
    private final TravelTaskToolAdapter travelTaskToolAdapter;
    private final TravelSubagentCatalog subagentCatalog;
    private final ObservabilityHook observabilityHook;
    private final AgentMetrics agentMetrics;
    private final AgentSessionRegistry agentSessionRegistry;
    private final ChatHistoryRepository chatHistoryRepository;
    private final Path workspaceRoot;
    private final int maxIters;

    private volatile HarnessAgent cachedAgent;

    @Autowired
    public HarnessTravelEngine(
            AgentScopeModelFactory modelFactory,
            TravelTaskToolAdapter travelTaskToolAdapter,
            TravelSubagentCatalog subagentCatalog,
            @Autowired(required = false) Tracer tracer,
            @Autowired(required = false) AgentMetrics agentMetrics,
            @Autowired(required = false) AgentSessionRegistry agentSessionRegistry,
            @Autowired(required = false) ChatHistoryRepository chatHistoryRepository,
            @Autowired(required = false) LlmCallLogService llmCallLogService,
            @Value("${agentscope.v6.workspace:}") String configuredWorkspace,
            @Value("${agentscope.v6.max-iters:" + DEFAULT_MAX_ITERS + "}") int maxIters) {
        this.modelFactory = Objects.requireNonNull(modelFactory, "modelFactory must not be null");
        this.explicitStreamingModel = null;
        this.explicitCompactionModel = null;
        this.travelTaskToolAdapter = Objects.requireNonNull(travelTaskToolAdapter, "travelTaskToolAdapter must not be null");
        this.subagentCatalog = Objects.requireNonNull(subagentCatalog, "subagentCatalog must not be null");
        this.agentMetrics = agentMetrics;
        this.agentSessionRegistry = agentSessionRegistry;
        this.chatHistoryRepository = chatHistoryRepository;
        this.workspaceRoot = resolveWorkspace(configuredWorkspace);
        this.maxIters = maxIters > 0 ? maxIters : DEFAULT_MAX_ITERS;
        this.observabilityHook = new ObservabilityHook(
                tracer,
                agentMetrics,
                null,
                traceId -> agentSessionRegistry != null && agentSessionRegistry.isCancelled(traceId),
                llmCallLogService);
    }

    /**
     * 单元测试专用构造函数：不依赖 Spring DI，直接注入桩/Mock {@link Model}。
     */
    public HarnessTravelEngine(
            Model streamingModel,
            Model compactionModel,
            TravelTaskToolAdapter travelTaskToolAdapter,
            TravelSubagentCatalog subagentCatalog,
            Tracer tracer,
            AgentMetrics agentMetrics,
            AgentSessionRegistry agentSessionRegistry,
            ChatHistoryRepository chatHistoryRepository,
            Path workspaceRoot,
            int maxIters) {
        this(streamingModel, compactionModel, travelTaskToolAdapter, subagentCatalog,
                tracer, agentMetrics, agentSessionRegistry, chatHistoryRepository, null, workspaceRoot, maxIters);
    }

    /**
     * 单元测试重载构造函数：支持同时注入 {@link LlmCallLogService} 验证明细表落库。
     */
    public HarnessTravelEngine(
            Model streamingModel,
            Model compactionModel,
            TravelTaskToolAdapter travelTaskToolAdapter,
            TravelSubagentCatalog subagentCatalog,
            Tracer tracer,
            AgentMetrics agentMetrics,
            AgentSessionRegistry agentSessionRegistry,
            ChatHistoryRepository chatHistoryRepository,
            LlmCallLogService llmCallLogService,
            Path workspaceRoot,
            int maxIters) {
        this.modelFactory = null;
        this.explicitStreamingModel = Objects.requireNonNull(streamingModel, "streamingModel must not be null");
        this.explicitCompactionModel = compactionModel != null ? compactionModel : streamingModel;
        this.travelTaskToolAdapter = Objects.requireNonNull(travelTaskToolAdapter, "travelTaskToolAdapter must not be null");
        this.subagentCatalog = subagentCatalog != null
                ? subagentCatalog
                : new TravelSubagentCatalog(this.travelTaskToolAdapter, null, null);
        this.agentMetrics = agentMetrics;
        this.agentSessionRegistry = agentSessionRegistry;
        this.chatHistoryRepository = chatHistoryRepository;
        this.workspaceRoot = workspaceRoot != null ? workspaceRoot : resolveWorkspace(null);
        this.maxIters = maxIters > 0 ? maxIters : DEFAULT_MAX_ITERS;
        this.observabilityHook = new ObservabilityHook(
                tracer,
                agentMetrics,
                null,
                traceId -> agentSessionRegistry != null && agentSessionRegistry.isCancelled(traceId),
                llmCallLogService);
    }

    /**
     * 通过 {@link HarnessAgent} 执行一轮旅行规划/对话，并输出兼容前端协议的 SSE 数据流。
     */
    public Flux<String> executeStream(String prompt, String userId, String sessionId, String traceId) {
        if (prompt == null || prompt.isBlank()) {
            return Flux.error(new IllegalArgumentException("prompt must not be blank"));
        }
        String effectiveTraceId = (traceId == null || traceId.isBlank())
                ? "tr-" + userId + "-" + System.currentTimeMillis()
                : traceId.trim();

        return Flux.create(sink -> {
            HarnessAgent agent = getOrCreateAgent();
            Long chatId;
            try (V6MdcScope ignored = V6MdcScope.open(
                    effectiveTraceId, userId, sessionId, null, ROOT_AGENT_NAME, null, 0,
                    AgentEventType.ORCHESTRATOR_ROUND.getType())) {
                chatId = openRoundSafely(userId, sessionId, effectiveTraceId, prompt);
            }
            TravelRunScope scope = new TravelRunScope(userId, sessionId, chatId, effectiveTraceId);
            ObservabilityRunState runState = new ObservabilityRunState(scope, sink::next);

            RuntimeContext runtimeContext = RuntimeContext.builder()
                    .userId(userId)
                    .sessionId(sessionId)
                    .put(TravelRunScope.class, scope)
                    .put(ObservabilityRunState.class, runState)
                    .put("chatId", chatId)
                    .put("traceId", effectiveTraceId)
                    .put(AgentSpawnTool.CTX_FORCE_SYNC, Boolean.TRUE)
                    .put(AgentSpawnTool.CTX_FORCE_SYNC_TIMEOUT_SECONDS, 120)
                    .build();

            AtomicBoolean bannerEmitted = new AtomicBoolean(false);
            AtomicBoolean cancelledByStream = new AtomicBoolean(false);
            AtomicBoolean completedOrErrored = new AtomicBoolean(false);
            StringBuilder streamedText = new StringBuilder();
            AtomicReference<String> finalResultText = new AtomicReference<>("");
            runState.onPreambleCleared(() -> {
                synchronized (streamedText) {
                    streamedText.setLength(0);
                }
            });

            try (V6MdcScope ignored = V6MdcScope.open(
                    scope, ROOT_AGENT_NAME, null, 0, AgentEventType.ORCHESTRATOR_ROUND.getType())) {
                log.info("[V6] HarnessAgent 开始执行 | traceId={} | userId={} | sessionId={} | chatId={}",
                        effectiveTraceId, userId, sessionId, chatId);
            }

            UserMessage turnMessage = buildTurnUserMessage(prompt, chatId);
            Disposable innerSubscription = agent.streamEvents(turnMessage, runtimeContext)
                    .subscribe(
                            event -> onAgentEvent(event, sink::next, streamedText, finalResultText),
                            error -> {
                                completedOrErrored.set(true);
                                try (V6MdcScope ignored = V6MdcScope.open(
                                        runState, ROOT_AGENT_NAME, AgentEventType.ERROR.getType())) {
                                    log.error("[V6] HarnessAgent 执行异常 | traceId={}", effectiveTraceId, error);
                                    closeRoundSafely(chatId, null, ChatHistoryDO.FinishReason.FAILED, runState);
                                }
                                removeSessionSafely(effectiveTraceId);
                                sink.error(error);
                            },
                            () -> {
                                completedOrErrored.set(true);
                                boolean cancelled = cancelledByStream.get() || isCancelled(effectiveTraceId);
                                String finalText = finalResultText.get();
                                if (!cancelled) {
                                    boolean emptyStreamed;
                                    synchronized (streamedText) {
                                        emptyStreamed = streamedText.isEmpty();
                                    }
                                    if (emptyStreamed) {
                                        String body = (finalText != null && !finalText.isBlank())
                                                ? finalText
                                                : "抱歉，本次未生成有效回复，请稍后重试。";
                                        sink.next(body);
                                    }
                                    if (bannerEmitted.compareAndSet(false, true)) {
                                        sink.next(FINAL_BANNER);
                                    }
                                    if (runState.isTasksMutated()) {
                                        sink.next(SSE_TASKS_UPDATED_SIGNAL);
                                    }
                                }

                                String reply;
                                synchronized (streamedText) {
                                    reply = cancelled
                                            ? "（用户已停止本次规划）"
                                            : (!streamedText.isEmpty() ? streamedText.toString() : finalText);
                                }
                                String finishReason = cancelled
                                        ? ChatHistoryDO.FinishReason.CANCELLED
                                        : ChatHistoryDO.FinishReason.FINISH;
                                try (V6MdcScope ignored = V6MdcScope.open(
                                        runState, ROOT_AGENT_NAME, AgentEventType.ORCHESTRATOR_FINISH.getType())) {
                                    closeRoundSafely(chatId, reply, finishReason, runState);
                                }
                                removeSessionSafely(effectiveTraceId);
                                sink.complete();
                            });

            sink.onCancel(() -> {
                cancelledByStream.set(true);
                if (!completedOrErrored.get() && agentMetrics != null) {
                    agentMetrics.recordAgentStop();
                }
                try (V6MdcScope ignored = V6MdcScope.open(
                        runState, ROOT_AGENT_NAME, AgentEventType.ORCHESTRATOR_FINISH.getType())) {
                    closeRoundSafely(chatId, "（用户已停止本次规划）", ChatHistoryDO.FinishReason.CANCELLED, runState);
                }
                removeSessionSafely(effectiveTraceId);
                if (!innerSubscription.isDisposed()) {
                    innerSubscription.dispose();
                }
            });

            sink.onDispose(() -> {
                if (!innerSubscription.isDisposed()) {
                    innerSubscription.dispose();
                }
            });
        });
    }

    HarnessAgent getOrCreateAgent() {
        HarnessAgent existing = cachedAgent;
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            if (cachedAgent != null) {
                return cachedAgent;
            }
            Model streaming = explicitStreamingModel != null ? explicitStreamingModel : modelFactory.streaming();
            Model compaction = explicitCompactionModel != null ? explicitCompactionModel : modelFactory.blocking();

            Toolkit toolkit = new Toolkit();

            CompactionConfig compactionConfig = CompactionConfig.builder()
                    .model(compaction)
                    .triggerMessages(24)
                    .keepMessages(10)
                    .flushBeforeCompact(true)
                    .offloadBeforeCompact(false)
                    .build();

            MemoryConfig memoryConfig = MemoryConfig.builder()
                    .model(compaction)
                    .build();

            HarnessAgent.Builder builder = HarnessAgent.builder()
                    .name(ROOT_AGENT_NAME)
                    .description("AgentScope HarnessAgent travel planner")
                    .sysPrompt(SYSTEM_PROMPT)
                    .model(streaming)
                    .toolkit(toolkit)
                    .hook(observabilityHook)
                    .maxIters(maxIters)
                    .workspace(workspaceRoot)
                    .stateStore(new JsonFileAgentStateStore(
                            workspaceRoot.resolve("state").resolve(ROOT_AGENT_NAME)))
                    .compaction(compactionConfig)
                    .memory(memoryConfig)
                    .disableFilesystemTools()
                    .disableShellTool()
                    .disableWebTools()
                    .disableAtPathExpansion()
                    .disableWorkspaceContext()
                    .disableDynamicSkills()
                    .disableDefaultWorkspaceSkills()
                    .disableDynamicSubagents()
                    .disableToolsConfig();

            subagentCatalog.registerAll(builder, compaction, observabilityHook);

            HarnessAgent built = builder.build();
            cachedAgent = built;
            return built;
        }
    }

    @PreDestroy
    public void close() {
        HarnessAgent agent = cachedAgent;
        cachedAgent = null;
        if (agent != null) {
            try {
                agent.close();
            } catch (Exception e) {
                log.warn("[V6] 关闭 HarnessAgent 异常", e);
            }
        }
    }

    static UserMessage buildTurnUserMessage(String prompt, Long chatId) {
        return buildTurnUserMessage(prompt, chatId, LocalDate.now());
    }

    static UserMessage buildTurnUserMessage(String prompt, Long chatId, LocalDate today) {
        LocalDate effectiveDate = today != null ? today : LocalDate.now();
        String dayOfWeek = effectiveDate.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.CHINA);
        String dateInfo = "today=" + effectiveDate + "（" + dayOfWeek + "）";
        String meta = chatId == null
                ? "[当前系统时间: " + dateInfo + "]"
                : "[当前系统时间: " + dateInfo + " | 当前会话轮次: current_chat_id=" + chatId
                        + "；若需用 queryTravelTasks 回溯同窗口早期行程，可配合 WHERE chat_id < " + chatId + "]";
        return new UserMessage(meta + "\n" + prompt);
    }

    private static void onAgentEvent(AgentEvent event,
                                     java.util.function.Consumer<String> emitter,
                                     StringBuilder streamedText,
                                     AtomicReference<String> finalResultText) {
        String source = event.getSource();
        boolean isRoot = source == null || source.isBlank() || ROOT_AGENT_NAME.equals(source);

        if (event instanceof TextBlockDeltaEvent delta) {
            if (!isRoot) {
                return;
            }
            String chunk = delta.getDelta();
            if (chunk != null && !chunk.isEmpty()) {
                synchronized (streamedText) {
                    streamedText.append(chunk);
                }
                emitter.accept(chunk);
            }
            return;
        }
        if (event instanceof AgentResultEvent resultEvent && isRoot) {
            Msg result = resultEvent.getResult();
            if (result != null && result.getTextContent() != null) {
                finalResultText.set(result.getTextContent());
            }
            return;
        }
        if (event instanceof ExceedMaxItersEvent && isRoot) {
            emitter.accept("🔄 已达到最大推理轮次，正在整理当前结果...\n");
        }
    }

    private Long openRoundSafely(String userId, String sessionId, String traceId, String prompt) {
        if (chatHistoryRepository == null) {
            return null;
        }
        try {
            return chatHistoryRepository.openRound(userId, sessionId, traceId, prompt);
        } catch (Exception e) {
            log.warn("[V6] openRound 失败（降级跳过落库）| traceId={}", traceId, e);
            return null;
        }
    }

    private void closeRoundSafely(Long chatId, String reply, String reason, ObservabilityRunState runState) {
        if (chatHistoryRepository == null || chatId == null) {
            return;
        }
        try {
            chatHistoryRepository.closeRound(chatId, reply, reason, runState.inputTokens(), runState.outputTokens());
        } catch (Exception e) {
            log.warn("[V6] closeRound 失败 | chatId={}", chatId, e);
        }
    }

    private boolean isCancelled(String traceId) {
        return agentSessionRegistry != null && agentSessionRegistry.isCancelled(traceId);
    }

    private void removeSessionSafely(String traceId) {
        if (agentSessionRegistry != null && traceId != null) {
            agentSessionRegistry.remove(traceId);
        }
    }

    private static Path resolveWorkspace(String configured) {
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured.trim());
        }
        String userDir = System.getProperty("user.dir");
        if (userDir != null && !userDir.isBlank()) {
            return Path.of(userDir, "temp", "v6-workspace");
        }
        return Path.of(System.getProperty("java.io.tmpdir"), "agentic-travel-hub", "v6-workspace");
    }
}
