package xyz.jasenon.lab.mqtt.client;

import xyz.jasenon.lab.common.error.ErrorCode;
import jakarta.annotation.PreDestroy;
import org.apache.dubbo.config.annotation.DubboService;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import xyz.jasenon.lab.api.mqtt.MqttIo;
import xyz.jasenon.lab.api.mqtt.dto.MqttMultiTaskDto;
import xyz.jasenon.lab.api.mqtt.dto.MqttResponseDto;
import xyz.jasenon.lab.api.mqtt.dto.MqttTaskDto;
import xyz.jasenon.lab.api.mqtt.dto.MqttTaskResultDto;
import xyz.jasenon.lab.mqtt.protocol.command.Task;
import xyz.jasenon.lab.common.exception.BusinessException;
import xyz.jasenon.lab.common.rpc.RpcResult;
import xyz.jasenon.lab.device.model.gateway.gateways.RS485Gateway;
import xyz.jasenon.lab.mqtt.client.common.PendingRequest;
import xyz.jasenon.lab.mqtt.client.event.GatewayClientReadyEvent;
import xyz.jasenon.lab.mqtt.client.event.GatewayClientsInitialRebuildCompletedEvent;
import xyz.jasenon.lab.mqtt.client.itfc.GatewayHelper;
import xyz.jasenon.lab.mqtt.client.itfc.TaskHelper;
import xyz.jasenon.lab.mqtt.client.mqtt.MqttCallback;
import xyz.jasenon.lab.mqtt.client.mqtt.MqttClient;
import xyz.jasenon.lab.mqtt.client.mqtt.MqttTask;
import xyz.jasenon.lab.mqtt.config.MqttOptions;
import xyz.jasenon.lab.observability.annotation.Traced;

import xyz.jasenon.lab.observability.rpc.RpcErrors;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

@DubboService
@Traced("mqtt-client-service")
public class SysClientManager implements MqttIo {

    private static final Logger log = LoggerFactory.getLogger(SysClientManager.class);
    private static final int MAX_MULTI_TARGETS = 20;

    private final TaskHelper thelper;
    private final GatewayHelper ghelper;
    private final ApplicationEventPublisher eventPublisher;
    private final Thread watchdog;
    private final MqttOptions options;
    private final VisibleLaboratoryScope visibleLaboratoryScope;

    public SysClientManager(
            TaskHelper thelper,
            GatewayHelper ghelper,
            ApplicationEventPublisher eventPublisher,
            MqttOptions options,
            VisibleLaboratoryScope visibleLaboratoryScope
    ) {
        this.thelper = thelper;
        this.ghelper = ghelper;
        this.eventPublisher = eventPublisher;
        this.options = options;
        this.visibleLaboratoryScope = visibleLaboratoryScope;
        watchdog = new Thread(this::watchdog);
        watchdog.setDaemon(true);
        watchdog.setName(this.getClass().getName() + "-" + "watchdog");
    }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void startWatchdog() {
        // The initial rebuild publishes events consumed by SysPollingManager.
        if (watchdog.getState() == Thread.State.NEW) {
            watchdog.start();
        }
    }

    @PreDestroy
    public void stopWatchdog() {
        watchdog.interrupt();
    }

    public RpcResult<MqttResponseDto> syncSend(MqttTaskDto dto) {
        MqttTask userTask = thelper.help(dto);
        if (userTask == null) throw new BusinessException(ErrorCode.MQTT_DEVICE_NOT_FOUND);
        assertVisible(userTask);
        try {
            return RpcResult.success(syncSendPrepared(userTask));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.MQTT_REQUEST_INTERRUPTED);
        } catch (TimeoutException exception) {
            throw new BusinessException(ErrorCode.MQTT_DEVICE_TIMEOUT, "设备响应超时，请检查设备连接");
        } catch (ExecutionException exception) {
            throw mqttFailure(exception);
        }
    }

    private MqttResponseDto syncSendPrepared(MqttTask userTask)
            throws ExecutionException, InterruptedException, TimeoutException {
        var client = (AbstractSysClient<MqttTask>) ClientsRuntime.client(userTask.getGatewayId());
        if (client != null){
            PendingRequest<MqttTask> task = userTask.decorate();
            client.offer(task);
            return toResponseDto(task.getFuture().get(task.getTimeout(), TimeUnit.MILLISECONDS));
        }
        throw new BusinessException(ErrorCode.MQTT_GATEWAY_NOT_FOUND);
    }

    public CompletableFuture<RpcResult<MqttResponseDto>> asyncSend(MqttTaskDto dto) {
        return asyncSend(dto, true);
    }

    CompletableFuture<RpcResult<MqttResponseDto>> asyncSendFromRuleEngine(MqttTaskDto dto) {
        return asyncSend(dto, false);
    }

    private CompletableFuture<RpcResult<MqttResponseDto>> asyncSend(
            MqttTaskDto dto,
            boolean requireUserVisibility
    ) {
        MqttTask userTask = thelper.help(dto);
        if (userTask == null) throw new BusinessException(ErrorCode.MQTT_DEVICE_NOT_FOUND);
        if (requireUserVisibility) {
            assertVisible(userTask);
        }
        var client = (AbstractSysClient<MqttTask>) ClientsRuntime.client(userTask.getGatewayId());
        if (client != null){
            PendingRequest<MqttTask> task = userTask.decorate();
            client.offer(task);
            var propagation = xyz.jasenon.lab.observability.context.Tracing.capture();
            return task.getFuture().handle((response, error) -> propagation.get(() -> error == null
                    ? RpcResult.success(toResponseDto(response))
                    : RpcResult.failure(RpcErrors.from(mqttFailure(error)))));
        }
        throw new BusinessException(ErrorCode.MQTT_GATEWAY_NOT_FOUND);
    }

    @Override
    public RpcResult<List<MqttTaskResultDto>> multiSend(MqttMultiTaskDto task) {
        if (task == null || task.deviceIds() == null || task.deviceIds().isEmpty()) {
            throw new BusinessException(ErrorCode.MQTT_TARGETS_REQUIRED, "至少需要选择一台设备");
        }
        List<String> deviceIds = task.deviceIds().stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(id -> !id.isEmpty())
                .distinct()
                .toList();
        if (deviceIds.isEmpty()) {
            throw new BusinessException(ErrorCode.MQTT_TARGETS_REQUIRED, "至少需要选择一台设备");
        }
        if (deviceIds.size() > MAX_MULTI_TARGETS) {
            throw new BusinessException(ErrorCode.MQTT_TOO_MANY_TARGETS, "单次批量控制最多支持 20 台设备");
        }
        List<MqttTask> preparedTasks = deviceIds.stream().map(deviceId -> {
            MqttTaskDto single = MqttTaskDto.of(
                    task.commandLine(),
                    task.args() == null ? new int[0] : task.args().clone(),
                    task.type(),
                    deviceId
            );
            MqttTask prepared = thelper.help(single);
            if (prepared == null) {
                throw new BusinessException(ErrorCode.MQTT_DEVICE_NOT_FOUND, "设备不存在: " + deviceId);
            }
            assertVisible(prepared);
            return prepared;
        }).toList();

        return RpcResult.success(preparedTasks.stream().map(prepared -> {
            try {
                return MqttTaskResultDto.success(prepared.getDeviceId(), syncSendPrepared(prepared));
            } catch (Exception error) {
                if (error instanceof InterruptedException) Thread.currentThread().interrupt();
                var failure = RpcErrors.from(mqttFailure(error));
                return new MqttTaskResultDto(prepared.getDeviceId(), false, null, failure.message(), failure.code());
            }
        }).toList());
    }

    private void assertVisible(MqttTask task) {
        visibleLaboratoryScope.requireControl(task.getType());
        if (task.getLaboratoryId() == null
                || visibleLaboratoryScope.resolve(List.of(task.getLaboratoryId())).isEmpty()) {
            throw new BusinessException(ErrorCode.MQTT_DEVICE_ACCESS_DENIED, "无权控制该实验室设备");
        }
    }

    private static Throwable rootCause(Throwable error) {
        Throwable current = error;
        while ((current instanceof ExecutionException || current instanceof java.util.concurrent.CompletionException)
                && current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }

    private static BusinessException mqttFailure(Throwable error) {
        Throwable cause = rootCause(error);
        if (cause instanceof BusinessException business) return business;
        ErrorCode code = cause instanceof TimeoutException ? ErrorCode.MQTT_DEVICE_TIMEOUT
                : cause instanceof InterruptedException ? ErrorCode.MQTT_REQUEST_INTERRUPTED : ErrorCode.INTERNAL_ERROR;
        return BusinessException.causedBy(code, cause);
    }

    private MqttResponseDto toResponseDto(Object resp) {
        if (resp instanceof Task task) {
            return MqttResponseDto.of(task.getGatewayId(), task.getPayload());
        }
        throw new BusinessException(ErrorCode.INTERNAL_ERROR);
    }

    public static void remove(AbstractSysClient<? extends Task> client) {
        synchronized (ClientsRuntime.class) {
            if (ClientsRuntime.remove(client)) {
                close(client);
            }
        }
    }

    public static void register(AbstractSysClient<? extends Task> client)  {
        ClientsRuntime.register(client);
    }

    static AbstractSysClient<? extends Task> client(String gatewayId) {
        return ClientsRuntime.client(gatewayId);
    }

    static Set<String> clientIds() {
        return ClientsRuntime.clientIds();
    }

    /**
     * CRUD 写路径主动刷新运行时；周期看门狗只负责连接异常后的最终修复。
     */
    void registerGateway(RS485Gateway gateway) {
        synchronized (ClientsRuntime.class) {
            AbstractSysClient<? extends Task> previous = ClientsRuntime.remove(gateway.getId());
            close(previous);
            start(gateway, "GatewayLifecycle");
        }
    }

    void unregisterGateway(String gatewayId) {
        synchronized (ClientsRuntime.class) {
            close(ClientsRuntime.remove(gatewayId));
        }
    }

    /**
     * 借助GatewayHelper 提供的能力list all gatewayId
     * 遍历clients entryset 检查缺失了哪个 gateway
     * 由watchdog 重新拉起他  并使用slf4j 记录warn
     */
    private void watchdog(){
        initialRebuild();

        while(!Thread.currentThread().isInterrupted()){
            sleep(options.getGateway().getWatchdogIntervalMillis());

            try {
                rebuildClients();
            } catch (Exception e) {
                log.warn("watchdog check failed", e);
            }
        }
    }

    private void initialRebuild() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                rebuildClients();
                publishInitialRebuildCompleted();
                return;
            } catch (Exception e) {
                log.warn("initial gateway client rebuild failed", e);
            }
            sleep(options.getGateway().getWatchdogIntervalMillis());
        }
    }

    private void rebuildClients() {
        synchronized (ClientsRuntime.class) {
            List<RS485Gateway> gateways = ghelper.listAll();
            Set<String> clientIds = gateways.stream()
                    .map(RS485Gateway::getId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());
            Set<String> nowClientIds = ClientsRuntime.clientIds();
            boolean equal = nowClientIds.equals(clientIds);
            // 补充缺失的  终止多余的
            if (!equal){
                for (RS485Gateway gateway : gateways) {
                    if (gateway.getId() == null || ClientsRuntime.contains(gateway.getId())) {
                        continue;
                    }

                    log.warn("[GatewayWatchDog] gateway-id:{} client missing, watchdog restarting", gateway.getId());
                    start(gateway, "GatewayWatchDog");
                }

                nowClientIds.stream()
                        .filter(clientId -> !clientIds.contains(clientId))
                        .forEach(clientId -> {
                            AbstractSysClient<? extends Task> client = ClientsRuntime.remove(clientId);
                            log.warn("gateway-id:{} client redundant, watchdog stopping", clientId);
                            close(client);
                        });
            }
        }
    }

    private void publishInitialRebuildCompleted() {
        log.info("[GatewayWatchDog] initial gateway client rebuild completed");
        eventPublisher.publishEvent(new GatewayClientsInitialRebuildCompletedEvent(clientIds()));
    }

    private void start(RS485Gateway gateway, String trigger) {
        if (gateway.getSendTopic() == null || gateway.getAcceptTopic() == null) {
            log.warn("[{}] gateway-id:{} topic missing, skip client start", trigger, gateway.getId());
            return;
        }
        if (options.getConnect().getUrl() == null || options.getConnect().getUrl().isBlank()) {
            log.warn("[{}] gateway-id:{} mqtt url missing, skip client start", trigger, gateway.getId());
            return;
        }

        MqttClient client = null;
        try {
            client = new MqttClient(
                    options.getConnect().getUrl(),
                    gateway.getId(),
                    gateway.getId(),
                    gateway.getSendTopic(),
                    gateway.getAcceptTopic()
            );
            var connection = connectOptions();
            client.setTimeToWait(TimeUnit.SECONDS.toMillis(connection.getConnectionTimeout()));
            client.setCallback(new MqttCallback(client, connection));
            client.connectAndSubscribe(connection);
            register(client);
            if (ClientsRuntime.client(gateway.getId()) == client) {
                log.info("[{}] gateway-id:{} client registered", trigger, gateway.getId());
                eventPublisher.publishEvent(new GatewayClientReadyEvent(gateway.getId()));
            } else {
                close(client);
            }
        } catch (MqttException | RuntimeException e) {
            log.warn("[{}] gateway-id:{} client start failed; watchdog will retry", trigger, gateway.getId(), e);
            ClientsRuntime.remove(client);
            close(client);
        }
    }

    private MqttConnectOptions connectOptions() {
        MqttConnectOptions connectOptions = new MqttConnectOptions();
        connectOptions.setCleanSession(true);
        connectOptions.setAutomaticReconnect(false);
        connectOptions.setConnectionTimeout(10);
        if (options.getConnect().getUsername() != null && !options.getConnect().getUsername().isBlank()) {
            connectOptions.setUserName(options.getConnect().getUsername());
        }
        if (options.getConnect().getPassword() != null && !options.getConnect().getPassword().isBlank()) {
            connectOptions.setPassword(options.getConnect().getPassword().toCharArray());
        }
        return connectOptions;
    }

    private static void close(AbstractSysClient<? extends Task> client) {
        if (client == null) {
            return;
        }
        synchronized (client) {
            client.stopWorker();
            try {
                // Also shuts down a Paho connection whose token timed out.
                client.disconnectForcibly(0, 0, false);
            } catch (MqttException e) {
                log.warn("[GatewayWatchDog] gateway-id:{} disconnect failed", client.gatewayId, e);
            }

            try {
                client.close(true);
            } catch (MqttException e) {
                log.warn("[GatewayWatchDog] gateway-id:{} close failed", client.gatewayId, e);
            }
        }
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

}
