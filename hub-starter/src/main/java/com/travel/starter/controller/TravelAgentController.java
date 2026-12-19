package com.travel.starter.controller;
// 爱你哦 
import com.travel.aiagent.auth.UserContext;
import com.travel.aiagent.common.memory.ShortTermMemory;
import com.travel.aiagent.common.router.IntentRecognitionRouter;
import com.travel.aiagent.common.session.AgentSession;
import com.travel.aiagent.common.session.AgentSessionRegistry;
import com.travel.aiagent.common.constant.AgentEventType;
import com.travel.aiagent.common.utils.AgentMDC;
import com.travel.aiagent.v6.hook.V6MdcScope;
import com.travel.aiagent.v0.DualCoreReactEngine;
import com.travel.aiagent.v1.GraphReactEngine;
import com.travel.aiagent.v2.OrchestratorAgent;
import com.travel.aiagent.v3.OrchestratorGraphAgent;
import com.travel.aiagent.v6.HarnessTravelEngine;
import com.travel.starter.vo.ServiceResponse;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

/**
 * Travel Agent 接口层 —— v0 / v1 / v2 架构迭代。
 *
 * <ul>
 *   <li>{@code /chat/stream/v0} — while-if-else ReAct（双模型分离）</li>
 *   <li>{@code /chat/stream/v1} — 手写状态机 Graph</li>
 *   <li>{@code /chat/stream/v2} — 多 Agent + 编排者 while 循环</li>
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/api/aiagent")
public class TravelAgentController {

    // ─── 引擎 ───
    @Resource
    private DualCoreReactEngine v0Engine;

    @Resource
    private GraphReactEngine v1Engine;

    @Resource
    private OrchestratorAgent v2Engine;

    @Resource
    private OrchestratorGraphAgent v3Engine;

    @Resource
    private HarnessTravelEngine v6Engine;

    // ─── 共享组件 ───
    @Resource
    private ShortTermMemory shortTermMemory;

    @Resource
    private IntentRecognitionRouter intentRecognitionRouter;

    @Resource
    private ChatClient assistantClient;

    @Resource
    private AgentSessionRegistry agentSessionRegistry;

    // ═══════════════════════════════════════
    // v0：while-if-else ReAct
    // ═══════════════════════════════════════

    @GetMapping(value = "/chat/stream/v0", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chatStreamV0(
            @RequestParam("prompt") String prompt,
            @RequestParam(value = "sessionId", defaultValue = "session_001") String sessionId) {
        // 在 servlet 线程上取出登录用户。下面的 Flux 跑在 boundedElastic，ThreadLocal 已经没了。
        final String userId = UserContext.require().sessionKey();

        return Flux.<String>create(sink -> {
            try {
                String intent = intentRecognitionRouter.doIntentRecognition(prompt);
                if (intent.equals("PLAN")) {
                    log.info("[V0] ReAct 引擎启动");
                    sink.next("✨ [V0 · ReAct] 收到任务，红豆开始规划喵！\n\n");
                    shortTermMemory.addUserTalking(userId, sessionId, prompt);
                    String history = shortTermMemory.getMemoryByUserIdAndSessionId(userId, sessionId);
                    String result = v0Engine.execute(prompt, history, sink::next);
                    shortTermMemory.addAgentTalking(userId, sessionId, result);
                    sink.next("\n🎉 最终规划完成：\n" + result);
                } else {
                    log.info("[V0] 闲聊模式");
                    sink.next(assistantClient.prompt().user(prompt).call().content());
                }
                sink.complete();
            } catch (Exception e) {
                log.error("[V0] 接口异常", e);
                sink.error(new RuntimeException("系统爆炸了！"));
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }

    // ═══════════════════════════════════════
    // v1：手写状态机 Graph
    // ═══════════════════════════════════════

    @GetMapping(value = "/chat/stream/v1", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chatStreamV1(
            @RequestParam("prompt") String prompt,
            @RequestParam(value = "sessionId", defaultValue = "session_001") String sessionId) {
        final String userId = UserContext.require().sessionKey();

        return Flux.<String>create(sink -> {
            try {
                String intent = intentRecognitionRouter.doIntentRecognition(prompt);
                if (intent.equals("PLAN")) {
                    log.info("[V1] Graph 引擎启动");
                    sink.next("✨ [V1 · Graph] 收到任务，红豆开始规划喵！\n\n");
                    shortTermMemory.addUserTalking(userId, sessionId, prompt);
                    String history = shortTermMemory.getMemoryByUserIdAndSessionId(userId, sessionId);
                    String result = v1Engine.execute(prompt, history, sink::next);
                    shortTermMemory.addAgentTalking(userId, sessionId, result);
                    sink.next("\n🎉 最终规划完成：\n" + result);
                } else {
                    log.info("[V1] 闲聊模式");
                    sink.next(assistantClient.prompt().user(prompt).call().content());
                }
                sink.complete();
            } catch (Exception e) {
                log.error("[V1] 接口异常", e);
                sink.error(new RuntimeException("系统爆炸了！"));
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }

    // ═══════════════════════════════════════
    // v2：多 Agent + 编排者 while 循环
    // ═══════════════════════════════════════

    @GetMapping(value = "/chat/stream/v2", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chatStreamV2(
            @RequestParam("prompt") String prompt,
            @RequestParam(value = "sessionId", defaultValue = "session_001") String sessionId) {
        final String userId = UserContext.require().sessionKey();

        return Flux.<String>create(sink -> {
            try {
                String intent = intentRecognitionRouter.doIntentRecognition(prompt);
                if (intent.equals("PLAN")) {
                    log.info("[V2] 多Agent 引擎启动");
                    sink.next("✨ [V2 · Multi-Agent] 收到任务，红豆调度专家团队中喵！\n\n");
                    shortTermMemory.addUserTalking(userId, sessionId, prompt);
                    String history = shortTermMemory.getMemoryByUserIdAndSessionId(userId, sessionId);
                    String result = v2Engine.execute(prompt, history, sink::next);
                    shortTermMemory.addAgentTalking(userId, sessionId, result);
                    sink.next("\n🎉 专家团队规划完成：\n" + result);
                } else {
                    log.info("[V2] 闲聊模式");
                    sink.next(assistantClient.prompt().user(prompt).call().content());
                }
                sink.complete();
            } catch (Exception e) {
                log.error("[V2] 接口异常", e);
                sink.error(new RuntimeException("系统爆炸了！"));
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }

    // ═══════════════════════════════════════
    // v3：多 Agent + Spring AI Alibaba Graph（原生流式）
    // ═══════════════════════════════════════

    @GetMapping(value = "/chat/stream/v3", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chatStreamV3(
            @RequestParam("prompt") String prompt,
            @RequestParam(value = "sessionId", defaultValue = "session_001") String sessionId,
            @RequestParam(value = "traceId", required = false) String traceId) {
        // servlet 线程上取登录用户，再显式传给图。不接受请求参数里的 userId，也不把 ThreadLocal 丢进 boundedElastic。
        final String userId = UserContext.require().sessionKey();
        if (traceId != null && !traceId.isBlank()) {
            AgentMDC.setTraceId(traceId);
        }
        log.info("[V3] 收到请求 | userId={} | sessionId={} | traceId={}", userId, sessionId, traceId);

        String intent = intentRecognitionRouter.doIntentRecognition(prompt);
        if (!"PLAN".equals(intent)) {
            log.info("[V3] 闲聊模式");
            return Flux.just(assistantClient.prompt().user(prompt).call().content());
        }

        // traceId 透传：前端可传（单次请求），缺省则生成，贯穿整条链路
        if (traceId == null || traceId.isBlank()) {
            traceId = "tr-" + userId + "-" + System.currentTimeMillis();
        }
        AgentMDC.setTraceId(traceId);
        AgentMDC.setUserId(userId);
        AgentMDC.setSessionId(sessionId);

        log.info("[V3] Graph多Agent 流式引擎启动 | traceId={}", traceId);
        shortTermMemory.addUserTalking(userId, sessionId, prompt);

        Sinks.Many<String> sink = Sinks.many().unicast().onBackpressureBuffer();

        // 先推欢迎语
        sink.tryEmitNext("✨ [V3 · Graph Multi-Agent] 两层Graph嵌套，红豆调度专家团队中喵！\n\n");

        // 图执行放独立线程，每到一个节点就 tryEmitNext 实时推给前端
        final String streamTraceId = traceId;
        Disposable disposable = v3Engine.executeStream(prompt, userId, sessionId, streamTraceId)
                .doOnNext(sink::tryEmitNext)
                .doOnComplete(sink::tryEmitComplete)
                .doOnError(e -> {
                    log.error("[V3] 接口异常", e);
                    sink.tryEmitNext("系统爆炸了！" + e.getMessage());
                    sink.tryEmitComplete();
                })
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe();

        // 注册进行中会话：traceId → (Disposable + sink)，供「停止」接口定位中断
        agentSessionRegistry.register(traceId, disposable, sink);
        log.info("[V3] 会话已注册，可停止 | traceId={}", traceId);

        return sink.asFlux();
    }

    // ═══════════════════════════════════════
    // v6：AgentScope HarnessAgent（原生流式 + Hook 观测）
    // ═══════════════════════════════════════

    @GetMapping(value = "/chat/stream/v6", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> chatStreamV6(
            @RequestParam("prompt") String prompt,
            @RequestParam(value = "sessionId", defaultValue = "session_001") String sessionId,
            @RequestParam(value = "traceId", required = false) String traceId) {
        final String userId = UserContext.require().sessionKey();
        final String streamTraceId = (traceId == null || traceId.isBlank())
                ? "tr-" + userId + "-" + System.currentTimeMillis()
                : traceId.trim();

        return Flux.defer(() -> {
            // v6 直接返回引擎流，不再手动订阅转发。停止信号会保留订阅前的完成事件。
            Sinks.Many<String> stopSignal = Sinks.many().unicast().onBackpressureBuffer();
            AgentSession session = new AgentSession(stopSignal::tryEmitComplete, stopSignal);
            if (!agentSessionRegistry.registerIfAbsent(streamTraceId, session)) {
                return Flux.just("该请求正在执行，请勿重复发送。");
            }
            return Flux.defer(() -> {
                        if (session.getCancelled().get()) {
                            return Flux.<String>empty();
                        }
                        try (V6MdcScope ignored = V6MdcScope.open(
                                streamTraceId, userId, sessionId, null,
                                HarnessTravelEngine.ROOT_AGENT_NAME, null, null,
                                AgentEventType.ORCHESTRATOR_ROUND.getType())) {
                            log.info("[V6] 收到请求 | userId={} | sessionId={} | traceId={}", userId, sessionId, streamTraceId);
                            return v6Engine.executeStream(prompt, userId, sessionId, streamTraceId);
                        }
                    })
                    .subscribeOn(Schedulers.boundedElastic())
                    .onErrorResume(e -> {
                        try (V6MdcScope errMdc = V6MdcScope.open(
                                streamTraceId, userId, sessionId, null,
                                HarnessTravelEngine.ROOT_AGENT_NAME, null, null,
                                AgentEventType.ERROR.getType())) {
                            log.error("[V6] 接口异常 | traceId={}", streamTraceId, e);
                        }
                        return Flux.just("系统爆炸了！" + e.getMessage());
                    })
                    .startWith("✨ [V6 · AgentScope Harness] 收到任务，红豆调度规划引擎中喵！\n\n")
                    .takeUntilOther(stopSignal.asFlux())
                    .doFinally(signal -> agentSessionRegistry.removeIfCurrent(streamTraceId, session));
        });
    }

    // ═══════════════════════════════════════
    // v3：用户停止（协作式取消）
    // ═══════════════════════════════════════

    /**
     * 停止进行中的 v3 / v6 会话。v6 的停止信号通过 takeUntilOther 取消上游。
     *
     * <p>协作式取消三层机制：
     * <ol>
     *   <li>置 cancelled 标志 → 各 node 检查点读到后优雅走 finish 退出</li>
     *   <li>dispose() 图执行订阅 → 不再启动新的 node / LLM / 工具</li>
     *   <li>sink.tryEmitComplete() → 前端 SSE 立即关闭</li>
     * </ol>
     *
     * <p>幂等：traceId 不存在（已停止/已结束）时直接返回 success。
     * 对 v0/v1/v2（同步阻塞模型）的 traceId 天然是 no-op。
     */
    @PostMapping(value = "/chat/stop")
    public ServiceResponse<Void> stop(@RequestParam("traceId") String traceId) {
        AgentSession session = agentSessionRegistry.remove(traceId);
        if (session == null) {
            log.info("[V3] 停止请求：会话不存在或已结束，忽略 | traceId={}", traceId);
            return ServiceResponse.success();
        }
        session.getCancelled().set(true);
        session.getSubscription().dispose();
        session.getSink().tryEmitComplete();
        log.info("[V3] 用户停止会话 | traceId={}", traceId);
        return ServiceResponse.success();
    }

    // ═══════════════════════════════════════
    // 记忆查看器：实时查看 ShortTermMemory 内容
    // ═══════════════════════════════════════

    @GetMapping(value = "/memory/view", produces = MediaType.TEXT_PLAIN_VALUE)
    public String viewMemory(
            @RequestParam(value = "sessionId", defaultValue = "session_001") String sessionId) {
        return shortTermMemory.getMemoryByUserIdAndSessionId(UserContext.require().sessionKey(), sessionId);
    }
}
