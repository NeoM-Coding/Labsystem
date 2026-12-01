package xyz.jasenon.lab.observability.context;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import org.junit.jupiter.api.*;
import org.slf4j.MDC;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import static org.assertj.core.api.Assertions.*;

public class TracingTests {
    @Test void businessRejectionDoesNotBecomeSystemErrorButDependencyFailureDoes() throws Throwable {
        Tracing.operation("rejected").invoke(() -> xyz.jasenon.lab.common.rpc.RpcResult.rejected(
                xyz.jasenon.lab.common.error.ErrorCode.PERMISSION_DENIED));
        Tracing.operation("conflict").run(() -> {
            try { throw new org.springframework.dao.DuplicateKeyException("duplicate"); }
            catch (RuntimeException error) { Tracing.failure(error); }
        });
        assertThatThrownBy(() -> Tracing.operation("dependency").run(() -> { throw new IllegalStateException("offline"); }))
                .isInstanceOf(IllegalStateException.class);
        var spans = exporter.getFinishedSpanItems();
        assertThat(spans.get(0).getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertThat(spans.get(0).getEvents()).isEmpty();
        assertThat(spans.get(1).getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertThat(spans.get(1).getEvents()).isEmpty();
        assertThat(spans.get(2).getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(spans.get(2).getEvents()).isNotEmpty();
    }
    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "TRACING_TEMPO_SMOKE", matches = "true")
    void javaMethodSpansReachTempo() throws Exception {
        String endpoint = System.getenv().getOrDefault("TRACING_SMOKE_OTLP", "http://localhost:4318/v1/traces");
        String tempo = System.getenv().getOrDefault("TRACING_SMOKE_TEMPO", "http://localhost:3200");
        var recording = InMemorySpanExporter.create();
        var httpExporter = io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter.builder()
                .setEndpoint(endpoint).setTimeout(java.time.Duration.ofSeconds(5)).build();
        var provider = SdkTracerProvider.builder()
                .setResource(io.opentelemetry.sdk.resources.Resource.create(io.opentelemetry.api.common.Attributes.of(
                        io.opentelemetry.api.common.AttributeKey.stringKey("service.name"), "lab-java-tracing-verification")))
                .addSpanProcessor(SimpleSpanProcessor.create(recording))
                .addSpanProcessor(SimpleSpanProcessor.create(httpExporter)).build();
        var live = OpenTelemetrySdk.builder().setTracerProvider(provider).build();
        Spans.install(live);
        try {
            var factory = new org.springframework.aop.aspectj.annotation.AspectJProxyFactory(new CoreService());
            factory.addAspect(new xyz.jasenon.lab.observability.aspect.TracedAspect(
                    new xyz.jasenon.lab.observability.log.SafeArgumentRenderer(2048, 20, 3)));
            CoreService proxy = factory.getProxy();
            Tracing.operation("java.tempo.verification").run(proxy::execute);
            provider.forceFlush().join(10, java.util.concurrent.TimeUnit.SECONDS);
            var spans = recording.getFinishedSpanItems();
            assertThat(spans).hasSize(2);
            assertThat(spans.get(0).getParentSpanId()).isEqualTo(spans.get(1).getSpanId());
            String traceId = spans.get(1).getTraceId();
            var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(tempo + "/api/traces/" + traceId))
                    .timeout(java.time.Duration.ofSeconds(5)).header("Accept", "application/json").build();
            var client = java.net.http.HttpClient.newHttpClient();
            String body = "";
            for (int attempt = 0; attempt < 20; attempt++) {
                var response = client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) { body = response.body(); break; }
                assertThat(response.statusCode()).isEqualTo(404);
                Thread.sleep(500);
            }
            assertThat(body).contains("CoreService.execute", "java.tempo.verification", "code.function");
            System.out.println("Tempo Java method trace verified: " + traceId);
        } finally {
            live.close();
            Spans.install(sdk);
        }
    }
    @xyz.jasenon.lab.observability.annotation.Traced("core-service")
    public static class CoreService {
        @xyz.jasenon.lab.observability.annotation.Traced
        public String execute() { return MDC.get(TraceContext.USER_ID); }
    }

    @Test void methodAspectExportsNestedMethodAndRestoresCallerIdentity() {
        assertThat(CoreService.class.getAnnotation(xyz.jasenon.lab.observability.annotation.Traced.class)).isNotNull();
        var pointcut = new org.springframework.aop.aspectj.AspectJExpressionPointcut();
        pointcut.setExpression("@within(xyz.jasenon.lab.observability.annotation.Traced)");
        assertThat(pointcut.matches(CoreService.class)).isTrue();
        var factory = new org.springframework.aop.aspectj.annotation.AspectJProxyFactory(new CoreService());
        factory.addAspect(new xyz.jasenon.lab.observability.aspect.TracedAspect(
                new xyz.jasenon.lab.observability.log.SafeArgumentRenderer(2048, 20, 3)));
        assertThat(factory.getAdvisors()).isNotEmpty();
        CoreService proxy = factory.getProxy();
        assertThat(org.springframework.aop.support.AopUtils.isAopProxy(proxy)).isTrue();
        MDC.put(TraceContext.USER_ID, "caller-user");
        Tracing.operation("http request").run(() -> {
            assertThat(proxy.execute()).isEqualTo("caller-user");
            assertThat(MDC.get(TraceContext.USER_ID)).isEqualTo("caller-user");
        });
        var spans = exporter.getFinishedSpanItems();
        assertThat(spans).hasSize(2);
        assertThat(spans.get(0).getName()).isEqualTo("CoreService.execute");
        assertThat(spans.get(0).getParentSpanId()).isEqualTo(spans.get(1).getSpanId());
        assertThat(spans.get(0).getTraceId()).isEqualTo(spans.get(1).getTraceId());
        assertThat(spans.get(0).getAttributes().get(io.opentelemetry.api.common.AttributeKey.stringKey("code.function"))).isEqualTo("execute");
    }
    InMemorySpanExporter exporter;
    OpenTelemetrySdk sdk;
    @BeforeEach void setup() {
        GlobalOpenTelemetry.resetForTest();
        exporter = InMemorySpanExporter.create();
        sdk = OpenTelemetrySdk.builder().setTracerProvider(SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build())
                .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance()))
                .buildAndRegisterGlobal();
        Spans.install(sdk);
    }
    @AfterEach void cleanup() { sdk.close(); Spans.install(io.opentelemetry.api.OpenTelemetry.noop()); GlobalOpenTelemetry.resetForTest(); MDC.clear(); }

    @Test void nestedCallsRestoreMdcAndPropagateW3c() {
        MDC.put("trace_id", "outer");
        Tracing.operation("publish").run(() -> {
            String trace = TraceContext.traceId();
            var headers = Tracing.headers();
            Tracing.operation("consume").consumer(headers).run(() ->
                    assertThat(TraceContext.traceId()).isEqualTo(trace));
        });
        assertThat(MDC.get("trace_id")).isEqualTo("outer");
        var spans = exporter.getFinishedSpanItems();
        assertThat(spans).hasSize(2);
        assertThat(spans.get(0).getParentSpanId()).isEqualTo(spans.get(1).getSpanId());
    }
    @Test void callablePreservesCheckedException() {
        IOException failure = new IOException("test");
        assertThatThrownBy(() -> Tracing.operation("call").call(() -> { throw failure; })).isSameAs(failure);
        assertThat(exporter.getFinishedSpanItems().get(0).getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
    }
    @Test void asyncEndsOnCompletionAndDoesNotLeakScope() {
        CompletableFuture<String> source = new CompletableFuture<>();
        var result = Tracing.operation("async").async(() -> source);
        assertThat(exporter.getFinishedSpanItems()).isEmpty();
        assertThat(MDC.get("trace_id")).isNull();
        source.complete("ok");
        assertThat(result.toCompletableFuture().join()).isEqualTo("ok");
        assertThat(exporter.getFinishedSpanItems()).hasSize(1);
    }
    @Test void invocationPreservesFutureIdentityAndRecordsCancellation() throws Throwable {
        CompletableFuture<String> source = new CompletableFuture<>();
        assertThat(Tracing.operation("aop").invoke(() -> source)).isSameAs(source);
        source.cancel(false);
        assertThat(exporter.getFinishedSpanItems()).hasSize(1);
        assertThat(exporter.getFinishedSpanItems().get(0).getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
    }
    @Test void linksAndExecutorPropagationAreReusable() {
        var captured = Tracing.operation("source").get(Tracing::capture);
        CompletableFuture.runAsync(captured.wrap(() -> Tracing.operation("child").run(() -> {}))).join();
        Tracing.operation("merged").linked(List.of(captured)).run(() -> {});
        var spans = exporter.getFinishedSpanItems();
        assertThat(spans.get(1).getParentSpanId()).isEqualTo(spans.get(0).getSpanId());
        assertThat(spans.get(2).getLinks().get(0).getSpanContext().getSpanId()).isEqualTo(spans.get(0).getSpanId());
        assertThat(MDC.get("trace_id")).isNull();
    }
    @Test void capturedMdcRestoresWorkerContextEvenOnFailure() {
        MDC.put("user_id", "caller");
        MDC.put("request_id", "request-1");
        var captured = Tracing.capture();
        MDC.put("user_id", "worker");
        assertThatThrownBy(() -> captured.wrap(() -> {
            assertThat(MDC.get("user_id")).isEqualTo("caller");
            assertThat(MDC.get("request_id")).isEqualTo("request-1");
            throw new IllegalStateException("failure");
        }).run()).isInstanceOf(IllegalStateException.class);
        assertThat(MDC.get("user_id")).isEqualTo("worker");
    }
}
