package xyz.jasenon.lab.observability.aspect;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.aop.support.AopUtils;
import org.springframework.core.annotation.AnnotatedElementUtils;
import xyz.jasenon.lab.auth.context.UserContext;
import xyz.jasenon.lab.auth.context.UserContextHolder;
import xyz.jasenon.lab.common.rpc.RpcResult;
import xyz.jasenon.lab.observability.annotation.Traced;
import xyz.jasenon.lab.observability.context.TraceContext;
import xyz.jasenon.lab.observability.context.Tracing;
import xyz.jasenon.lab.observability.log.SafeArgumentRenderer;

import java.lang.reflect.Method;

@Aspect
public class TracedAspect {

    private static final Logger log = LoggerFactory.getLogger(TracedAspect.class);
    private final SafeArgumentRenderer renderer;

    public TracedAspect(SafeArgumentRenderer renderer) {
        this.renderer = renderer;
    }

    @Around("@annotation(xyz.jasenon.lab.observability.annotation.Traced) || "
            + "@within(xyz.jasenon.lab.observability.annotation.Traced) || "
            + "execution(public * xyz.jasenon.lab..service.impl..*(..)) || "
            + "execution(public * xyz.jasenon.lab..service.*Service*.*(..)) || "
            + "execution(public * xyz.jasenon.lab.auth.service..*(..)) || "
            + "execution(public * xyz.jasenon.lab.auth.client.AuthClient*.*(..)) || "
            + "execution(public * xyz.jasenon.lab.engine.compiler..*(..)) || "
            + "execution(public * xyz.jasenon.lab.mqtt.client.VisibleLaboratoryScope*.*(..)) || "
            + "execution(public * xyz.jasenon.lab.mqtt.client.itfc.impl..*(..))")
    public Object trace(ProceedingJoinPoint joinPoint) throws Throwable {
        Method method = resolveMethod(joinPoint);
        return Tracing.operation(method.getDeclaringClass().getSimpleName() + "." + method.getName())
                .attribute("code.namespace", method.getDeclaringClass().getName())
                .attribute("code.function", method.getName())
                .invoke(() -> traceInvocation(joinPoint));
    }

    private Object traceInvocation(ProceedingJoinPoint joinPoint) throws Throwable {
        Method method = resolveMethod(joinPoint);
        Traced traced = AnnotatedElementUtils.findMergedAnnotation(method, Traced.class);
        if (traced == null) {
            traced = AnnotatedElementUtils.findMergedAnnotation(method.getDeclaringClass(), Traced.class);
        }
        if (traced == null) {
            return joinPoint.proceed();
        }

        boolean ownsContext = TraceContext.traceId() == null;
        TraceContext.Scope scope = ownsContext ? TraceContext.open(null, null) : null;
        String previousUserId = MDC.get(TraceContext.USER_ID);
        String previousUsername = MDC.get(TraceContext.USERNAME);
        addUserToMdc();
        String operation = traced.value().isBlank()
                ? method.getDeclaringClass().getSimpleName() + "." + method.getName()
                : traced.value();
        long startedAt = System.nanoTime();
        String arguments = traced.recordArgs() ? renderer.render(joinPoint.getArgs()) : "<disabled>";
        try {
            log.info("trace_start operation={} args={}", operation, arguments);
            Object result = joinPoint.proceed();
            if (result instanceof java.util.concurrent.CompletionStage<?> stage) {
                var context = Tracing.capture();
                stage.whenComplete((value, error) -> context.wrap(() -> {
                    long duration = (System.nanoTime() - startedAt) / 1_000_000;
                    if (error != null && xyz.jasenon.lab.observability.context.Spans.businessRejection(error)) {
                        log.info("business_rejection operation={} duration_ms={}", operation, duration);
                    } else if (error != null) log.error("trace_failure operation={} duration_ms={} error_type={}",
                            operation, duration, error.getClass().getName(), error);
                    else if (value instanceof RpcResult<?> rpc && !rpc.successful()) {
                        log.warn("trace_failure operation={} duration_ms={} rpc_code={}",
                                operation, duration, rpc.error().code());
                    } else log.info("trace_success operation={} duration_ms={}", operation, duration);
                }).run());
                return result;
            }
            long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;
            if (result instanceof RpcResult<?> rpc && !rpc.successful()) {
                log.warn("trace_failure operation={} duration_ms={} rpc_code={}",
                        operation, elapsedMs, rpc.error().code());
            } else if (traced.recordResult()) {
                log.info("trace_success operation={} duration_ms={} result={}", operation, elapsedMs, renderer.render(result));
            } else {
                log.info("trace_success operation={} duration_ms={}", operation, elapsedMs);
            }
            return result;
        } catch (Throwable error) {
            long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;
            if (error instanceof xyz.jasenon.lab.common.exception.BusinessException business && business.getHttpStatus() < 500
                    || error instanceof xyz.jasenon.lab.auth.exception.PermissionDeniedException
                    || error instanceof xyz.jasenon.lab.auth.exception.AuthenticationRequiredException
                    || error instanceof org.springframework.dao.DataIntegrityViolationException
                    || error instanceof org.springframework.dao.ConcurrencyFailureException) {
                log.info("business_rejection operation={} duration_ms={} reason={}", operation, elapsedMs, error.getMessage());
            } else {
                log.error("trace_failure operation={} duration_ms={} error_type={} error_message={}",
                        operation, elapsedMs, error.getClass().getName(), error.getMessage(), error);
            }
            throw error;
        } finally {
            restoreMdc(TraceContext.USER_ID, previousUserId);
            restoreMdc(TraceContext.USERNAME, previousUsername);
            if (scope != null) scope.close();
        }
    }

    private static void restoreMdc(String key, String value) {
        if (value == null) MDC.remove(key);
        else MDC.put(key, value);
    }

    private static Method resolveMethod(ProceedingJoinPoint joinPoint) {
        Method method = ((MethodSignature) joinPoint.getSignature()).getMethod();
        return AopUtils.getMostSpecificMethod(method, joinPoint.getTarget().getClass());
    }

    private static void addUserToMdc() {
        UserContext user = UserContextHolder.get();
        if (user != null) {
            TraceContext.putUser(user.getUserId(), user.getUsername());
        }
    }
}
