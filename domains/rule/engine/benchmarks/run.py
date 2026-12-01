from pathlib import Path
import subprocess
import sys

here = Path(__file__).resolve().parent
repo = here.parents[3]
build = here / "build"
build.mkdir(exist_ok=True)
jars = list((Path.home() / ".m2/repository").rglob("*.jar"))
classes = [repo / path / "target/classes" for path in ["domains/rule/engine", "domains/rule/api", "domains/device/domain", "domains/mqtt/api", "shared/common", "shared/persistence-core", "shared/observability"]]
cp = ":".join(map(str, [build, *classes, *jars]))
src = here.parent / "src/main/java/xyz/jasenon/lab/engine"
# Compile current source rather than timing a potentially stale target/classes copy.
subprocess.run(["javac", "-cp", cp, "-d", str(build),
    str(src / "eval/ConditionTree.java"), str(src / "eval/TypedValueParser.java"),
    str(src / "eval/RecordFieldTypeResolver.java"), str(src / "plan/RuntimePlan.java"),
    str(src / "runtime/RuntimeInstance.java"), str(src / "runtime/RuntimeSnapshot.java"),
    str(src / "trigger/TriggerPolicy.java"),
    str(src / "event/DeviceEvent.java"), str(src / "event/DeviceEventKey.java"),
    str(src / "event/TimeWindowStatusEvent.java"),
    str(src / "time/TimeWindowCondition.java"), str(src / "time/CalendarConstraint.java"),
    str(here / "ConditionTreeBenchmark.java"), str(here / "MultiConditionGroupBenchmark.java")], check=True)
runtime_jars = [j for j in jars if any(s in str(j) for s in ["/org/openjdk/jmh/jmh-core/1.37/", "/net/sf/jopt-simple/", "/org/apache/commons/commons-math3/", "/org/slf4j/slf4j-api/2.0."])]
cp = ":".join(map(str, [build, *classes, *runtime_jars]))
single = "--single" in sys.argv
multi = "--multi" in sys.argv or single
name = "single-group-complexity" if single else ("event-groups" if multi else "jmh")
benchmark = "bench.MultiConditionGroupBenchmark" if multi else "bench.ConditionTreeBenchmark"
parameters = ["-p", "groups=1", "-p", "conditions=8,32,128"] if single else []
with (here / f"results/{name}.log").open("w") as log:
    subprocess.run(["java", "-cp", cp, "org.openjdk.jmh.Main", benchmark,
        "-foe", "true", "-t", "1", "-prof", "gc", "-rf", "json", "-rff", str(here / f"results/{name}.json"), *parameters],
        stdout=log, stderr=subprocess.STDOUT, check=True)
print((here / f"results/{name}.log").read_text()[-6000:])
