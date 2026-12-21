package com.travel.aiagent.v6;

import com.travel.aiagent.common.constant.AgentEventType;
import com.travel.aiagent.common.domain.ChatHistoryDO;
import com.travel.aiagent.common.memory.ChatCompactionService;
import com.travel.aiagent.common.metrics.AgentMetrics;
import com.travel.aiagent.common.repository.ChatHistoryRepository;
import com.travel.aiagent.common.service.LlmCallLogService;
import com.travel.aiagent.common.session.AgentSessionRegistry;
import com.travel.aiagent.v6.agent.TravelSubagentCatalog;
import com.travel.aiagent.v6.config.AgentScopeModelFactory;
import com.travel.aiagent.v6.grounding.ConstraintStore;
import com.travel.aiagent.v6.grounding.EvidenceRegistry;
import com.travel.aiagent.v6.grounding.BudgetTool;
import com.travel.aiagent.v6.grounding.CitationReview;
import com.travel.aiagent.v6.grounding.GroundingModel;
import com.travel.aiagent.v6.grounding.GovernanceLog;
import com.travel.aiagent.v6.grounding.PlanConstraints;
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
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.tool.AgentSpawnTool;
import io.micrometer.tracing.Tracer;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.scheduler.Schedulers;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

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
            5. 历史摘要仅供理解背景，以用户最新明确的更正为准。子专家看不到对话历史，只向其提供独立完整的任务和相关事实、约束，禁止转发整段历史。
            6. 专家返回 CLARIFY 时先核对已有信息。能补全时用 agent_spawn 重新派发完整任务，不指定 label；仍缺信息则只向用户询问缺项，不要重复派发相同的模糊任务。
            7. 仅沿用本轮专家实际提供的 [F数字] 引用，不从历史复用编号。搜索摘要不代表实时库存或成交价。只有收到成功写入回执才能宣称已保存。
            8. 检查所选方案的跨专家依赖、通勤和隐性成本；疑点先查证，不把推测升级为用户的硬要求。安全限制未核实先澄清。
            9. 有人民币总预算时，汇总各专家已选项目，先调用 checkPlanBudget 核算全稿，超额则调整，费用缺失则补查或澄清。
               仅汇报申报估算，不可编造金额、将未知费用视为免费或将备选重复计费。需保存时把完整 tasksJson 连同 costs 和 costsComplete 原样派给行程专家。
            """;

    private final AgentScopeModelFactory modelFactory;
    private final Model explicitStreamingModel;
    private final Model explicitCompactionModel;
    private final Model explicitGroundingModel;
    private final TravelTaskToolAdapter travelTaskToolAdapter;
    private final TravelSubagentCatalog subagentCatalog;
    private final ObservabilityHook observabilityHook;
    private final AgentMetrics agentMetrics;
    private final AgentSessionRegistry agentSessionRegistry;
    private final ChatHistoryRepository chatHistoryRepository;
    private final ChatCompactionService chatCompactionService;
    private final InMemoryAgentStateStore workingState = new InMemoryAgentStateStore();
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
            ChatCompactionService chatCompactionService,
            @Value("${agentscope.v6.workspace:}") String configuredWorkspace,
            @Value("${agentscope.v6.max-iters:" + DEFAULT_MAX_ITERS + "}") int maxIters) {
        this.modelFactory = Objects.requireNonNull(modelFactory, "modelFactory must not be null");
        this.explicitStreamingModel = null;
        this.explicitCompactionModel = null;
        this.explicitGroundingModel = null;
        this.travelTaskToolAdapter = Objects.requireNonNull(travelTaskToolAdapter, "travelTaskToolAdapter must not be null");
        this.subagentCatalog = Objects.requireNonNull(subagentCatalog, "subagentCatalog must not be null");
        this.agentMetrics = agentMetrics;
        this.agentSessionRegistry = agentSessionRegistry;
        this.chatHistoryRepository = chatHistoryRepository;
        this.chatCompactionService = chatCompactionService;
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
        this(streamingModel, compactionModel, travelTaskToolAdapter, subagentCatalog, tracer, agentMetrics,
                agentSessionRegistry, chatHistoryRepository, llmCallLogService, null, workspaceRoot, maxIters);
    }

    HarnessTravelEngine(Model streamingModel, Model compactionModel, TravelTaskToolAdapter travelTaskToolAdapter,
                        TravelSubagentCatalog subagentCatalog, Tracer tracer, AgentMetrics agentMetrics,
                        AgentSessionRegistry agentSessionRegistry, ChatHistoryRepository chatHistoryRepository,
                        LlmCallLogService llmCallLogService, ChatCompactionService chatCompactionService,
                        Path workspaceRoot, int maxIters) {
        this(streamingModel, compactionModel, travelTaskToolAdapter, subagentCatalog, tracer, agentMetrics,
                agentSessionRegistry, chatHistoryRepository, llmCallLogService, chatCompactionService, workspaceRoot, maxIters, null);
    }

    HarnessTravelEngine(Model streamingModel, Model compactionModel, TravelTaskToolAdapter travelTaskToolAdapter,
                        TravelSubagentCatalog subagentCatalog, Tracer tracer, AgentMetrics agentMetrics,
                        AgentSessionRegistry agentSessionRegistry, ChatHistoryRepository chatHistoryRepository,
                        LlmCallLogService llmCallLogService, ChatCompactionService chatCompactionService,
                        Path workspaceRoot, int maxIters, Model groundingModel) {
        this.explicitGroundingModel = groundingModel;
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
        this.chatCompactionService = chatCompactionService;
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
            if (sink.isCancelled()) {
                return;
            }
            HarnessAgent agent = getOrCreateAgent();
            Long chatId;
            try (V6MdcScope ignored = V6MdcScope.open(
                    effectiveTraceId, userId, sessionId, null, ROOT_AGENT_NAME, null, 0,
                    AgentEventType.ORCHESTRATOR_ROUND.getType())) {
                chatId = openRoundSafely(userId, sessionId, effectiveTraceId, prompt);
            }
            TravelRunScope scope = new TravelRunScope(userId, sessionId, chatId, effectiveTraceId);
            RoundSubscriber round = new RoundSubscriber(scope, sink);
            // 先绑定取消回调。即使此时尚未收到内层 onSubscribe，BaseSubscriber 也会取消迟到的订阅。
            sink.onCancel(round::stop);
            if (sink.isCancelled() || isCancelled(effectiveTraceId)) {
                round.stop();
                return;
            }
            Model model = modelFactory == null ? explicitGroundingModel : modelFactory.blocking();
            GroundingModel reviewer = model == null ? null : new GroundingModel(model, round.runState::addTokenUsage);
            var audit = new GovernanceLog(effectiveTraceId);
            Flux.<AgentEvent>defer(() -> {
                audit.info("进入幻觉治理流程 | chatId={} | 来源=同窗口用户原话，不采信助手回复或摘要", chatId);
                List<String> inputs = new ArrayList<>();
                if (chatHistoryRepository != null && chatId != null) {
                    try {
                        inputs.addAll(chatHistoryRepository.constraintInputs(userId, sessionId, chatId));
                    } catch (DataAccessException error) {
                        audit.info("历史约束不可用，禁止整稿替换 | cause={}", error.getClass().getSimpleName());
                        return streamPlan(agent, round, scope, prompt, PlanConstraints.unverified(prompt), reviewer);
                    }
                } else if (chatHistoryRepository != null) {
                    audit.info("历史约束不可用，禁止整稿替换 | cause=缺少当前轮次编号");
                    return streamPlan(agent, round, scope, prompt, PlanConstraints.unverified(prompt), reviewer);
                }
                inputs.add(prompt);
                return PlanConstraints.extract(reviewer, inputs, audit).flatMapMany(plan -> {
                    if (sink.isCancelled() || round.isDisposed()) return Flux.empty();
                    return streamPlan(agent, round, scope, prompt, plan, reviewer);
                });
            }).doFinally(signal -> audit.info("幻觉治理流程结束 | signal={} | 行程实际变更={}", signal, round.runState.isTasksMutated()))
                    .subscribe(round);
        });
    }

    private Flux<AgentEvent> streamPlan(HarnessAgent agent, RoundSubscriber round, TravelRunScope scope,
                                        String prompt, PlanConstraints plan, GroundingModel reviewer) {
        EvidenceRegistry registry = new EvidenceRegistry();
        var audit = new GovernanceLog(scope.traceId());
        audit.info("约束快照 | 条数={} | 日期闭区间={} | 总预算上限CNY={} | 待澄清={} | 其余语义约束仅提示主控，未做硬校验",
                plan.active().size(), plan.dates().quote(), plan.budgetCny(), plan.requiresClarification());
        plan.active().forEach((key, source) -> audit.detail("生效约束", java.util.Map.of(key, source)));
        // 框架会自动恢复同名会话，故每次执行独占一个临时槽。工具仍从 TravelRunScope 读取真实窗口。
        String executionId = UUID.randomUUID().toString();
        RuntimeContext runtimeContext = RuntimeContext.builder()
                .userId(scope.userId())
                .sessionId(executionId)
                .put(TravelRunScope.class, scope)
                .put(ConstraintStore.class, plan.dates())
                .put(PlanConstraints.class, plan)
                .put(EvidenceRegistry.class, registry)
                .put(ObservabilityRunState.class, round.runState)
                .put("chatId", scope.chatId())
                .put("traceId", scope.traceId())
                .put(AgentSpawnTool.CTX_FORCE_SYNC, Boolean.TRUE)
                .put(AgentSpawnTool.CTX_FORCE_SYNC_TIMEOUT_SECONDS, 120)
                .build();
        List<Msg> messages;
        try (V6MdcScope ignored = V6MdcScope.open(
                scope, ROOT_AGENT_NAME, null, 0, AgentEventType.ORCHESTRATOR_ROUND.getType())) {
            log.info("[V6] HarnessAgent 开始执行 | traceId={} | chatId={} | constraints={} | clarify={}",
                    scope.traceId(), scope.chatId(), plan.active().size(), plan.requiresClarification());
            messages = buildRootMessages(prompt, scope, plan);
        }
        if (round.isDisposed() || isCancelled(scope.traceId())) return Flux.empty();
        Flux<AgentEvent> stream = agent.streamEvents(messages, runtimeContext).doFinally(signal -> {
            agent.clearStateCache(scope.userId(), executionId);
            workingState.delete(scope.userId(), executionId);
        });
        if (reviewer == null) return stream;
        return stream.concatWith(Flux.defer(() -> CitationReview.review(reviewer, registry, round.reply(), audit)
                .doOnNext(result -> audit.info("引用语义影子复核结束 | 支持={} | 矛盾={} | 未核实={} | 不拦截已发送正文",
                        result.supported(), result.contradicted(), result.unknown()))
                .thenMany(Flux.empty())));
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
            toolkit.registerTool(new BudgetTool());

            CompactionConfig compactionConfig = CompactionConfig.builder()
                    .model(compaction)
                    // 历史已按业务轮次压缩；运行时仅按模型上下文预算压缩，避免超过 11 轮就重复总结。
                    .triggerMessages(0)
                    .keepMessages(10)
                    .flushBeforeCompact(false)
                    .offloadBeforeCompact(false)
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
                    .stateStore(workingState)
                    .compaction(compactionConfig)
                    .disableMemoryTools()
                    .disableMemoryHooks()
                    .disableTranscript()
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
            // 澄清后只允许派发新的完整任务，不复用旧专家的私有上下文。
            built.getDelegate().getToolkit().removeTool("agent_send");
            // 2.0.5 的专家列表按工具实例维护，不能向其他业务窗口暴露已派发的专家标识。
            built.getDelegate().getToolkit().removeTool("agent_list");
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

    /** 只在主控入口将业务轮次转换为框架消息，历史不进入会被子专家继承的运行上下文。 */
    private List<Msg> buildRootMessages(String prompt, TravelRunScope scope, PlanConstraints plan) {
        List<Msg> messages = new ArrayList<>();
        if (chatCompactionService != null && scope.chatId() != null) {
            ChatCompactionService.History history = chatCompactionService.loadHistory(
                    scope.userId(), scope.sessionId(), scope.chatId());
            if (history.summary() != null && !history.summary().isBlank()) {
                messages.add(assistantMessage("【早期对话摘要，仅供参考】\n" + EvidenceRegistry.stripHistoryRefs(history.summary())));
            }
            for (ChatHistoryDO turn : history.rounds()) {
                messages.add(new UserMessage(EvidenceRegistry.stripHistoryRefs(turn.getUserInput())));
                messages.add(assistantMessage(EvidenceRegistry.stripHistoryRefs(turn.getFinalReply())));
            }
        }
        if (!plan.active().isEmpty() || plan.requiresClarification()) {
            messages.add(new UserMessage(EvidenceRegistry.stripHistoryRefs(plan.summary())));
        }
        messages.add(buildTurnUserMessage(prompt, scope.chatId()));
        return messages;
    }

    private static Msg assistantMessage(String text) {
        return Msg.builder().role(MsgRole.ASSISTANT).textContent(text).build();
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

    /** 单次订阅独占一轮状态。正文修改与终态竞争共用同一把锁，落库和取消上游在锁外执行。 */
    private final class RoundSubscriber extends BaseSubscriber<AgentEvent> {
        private final TravelRunScope scope;
        private final FluxSink<String> sink;
        private final ObservabilityRunState runState;
        private final StringBuilder streamedText = new StringBuilder();
        private String finalText = "";
        private volatile boolean terminated;

        RoundSubscriber(TravelRunScope scope, FluxSink<String> sink) {
            this.scope = scope;
            this.sink = sink;
            this.runState = new ObservabilityRunState(scope, this::emit);
            runState.onPreambleCleared(this::clearPreamble);
        }

        private synchronized void clearPreamble() {
            if (!terminated) {
                streamedText.setLength(0);
            }
        }

        private void emit(String frame) {
            if (!terminated && !sink.isCancelled()) {
                sink.next(frame);
            }
        }

        @Override
        protected void hookOnNext(AgentEvent event) {
            if (terminated || sink.isCancelled()) {
                return;
            }
            String source = event.getSource();
            if (source != null && !source.isBlank() && !ROOT_AGENT_NAME.equals(source)) {
                return;
            }
            if (event instanceof TextBlockDeltaEvent delta) {
                String chunk = delta.getDelta();
                if (chunk != null && !chunk.isEmpty()) {
                    synchronized (this) {
                        if (terminated) {
                            return;
                        }
                        streamedText.append(chunk);
                    }
                    // 下游可能在收到首段文本时同步取消，不能持锁调用外部回调。
                    emit(chunk);
                }
            } else if (event instanceof AgentResultEvent resultEvent) {
                Msg result = resultEvent.getResult();
                if (result != null && result.getTextContent() != null) {
                    synchronized (this) {
                        if (!terminated) {
                            finalText = result.getTextContent();
                        }
                    }
                }
            } else if (event instanceof ExceedMaxItersEvent) {
                emit("🔄 已达到最大推理轮次，正在整理当前结果...\n");
            }
        }

        private synchronized String reply() {
            return streamedText.isEmpty() ? finalText : streamedText.toString();
        }

        private synchronized boolean claimTerminal() {
            if (terminated) {
                return false;
            }
            terminated = true;
            return true;
        }

        void stop() {
            if (!claimTerminal()) {
                return;
            }
            runState.markCancelled();
            cancel();
            try (V6MdcScope ignored = V6MdcScope.open(
                    runState, ROOT_AGENT_NAME, AgentEventType.ORCHESTRATOR_FINISH.getType())) {
                closeRoundSafely(scope.chatId(), "（用户已停止本次规划）", ChatHistoryDO.FinishReason.CANCELLED, runState);
                if (agentMetrics != null) {
                    agentMetrics.recordAgentStop();
                }
            }
            sink.complete();
        }

        @Override
        protected void hookOnError(Throwable error) {
            if (sink.isCancelled() || isCancelled(scope.traceId())) {
                stop();
                return;
            }
            if (!claimTerminal()) {
                return;
            }
            try (V6MdcScope ignored = V6MdcScope.open(runState, ROOT_AGENT_NAME, AgentEventType.ERROR.getType())) {
                log.error("[V6] HarnessAgent 执行异常 | traceId={}", scope.traceId(), error);
                closeRoundSafely(scope.chatId(), null, ChatHistoryDO.FinishReason.FAILED, runState);
            }
            sink.error(error);
        }

        @Override
        protected void hookOnComplete() {
            if (sink.isCancelled() || isCancelled(scope.traceId())) {
                stop();
                return;
            }
            if (!claimTerminal()) {
                return;
            }
            String reply = reply();
            try (V6MdcScope ignored = V6MdcScope.open(
                    runState, ROOT_AGENT_NAME, AgentEventType.ORCHESTRATOR_FINISH.getType())) {
                closeRoundSafely(scope.chatId(), reply, ChatHistoryDO.FinishReason.FINISH, runState);
            }
            if (streamedText.isEmpty()) {
                sink.next(reply.isBlank() ? "抱歉，本次未生成有效回复，请稍后重试。" : reply);
            }
            sink.next(FINAL_BANNER);
            if (runState.isTasksMutated()) {
                sink.next(SSE_TASKS_UPDATED_SIGNAL);
            }
            sink.complete();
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
            boolean closed = chatHistoryRepository.closeRound(chatId, reply, reason,
                    runState.inputTokens(), runState.outputTokens());
            if (closed && ChatHistoryDO.FinishReason.FINISH.equals(reason) && chatCompactionService != null) {
                scheduleCompaction(runState.scope());
            }
        } catch (Exception e) {
            log.warn("[V6] closeRound 失败 | chatId={}", chatId, e);
        }
    }

    /** 压缩可能调用模型，不阻塞响应收尾，也不把流和整个运行状态带到后台。 */
    private void scheduleCompaction(TravelRunScope scope) {
        try {
            Schedulers.boundedElastic().schedule(() -> {
                try (V6MdcScope ignored = V6MdcScope.open(scope, ROOT_AGENT_NAME, null, null,
                        AgentEventType.ORCHESTRATOR_FINISH.getType())) {
                    chatCompactionService.compactHistory(scope.userId(), scope.sessionId());
                }
            });
        } catch (RuntimeException e) {
            log.warn("[V6] 无法调度历史压缩，保留原文 | chatId={}", scope.chatId(), e);
        }
    }

    private boolean isCancelled(String traceId) {
        return agentSessionRegistry != null && agentSessionRegistry.isCancelled(traceId);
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
