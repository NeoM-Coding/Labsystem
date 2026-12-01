# 核心调用追踪

Tempo 中的方法 span 使用 `类名.方法名`，并携带 `code.namespace`、`code.function`。HTTP、Dubbo、业务方法和异步设备指令共用 W3C trace context。

默认覆盖 Spring 代理调用的 Service 实现、鉴权服务、AuthClient、规则编译器、MQTT 任务转换和实验室范围校验。`@Traced` 可显式覆盖其他核心入口。默认方法覆盖不记录参数；注解参数仍经过安全渲染器。

Spring AOP 不拦截对象内部自调用、private/static 方法和自行 new 的对象。这些边界用 `Tracing.operation(...)` 显式包裹。首次鉴权中的模型查询独立显示为 `permify.schema.list`，包含目标地址、tenant 和错误事件。MQTT 队列继续使用捕获上下文的 `device.command` span。

排障时在 Tempo 按 trace ID 查看调用树，定位最内层 ERROR span；日志使用同一 trace ID 和 span ID 关联。Dubbo span 包含 rpc.service、rpc.method、server.address 和 server.port。

部署需要启用 TRACING_ENABLED、TRACING_OTLP_ENABLED，并确保 OTEL_EXPORTER_OTLP_ENDPOINT 可从服务容器访问。Compose 默认采样率为 0.25，临时完整复现时可设置 OTEL_TRACES_SAMPLER_ARG=1 后重建相关容器；未采样请求不会出现在 Tempo。

验证包含真实 Spring AOP 代理、W3C 在分离上下文的 Dubbo 消费者/提供者间传播、异步完成后结束 span，以及 MDC 恢复。最终上线仍应选择一次真实请求，在 Tempo 确认服务名、方法树、错误及异步步骤。

本地已完成 Java SDK → Alloy → Tempo 验证，真实代理生成的 `CoreService.execute` 和父 span 均可查询。可重复执行：

```zsh
TRACING_TEMPO_SMOKE=true ./mvnw -pl shared/observability -am test \
  -Dtest=TracingTests#javaMethodSpansReachTempo -Dsurefire.failIfNoSpecifiedTests=false
```

此测试仅在显式启用时连接本地 Alloy/Tempo，默认测试不依赖采集基础设施。可用 TRACING_SMOKE_OTLP、TRACING_SMOKE_TEMPO 覆盖验证地址。验证服务名为 lab-java-tracing-verification，不触发真实设备命令。
