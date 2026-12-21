package com.travel.aiagent.v6.grounding;

import com.travel.aiagent.task.TravelTaskRepository.TaskDraft;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static com.travel.aiagent.v6.grounding.ConstraintStore.Status.*;
import static org.assertj.core.api.Assertions.assertThat;

class ConstraintStoreTest {
    private static TaskDraft task(String date) {
        return new TaskDraft("京都", date, List.of());
    }

    @Test
    void checksWholePlanAndInclusiveBounds() {
        var store = ConstraintStore.fromInput("只安排4月1日至4月5日的旅行。");
        assertThat(store.quote()).isEqualTo("4月1日至4月5日");
        assertThat(store.check(List.of(task("4月1日"), task("2027-04-05"))).status()).isEqualTo(PASS);
        var check = store.check(List.of(task("4月1日"), task("4月6日")));
        assertThat(check.status()).isEqualTo(VIOLATION);
        assertThat(check.feedback()).contains("第2项", "DATE_OUT_OF_RANGE");
        assertThat(store.check(List.of()).blocked()).isTrue();
        assertThat(store.check(List.of(task(null))).blocked()).isTrue();
    }

    @Test
    void respectsYearAndCalendar() {
        var store = ConstraintStore.fromInput("行程日期：2027-12-31 至 2028-03-01");
        assertThat(store.check(List.of(task("2028年2月29日"))).status()).isEqualTo(PASS);
        for (String date : List.of("2027-02-28", "2月28日", "2028-02-30", "Day 1", "2028-03-02")) {
            assertThat(store.check(List.of(task(date))).status()).as(date).isEqualTo(VIOLATION);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"旅行日期：4月5日至4月1日", "出行日期：2027-02-29至2027-03-01", "只安排4月1日至4月5日或5月1日至5月4日"})
    void ambiguousRangeNeedsClarification(String input) {
        assertThat(ConstraintStore.fromInput(input).check(List.of(task("4月1日"))).status()).isEqualTo(CLARIFY);
    }

    @ParameterizedTest
    @ValueSource(strings = {"保存京都行程", "酒店入住4月1日至4月5日", "不要安排4月1日至4月5日的旅行",
            "只安排4月1日至4月5日以外的旅行", "请帮我安排4月1日至4月5日的酒店"})
    void doesNotTreatOtherDatesAsTravelWindow(String input) {
        assertThat(ConstraintStore.fromInput(input).check(List.of(task("Day 1"))).status()).isEqualTo(NOT_APPLICABLE);
    }
}
