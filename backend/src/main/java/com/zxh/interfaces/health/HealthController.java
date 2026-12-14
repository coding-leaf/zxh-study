package com.zxh.interfaces.health;

import com.zxh.application.health.HealthCheckService;
import com.zxh.domain.port.InfraHealthSnapshot;
import com.zxh.interfaces.common.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/health")
public class HealthController {

    private final HealthCheckService healthCheckService;

    public HealthController(HealthCheckService healthCheckService) {
        this.healthCheckService = healthCheckService;
    }

    @GetMapping
    public ApiResponse<InfraHealthSnapshot> health() {
        return ApiResponse.ok(healthCheckService.checkHealth());
    }
}
