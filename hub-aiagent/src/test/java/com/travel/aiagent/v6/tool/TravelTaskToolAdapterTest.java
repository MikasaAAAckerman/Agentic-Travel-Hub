package com.travel.aiagent.v6.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travel.aiagent.task.TravelTaskReadExecutor;
import com.travel.aiagent.task.TravelTaskRepository;
import io.agentscope.core.agent.RuntimeContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("单测：TravelTaskToolAdapter RuntimeContext 隔离与参数校验")
class TravelTaskToolAdapterTest {

    private TravelTaskReadExecutor readExecutor;
    private TravelTaskRepository repository;
    private TravelTaskToolAdapter adapter;

    @BeforeEach
    void setUp() {
        readExecutor = mock(TravelTaskReadExecutor.class);
        repository = mock(TravelTaskRepository.class);
        adapter = new TravelTaskToolAdapter(readExecutor, repository, new ObjectMapper());
    }

    private static RuntimeContext scopeContext() {
        TravelRunScope scope = new TravelRunScope("user_a", "sess_1", 88L, "tr-88");
        return RuntimeContext.builder()
                .userId("user_a")
                .sessionId("sess_1")
                .put(TravelRunScope.class, scope)
                .build();
    }

    @Test
    @DisplayName("queryTravelTasks 从 RuntimeContext 提取身份并透传给 ReadExecutor")
    void queryUsesRuntimeContextScope() {
        when(readExecutor.query("SELECT id, destination FROM v_travel_task_detail_safe", "user_a", "sess_1"))
                .thenReturn("共 1 条\n{id=1, destination=京都}");

        String result = adapter.queryTravelTasks(
                "SELECT id, destination FROM v_travel_task_detail_safe",
                scopeContext());

        assertThat(result).contains("京都");
        verify(readExecutor).query("SELECT id, destination FROM v_travel_task_detail_safe", "user_a", "sess_1");
    }

    @Test
    @DisplayName("replacePendingTasks 解析 JSON 并透传 chatId 与 traceId")
    void replacePendingParsesDraftsAndForwardsScope() {
        when(repository.replacePending(eq("user_a"), eq("sess_1"), eq(88L), eq("tr-88"), anyList()))
                .thenReturn(2);

        String json = """
                [
                  {
                    "destination": "京都",
                    "plannedDate": "Day 1",
                    "details": [{"poiName": "清水寺", "detailSummary": "上午游览", "rawSource": "v6"}]
                  },
                  {
                    "destination": "大阪",
                    "plannedDate": "Day 2",
                    "details": []
                  }
                ]
                """;
        String result = adapter.replacePendingTasks(json, scopeContext());

        assertThat(result).contains("共 2 条");
        verify(repository).replacePending(eq("user_a"), eq("sess_1"), eq(88L), eq("tr-88"), anyList());
    }

    @Test
    @DisplayName("updateTravelTaskStatus 缺少 taskId 和 destination 时直接拒绝")
    void updateRejectsMissingIdentifiers() {
        String result = adapter.updateTravelTaskStatus("", "  ", "ACCEPTED", scopeContext());

        assertThat(result).contains("改状态失败");
        verifyNoInteractions(repository);
    }

    @Test
    @DisplayName("updateTravelTaskStatus 遇到多条同名候选时返回确认提示")
    void updateReturnsClarificationCandidates() {
        List<TravelTaskRepository.TravelTaskRow> candidates = List.of(
                new TravelTaskRepository.TravelTaskRow(1L, 10L, 1, "广州", "Day 1", "PENDING", List.of()),
                new TravelTaskRepository.TravelTaskRow(2L, 11L, 1, "广州", "Day 2", "ACCEPTED", List.of())
        );
        when(repository.changeStatus("user_a", "sess_1", null, "广州", "ACCEPTED"))
                .thenReturn(new TravelTaskRepository.StatusChange("AMBIGUOUS", "有多条同名行程，需要用户指定", candidates));

        String result = adapter.updateTravelTaskStatus(null, "广州", "ACCEPTED", scopeContext());

        assertThat(result).contains("需要用户确认").contains("id=1").contains("id=2");
    }

    @Test
    @DisplayName("deleteTravelTask 校验并委托 Repository 删除")
    void deleteDelegatesToRepository() {
        when(repository.delete("user_a", "sess_1", 5L, null))
                .thenReturn(new TravelTaskRepository.StatusChange("UPDATED", "京都 → DELETED", List.of()));

        String result = adapter.deleteTravelTask("5", null, scopeContext());

        assertThat(result).contains("京都 → DELETED");
    }

    @Test
    @DisplayName("缺少 RuntimeContext 身份时拒绝执行")
    void throwsWhenRuntimeContextMissing() {
        assertThatThrownBy(() -> adapter.queryTravelTasks("SELECT id FROM v_travel_task_detail_safe", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("RuntimeContext");
    }
}
