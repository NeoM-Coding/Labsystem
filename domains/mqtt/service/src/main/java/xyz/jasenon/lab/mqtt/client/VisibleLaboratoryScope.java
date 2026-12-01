package xyz.jasenon.lab.mqtt.client;

import xyz.jasenon.lab.common.error.ErrorCode;
import org.springframework.stereotype.Component;
import xyz.jasenon.lab.auth.context.UserContext;
import xyz.jasenon.lab.auth.context.UserContextHolder;
import xyz.jasenon.lab.common.exception.BusinessException;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Component
public class VisibleLaboratoryScope {

    @org.springframework.beans.factory.annotation.Autowired
    private xyz.jasenon.lab.auth.service.Auth auth;

    public void requireControl(xyz.jasenon.lab.device.model.DeviceType type) {
        UserContext context = UserContextHolder.get();
        if (context == null) throw new BusinessException(ErrorCode.AUTHENTICATION_REQUIRED);
        if (type == null) throw new BusinessException(ErrorCode.MQTT_DEVICE_ACCESS_DENIED);
        var action = switch (type) {
            case Access -> xyz.jasenon.lab.auth.permission.Action.App.control_access;
            case AirCondition -> xyz.jasenon.lab.auth.permission.Action.App.control_aircondition;
            case CircuitBreak -> xyz.jasenon.lab.auth.permission.Action.App.control_circuitbreak;
            case Light -> xyz.jasenon.lab.auth.permission.Action.App.control_light;
            case Sensor -> xyz.jasenon.lab.auth.permission.Action.App.control_sensor;
        };
        if (!auth.check(new xyz.jasenon.lab.auth.command.ActionCommand(
                xyz.jasenon.lab.auth.SourceType.app, "global", action,
                xyz.jasenon.lab.auth.SourceType.user, context.getUserId()))) {
            throw new BusinessException(ErrorCode.MQTT_DEVICE_ACCESS_DENIED, "未获得该类型设备的控制授权");
        }
    }


    public List<String> resolve(List<String> requestedIds) {
        UserContext context = UserContextHolder.get();
        if (context == null) {
            throw new BusinessException(ErrorCode.AUTHENTICATION_REQUIRED, "登陆已过期");
        }
        Set<String> visibleIds = new LinkedHashSet<>(context.filterLaboratoryIds());
        if (requestedIds == null || requestedIds.isEmpty()) {
            return List.copyOf(visibleIds);
        }
        return requestedIds.stream()
                .filter(id -> id != null && !id.isBlank())
                .map(String::trim)
                .filter(visibleIds::contains)
                .distinct()
                .toList();
    }
}
