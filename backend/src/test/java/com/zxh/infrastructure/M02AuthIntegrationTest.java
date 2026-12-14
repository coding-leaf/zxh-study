package com.zxh.infrastructure;

import com.zxh.domain.common.ErrorCode;
import com.zxh.interfaces.common.AuthContextHolder;
import com.zxh.interfaces.common.TraceIdFilter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
class M02AuthIntegrationTest {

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
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate stringRedisTemplate;

    @Autowired
    M02AuthIntegrationTest(
            MockMvc mockMvc,
            ObjectMapper objectMapper,
            StringRedisTemplate stringRedisTemplate
    ) {
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    @Test
    void shouldRegisterAndRejectDuplicateUsernameOrEmailWith409() throws Exception {
        String traceId = "m02-register-ok";
        String secretPassword = "StrongPassword#2026";

        MvcResult created = mockMvc.perform(post("/api/v1/auth/register")
                        .header(TraceIdFilter.TRACE_ID_HEADER, traceId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "username": "alice_dup",
                                  "email": "alice_dup@example.com",
                                  "password": "%s"
                                }
                                """.formatted(secretPassword)))
                .andExpect(status().isCreated())
                .andExpect(header().string(TraceIdFilter.TRACE_ID_HEADER, traceId))
                .andExpect(jsonPath("$.code").value(ErrorCode.OK.code()))
                .andExpect(jsonPath("$.traceId").value(traceId))
                .andExpect(jsonPath("$.data.userId").isNumber())
                .andExpect(jsonPath("$.data.username").value("alice_dup"))
                .andExpect(jsonPath("$.data.email").value("alice_dup@example.com"))
                .andExpect(jsonPath("$.data.role").value("STUDENT"))
                .andReturn();

        assertThat(created.getResponse().getContentAsString()).doesNotContain(secretPassword);

        MvcResult dupUsername = mockMvc.perform(post("/api/v1/auth/register")
                        .header(TraceIdFilter.TRACE_ID_HEADER, "m02-dup-user")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "username": "alice_dup",
                                  "email": "alice_other@example.com",
                                  "password": "%s"
                                }
                                """.formatted(secretPassword)))
                .andExpect(status().isConflict())
                .andExpect(header().string(TraceIdFilter.TRACE_ID_HEADER, "m02-dup-user"))
                .andExpect(jsonPath("$.code").value(ErrorCode.CONFLICT.code()))
                .andExpect(jsonPath("$.traceId").value("m02-dup-user"))
                .andReturn();

        String dupUserBody = dupUsername.getResponse().getContentAsString();
        assertThat(dupUserBody).doesNotContain(secretPassword);
        assertThat(dupUserBody).doesNotContain("PSQLException");
        assertThat(dupUserBody).doesNotContain("users_username_key");

        mockMvc.perform(post("/api/v1/auth/register")
                        .header(TraceIdFilter.TRACE_ID_HEADER, "m02-dup-email")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "username": "bob_dup_email",
                                  "email": "ALICE_DUP@example.com",
                                  "password": "%s"
                                }
                                """.formatted(secretPassword)))
                .andExpect(status().isConflict())
                .andExpect(header().string(TraceIdFilter.TRACE_ID_HEADER, "m02-dup-email"))
                .andExpect(jsonPath("$.code").value(ErrorCode.CONFLICT.code()))
                .andExpect(jsonPath("$.traceId").value("m02-dup-email"));
    }

    @Test
    void shouldRejectWrongPasswordAndUnknownUserWith401WithoutLeakingDetails() throws Exception {
        String rawPassword = "CorrectPassword#99";
        String wrongPassword = "WrongPassword#00";

        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "username": "charlie_auth",
                                  "email": "charlie_auth@example.com",
                                  "password": "%s"
                                }
                                """.formatted(rawPassword)))
                .andExpect(status().isCreated());

        MvcResult wrongPwdResult = mockMvc.perform(post("/api/v1/auth/login")
                        .header(TraceIdFilter.TRACE_ID_HEADER, "m02-wrong-pwd")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "username": "charlie_auth",
                                  "password": "%s"
                                }
                                """.formatted(wrongPassword)))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(TraceIdFilter.TRACE_ID_HEADER, "m02-wrong-pwd"))
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.code()))
                .andExpect(jsonPath("$.traceId").value("m02-wrong-pwd"))
                .andReturn();

        String wrongPwdBody = wrongPwdResult.getResponse().getContentAsString();
        assertThat(wrongPwdBody).doesNotContain(wrongPassword);
        assertThat(wrongPwdBody).doesNotContain(rawPassword);
        assertThat(wrongPwdBody).doesNotContain("password mismatch");

        MvcResult unknownResult = mockMvc.perform(post("/api/v1/auth/login")
                        .header(TraceIdFilter.TRACE_ID_HEADER, "m02-unknown-user")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "username": "non_existent_student",
                                  "password": "AnyPassword#123"
                                }
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.code()))
                .andExpect(jsonPath("$.traceId").value("m02-unknown-user"))
                .andReturn();

        assertThat(unknownResult.getResponse().getContentAsString()).doesNotContain("unknown username");
    }

    @Test
    void shouldLoginVerifyMeIgnoreSpoofedStudentIdBackfillRedisAndRevokeImmediately() throws Exception {
        String password = "StudentPass#2026";
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "username": "student_revoke",
                                  "email": "student_revoke@example.com",
                                  "password": "%s"
                                }
                                """.formatted(password)))
                .andExpect(status().isCreated());

        MvcResult loginResult = mockMvc.perform(post("/api/v1/auth/login")
                        .header(TraceIdFilter.TRACE_ID_HEADER, "m02-login-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "username": "student_revoke",
                                  "password": "%s"
                                }
                                """.formatted(password)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(ErrorCode.OK.code()))
                .andExpect(jsonPath("$.data.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.data.expiresAt").isNotEmpty())
                .andExpect(jsonPath("$.data.role").value("STUDENT"))
                .andReturn();

        JsonNode loginJson = objectMapper.readTree(loginResult.getResponse().getContentAsString());
        String firstToken = loginJson.path("data").path("accessToken").asText();
        long userId = loginJson.path("data").path("userId").asLong();
        assertThat(userId).isPositive();
        assertThat(stringRedisTemplate.opsForValue().get("zxh:auth:tv:" + userId)).isEqualTo("1");

        // Normal /me call
        mockMvc.perform(get("/api/v1/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + firstToken)
                        .header(TraceIdFilter.TRACE_ID_HEADER, "m02-me-ok"))
                .andExpect(status().isOk())
                .andExpect(header().string(TraceIdFilter.TRACE_ID_HEADER, "m02-me-ok"))
                .andExpect(jsonPath("$.code").value(ErrorCode.OK.code()))
                .andExpect(jsonPath("$.traceId").value("m02-me-ok"))
                .andExpect(jsonPath("$.data.userId").value(userId))
                .andExpect(jsonPath("$.data.role").value("STUDENT"));

        assertThat(AuthContextHolder.getOptional()).isEmpty();

        // Anti-IDOR: spoofed studentId/userId query params must be ignored completely
        mockMvc.perform(get("/api/v1/auth/me")
                        .param("studentId", "999")
                        .param("userId", "999")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + firstToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value(userId))
                .andExpect(jsonPath("$.data.role").value("STUDENT"));

        // Cache-miss fallback: delete Redis key, /me must fall back to PG and backfill Redis
        stringRedisTemplate.delete("zxh:auth:tv:" + userId);
        assertThat(stringRedisTemplate.opsForValue().get("zxh:auth:tv:" + userId)).isNull();

        mockMvc.perform(get("/api/v1/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + firstToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value(userId));
        assertThat(stringRedisTemplate.opsForValue().get("zxh:auth:tv:" + userId)).isEqualTo("1");

        // Revoke all tokens -> DB & Redis token_version increment to 2
        mockMvc.perform(post("/api/v1/auth/revoke")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + firstToken)
                        .header(TraceIdFilter.TRACE_ID_HEADER, "m02-revoke-ok"))
                .andExpect(status().isOk())
                .andExpect(header().string(TraceIdFilter.TRACE_ID_HEADER, "m02-revoke-ok"))
                .andExpect(jsonPath("$.code").value(ErrorCode.OK.code()))
                .andExpect(jsonPath("$.traceId").value("m02-revoke-ok"));

        assertThat(stringRedisTemplate.opsForValue().get("zxh:auth:tv:" + userId)).isEqualTo("2");

        // Immediate replay of revoked JWT must fail with real HTTP 401 and no detail leak
        MvcResult replayResult = mockMvc.perform(get("/api/v1/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + firstToken)
                        .header(TraceIdFilter.TRACE_ID_HEADER, "m02-replay-401"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(TraceIdFilter.TRACE_ID_HEADER, "m02-replay-401"))
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.code()))
                .andExpect(jsonPath("$.message").value(ErrorCode.UNAUTHORIZED.userMessage()))
                .andExpect(jsonPath("$.traceId").value("m02-replay-401"))
                .andReturn();

        String replayBody = replayResult.getResponse().getContentAsString();
        assertThat(replayBody).doesNotContain(firstToken);
        assertThat(replayBody).doesNotContain("token_version mismatch");
        assertThat(AuthContextHolder.getOptional()).isEmpty();

        // Re-login after revoke issues a fresh token with tv=2 that succeeds
        MvcResult reloginResult = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "username": "student_revoke",
                                  "password": "%s"
                                }
                                """.formatted(password)))
                .andExpect(status().isOk())
                .andReturn();

        String secondToken = objectMapper.readTree(reloginResult.getResponse().getContentAsString())
                .path("data").path("accessToken").asText();

        mockMvc.perform(get("/api/v1/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + secondToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value(userId));
    }

    @Test
    void shouldRejectMissingOrMalformedBearerTokenWith401AndTraceId() throws Exception {
        mockMvc.perform(get("/api/v1/auth/me")
                        .header(TraceIdFilter.TRACE_ID_HEADER, "m02-no-auth"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(TraceIdFilter.TRACE_ID_HEADER, "m02-no-auth"))
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.code()))
                .andExpect(jsonPath("$.traceId").value("m02-no-auth"));

        String bogusToken = "malformed.jwt.secret_payload_123";
        MvcResult malformed = mockMvc.perform(get("/api/v1/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bogusToken)
                        .header(TraceIdFilter.TRACE_ID_HEADER, "m02-bad-jwt"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(TraceIdFilter.TRACE_ID_HEADER, "m02-bad-jwt"))
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.code()))
                .andExpect(jsonPath("$.traceId").value("m02-bad-jwt"))
                .andReturn();

        assertThat(malformed.getResponse().getContentAsString()).doesNotContain(bogusToken);
        assertThat(AuthContextHolder.getOptional()).isEmpty();
    }
}
