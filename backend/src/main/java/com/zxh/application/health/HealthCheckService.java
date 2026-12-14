package com.zxh.application.health;

import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.port.InfraHealthProbePort;
import com.zxh.domain.port.InfraHealthSnapshot;
import org.springframework.stereotype.Service;

@Service
public class HealthCheckService {

    private final InfraHealthProbePort infraHealthProbePort;

    public HealthCheckService(InfraHealthProbePort infraHealthProbePort) {
        this.infraHealthProbePort = infraHealthProbePort;
    }

    public InfraHealthSnapshot checkHealth() {
        InfraHealthSnapshot snapshot = infraHealthProbePort.probe();
        if (!snapshot.postgresUp()
                || !snapshot.pgvectorInstalled()
                || !snapshot.pgTrgmInstalled()
                || !snapshot.redisUp()) {
            throw new BizException(
                    ErrorCode.INFRA_UNAVAILABLE,
                    ErrorCode.INFRA_UNAVAILABLE.userMessage(),
                    snapshot.detail()
            );
        }
        return snapshot;
    }
}
