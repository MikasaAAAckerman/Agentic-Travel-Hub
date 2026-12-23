package com.travel.aiagent.v6.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travel.aiagent.common.core.rag.ToolRagChannel;
import com.travel.aiagent.task.TravelTaskTools;
import com.travel.aiagent.v6.hook.ObservabilityHook;
import com.travel.aiagent.v6.hook.ToolRagHook;
import com.travel.aiagent.v6.tool.SpringAiToolBridge;
import com.travel.aiagent.v6.tool.TravelRagTool;
import com.travel.aiagent.v6.tool.TravelTaskToolAdapter;
import com.travel.hubtools.tool.accommodation.HotelBookingTool;
import com.travel.hubtools.tool.clothing.WeatherOutfitTool;
import com.travel.hubtools.tool.entertainment.AttractionAndEntertainmentTool;
import com.travel.hubtools.tool.food.RestaurantSearchTool;
import com.travel.hubtools.tool.search.TavilySearchTool;
import com.travel.hubtools.tool.travel.AmapPOISearchTool;
import com.travel.hubtools.tool.travel.FlightTicketTool;
import com.travel.hubtools.tool.travel.RouteQueryTool;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.model.Model;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 定义并向 {@link HarnessAgent.Builder} 注册 v6 的 6 位垂直领域子专家。
 *
 * <p>每位子专家运行在独立的 {@link ReActAgent} 实例中，按领域隔离挂载 {@code hub-tools} 工具、
 * 可选本地知识库检索（{@link TravelRagTool}）或受控行程工具（{@link TravelTaskToolAdapter}），
 * 并与总控共享同一个 {@link ObservabilityHook}。
 */
@Component
public class TravelSubagentCatalog {

    private static final int DEFAULT_SUBAGENT_MAX_ITERS = 6;
    private static final Set<String> POI_TOOLS = Set.of("poiKeywordSearchTool", "poiAroundSearchTool");
    private static final Set<String> WEATHER_POI_TOOL = Set.of("weatherQueryTool");

    private final TravelTaskToolAdapter travelTaskToolAdapter;
    private final TravelRagTool travelRagTool;
    private final WeatherOutfitTool weatherOutfitTool;
    private final RestaurantSearchTool restaurantSearchTool;
    private final HotelBookingTool hotelBookingTool;
    private final RouteQueryTool routeQueryTool;
    private final FlightTicketTool flightTicketTool;
    private final AmapPOISearchTool amapPOISearchTool;
    private final AttractionAndEntertainmentTool entertainmentTool;
    private final TavilySearchTool tavilySearchTool;
    private final SpringAiToolBridge toolBridge;
    private final ToolRagHook toolRagHook;

    @Autowired
    public TravelSubagentCatalog(
            TravelTaskToolAdapter travelTaskToolAdapter,
            ObjectProvider<TravelRagTool> travelRagToolProvider,
            ObjectProvider<WeatherOutfitTool> weatherOutfitToolProvider,
            ObjectProvider<RestaurantSearchTool> restaurantSearchToolProvider,
            ObjectProvider<HotelBookingTool> hotelBookingToolProvider,
            ObjectProvider<RouteQueryTool> routeQueryToolProvider,
            ObjectProvider<FlightTicketTool> flightTicketToolProvider,
            ObjectProvider<AmapPOISearchTool> amapPOISearchToolProvider,
            ObjectProvider<AttractionAndEntertainmentTool> entertainmentToolProvider,
            ObjectProvider<TavilySearchTool> tavilySearchToolProvider,
            ObjectProvider<ObjectMapper> objectMapperProvider,
            ObjectProvider<ToolRagChannel> channelProvider,
            @Value("${tool-rag.v6.enabled:true}") boolean enabled,
            @Value("${tool-rag.v6.top-k:5}") int topK,
            @Value("${tool-rag.v6.timeout-ms:3000}") long timeoutMs) {
        var channel = enabled ? getIfAvailable(channelProvider) : null;
        // 业务侧指定常驻的资料查询与联网兜底工具；检索模块不感知具体旅行领域。
        this.toolRagHook = channel == null ? null : new ToolRagHook(channel,
                Set.of("webSearchTool", "searchTravelKnowledge"), topK, Duration.ofMillis(timeoutMs));
        this.travelTaskToolAdapter = Objects.requireNonNull(travelTaskToolAdapter, "travelTaskToolAdapter must not be null");
        this.travelRagTool = getIfAvailable(travelRagToolProvider);
        this.weatherOutfitTool = getIfAvailable(weatherOutfitToolProvider);
        this.restaurantSearchTool = getIfAvailable(restaurantSearchToolProvider);
        this.hotelBookingTool = getIfAvailable(hotelBookingToolProvider);
        this.routeQueryTool = getIfAvailable(routeQueryToolProvider);
        this.flightTicketTool = getIfAvailable(flightTicketToolProvider);
        this.amapPOISearchTool = getIfAvailable(amapPOISearchToolProvider);
        this.entertainmentTool = getIfAvailable(entertainmentToolProvider);
        this.tavilySearchTool = getIfAvailable(tavilySearchToolProvider);
        ObjectMapper mapper = objectMapperProvider != null && objectMapperProvider.getIfAvailable() != null
                ? objectMapperProvider.getIfAvailable()
                : new ObjectMapper();
        this.toolBridge = new SpringAiToolBridge(mapper);
    }

    /**
     * 单元测试极简构造函数：无需加载 {@code hub-tools} Bean，即可验证子专家注册逻辑。
     */
    public TravelSubagentCatalog(TravelTaskToolAdapter travelTaskToolAdapter,
                                 TravelRagTool travelRagTool,
                                 ObjectMapper objectMapper) {
        this.travelTaskToolAdapter = Objects.requireNonNull(travelTaskToolAdapter, "travelTaskToolAdapter must not be null");
        this.travelRagTool = travelRagTool;
        this.toolRagHook = null;
        this.weatherOutfitTool = null;
        this.restaurantSearchTool = null;
        this.hotelBookingTool = null;
        this.routeQueryTool = null;
        this.flightTicketTool = null;
        this.amapPOISearchTool = null;
        this.entertainmentTool = null;
        this.tavilySearchTool = null;
        this.toolBridge = new SpringAiToolBridge(objectMapper != null ? objectMapper : new ObjectMapper());
    }

    /**
     * 向 {@code builder} 批量注册全部 6 位领域子专家。
     */
    public void registerAll(HarnessAgent.Builder builder, Model subagentModel, ObservabilityHook hook) {
        Objects.requireNonNull(builder, "builder must not be null");
        Objects.requireNonNull(subagentModel, "subagentModel must not be null");

        for (SubagentSpec spec : specs()) {
            builder.subagentFactory(
                    spec.name(),
                    spec.description(),
                    ignoredChildSessionId -> buildSubagent(spec, subagentModel, hook));
        }
    }

    /**
     * 返回按固定顺序排列的子专家规格列表，供检视或单测使用。
     */
    public List<SubagentSpec> specs() {
        return List.of(
                new SubagentSpec(
                        "WeatherAgent",
                        "天气穿搭专家：实时天气查询、紫外线防晒、降水雨具、湿度面料推荐、风寒指数、昼夜温差叠穿",
                        """
                                你是旅行天气与穿搭专家（WeatherAgent）。请用中文简洁准确地给出天气情况、昼夜温差与穿衣建议。
                                优先使用天气穿搭工具或联网搜索确认目的地最新天气，严禁凭空编造天气数值。
                                """,
                        this::buildWeatherToolkit
                ),
                new SubagentSpec(
                        "FoodAgent",
                        "美食探索专家：附近餐厅搜索、地道美食推荐、深夜食堂、宠物友好/亲子餐厅、Brunch咖啡馆",
                        """
                                你是旅行美食探索专家（FoodAgent）。请结合用户饮食偏好、禁忌与预算，推荐真实靠谱的餐厅与特色菜品。
                                优先调用美食检索、POI 与知识库工具核实，不要编造不存在的店名或营业状态。
                                """,
                        this::buildFoodToolkit
                ),
                new SubagentSpec(
                        "HotelAgent",
                        "酒店住宿专家：酒店搜索、停车充电桩、周边设施、取消政策、早餐/洗衣/接送机服务",
                        """
                                你是酒店住宿专家（HotelAgent）。请根据出行人数、日期、地段、交通与特殊设施要求推荐合适住宿，并说明关键政策或周边便利性。
                                """,
                        this::buildHotelToolkit
                ),
                new SubagentSpec(
                        "RouteAgent",
                        "出行路线专家：驾车/公交/步行路线规划、实时路况、网约车估价、过路费计算、航班机票与POI查询",
                        """
                                你是出行路线与交通规划专家（RouteAgent）。请给出清晰可达的接驳方案、换乘方式与耗时预估。
                                若用户提出了任何行动能力方面的要求（步行距离、台阶、久站等），只能给出无障碍可达、步行距离短的路线或接驳方式。
                                """,
                        this::buildRouteToolkit
                ),
                new SubagentSpec(
                        "EntertainmentAgent",
                        "景点娱乐专家：博物馆预约、主题乐园攻略、夜生活酒吧、集市市场、寺庙祈福、户外徒步、演出影讯",
                        """
                                你是景点娱乐专家（EntertainmentAgent）。请核实开放时间、预约要求、室内备选或动线顺序，给出可落地的游玩建议。
                                """,
                        this::buildEntertainmentToolkit
                ),
                new SubagentSpec(
                        TravelTaskTools.GROUP_NAME,
                        "行程清单专家：查询、记下、修改或删除当前对话窗口（session_id）的行程。纯规划不要派。要记下新方案时，等其他专家都完成后再派，需把完整定稿清单明细传给它",
                        """
                                你是行程清单执行器（UserTravelTaskAgent），只能使用本次提供的四个行程工具，严禁编造查询结果：
                                - 查（queryTravelTasks）：SQL 只准查视图 v_travel_task_detail_safe（列：id, chat_id, seq, destination, planned_date, status, detail_text, created_at, updated_at）。不要自己写 user_id 或 session_id 条件，服务端会自动注入；若需按历史轮次排查，可依据上游提供的当前 chatId 使用 WHERE chat_id < 当前chatId。禁止 SELECT *。
                                - 记（replacePendingTasks）：仅在总控明确要求写入/更新定稿方案时调用；只替换当前对话窗口的全部 PENDING 草案，不动 ACCEPTED、REJECTED、VISITED，并关联当前 chat_id。
                                - 改（updateTravelTaskStatus）：修改状态为 PENDING、ACCEPTED、REJECTED 或 VISITED。
                                - 删（deleteTravelTask）：删除指定行程。
                                若工具返回「需要用户确认」「查询被拒绝」或报错信息，请在汇报中如实说明，不要自行猜测或挑选。
                                有明确旅行区间时 plannedDate 使用实际日期而非 Day N。若写入返回 VIOLATION，按原任务修正后最多重试一次完整清单；不得删项绕过限制。若无法修正或收到 CLARIFY，停止写入并向总控说明。
                                原样保留定稿的 costs 与 costsComplete；遇到 BUDGET_EXCEEDED 或 BUDGET_UNKNOWN 返回总控重选或补查，禁止改价、漏项或擅填免费。
                                """,
                        this::buildTaskToolkit
                )
        );
    }

    Agent buildSubagent(SubagentSpec spec, Model subagentModel, ObservabilityHook hook) {
        ReActAgent.Builder builder = ReActAgent.builder()
                .name(spec.name())
                .description(spec.description())
                .sysPrompt(spec.sysPrompt() + """

                        不要把搜索摘要当作实时库存。使用工具结果时保留其 [F数字] 引用，不编造编号。
                        仅执行总控委派的当前任务。若缺失执行必需的信息或存在无法消解的歧义，
                        请以 CLARIFY 开头向总控列出缺项或候选，停止执行；不要猜测、直接询问用户或尝试写入。
                        """)
                .model(subagentModel)
                .toolkit(spec.toolkitSupplier().get())
                .maxIters(DEFAULT_SUBAGENT_MAX_ITERS);
        // 工厂每次创建独立专家和工具包；主控及固定的行程读写工具不参与动态筛选。
        if (toolRagHook != null && !TravelTaskTools.GROUP_NAME.equals(spec.name())) {
            builder.hook(toolRagHook);
        }
        if (hook != null) {
            builder.hook(hook);
        }
        return builder.build();
    }

    private Toolkit buildWeatherToolkit() {
        Toolkit toolkit = new Toolkit();
        toolBridge.registerBean(toolkit, weatherOutfitTool);
        toolBridge.registerBean(toolkit, amapPOISearchTool, WEATHER_POI_TOOL);
        toolBridge.registerBean(toolkit, tavilySearchTool);
        registerRagIfAvailable(toolkit);
        return toolkit;
    }

    private Toolkit buildFoodToolkit() {
        Toolkit toolkit = new Toolkit();
        toolBridge.registerBean(toolkit, restaurantSearchTool);
        toolBridge.registerBean(toolkit, amapPOISearchTool, POI_TOOLS);
        toolBridge.registerBean(toolkit, tavilySearchTool);
        registerRagIfAvailable(toolkit);
        return toolkit;
    }

    private Toolkit buildHotelToolkit() {
        Toolkit toolkit = new Toolkit();
        toolBridge.registerBean(toolkit, hotelBookingTool);
        toolBridge.registerBean(toolkit, amapPOISearchTool, POI_TOOLS);
        toolBridge.registerBean(toolkit, tavilySearchTool);
        registerRagIfAvailable(toolkit);
        return toolkit;
    }

    private Toolkit buildRouteToolkit() {
        Toolkit toolkit = new Toolkit();
        toolBridge.registerBean(toolkit, routeQueryTool);
        toolBridge.registerBean(toolkit, flightTicketTool);
        toolBridge.registerBean(toolkit, amapPOISearchTool);
        toolBridge.registerBean(toolkit, tavilySearchTool);
        registerRagIfAvailable(toolkit);
        return toolkit;
    }

    private Toolkit buildEntertainmentToolkit() {
        Toolkit toolkit = new Toolkit();
        toolBridge.registerBean(toolkit, entertainmentTool);
        toolBridge.registerBean(toolkit, amapPOISearchTool, POI_TOOLS);
        toolBridge.registerBean(toolkit, tavilySearchTool);
        registerRagIfAvailable(toolkit);
        return toolkit;
    }

    private Toolkit buildTaskToolkit() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(travelTaskToolAdapter);
        return toolkit;
    }

    private void registerRagIfAvailable(Toolkit toolkit) {
        if (travelRagTool != null) {
            toolkit.registerTool(travelRagTool);
        }
    }

    private static <T> T getIfAvailable(ObjectProvider<T> provider) {
        return provider != null ? provider.getIfAvailable() : null;
    }

    public record SubagentSpec(
            String name,
            String description,
            String sysPrompt,
            Supplier<Toolkit> toolkitSupplier
    ) {
    }
}
