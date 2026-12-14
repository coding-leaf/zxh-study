package com.zxh.domain.port;

public record InfraHealthSnapshot(
        boolean postgresUp,
        boolean pgvectorInstalled,
        boolean pgTrgmInstalled,
        boolean redisUp,
        String detail
) {
    public boolean isHealthy() {
        return postgresUp && pgvectorInstalled && pgTrgmInstalled && redisUp;
    }
}
