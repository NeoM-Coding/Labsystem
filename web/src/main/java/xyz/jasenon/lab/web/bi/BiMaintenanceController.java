package xyz.jasenon.lab.web.bi;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.web.bind.annotation.*;
import xyz.jasenon.lab.bi.api.BiMaintenanceService;
import xyz.jasenon.lab.common.util.R;
import xyz.jasenon.lab.observability.rpc.RpcClient;
import xyz.jasenon.lab.web.response.DiyResponseEntity;
import java.time.LocalDate;
import java.util.*;
@RestController
@RequestMapping("/api/bi/maintenance")
public class BiMaintenanceController {
    @DubboReference(check=false) private BiMaintenanceService maintenanceService;
    public record Backfill(LocalDate startDate,LocalDate endDate) {}
    @GetMapping public DiyResponseEntity<R<Object>> status() { return DiyResponseEntity.fromRpc(RpcClient.outcome(()->maintenanceService.status())); }
    @PostMapping("/backfill") public DiyResponseEntity<R<Object>> backfill(@RequestBody Backfill input) {
        return DiyResponseEntity.fromRpc(RpcClient.outcome(()->maintenanceService.backfill(input.startDate(),input.endDate())));
    }
    @PostMapping("/{jobId}/retry") public DiyResponseEntity<R<Object>> retry(@PathVariable String jobId) {
        return DiyResponseEntity.fromRpc(RpcClient.outcome(()->maintenanceService.retry(jobId)));
    }
    @PostMapping("/archive") public DiyResponseEntity<R<Object>> archive(@RequestParam(defaultValue="true") boolean dryRun) {
        return DiyResponseEntity.fromRpc(RpcClient.outcome(()->maintenanceService.archive(dryRun)));
    }
}
