package com.bhagwat.scm.paymentService.readmodel;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/admin/read-model")
public class ReadModelAdminController {

    private final ReadModelMaintenance maintenance;
    private final ReadModelProjector projector;

    public ReadModelAdminController(ReadModelMaintenance maintenance, ReadModelProjector projector) {
        this.maintenance = maintenance;
        this.projector = projector;
    }

    @PostMapping("/rebuild")
    public ResponseEntity<Map<String, Object>> rebuild() {
        long n = maintenance.rebuildAll();
        if (n < 0) return ResponseEntity.status(409).body(Map.of("error", "rebuild already running"));
        return ResponseEntity.accepted().body(Map.of("queued", n));
    }

    @PostMapping("/drift-check")
    public ReadModelMaintenance.DriftReport driftCheck() {
        return maintenance.checkDrift();
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        return Map.of("stuckOutboxRows", projector.stuckCount());
    }
}
