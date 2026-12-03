package xyz.jasenon.lab.engine.compiler;

import xyz.jasenon.lab.engine.definition.RuntimeRevision.*;
import java.time.*;
import java.time.temporal.TemporalAdjusters;
import java.util.*;

/** Compiles an independent semester snapshot without querying education services. */
public final class TimetableConditionExpander {
    private TimetableConditionExpander() {}

    public static List<TimeConditionDefinition> expand(TimetableSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "timetable snapshot required");
        if (snapshot.laboratoryId() == null || snapshot.laboratoryId().isBlank()
                || snapshot.semesterId() == null || snapshot.semesterId().isBlank()) {
            throw new IllegalArgumentException("laboratory and semester required");
        }
        LocalDate start = Objects.requireNonNull(snapshot.semesterStartDate());
        LocalDate end = Objects.requireNonNull(snapshot.semesterEndDate());
        ZoneId.of(Objects.requireNonNull(snapshot.zoneId()));
        if (end.isBefore(start) || snapshot.rules().isEmpty())
            throw new IllegalArgumentException("semester dates and nonempty course rules required");
        LocalDate monday = start.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        long maxWeek = java.time.temporal.ChronoUnit.WEEKS.between(monday, end) + 1;
        List<TimeConditionDefinition> result = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (CourseTimeRule rule : snapshot.rules()) {
            if (rule.ruleId() == null || rule.ruleId().isBlank() || !ids.add(rule.ruleId()))
                throw new IllegalArgumentException("unique course rule ID required");
            if (rule.startWeek() == null || rule.endWeek() == null
                    || rule.startWeek() < 1 || rule.endWeek() < rule.startWeek()
                    || rule.endWeek() > maxWeek || rule.weekday() == null
                    || rule.weekday() < 1 || rule.weekday() > 7
                    || !Set.of("Single", "Double", "Both").contains(Objects.requireNonNull(rule.weekType()))
                    || rule.startTime() == null || rule.endTime() == null
                    || !rule.endTime().isAfter(rule.startTime()))
                throw new IllegalArgumentException("invalid course rule: " + rule.ruleId());
            int before = result.size();
            for (int week = rule.startWeek(); week <= rule.endWeek(); week++) {
                if ("Single".equals(rule.weekType()) && week % 2 == 0
                        || "Double".equals(rule.weekType()) && week % 2 != 0) continue;
                LocalDate date = monday.plusWeeks(week - 1L).plusDays(rule.weekday() - 1L);
                if (date.isBefore(start) || date.isAfter(end)) continue;
                result.add(new TimeConditionDefinition(rule.ruleId() + ":" + date,
                        TimeConditionType.WINDOW, date, date, Set.of(), snapshot.zoneId(),
                        rule.startTime(), rule.endTime(), null));
            }
            if (before == result.size())
                throw new IllegalArgumentException("course rule has no effective dates: " + rule.ruleId());
        }
        List<TimeConditionDefinition> merged = merge(result, snapshot.zoneId());
        return snapshot.matchMode() == TimetableMatchMode.FREE_TIME
                ? complement(merged, start, end, snapshot.zoneId()) : merged;
    }

    private static TimeConditionDefinition window(LocalDate date, LocalTime start, LocalTime end, String zone) {
        return new TimeConditionDefinition("timetable:" + date + ":" + start + ":" + end,
                TimeConditionType.WINDOW, date, date, Set.of(), zone, start, end, null);
    }

    private static List<TimeConditionDefinition> merge(List<TimeConditionDefinition> input, String zone) {
        List<TimeConditionDefinition> sorted = input.stream().sorted(Comparator
                .comparing(TimeConditionDefinition::startDate).thenComparing(TimeConditionDefinition::startTime)).toList();
        List<TimeConditionDefinition> merged = new ArrayList<>();
        for (var current : sorted) {
            if (!merged.isEmpty()) {
                var previous = merged.get(merged.size() - 1);
                if (previous.startDate().equals(current.startDate()) && !current.startTime().isAfter(previous.endTime())) {
                    merged.set(merged.size() - 1, window(current.startDate(), previous.startTime(),
                            previous.endTime().isAfter(current.endTime()) ? previous.endTime() : current.endTime(), zone));
                    continue;
                }
            }
            merged.add(window(current.startDate(), current.startTime(), current.endTime(), zone));
        }
        return List.copyOf(merged);
    }

    private static List<TimeConditionDefinition> complement(List<TimeConditionDefinition> occupied,
                                                            LocalDate start, LocalDate end, String zone) {
        Map<LocalDate, List<TimeConditionDefinition>> byDate = new HashMap<>();
        occupied.forEach(c -> byDate.computeIfAbsent(c.startDate(), ignored -> new ArrayList<>()).add(c));
        List<TimeConditionDefinition> free = new ArrayList<>();
        for (LocalDate date = start; !date.isAfter(end); date = date.plusDays(1)) {
            LocalTime cursor = LocalTime.MIDNIGHT;
            for (var course : byDate.getOrDefault(date, List.of())) {
                if (cursor.isBefore(course.startTime())) free.add(window(date, cursor, course.startTime(), zone));
                cursor = course.endTime();
            }
            // Equal start/end is deliberately invalid for ordinary windows. Split a whole free day
            // into two adjacent half-open windows; together they cover midnight to next midnight exactly.
            if (cursor.equals(LocalTime.MIDNIGHT)) {
                free.add(window(date, LocalTime.MIDNIGHT, LocalTime.NOON, zone));
                cursor = LocalTime.NOON;
            }
            free.add(window(date, cursor, LocalTime.MIDNIGHT, zone));
        }
        return List.copyOf(free);
    }
}
