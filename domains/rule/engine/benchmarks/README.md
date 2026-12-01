# ConditionTree JMH 基准

运行日期：2026-11-20。环境：macOS arm64、Homebrew OpenJDK 17.0.18、JMH 1.37。

测量真实生产 `ConditionTree.observe` 加 `value`。32 / 128 个不同设备的布尔条件，以 AND 左结合；初始化为全 true，持续翻转最深叶子，确保每次事件都改变条件值并传播至根。返回根结果供 JMH 消费，初始化包含真假语义检查。

单线程，2 个独立 JVM fork；每个 fork 预热 3 × 1 秒、测量 5 × 1 秒；堆 256 MiB，启用 GC profiler。每个参数共 10 个测量样本，误差为 JMH 99.9% 置信区间半宽。

| 条件数 | 吞吐 ops/s（均值 ± 误差） | 分配 B/op |
| --- | --- | --- |
| 32 | 5,362,577.612 ± 264,356.369 | 216.001 |
| 128 | 2,302,394.536 ± 176,653.665 | 216.003 |

这是单棵条件树求值内核的本机微基准，不包含 Worker 路由、规则注册替换、消息传输、数据库或外部动作执行，不代表平台端到端吞吐。未进行旧版本性能提升比例对比。

## 复现

先构建当前 engine 及依赖模块，使 `target/classes` 可用；本地 Maven 缓存需有 JMH 1.37（core、generator-annprocess）、jopt-simple、commons-math3。脚本重新编译当前 ConditionTree、TypedValueParser、RecordFieldTypeResolver、RuntimePlan 源码，优先于已有构建类加载。

在仓库根目录运行：

```zsh
zsh -lic 'whence -a java; java -version; python3 lab-system-cloud/domains/rule/engine/benchmarks/run.py'
```

JMH fork 需要本机回环 socket 通信。原始结果保存在 `results/jmh.json`，完整日志见 `results/jmh.log`。简历按约 536 万 / 230 万次/秒呈现。

## 多条件组事件吞吐

首次补测的 `MultiConditionGroupBenchmark.deviceEvent` 使用当前生产 `RuntimeInstance.observe`，一个运行实例分别包含 100 / 1000 个独立设备条件组，每组 8 个 AND 左结合布尔条件。每个条件组使用不同组 ID，对应独立的 ConditionTree，不共享求值状态。该次源码已扩展为下述统一事件基准；`multi-group.json` 作为历史结果保留。

各组订阅相同的 8 个字段；每次创建一个 DeviceEvent 并翻转第一个字段，使该事件影响全部条件组，且每组的值变化传播至根。一次 JMH operation 就是一个事件处理调用，单位为 events/s，不将条件组求值次数当作事件数。

包含 RuntimeInstance 内部字段索引查找、各组增量求值、触发判定及 RECONCILE 待执行集合合并。不调用动作 pump，不包含 Engine 入口、Worker 队列、跨线程调度或外部动作执行。初始化检查全真和全假场景，测量结束检查所有条件组结果与最后事件一致。配置与上文相同：单线程、2 forks、3 × 1 秒预热、5 × 1 秒测量、256 MiB 堆。

最新统一事件基准的运行命令：

```zsh
zsh -lic 'whence -a java; java -version; python3 lab-system-cloud/domains/rule/engine/benchmarks/run.py --multi'
```

原始结果及日志分别为 `results/multi-group.json` 和 `results/multi-group.log`。

| 条件组数 | 每组条件数 | 每事件影响组数 | events/s（均值 ± 99.9% CI 半宽） |
| --- | --- | --- | --- |
| 100 | 8 | 100 | 39,929.860 ± 1,888.991 |
| 1000 | 8 | 1000 | 3,663.798 ± 286.818 |

历史简历曾使用该多条件组数据，现已被下述统一事件基准替代。该结果为事件求值吞吐，不是包含外部动作执行的系统吞吐。

## 统一设备数据与时间事件基准（重新核验）

最新 `MultiConditionGroupBenchmark.processEvent` 参数为 1 / 100 / 1000 个独立条件组，以及 DEVICE / TIME_WINDOW 两种事件。每个组均为 8 个设备条件加一个时间窗口；不同设备条件组 ID 保证每组有独立求值状态。

- DEVICE：时间窗口固定为真，持续翻转各组订阅的同一设备字段，调用当前 `RuntimeInstance.observe`。
- TIME_WINDOW：设备条件固定为真，持续翻转时间窗口状态，调用当前 `RuntimeInstance.windows`。这里测的是时间窗口状态事件消费，不是日历计算、定时器唤醒或定时脉冲。
- 每次操作都构造真实事件、读取当前时间；变化影响全部组并改变所有组结果。每个事件只计一次，不乘组数。
- 初始化对真假两个方向均作验证；每轮 trial 结束检查全部组的最终结果，防止测到无变化或错误路径。
- 包含组索引、增量传播、触发判定及 RECONCILE 待执行集合合并；不 pump 动作，不含入口队列、Worker 调度及外部 I/O。
- 同一单线程口径、相同条件数量，用于比较单组与多组；不是全系统极限容量或全局共享 EvalForest 基准。当前生产实现没有全局共享 EvalForest。

运行命令同上，加 `--multi`。新结果保存在 `results/event-groups.json` 和 `results/event-groups.log`，不会覆盖历史单组与多组数据。源码重新编译范围包含实际调用的条件组求值、运行实例、事件类型及时间窗口实现。

| 条件组数 | 设备数据 events/s（均值 ± 99.9% CI 半宽） | 时间窗口 events/s（均值 ± 99.9% CI 半宽） |
| --- | --- | --- |
| 1 | 3,541,147 ± 332,830 | 5,758,487 ± 366,390 |
| 100 | 38,183 ± 3,051 | 98,861 ± 11,174 |
| 1000 | 3,550 ± 802 | 7,351 ± 642 |

测量配置仍为每参数 2 forks、每 fork 3 × 1 秒预热和 5 × 1 秒测量，共 6 组参数、60 个测量样本。全部 setup / teardown 语义校验通过。1000 组设备事件的置信区间较宽，简历仅呈现约 3500 events/s，不声称是保证值或严格理论极限。

单组也可能达到百万级 events/s：事件在内存中处理，不包含队列调度、网络或动作执行。旧的 536 万 / 230 万数据只覆盖 ConditionTree 的 observe + value，且使用 32 / 128 个条件；本次统一为每组 8 个设备条件加一个时间窗口，不能将两次结果作为直接性能提升对比。时间事件指时间窗口状态消费，不能外推到全部时间事件类型。

简历按设备数据/时间窗口顺序写入单组约 354 万/576 万、1000 组全量受影响约 3500/7400 events/s。源码 SHA-256 保存在 `results/event-groups-sources.json`，用于核对本次测量对应实现。

## 按两个维度区分吞吐

不能用单组、8 个条件的吞吐概括所有单组性能。新增 `conditions` 参数，并用同一个 `RuntimeInstance` 事件基准测量以下维度：

1. 单组复杂度：固定 `groups=1`，设备条件数分别为 8 / 32 / 128。翻转最深设备叶子，其他条件保持为真，设备事件的值变化必须沿左结合链传播到根。每组另有一个时间窗口。
2. 多组规模：固定每组 8 个设备条件，使用前节的 100 / 1000 个独立条件组数据；每个事件影响全部组。增加的是独立求值状态的数量，不是把叶子数换算成规则数。

时间窗口事件仅改变时间侧节点，复用设备侧已经缓存的结果，因此增加设备叶子数不应要求时间事件重新扫描这些叶子。分别报告设备与时间吞吐，不把两种事件的数字混为一个指标。

单组复杂度复现：

```zsh
zsh -lic 'whence -a java; java -version; python3 lab-system-cloud/domains/rule/engine/benchmarks/run.py --single'
```

结果见 `results/single-group-complexity.json` 和同名 `.log`。仍为 2 forks，每 fork 3 × 1 秒预热、5 × 1 秒测量。这里的单线程是直接消费事件的调用线程，不包含生产 Worker 入口排队。

| 单组设备条件数 | 设备数据 events/s（均值 ± 99.9% CI 半宽） | 时间窗口 events/s（均值 ± 99.9% CI 半宽） |
| --- | --- | --- |
| 8 | 3,348,006 ± 493,825 | 6,011,122 ± 476,635 |
| 32 | 3,010,120 ± 260,700 | 6,040,261 ± 151,865 |
| 128 | 1,775,203 ± 131,424 | 6,069,731 ± 183,436 |

8 条件单组复测约 335 万设备 events/s，与此前 354 万数据的置信区间重叠；百万量级可复现，但仅对应内存求值。简历以 32 / 128 条件说明单组复杂度，并另以每组 8 条件、1000 组全量受影响说明多组规模。每组另有一个时间窗口。

单组与多组均使用 RuntimeInstance 事件消费基准，不能与旧 ConditionTree 局部调用作直接比较。单组复杂度测试的源码 SHA-256 保存在 `results/single-group-complexity-sources.json`。
