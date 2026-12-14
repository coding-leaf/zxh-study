package com.zxh.infrastructure;

import com.zxh.domain.common.ErrorCode;
import com.zxh.interfaces.common.TraceIdFilter;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class M01ContainersSmokeTest {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres")
    )
            .withDatabaseName("zxh_study")
            .withUsername("zxh")
            .withPassword("zxh_test_pass");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(
            DockerImageName.parse("redis:7-alpine")
    )
            .withCommand("redis-server", "--maxmemory", "64mb", "--appendonly", "yes")
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("spring.data.redis.timeout", () -> "2s");
    }

    private final MockMvc mockMvc;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    M01ContainersSmokeTest(MockMvc mockMvc, JdbcTemplate jdbcTemplate) {
        this.mockMvc = mockMvc;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Test
    @Order(1)
    void shouldBootCleanlyInstallFlywayExtensionsAndReturnHealthy200() throws Exception {
        List<String> extensions = jdbcTemplate.queryForList(
                "SELECT extname FROM pg_extension WHERE extname IN ('vector', 'pg_trgm')",
                String.class
        );
        assertThat(extensions).containsExactlyInAnyOrder("vector", "pg_trgm");

        String traceId = "m01-smoke-healthy-200";
        mockMvc.perform(get("/api/v1/health")
                        .header(TraceIdFilter.TRACE_ID_HEADER, traceId))
                .andExpect(status().isOk())
                .andExpect(header().string(TraceIdFilter.TRACE_ID_HEADER, traceId))
                .andExpect(jsonPath("$.code").value(ErrorCode.OK.code()))
                .andExpect(jsonPath("$.traceId").value(traceId))
                .andExpect(jsonPath("$.data.postgresUp").value(true))
                .andExpect(jsonPath("$.data.pgvectorInstalled").value(true))
                .andExpect(jsonPath("$.data.pgTrgmInstalled").value(true))
                .andExpect(jsonPath("$.data.redisUp").value(true));

        MvcResult openApiResult = mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(openApiResult.getResponse().getContentAsString()).contains("/api/v1/health");
    }

    @Test
    @Order(2)
    void shouldReturnSafe503WithoutInternalDetailsWhenRedisIsStopped() throws Exception {
        REDIS.stop();

        String traceId = "m01-smoke-redis-down-503";
        MvcResult result = mockMvc.perform(get("/api/v1/health")
                        .header(TraceIdFilter.TRACE_ID_HEADER, traceId))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string(TraceIdFilter.TRACE_ID_HEADER, traceId))
                .andExpect(jsonPath("$.code").value(ErrorCode.INFRA_UNAVAILABLE.code()))
                .andExpect(jsonPath("$.message").value(ErrorCode.INFRA_UNAVAILABLE.userMessage()))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(jsonPath("$.traceId").value(traceId))
                .andReturn();

        String body = result.getResponse().getContentAsString();
        assertThat(body).doesNotContain("redis_error");
        assertThat(body).doesNotContain("Exception");
        assertThat(body).doesNotContain("Connection");
        assertThat(body).doesNotContain("Lettuce");
    }
}
