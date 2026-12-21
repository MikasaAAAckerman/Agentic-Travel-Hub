package com.travel.aiagent.v6.grounding;

import com.travel.aiagent.task.TravelTaskRepository.TaskDraft;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.MonthDay;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 本轮用户原文的只读约束。仅识别明确的旅行区间，不从模型摘要、专家任务或酒店入住日期反推。 */
public final class ConstraintStore {
    private static final String DATE = "(?:(\\d{4})[年/-])?(\\d{1,2})[月/-](\\d{1,2})[日号]?(?!\\d)";
    private static final Pattern RANGE = Pattern.compile("(?<![\\d/-])" + DATE + "\\s*(?:到|至|~|～|—|-)\\s*" + DATE);
    private static final String BOUNDARY = "(?:^|[，,。；;！!\\n])\\h*+";
    private static final Pattern START = Pattern.compile(BOUNDARY + "(?:请|帮我|请帮我)?"
            + "(?:只安排|限定在|(?:行程|旅行|出行)(?:日期|时间|限定在))[:：是为从\\s]*$");
    private static final Pattern PLAN = Pattern.compile(BOUNDARY + "(?:请|帮我|请帮我)?(?:安排|规划)?\\h*$");
    private static final Pattern END = Pattern.compile("^\\s*(?:的)?(?:旅行|旅游|出行|行程)");
    private static final Pattern EXCEPTION = Pattern.compile("^\\s*(?:之外|以外|除外|不|别|的酒店|的住宿|的机票)");
    private static final Pattern SINGLE = Pattern.compile(DATE);

    public enum Status { NOT_APPLICABLE, PASS, VIOLATION, CLARIFY }
    public record Check(Status status, String feedback) {
        public boolean blocked() { return status == Status.VIOLATION || status == Status.CLARIFY; }
    }

    /** 年份未指定时只比较月日，不自动补今年或明年。 */
    private record DatePart(Integer year, MonthDay day) {
        static DatePart read(Matcher m, int index) {
            Integer year = m.group(index) == null ? null : Integer.valueOf(m.group(index));
            MonthDay day = MonthDay.of(Integer.parseInt(m.group(index + 1)), Integer.parseInt(m.group(index + 2)));
            if (year != null && !day.isValidYear(year)) throw new DateTimeException("年份与月日不匹配");
            return new DatePart(year, day);
        }
    }

    private final String quote;
    private final DatePart start;
    private final DatePart end;

    private ConstraintStore(String quote, DatePart start, DatePart end) {
        this.quote = quote;
        this.start = start;
        this.end = end;
    }

    public static ConstraintStore fromInput(String input) {
        Matcher range = RANGE.matcher(input);
        if (!range.find()) return new ConstraintStore(null, null, null);
        String prefix = input.substring(0, range.start());
        String suffix = input.substring(range.end());
        boolean explicit = START.matcher(prefix).find() ||
                (PLAN.matcher(prefix).find() && END.matcher(suffix).find());
        if (!explicit || EXCEPTION.matcher(suffix).find()) return new ConstraintStore(null, null, null);
        String quote = range.group();
        try {
            DatePart start = DatePart.read(range, 1);
            DatePart end = DatePart.read(range, 4);
            if (!range.find() && ordered(start, end)) return new ConstraintStore(quote, start, end);
        } catch (DateTimeException ignored) {
            // 无效的日历日期不能作为已确认范围。
        }
        return new ConstraintStore(quote, null, null);
    }

    private static boolean ordered(DatePart start, DatePart end) {
        if (start.year == null && end.year == null) return !start.day.isAfter(end.day);
        return start.year != null && end.year != null && !start.day.atYear(start.year).isAfter(end.day.atYear(end.year));
    }

    public String quote() { return quote; }

    public Check check(List<TaskDraft> drafts) {
        return check(drafts, GovernanceLog.from(null));
    }

    public Check check(List<TaskDraft> drafts, GovernanceLog audit) {
        if (quote == null) return new Check(Status.NOT_APPLICABLE, "");
        audit.info("日期检查 | 原文区间={} | 规则={}", quote, start == null ? "无效、倒序或有备选区间" :
                start.year == null ? "仅按月日比较，含首尾" : "按年月日比较，含首尾");
        if (start == null) return new Check(Status.CLARIFY, "DATE_AMBIGUOUS 请向总控确认唯一有效的旅行起止日期");
        if (drafts.isEmpty()) return new Check(Status.CLARIFY, "EMPTY_PLAN 不得用空清单绕过日期校验，请确认清空意图");
        for (int i = 0; i < drafts.size(); i++) {
            String value = drafts.get(i).plannedDate();
            String hint = " 第" + (i + 1) + "项，允许范围=" + quote + "（含首尾），请修正完整清单；无法确定则返回 CLARIFY";
            Check check = checkDate(value, hint);
            audit.info("日期检查 | 第{}项 | plannedDate={} | {}", i + 1,
                    value == null ? "缺失" : SINGLE.matcher(value).matches() ? value : "格式不符", check.status());
            if (check.blocked()) return check;
        }
        return new Check(Status.PASS, "");
    }

    public Check checkDate(String value, String hint) {
        if (quote == null) return new Check(Status.NOT_APPLICABLE, "");
        if (start == null) return new Check(Status.CLARIFY, "DATE_AMBIGUOUS 请先确认日期");
        Matcher date = SINGLE.matcher(value == null ? "" : value);
        if (!date.matches()) return new Check(Status.VIOLATION, "DATE_REQUIRED 需要明确的日历日期。" + hint);
        try {
            DatePart actual = DatePart.read(date, 1);
            if (start.year != null && actual.year == null) return new Check(Status.VIOLATION, "YEAR_REQUIRED" + hint);
            if (!contains(actual)) return new Check(Status.VIOLATION, "DATE_OUT_OF_RANGE 实际=" + value + hint);
        } catch (DateTimeException e) {
            return new Check(Status.VIOLATION, "INVALID_DATE" + hint);
        }
        return new Check(Status.PASS, "");
    }

    private boolean contains(DatePart actual) {
        if (start.year == null) return !actual.day.isBefore(start.day) && !actual.day.isAfter(end.day);
        LocalDate day = actual.day.atYear(actual.year);
        return !day.isBefore(start.day.atYear(start.year)) && !day.isAfter(end.day.atYear(end.year));
    }
}
