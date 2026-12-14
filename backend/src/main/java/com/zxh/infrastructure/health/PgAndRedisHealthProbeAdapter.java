package com.zxh.infrastructure.health;

import com.zxh.domain.port.InfraHealthProbePort;
import com.zxh.domain.port.InfraHealthSnapshot;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

@Component
public class PgAndRedisHealthProbeAdapter implements InfraHealthProbePort {

    private static final String PING_SQL = "SELECT 1";
    private static final String EXTENSIONS_SQL =
            "SELECT extname FROM pg_extension WHERE extname IN ('vector', 'pg_trgm')";

    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate stringRedisTemplate;

    public PgAndRedisHealthProbeAdapter(JdbcTemplate jdbcTemplate, StringRedisTemplate stringRedisTemplate) {
        this.jdbcTemplate = jdbcTemplate;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    @Override
    public InfraHealthSnapshot probe() {
        boolean postgresUp = false;
        boolean pgvectorInstalled = false;
        boolean pgTrgmInstalled = false;
        boolean redisUp = false;
        List<String> diagnostics = new ArrayList<>();

        try {
            Integer pingResult = jdbcTemplate.queryForObject(PING_SQL, Integer.class);
            postgresUp = Integer.valueOf(1).equals(pingResult);
            if (!postgresUp) {
                diagnostics.add("postgres_ping_unexpected=" + pingResult);
            } else {
                List<String> installed = jdbcTemplate.queryForList(EXTENSIONS_SQL, String.class);
                pgvectorInstalled = installed.contains("vector");
                pgTrgmInstalled = installed.contains("pg_trgm");
                if (!pgvectorInstalled) {
                    diagnostics.add("missing_pg_extension=vector");
                }
                if (!pgTrgmInstalled) {
                    diagnostics.add("missing_pg_extension=pg_trgm");
                }
            }
        } catch (Exception ex) {
            diagnostics.add("postgres_error=" + ex.getClass().getSimpleName() + ":" + safeMessage(ex));
        }

        try {
            String pong = stringRedisTemplate.execute((RedisCallback<String>) connection -> connection.ping());
            redisUp = "PONG".equalsIgnoreCase(pong);
            if (!redisUp) {
                diagnostics.add("redis_ping_unexpected=" + pong);
            }
        } catch (Exception ex) {
            diagnostics.add("redis_error=" + ex.getClass().getSimpleName() + ":" + safeMessage(ex));
        }

        String detail = diagnostics.isEmpty() ? "OK" : String.join("; ", diagnostics);
        return new InfraHealthSnapshot(postgresUp, pgvectorInstalled, pgTrgmInstalled, redisUp, detail);
    }

    private static String safeMessage(Throwable throwable) {
        String msg = throwable.getMessage();
        return msg == null ? "no-message" : msg;
    }
}
