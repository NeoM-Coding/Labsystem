package bench;

import org.openjdk.jmh.annotations.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import xyz.jasenon.lab.engine.eval.*;
import xyz.jasenon.lab.engine.event.DeviceEventKey;
import xyz.jasenon.lab.engine.plan.RuntimePlan.Predicate;
import xyz.jasenon.lab.device.model.DeviceType;

/** One operation = one changed field observation plus reading the root result. */
@State(Scope.Thread)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgsAppend = {"-Xms256m", "-Xmx256m"})
public class ConditionTreeBenchmark {
    @Param({"32", "128"}) public int conditions;
    private ConditionTree tree;
    private DeviceEventKey changed;
    private boolean value;

    @Setup public void setup() {
        List<Predicate> predicates = new ArrayList<>();
        for (int i = 0; i < conditions; i++) {
            var key = new DeviceEventKey(DeviceType.AirCondition, "ac-" + i, "opened");
            predicates.add(new Predicate("p-" + i, key, Operator.EQ, "true", LogicType.AND));
        }
        tree = new ConditionTree(predicates, List.of());
        for (var p : predicates) tree.observe(p.key(), "true");
        changed = predicates.get(0).key(); // Deepest leaf: every toggle reaches the root.
        tree.observe(changed, "false");
        if (tree.value()) throw new IllegalStateException("false leaf must make AND root false");
        tree.observe(changed, "true");
        if (!tree.value()) throw new IllegalStateException("all true must make AND root true");
        value = true;
    }

    @Benchmark public boolean changedField() {
        value = !value;
        tree.observe(changed, value ? "true" : "false");
        return tree.value();
    }
}
