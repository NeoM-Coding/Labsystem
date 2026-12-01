package xyz.jasenon.lab.engine.compiler;

import org.junit.jupiter.api.Test;
import xyz.jasenon.lab.engine.definition.RuntimeRevision.*;
import xyz.jasenon.lab.engine.time.CalendarConstraint;
import xyz.jasenon.lab.engine.time.TimeWindowCondition;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class TimetableConditionExpanderTests {
    @Test void compilerExpandsOnlyTimetableGroups() {
        var revision = new xyz.jasenon.lab.engine.definition.RuntimeRevision("runtime", null, null, List.of(),
                List.of(new TimeConditionGroupDefinition("courses", List.of(), TimeGroupType.TIMETABLE, snapshot("Both", 3)),
                        new TimeConditionGroupDefinition("legacy", List.of())), List.of());
        var plan = new RuntimeRevisionCompiler().compile(revision);
        assertEquals(4, plan.timeGroups().get("courses").size());
        assertTrue(plan.timeGroups().get("legacy").isEmpty());
        assertTrue(plan.timeGroups().get("courses").get(0).isWindowActive(Instant.parse("2026-09-02T00:00:00Z")));
    }
    @Test void snapshotSurvivesJsonAndLegacyGroupsDefaultToStandard() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        var group = new TimeConditionGroupDefinition("courses", List.of(), TimeGroupType.TIMETABLE, snapshot("Both", 3));
        var restored = mapper.readValue(mapper.writeValueAsString(group), TimeConditionGroupDefinition.class);
        assertEquals(group, restored);
        assertEquals(TimetableConditionExpander.expand(group.timetable()), TimetableConditionExpander.expand(restored.timetable()));
        var legacy = mapper.readValue("{\"groupId\":\"legacy\",\"conditions\":[]}", TimeConditionGroupDefinition.class);
        assertEquals(TimeGroupType.STANDARD, legacy.sourceType());
    }
    private TimetableSnapshot snapshot(String weekType, int weekday) {
        return new TimetableSnapshot("lab", "semester", LocalDate.parse("2026-09-01"),
                LocalDate.parse("2026-09-27"), "Asia/Shanghai", List.of(new CourseTimeRule(
                "rule", "source", "course", "teacher", 1, 4, weekType, weekday,
                LocalTime.of(8, 0), LocalTime.of(9, 40))));
    }

    @Test void respectsNaturalWeeksParityAndSemesterClipping() {
        assertEquals(List.of(LocalDate.parse("2026-09-14")),
                TimetableConditionExpander.expand(snapshot("Single", 1)).stream().map(TimeConditionDefinition::startDate).toList());
        assertEquals(List.of(LocalDate.parse("2026-09-07"), LocalDate.parse("2026-09-21")),
                TimetableConditionExpander.expand(snapshot("Double", 1)).stream().map(TimeConditionDefinition::startDate).toList());
    }

    @Test void usesExistingWindowBoundariesAndTransitions() {
        var c = TimetableConditionExpander.expand(snapshot("Both", 3)).get(0);
        var window = new TimeWindowCondition(c.conditionId(), new CalendarConstraint(c.startDate(), c.endDate(),
                c.weekdays(), ZoneId.of(c.zoneId())), c.startTime(), c.endTime());
        Instant enter = Instant.parse("2026-09-02T00:00:00Z");
        Instant exit = Instant.parse("2026-09-02T01:40:00Z");
        assertFalse(window.isWindowActive(enter.minusNanos(1)));
        assertTrue(window.isWindowActive(enter));
        assertFalse(window.isWindowActive(exit));
        assertEquals(enter, window.nextTransitionAfter(enter.minusSeconds(1)).orElseThrow().scheduledAt());
        assertEquals(exit, window.nextTransitionAfter(enter).orElseThrow().scheduledAt());
        assertTrue(window.nextTransitionAfter(exit).isEmpty());
    }

    @Test void rejectsEmptyAndIneffectiveRules() {
        var s = snapshot("Both", 1);
        assertThrows(IllegalArgumentException.class, () -> TimetableConditionExpander.expand(new TimetableSnapshot(
                s.laboratoryId(), s.semesterId(), s.semesterStartDate(), s.semesterEndDate(), s.zoneId(), List.of())));
        assertThrows(IllegalArgumentException.class, () -> TimetableConditionExpander.expand(new TimetableSnapshot(
                "lab", "semester", LocalDate.parse("2026-09-01"), LocalDate.parse("2026-09-06"), "Asia/Shanghai",
                List.of(new CourseTimeRule("rule", null, "course", "", 1, 1, "Both", 1, LocalTime.of(8, 0), LocalTime.of(9, 0))))));
    }
}
