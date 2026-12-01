package xyz.jasenon.lab.observability.dubbo;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.AppResponse;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.Result;
import org.apache.dubbo.rpc.RpcInvocation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import xyz.jasenon.lab.observability.context.TraceContext;

import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

class TraceDubboFilterTests {
    @Test
    void w3cCarriesClientParentAcrossProviderAndCoreMethod() {
        var exporter = io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter.create();
        var provider = io.opentelemetry.sdk.trace.SdkTracerProvider.builder()
                .addSpanProcessor(io.opentelemetry.sdk.trace.export.SimpleSpanProcessor.create(exporter)).build();
        var sdk = io.opentelemetry.sdk.OpenTelemetrySdk.builder().setTracerProvider(provider)
                .setPropagators(io.opentelemetry.context.propagation.ContextPropagators.create(
                        io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator.getInstance())).build();
        xyz.jasenon.lab.observability.context.Spans.install(sdk);
        try {
            RpcInvocation invocation = new RpcInvocation();
            invocation.setMethodName("syncSend");
            var server = invoker("provider", () -> {
                xyz.jasenon.lab.observability.context.Tracing.operation("CoreService.syncSend").run(() -> {});
                return new AppResponse();
            });
            var client = invoker("consumer", () -> {
                try (var detached = io.opentelemetry.context.Context.root().makeCurrent()) {
                    return filter.invoke(server, invocation);
                }
            });
            xyz.jasenon.lab.observability.context.Tracing.operation("http request")
                    .run(() -> filter.invoke(client, invocation));
            var spans = exporter.getFinishedSpanItems();
            assertThat(spans).hasSize(4);
            assertThat(spans.stream().map(span -> span.getTraceId()).distinct().count()).isEqualTo(1);
            assertThat(spans.get(0).getParentSpanId()).isEqualTo(spans.get(1).getSpanId());
            assertThat(spans.get(1).getParentSpanId()).isEqualTo(spans.get(2).getSpanId());
            assertThat(spans.get(2).getParentSpanId()).isEqualTo(spans.get(3).getSpanId());
        } finally {
            sdk.close();
            xyz.jasenon.lab.observability.context.Spans.install(io.opentelemetry.api.OpenTelemetry.noop());
        }
    }

    private final TraceDubboFilter filter = new TraceDubboFilter();

    @AfterEach
    void cleanUp() {
        MDC.clear();
    }

    @Test
    void consumerWritesCurrentTraceToInvocationAttachments() {
        RpcInvocation invocation = new RpcInvocation();

        try (TraceContext.Scope ignored = TraceContext.open("trace-1", "request-1")) {
            filter.invoke(invoker("consumer", AppResponse::new), invocation);
        }

        assertThat(invocation.getAttachment("trace-id")).isEqualTo("trace-1");
        assertThat(invocation.getAttachment("request-id")).isEqualTo("request-1");
    }

    @Test
    void providerRestoresTraceBeforeCallingRemainingFilterChain() {
        RpcInvocation invocation = new RpcInvocation();
        invocation.setAttachment("trace-id", "trace-1");
        invocation.setAttachment("request-id", "request-1");
        Invoker<Object> provider = invoker("provider", () -> {
            assertThat(TraceContext.traceId()).isEqualTo("trace-1");
            assertThat(TraceContext.requestId()).isEqualTo("request-1");
            return new AppResponse();
        });

        filter.invoke(provider, invocation);

        assertThat(TraceContext.traceId()).isNull();
        assertThat(TraceContext.requestId()).isNull();
    }

    private static Invoker<Object> invoker(String side, Supplier<Result> invocation) {
        return new Invoker<>() {
            @Override
            public Class<Object> getInterface() {
                return Object.class;
            }

            @Override
            public Result invoke(Invocation ignored) {
                return invocation.get();
            }

            @Override
            public URL getUrl() {
                return URL.valueOf("tri://localhost/service?side=" + side);
            }

            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public void destroy() {
            }
        };
    }
}
