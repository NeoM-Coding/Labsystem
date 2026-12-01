package bench;

import org.openjdk.jmh.annotations.*;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.TimeUnit;
import xyz.jasenon.lab.device.model.DeviceType;
import xyz.jasenon.lab.engine.definition.RuntimeRevision.TriggerMode;
import xyz.jasenon.lab.engine.eval.*;
import xyz.jasenon.lab.engine.event.*;
import xyz.jasenon.lab.engine.plan.RuntimePlan;
import xyz.jasenon.lab.engine.plan.RuntimePlan.*;
import xyz.jasenon.lab.engine.runtime.RuntimeInstance;
import xyz.jasenon.lab.engine.time.*;

/** One op = one real device/window event affecting every condition group in a runtime. */
@State(Scope.Thread)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgsAppend = {"-Xms256m", "-Xmx256m"})
public class MultiConditionGroupBenchmark {
    @Param({"1", "100", "1000"}) public int groups;
    @Param({"8"}) public int conditions;
    @Param({"DEVICE", "TIME_WINDOW"}) public String eventKind;
    private RuntimeInstance runtime;
    private boolean value;
    private String windowKey;

    @Setup public void setup() {
        Map<String, List<Predicate>> conditionGroups = new LinkedHashMap<>();
        List<Binding> bindings = new ArrayList<>();
        for (int g = 0; g < groups; g++) {
            List<Predicate> predicates = new ArrayList<>();
            for (int p = 0; p < conditions; p++) {
                var key = new DeviceEventKey(DeviceType.AirCondition, "ac-" + p, "opened");
                predicates.add(new Predicate("p-" + p, key, Operator.EQ, "true", LogicType.AND));
            }
            conditionGroups.put("g-" + g, predicates);
            bindings.add(new Binding("b-" + g, "g-" + g, "t", "a", TriggerMode.RECONCILE));
        }
        var window = new TimeWindowCondition("w", CalendarConstraint.everyDay(ZoneOffset.UTC),
                LocalTime.MIN, LocalTime.NOON);
        var plan = new RuntimePlan("multi-group", new Lifetime(null, null), conditionGroups,
                Map.of("t", List.of(window)), Map.of("a", new ActionGroup("a", List.of())), bindings);
        runtime = new RuntimeInstance(plan, 1, groups);
        windowKey = RuntimeInstance.windowKey("t", "w");
        Instant now = Instant.now();
        runtime.windows(new TimeWindowStatusEvent(plan.runtimeId(), 1, 1, Map.of(windowKey, true), now), now, true);
        for (int p = 0; p < conditions; p++) runtime.observe(event(p, true, now), now);
        value = true;
        verify();
        value = false;
        apply(now);
        verify();
    }

    private DeviceEvent event(int p, boolean v, Instant at) {
        return new DeviceEvent(DeviceType.AirCondition, "ac-" + p, "opened", v ? "true" : "false", at);
    }

    @Benchmark public void processEvent() {
        value = !value;
        Instant now = Instant.now();
        apply(now);
    }

    private void apply(Instant now) {
        if (eventKind.equals("DEVICE")) runtime.observe(event(0, value, now), now);
        else runtime.windows(new TimeWindowStatusEvent("multi-group", 1, 1,
                Map.of(windowKey, value), now), now, false);
    }

    @TearDown public void verify() {
        var states = runtime.snapshot(Instant.now()).roots();
        if (states.size() != groups || states.values().stream().anyMatch(v -> v != value))
            throw new IllegalStateException("all condition groups must match the changed event");
    }
}
