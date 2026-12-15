package com.zxh.infrastructure;

import com.zxh.application.agent.StudyWorkspaceTools;
import com.zxh.application.job.AsyncJobWorker;
import com.zxh.application.material.MaterialIngestionGraph;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.course.PersonalExtensionMountType;
import com.zxh.domain.material.ClassificationStatus;
import com.zxh.domain.material.ConceptCandidateStatus;
import com.zxh.domain.material.Material;
import com.zxh.domain.material.MaterialItemType;
import com.zxh.domain.material.MaterialTag;
import com.zxh.domain.material.ParsingStatus;
import com.zxh.domain.port.AiPort;
import com.zxh.domain.port.MaterialRepositoryPort;
import com.zxh.infrastructure.ai.AiProperties;
import com.zxh.infrastructure.ai.ResilientAiPortAdapter;
import com.zxh.infrastructure.ai.SpringAiInvocation;
import com.zxh.infrastructure.ai.SpringAiModelInvoker;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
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

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Testcontainers
@SpringBootTest(properties = {
        "zxh.async-jobs.scheduler.enabled=false",
        "zxh.ai.bulkhead-max-concurrent=4"
})
@AutoConfigureMockMvc
class V1c2StudyOrchestratorIntegrationTest {

    private static final Map<String, String> DOTENV = loadLocalDotEnv();

    @TempDir
    static Path storageTempDir;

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
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("spring.data.redis.timeout", () -> "2s");
        registry.add("zxh.storage.local-root-dir", () -> storageTempDir.toAbsolutePath().toString());

        registerIfPresent(registry, "spring.ai.model.chat", "AI_CHAT_PROVIDER");
        registerIfPresent(registry, "spring.ai.model.embedding", "AI_EMBEDDING_PROVIDER");
        registerIfPresent(registry, "spring.ai.dashscope.enabled", "AI_DASHSCOPE_ENABLED");
        registerIfPresent(registry, "spring.ai.dashscope.api-key", "DASHSCOPE_API_KEY");
        registerIfPresent(registry, "spring.ai.openai.api-key", "AI_OPENAI_API_KEY");
        registerIfPresent(registry, "spring.ai.openai.chat.base-url", "AI_OPENAI_CHAT_BASE_URL");
        registerIfPresent(registry, "spring.ai.openai.chat.api-key", "AI_OPENAI_CHAT_API_KEY");
        registerIfPresent(registry, "spring.ai.openai.chat.options.model", "AI_OPENAI_CHAT_MODEL");
        registerIfPresent(registry, "spring.ai.openai.embedding.base-url", "AI_OPENAI_EMBEDDING_BASE_URL");
        registerIfPresent(registry, "spring.ai.openai.embedding.api-key", "AI_OPENAI_EMBEDDING_API_KEY");
        registerIfPresent(registry, "spring.ai.openai.embedding.options.model", "AI_OPENAI_EMBEDDING_MODEL");
    }

    static final class ControllableV1c2Controller {
        private final SpringAiInvocation liveInvoker;
        private volatile SpringAiInvocation liveDelegate;

        final AtomicInteger chatTurnCalls = new AtomicInteger();
        final List<AiPort.AiChatTurnRequest> capturedChatTurnRequests =
                java.util.Collections.synchronizedList(new ArrayList<>());

        final AtomicReference<Function<String, MaterialIngestionGraph.ClassificationAiReply>> classificationResponder =
                new AtomicReference<>(defaultClassificationResponder());
        final AtomicReference<Function<String, MaterialIngestionGraph.DecomposeAiReply>> decomposeResponder =
                new AtomicReference<>(defaultDecomposeResponder());
        final AtomicReference<Function<List<String>, List<float[]>>> embedBatchResponder =
                new AtomicReference<>(texts -> texts.stream()
                        .map(V1c2StudyOrchestratorIntegrationTest::topicVector)
                        .toList());
        final AtomicReference<Function<AiPort.AiChatTurnRequest, AiPort.AiChatTurnResult>> chatTurnResponder =
                new AtomicReference<>(req -> new AiPort.AiChatTurnResult("默认回复", List.of()));

        ControllableV1c2Controller(SpringAiInvocation liveInvoker) {
            this.liveInvoker = liveInvoker;
        }

        SpringAiInvocation asInvocation() {
            return new SpringAiInvocation() {
                @Override
                @SuppressWarnings("unchecked")
                public <T> T chatForObject(String systemPrompt, String userPrompt, Class<T> responseType) {
                    SpringAiInvocation delegate = liveDelegate;
                    if (delegate != null) {
                        return delegate.chatForObject(systemPrompt, userPrompt, responseType);
                    }
                    if (responseType == MaterialIngestionGraph.ClassificationAiReply.class) {
                        return (T) classificationResponder.get().apply(userPrompt);
                    }
                    if (responseType == MaterialIngestionGraph.DecomposeAiReply.class) {
                        return (T) decomposeResponder.get().apply(userPrompt);
                    }
                    throw new UnsupportedOperationException("Unexpected responseType: " + responseType);
                }

                @Override
                public List<float[]> embedBatch(List<String> texts) {
                    SpringAiInvocation delegate = liveDelegate;
                    if (delegate != null) {
                        return delegate.embedBatch(texts);
                    }
                    return embedBatchResponder.get().apply(texts);
                }

                @Override
                public AiPort.AiChatTurnResult chatTurn(AiPort.AiChatTurnRequest request) {
                    chatTurnCalls.incrementAndGet();
                    capturedChatTurnRequests.add(request);
                    SpringAiInvocation delegate = liveDelegate;
                    if (delegate != null) {
                        return delegate.chatTurn(request);
                    }
                    return chatTurnResponder.get().apply(request);
                }
            };
        }

        void enableLiveMode() {
            this.liveDelegate = liveInvoker;
        }

        void resetToStubMode() {
            this.liveDelegate = null;
            this.chatTurnCalls.set(0);
            this.capturedChatTurnRequests.clear();
            this.classificationResponder.set(defaultClassificationResponder());
            this.decomposeResponder.set(defaultDecomposeResponder());
            this.embedBatchResponder.set(texts -> texts.stream()
                    .map(V1c2StudyOrchestratorIntegrationTest::topicVector)
                    .toList());
            this.chatTurnResponder.set(req -> new AiPort.AiChatTurnResult("默认回复", List.of()));
        }

        private static Function<String, MaterialIngestionGraph.ClassificationAiReply> defaultClassificationResponder() {
            return userPrompt -> new MaterialIngestionGraph.ClassificationAiReply(
                    MaterialTag.LECTURE_NOTES.name(),
                    new BigDecimal("0.95"),
                    "数据结构课堂讲义"
            );
        }

        private static Function<String, MaterialIngestionGraph.DecomposeAiReply> defaultDecomposeResponder() {
            return userPrompt -> new MaterialIngestionGraph.DecomposeAiReply(
                    List.of(new MaterialIngestionGraph.DecomposeItemPlan(
                            MaterialItemType.CONTENT_SECTION.name(),
                            0,
                            0,
                            false,
                            List.of(2L),
                            List.of(
                                    new MaterialIngestionGraph.ConceptCandidatePlan(
                                            "Skip List 跳表",
                                            "基于多层有序链表的概率型数据结构，Redis ZSet 底层核心实现"
                                    ),
                                    new MaterialIngestionGraph.ConceptCandidatePlan(
                                            "Bloom Filter 布隆过滤器",
                                            "空间高效的概率型集合成员判重结构"
                                    )
                            )
                    ))
            );
        }
    }

    @TestConfiguration
    static class V1c2TestAiConfig {

        @Bean
        ControllableV1c2Controller controllableV1c2Controller(
                ChatClient.Builder chatClientBuilder,
                ChatModel chatModel,
                EmbeddingModel embeddingModel
        ) {
            return new ControllableV1c2Controller(
                    new SpringAiModelInvoker(chatClientBuilder, chatModel, embeddingModel)
            );
        }

        @Bean(destroyMethod = "close")
        @Primary
        ResilientAiPortAdapter primaryTestResilientAiPort(
                ControllableV1c2Controller controller,
                AiProperties aiProperties
        ) {
            return new ResilientAiPortAdapter(controller.asInvocation(), aiProperties, "BAAI/bge-m3");
        }
    }

    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    private final AsyncJobWorker asyncJobWorker;
    private final MaterialRepositoryPort materialRepositoryPort;
    private final ControllableV1c2Controller invocation;
    private final ResilientAiPortAdapter resilientAiPortAdapter;
    private final StudyWorkspaceTools studyWorkspaceTools;

    @Autowired
    V1c2StudyOrchestratorIntegrationTest(
            MockMvc mockMvc,
            ObjectMapper objectMapper,
            JdbcTemplate jdbcTemplate,
            StringRedisTemplate redisTemplate,
            AsyncJobWorker asyncJobWorker,
            MaterialRepositoryPort materialRepositoryPort,
            ControllableV1c2Controller invocation,
            ResilientAiPortAdapter resilientAiPortAdapter,
            StudyWorkspaceTools studyWorkspaceTools
    ) {
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
        this.asyncJobWorker = asyncJobWorker;
        this.materialRepositoryPort = materialRepositoryPort;
        this.invocation = invocation;
        this.resilientAiPortAdapter = resilientAiPortAdapter;
        this.studyWorkspaceTools = studyWorkspaceTools;
    }

    @BeforeEach
    void resetWorkspace() {
        jdbcTemplate.execute(
                "TRUNCATE TABLE personal_extension_nodes, materials, student_enrollments, async_jobs, users RESTART IDENTITY CASCADE"
        );
        jdbcTemplate.execute("DELETE FROM course_nodes WHERE course_instance_id > 1");
        jdbcTemplate.execute("DELETE FROM course_instances WHERE course_instance_id > 1");
        Set<String> keys = redisTemplate.keys("zxh:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
        invocation.resetToStubMode();
        cleanStorageTempDir();
    }

    private static void cleanStorageTempDir() {
        Path materialsDir = storageTempDir.resolve("materials");
        if (!Files.isDirectory(materialsDir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(materialsDir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // best-effort test cleanup
                }
            });
        } catch (IOException ignored) {
            // best-effort test cleanup
        }
    }

    @Test
    void shouldEnforceZeroTokenInputGuardrailsIdorProtectionAndSessionLock() throws Exception {
        String tokenA = registerAndLogin("agent_u1", "agent_u1@example.com");
        String tokenB = registerAndLogin("agent_u2", "agent_u2@example.com");
        long enrollmentA = enroll(tokenA, 1L);

        // 1. Cross-user access -> 403 FORBIDDEN, 0 LLM calls
        mockMvc.perform(post("/api/v1/enrollments/{id}/agent/chat", enrollmentA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"查看我的知识树\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.code()));

        // 2. Blank message, oversized (>1000 chars) message, invalid sessionId, null body -> 400 BAD_REQUEST
        mockMvc.perform(post("/api/v1/enrollments/{id}/agent/chat", enrollmentA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.BAD_REQUEST.code()));

        String oversized = "测".repeat(1001);
        mockMvc.perform(post("/api/v1/enrollments/{id}/agent/chat", enrollmentA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("message", oversized))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.BAD_REQUEST.code()));

        mockMvc.perform(post("/api/v1/enrollments/{id}/agent/chat", enrollmentA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"你好\",\"sessionId\":\"bad/session\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.BAD_REQUEST.code()));

        mockMvc.perform(post("/api/v1/enrollments/{id}/agent/chat", enrollmentA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.BAD_REQUEST.code()));

        assertThat(invocation.chatTurnCalls.get()).isZero();

        // 3. Same-session concurrency mutex -> concurrent request gets 409, unlocked after completion
        CountDownLatch enteredLlm = new CountDownLatch(1);
        CountDownLatch releaseLlm = new CountDownLatch(1);
        invocation.chatTurnResponder.set(req -> {
            enteredLlm.countDown();
            try {
                releaseLlm.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new AiPort.AiChatTurnResult("锁内请求完成", List.of());
        });

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<MvcResult> first = pool.submit(() -> mockMvc.perform(
                            post("/api/v1/enrollments/{id}/agent/chat", enrollmentA)
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"message\":\"第一条\",\"sessionId\":\"lock-s1\"}"))
                    .andReturn());

            assertThat(enteredLlm.await(5, TimeUnit.SECONDS)).isTrue();

            mockMvc.perform(post("/api/v1/enrollments/{id}/agent/chat", enrollmentA)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"message\":\"连点第二条\",\"sessionId\":\"lock-s1\"}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value(ErrorCode.CONFLICT.code()));

            releaseLlm.countDown();
            MvcResult firstRes = first.get(5, TimeUnit.SECONDS);
            assertThat(firstRes.getResponse().getStatus()).isEqualTo(200);
        }

        // Subsequent sequential request on same sessionId succeeds cleanly
        invocation.chatTurnResponder.set(req -> new AiPort.AiChatTurnResult("解锁后成功", List.of()));
        mockMvc.perform(post("/api/v1/enrollments/{id}/agent/chat", enrollmentA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"第三条\",\"sessionId\":\"lock-s1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replyMarkdown").value("解锁后成功"));
    }

    @Test
    void shouldOrchestrateAllSevenToolsWithRedisMemoryAndDeterministicProvenance() throws Exception {
        String token = registerAndLogin("agent_full", "agent_full@example.com");
        long enrollmentId = enroll(token, 1L);
        long studentId = jdbcTemplate.queryForObject(
                "SELECT student_id FROM student_enrollments WHERE enrollment_id = ?",
                Long.class,
                enrollmentId
        );

        // Material 1 -> AWAITING_CONFIRM
        invocation.classificationResponder.set(prompt -> new MaterialIngestionGraph.ClassificationAiReply(
                MaterialTag.LECTURE_NOTES.name(),
                new BigDecimal("0.50"),
                "内容兼顾讲义与题型，建议人工确认"
        ));
        long materialAwaitingId = uploadMaterial(
                token,
                enrollmentId,
                MaterialTag.MISTAKE_BOOK,
                "待确认数据结构笔记",
                "awaiting.md",
                "# 链表与队列\n链表支持 O(1) 插入删除，附带若干练习思考题。\n"
        );
        assertThat(asyncJobWorker.pollAndProcessOnce("v1c2-w1")).isTrue();
        Material awaitingMat = materialRepositoryPort.findById(materialAwaitingId).orElseThrow();
        assertThat(awaitingMat.parsingStatus()).isEqualTo(ParsingStatus.AWAITING_CONFIRM);

        // Material 2 -> COMPLETED with 2 PENDING concept candidates
        invocation.classificationResponder.set(prompt -> new MaterialIngestionGraph.ClassificationAiReply(
                MaterialTag.LECTURE_NOTES.name(),
                new BigDecimal("0.96"),
                "典型数据结构讲义"
        ));
        long materialCompletedId = uploadMaterial(
                token,
                enrollmentId,
                MaterialTag.LECTURE_NOTES,
                "跳表与布隆过滤器讲义",
                "skiplist.md",
                "# Skip List 跳表\n跳表通过多层有序链表与随机抛硬币层高实现 O(log n) 区间查找，常用于 Redis ZSet。\n"
        );
        assertThat(asyncJobWorker.pollAndProcessOnce("v1c2-w2")).isTrue();
        Material completedMat = materialRepositoryPort.findById(materialCompletedId).orElseThrow();
        assertThat(completedMat.parsingStatus()).isEqualTo(ParsingStatus.COMPLETED);

        List<Long> candidateIds = jdbcTemplate.queryForList(
                "SELECT candidate_id FROM concept_candidates WHERE enrollment_id = ? ORDER BY candidate_id ASC",
                Long.class,
                enrollmentId
        );
        assertThat(candidateIds).hasSize(2);
        long skipListCandidateId = candidateIds.get(0);
        long bloomCandidateId = candidateIds.get(1);

        // Turn 1: Read-only tools (tree, materials, candidates)
        AtomicInteger turnStep = new AtomicInteger();
        invocation.chatTurnResponder.set(req -> {
            int step = turnStep.incrementAndGet();
            if (step == 1) {
                return new AiPort.AiChatTurnResult("", List.of(
                        new AiPort.AiToolCall("tc-1", StudyWorkspaceTools.TOOL_GET_KNOWLEDGE_TREE, "{}"),
                        new AiPort.AiToolCall("tc-2", StudyWorkspaceTools.TOOL_LIST_MATERIALS, "{\"statusFilter\":\"AWAITING_CONFIRM\"}"),
                        new AiPort.AiToolCall("tc-3", StudyWorkspaceTools.TOOL_LIST_CANDIDATES, "")
                ));
            }
            return new AiPort.AiChatTurnResult("查到 1 份待确认资料和 2 个待处理超纲概念。", List.of());
        });

        MvcResult turn1Res = mockMvc.perform(post("/api/v1/enrollments/{id}/agent/chat", enrollmentId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"看看我有哪些资料卡住了，还有哪些超纲概念待处理？\",\"sessionId\":\"s1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.sessionId").value("s1"))
                .andExpect(jsonPath("$.data.toolRoundsUsed").value(1))
                .andExpect(jsonPath("$.data.executedActions").isEmpty())
                .andExpect(jsonPath("$.data.citations").isEmpty())
                .andReturn();

        JsonNode turn1Data = objectMapper.readTree(turn1Res.getResponse().getContentAsString()).get("data");
        assertThat(turn1Data.get("replyMarkdown").asText()).contains("1 份待确认资料");

        // Verify Turn 1 tool response payload actually contained real DB items
        AiPort.AiChatTurnRequest round2Req = invocation.capturedChatTurnRequests.get(1);
        AiPort.AiChatMessage toolResponseMsg = round2Req.messages().getLast();
        assertThat(toolResponseMsg.role()).isEqualTo(AiPort.AiChatRole.TOOL);
        assertThat(toolResponseMsg.toolResponses().get(1).responseJson()).contains("待确认数据结构笔记");
        assertThat(toolResponseMsg.toolResponses().get(2).responseJson()).contains("Skip List 跳表");

        // Turn 2: Same sessionId -> verify Redis memory history loaded, execute 3 writes + Agentic RAG search
        turnStep.set(0);
        invocation.capturedChatTurnRequests.clear();
        invocation.chatTurnResponder.set(req -> {
            int step = turnStep.incrementAndGet();
            if (step == 1) {
                return new AiPort.AiChatTurnResult("", List.of(
                        new AiPort.AiToolCall(
                                "tc-w1",
                                StudyWorkspaceTools.TOOL_CONFIRM_CLASSIFICATION,
                                "{\"materialId\":" + materialAwaitingId + ",\"confirmedTag\":\"LECTURE_NOTES\"}"
                        ),
                        new AiPort.AiToolCall(
                                "tc-w2",
                                StudyWorkspaceTools.TOOL_ADOPT_CANDIDATE,
                                "{\"candidateId\":" + skipListCandidateId + ",\"mountType\":\"ON_COURSE_NODE\",\"anchorCourseNodeId\":2}"
                        ),
                        new AiPort.AiToolCall(
                                "tc-w3",
                                StudyWorkspaceTools.TOOL_IGNORE_CANDIDATE,
                                "{\"candidateId\":" + bloomCandidateId + "}"
                        ),
                        new AiPort.AiToolCall(
                                "tc-r1",
                                StudyWorkspaceTools.TOOL_SEARCH_NOTES,
                                "{\"query\":\"Skip List 跳表 Redis ZSet\",\"topK\":3}"
                        )
                ));
            }
            return new AiPort.AiChatTurnResult("已完成分类确认与概念处理，并结合你的跳表笔记作答。", List.of());
        });

        MvcResult turn2Res = mockMvc.perform(post("/api/v1/enrollments/{id}/agent/chat", enrollmentId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"确认那份资料为讲义，采纳跳表挂到节点2下，忽略布隆过滤器，并结合笔记讲讲跳表\",\"sessionId\":\"s1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.toolRoundsUsed").value(1))
                .andReturn();

        // Turn 2 first LLM request must include Turn 1 (USER + ASSISTANT) before Turn 2 USER
        AiPort.AiChatTurnRequest turn2FirstReq = invocation.capturedChatTurnRequests.getFirst();
        assertThat(turn2FirstReq.messages()).hasSize(3);
        assertThat(turn2FirstReq.messages().get(0).role()).isEqualTo(AiPort.AiChatRole.USER);
        assertThat(turn2FirstReq.messages().get(0).content()).contains("资料卡住了");
        assertThat(turn2FirstReq.messages().get(1).role()).isEqualTo(AiPort.AiChatRole.ASSISTANT);
        assertThat(turn2FirstReq.messages().get(1).content()).contains("1 份待确认资料");
        assertThat(turn2FirstReq.messages().get(2).role()).isEqualTo(AiPort.AiChatRole.USER);

        JsonNode turn2Data = objectMapper.readTree(turn2Res.getResponse().getContentAsString()).get("data");
        assertThat(turn2Data.get("executedActions").size()).isEqualTo(3);
        for (JsonNode action : turn2Data.get("executedActions")) {
            assertThat(action.get("status").asText()).isEqualTo("SUCCEEDED");
        }
        assertThat(turn2Data.get("citations").size()).isGreaterThanOrEqualTo(1);
        assertThat(turn2Data.get("citations").get(0).get("materialId").asLong()).isEqualTo(materialCompletedId);
        assertThat(turn2Data.get("citations").get(0).get("snippet").asText()).contains("跳表");

        // Verify real PostgreSQL side effects
        Material confirmedMat = materialRepositoryPort.findById(materialAwaitingId).orElseThrow();
        assertThat(confirmedMat.classificationStatus()).isEqualTo(ClassificationStatus.USER_CONFIRMED);
        assertThat(confirmedMat.parsingStatus()).isEqualTo(ParsingStatus.QUEUED);
        Integer queuedJobs = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM async_jobs WHERE biz_key LIKE ? AND status = 'PENDING'",
                Integer.class,
                "material:" + materialAwaitingId + ":v%"
        );
        assertThat(queuedJobs).isEqualTo(1);

        String skipStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM concept_candidates WHERE candidate_id = ?",
                String.class,
                skipListCandidateId
        );
        String bloomStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM concept_candidates WHERE candidate_id = ?",
                String.class,
                bloomCandidateId
        );
        assertThat(skipStatus).isEqualTo(ConceptCandidateStatus.CONFIRMED.name());
        assertThat(bloomStatus).isEqualTo(ConceptCandidateStatus.IGNORED.name());

        Integer extNodeCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM personal_extension_nodes WHERE enrollment_id = ? AND anchor_course_node_id = 2 AND mount_type = ?",
                Integer.class,
                enrollmentId,
                PersonalExtensionMountType.ON_COURSE_NODE.name()
        );
        assertThat(extNodeCount).isEqualTo(1);

        String memKey = "zxh:agent:mem:" + studentId + ":" + enrollmentId + ":s1";
        assertThat(redisTemplate.opsForList().size(memKey)).isEqualTo(2L);
    }

    @Test
    void shouldEnforceCrossEnrollmentGuardSoften4xxWithoutCircuitTripAndStopRunawayLoops() throws Exception {
        String token = registerAndLogin("agent_guard", "agent_guard@example.com");
        long enrollment1 = enroll(token, 1L);

        // Create second course instance + node and enroll same user -> enrollment2
        jdbcTemplate.update(
                "INSERT INTO course_instances (course_instance_id, space_type, institution_id, template_course_id, title, status) "
                        + "VALUES (2, 'PLATFORM_PUBLIC', NULL, NULL, '操作系统', 'PUBLISHED')"
        );
        jdbcTemplate.update(
                "INSERT INTO course_nodes (course_node_id, course_instance_id, node_type, title, sort_order) VALUES (201, 2, 'CHAPTER', '进程管理', 1)"
        );
        long enrollment2 = enroll(token, 2L);

        // Upload AWAITING_CONFIRM material under enrollment2
        invocation.classificationResponder.set(prompt -> new MaterialIngestionGraph.ClassificationAiReply(
                MaterialTag.LECTURE_NOTES.name(),
                new BigDecimal("0.45"),
                "不确定"
        ));
        long matInEnrollment2 = uploadMaterial(
                token,
                enrollment2,
                MaterialTag.OTHER,
                "课程2待确认资料",
                "os-awaiting.md",
                "# 进程调度与时间片轮转\n操作系统中常见调度算法包括先来先服务、短作业优先、时间片轮转与多级反馈队列，用于平衡吞吐量与响应时间。\n"
        );
        assertThat(asyncJobWorker.pollAndProcessOnce("v1c2-guard-w1")).isTrue();
        assertThat(materialRepositoryPort.findById(matInEnrollment2).orElseThrow().parsingStatus())
                .isEqualTo(ParsingStatus.AWAITING_CONFIRM);

        // Upload COMPLETED material under enrollment1
        invocation.classificationResponder.set(prompt -> new MaterialIngestionGraph.ClassificationAiReply(
                MaterialTag.LECTURE_NOTES.name(),
                new BigDecimal("0.97"),
                "讲义"
        ));
        long matCompletedInEnrollment1 = uploadMaterial(
                token,
                enrollment1,
                MaterialTag.LECTURE_NOTES,
                "课程1已完成资料",
                "completed.md",
                "# 二叉树遍历与查找\n二叉树的前序、中序、后序与层序遍历可以通过递归或显式栈与队列实现，是理解树型结构的基础。\n"
        );
        assertThat(asyncJobWorker.pollAndProcessOnce("v1c2-guard-w2")).isTrue();
        assertThat(materialRepositoryPort.findById(matCompletedInEnrollment1).orElseThrow().parsingStatus())
                .isEqualTo(ParsingStatus.COMPLETED);

        // 1. Cross-enrollment confirm + 409 conflict + duplicate tool call + 4th write quota exceeded
        int beforeFailureCalls = resilientAiPortAdapter.circuitBreakerMetrics().getNumberOfFailedCalls();
        AtomicInteger step = new AtomicInteger();
        invocation.chatTurnResponder.set(req -> {
            int s = step.incrementAndGet();
            if (s == 1) {
                return new AiPort.AiChatTurnResult("", List.of(
                        // Cross-enrollment attempt -> REJECTED (AUTH_FORBIDDEN)
                        new AiPort.AiToolCall(
                                "g-1",
                                StudyWorkspaceTools.TOOL_CONFIRM_CLASSIFICATION,
                                "{\"materialId\":" + matInEnrollment2 + ",\"confirmedTag\":\"LECTURE_NOTES\"}"
                        ),
                        // Already COMPLETED -> REJECTED (CONFLICT) softened without tripping CircuitBreaker
                        new AiPort.AiToolCall(
                                "g-2",
                                StudyWorkspaceTools.TOOL_CONFIRM_CLASSIFICATION,
                                "{\"materialId\":" + matCompletedInEnrollment1 + ",\"confirmedTag\":\"LECTURE_NOTES\"}"
                        ),
                        // Non-existent candidate -> REJECTED (NOT_FOUND)
                        new AiPort.AiToolCall(
                                "g-3",
                                StudyWorkspaceTools.TOOL_IGNORE_CANDIDATE,
                                "{\"candidateId\":99999}"
                        ),
                        // 4th write call in same turn -> REJECTED (WRITE_QUOTA_EXCEEDED)
                        new AiPort.AiToolCall(
                                "g-4",
                                StudyWorkspaceTools.TOOL_IGNORE_CANDIDATE,
                                "{\"candidateId\":99998}"
                        ),
                        // Valid read-only call + duplicate with whitespace/different key equivalence
                        new AiPort.AiToolCall("g-5", StudyWorkspaceTools.TOOL_LIST_CANDIDATES, "{}"),
                        new AiPort.AiToolCall("g-6", StudyWorkspaceTools.TOOL_LIST_CANDIDATES, "   ")
                ));
            }
            return new AiPort.AiChatTurnResult("已根据系统限制说明情况。", List.of());
        });

        MvcResult guardRes = mockMvc.perform(post("/api/v1/enrollments/{id}/agent/chat", enrollment1)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"执行这批操作\",\"sessionId\":\"guard-s1\"}"))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode guardData = objectMapper.readTree(guardRes.getResponse().getContentAsString()).get("data");
        JsonNode actions = guardData.get("executedActions");
        assertThat(actions.size()).isEqualTo(4);
        assertThat(actions.get(0).get("status").asText()).isEqualTo("REJECTED");
        assertThat(actions.get(0).get("resultCode").asText()).isEqualTo(ErrorCode.FORBIDDEN.code());
        assertThat(actions.get(1).get("status").asText()).isEqualTo("REJECTED");
        assertThat(actions.get(1).get("resultCode").asText()).isEqualTo(ErrorCode.CONFLICT.code());
        assertThat(actions.get(2).get("status").asText()).isEqualTo("REJECTED");
        assertThat(actions.get(2).get("resultCode").asText()).isEqualTo(ErrorCode.NOT_FOUND.code());
        assertThat(actions.get(3).get("status").asText()).isEqualTo("REJECTED");
        assertThat(actions.get(3).get("resultCode").asText()).isEqualTo("WRITE_QUOTA_EXCEEDED");

        // Verify duplicate read call was blocked
        AiPort.AiChatTurnRequest round2 = invocation.capturedChatTurnRequests.get(1);
        AiPort.AiChatMessage toolRespMsg = round2.messages().getLast();
        assertThat(toolRespMsg.toolResponses().get(5).responseJson()).contains("DUPLICATE_TOOL_CALL");

        // Verify enrollment2 material stayed untouched & CircuitBreaker failures did NOT increment
        assertThat(materialRepositoryPort.findById(matInEnrollment2).orElseThrow().parsingStatus())
                .isEqualTo(ParsingStatus.AWAITING_CONFIRM);
        assertThat(resilientAiPortAdapter.circuitBreakerMetrics().getNumberOfFailedCalls())
                .isEqualTo(beforeFailureCalls);

        // 2. Runaway tool loop capped at maxToolRounds = 4 and forced to finalize without tools
        invocation.capturedChatTurnRequests.clear();
        AtomicInteger runawayRound = new AtomicInteger();
        invocation.chatTurnResponder.set(req -> {
            int r = runawayRound.incrementAndGet();
            if (req.tools().isEmpty()) {
                return new AiPort.AiChatTurnResult("达到最大思考轮次后强制收尾总结。", List.of());
            }
            return new AiPort.AiChatTurnResult("", List.of(
                    new AiPort.AiToolCall(
                            "run-" + r,
                            StudyWorkspaceTools.TOOL_LIST_MATERIALS,
                            "{\"statusFilter\":\"" + (r % 2 == 0 ? "ALL" : "COMPLETED") + "\"}"
                    )
            ));
        });

        mockMvc.perform(post("/api/v1/enrollments/{id}/agent/chat", enrollment1)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"测试防死循环\",\"sessionId\":\"loop-s1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.toolRoundsUsed").value(4))
                .andExpect(jsonPath("$.data.replyMarkdown").value("达到最大思考轮次后强制收尾总结。"));

        assertThat(invocation.capturedChatTurnRequests).hasSize(5);
        assertThat(invocation.capturedChatTurnRequests.get(4).tools()).isEmpty();

        // 3. Schema zero-trust check: identity / server context fields never exposed to LLM
        assertThat(studyWorkspaceTools.toolSpecs()).hasSize(7);
        for (AiPort.AiToolSpec spec : studyWorkspaceTools.toolSpecs()) {
            assertThat(spec.inputJsonSchema())
                    .doesNotContain("studentId")
                    .doesNotContain("enrollmentId")
                    .doesNotContain("currentUser")
                    .doesNotContain("toolContext");
        }

        // 4. Malformed JSON, type-mismatch JSON (Jackson IllegalStateException), unknown tool, and total-call cap
        invocation.capturedChatTurnRequests.clear();
        AtomicInteger badArgStep = new AtomicInteger();
        invocation.chatTurnResponder.set(req -> {
            int s = badArgStep.incrementAndGet();
            if (s == 1) {
                return new AiPort.AiChatTurnResult("", List.of(
                        new AiPort.AiToolCall("bad-1", StudyWorkspaceTools.TOOL_CONFIRM_CLASSIFICATION, "{bad"),
                        new AiPort.AiToolCall("bad-2", StudyWorkspaceTools.TOOL_IGNORE_CANDIDATE, "[1]"),
                        new AiPort.AiToolCall(
                                "bad-3",
                                StudyWorkspaceTools.TOOL_CONFIRM_CLASSIFICATION,
                                "{\"materialId\":\"abc\",\"confirmedTag\":\"LECTURE_NOTES\"}"
                        ),
                        new AiPort.AiToolCall(
                                "bad-4",
                                StudyWorkspaceTools.TOOL_ADOPT_CANDIDATE,
                                "{\"candidateId\":1,\"mountType\":\"INDEPENDENT_ROOT\",\"anchorCourseNodeId\":\"\"}"
                        ),
                        new AiPort.AiToolCall("bad-5", "non_existent_tool", "{}"),
                        new AiPort.AiToolCall("ok-1", StudyWorkspaceTools.TOOL_LIST_MATERIALS, "{\"statusFilter\":\"ALL\"}"),
                        new AiPort.AiToolCall("ok-2", StudyWorkspaceTools.TOOL_LIST_MATERIALS, "{\"statusFilter\":\"COMPLETED\"}"),
                        new AiPort.AiToolCall("ok-3", StudyWorkspaceTools.TOOL_LIST_MATERIALS, "{\"statusFilter\":\"FAILED\"}"),
                        new AiPort.AiToolCall("ok-4", StudyWorkspaceTools.TOOL_LIST_MATERIALS, "{\"statusFilter\":\"PROCESSING\"}"),
                        new AiPort.AiToolCall("cap-7", StudyWorkspaceTools.TOOL_GET_KNOWLEDGE_TREE, "{}")
                ));
            }
            return new AiPort.AiChatTurnResult("参数类型错误与超限均已软化处理。", List.of());
        });

        MvcResult badArgsRes = mockMvc.perform(post("/api/v1/enrollments/{id}/agent/chat", enrollment1)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"测试参数异常与总次数上限\",\"sessionId\":\"bad-args-s1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replyMarkdown").value("参数类型错误与超限均已软化处理。"))
                .andReturn();

        JsonNode badArgsActions = objectMapper.readTree(badArgsRes.getResponse().getContentAsString())
                .get("data").get("executedActions");
        assertThat(badArgsActions.size()).isEqualTo(4);
        for (JsonNode act : badArgsActions) {
            assertThat(act.get("status").asText()).isEqualTo("REJECTED");
            assertThat(act.get("resultCode").asText()).isEqualTo("BAD_TOOL_ARGUMENTS");
        }
        AiPort.AiChatMessage badToolResponses = invocation.capturedChatTurnRequests.get(1).messages().getLast();
        assertThat(badToolResponses.toolResponses().get(2).responseJson()).contains("BAD_TOOL_ARGUMENTS");
        assertThat(badToolResponses.toolResponses().get(3).responseJson()).contains("BAD_TOOL_ARGUMENTS");
        assertThat(badToolResponses.toolResponses().get(4).responseJson()).contains("UNKNOWN_TOOL");
        assertThat(badToolResponses.toolResponses().get(9).responseJson()).contains("TOOL_CALL_LIMIT_EXCEEDED");
        assertThat(resilientAiPortAdapter.circuitBreakerMetrics().getNumberOfFailedCalls())
                .isEqualTo(beforeFailureCalls);
    }

    @Test
    void shouldNotDeadlockUnderFourConcurrentBulkheadFullCallsWithAgenticRag() throws Exception {
        String token = registerAndLogin("agent_bh", "agent_bh@example.com");
        long enrollmentId = enroll(token, 1L);

        long matId = uploadMaterial(
                token,
                enrollmentId,
                MaterialTag.LECTURE_NOTES,
                "并发舱壁测试讲义",
                "bulkhead.md",
                "# 最小生成树\nKruskal 算法按边权升序并查集选边，Prim 算法从单点扩展。\n"
        );
        assertThat(asyncJobWorker.pollAndProcessOnce("v1c2-bh-w")).isTrue();
        assertThat(materialRepositoryPort.findById(matId).orElseThrow().parsingStatus())
                .isEqualTo(ParsingStatus.COMPLETED);

        CountDownLatch fourInChatTurn = new CountDownLatch(4);
        CountDownLatch fourInEmbed = new CountDownLatch(4);
        invocation.chatTurnResponder.set(req -> {
            boolean isFirstRound = req.messages().stream().noneMatch(m -> m.role() == AiPort.AiChatRole.TOOL);
            if (isFirstRound) {
                fourInChatTurn.countDown();
                try {
                    // Prove all 4 occupy the bulkhead(4) concurrently before releasing on return.
                    assertThat(fourInChatTurn.await(5, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return new AiPort.AiChatTurnResult("", List.of(
                        new AiPort.AiToolCall(
                                "rag-call",
                                StudyWorkspaceTools.TOOL_SEARCH_NOTES,
                                "{\"query\":\"Kruskal Prim\",\"topK\":2}"
                        )
                ));
            }
            return new AiPort.AiChatTurnResult("并发检索成功，未发生舱壁自锁。", List.of());
        });

        invocation.embedBatchResponder.set(texts -> {
            fourInEmbed.countDown();
            try {
                fourInEmbed.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return texts.stream().map(V1c2StudyOrchestratorIntegrationTest::topicVector).toList();
        });

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<MvcResult>> tasks = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                String sid = "bh-s-" + i;
                tasks.add(() -> mockMvc.perform(post("/api/v1/enrollments/{id}/agent/chat", enrollmentId)
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"message\":\"讲解一下 Kruskal\",\"sessionId\":\"" + sid + "\"}"))
                        .andReturn());
            }
            List<Future<MvcResult>> futures = pool.invokeAll(tasks);
            for (Future<MvcResult> future : futures) {
                MvcResult res = future.get(15, TimeUnit.SECONDS);
                assertThat(res.getResponse().getStatus()).isEqualTo(200);
                JsonNode data = objectMapper.readTree(res.getResponse().getContentAsString()).get("data");
                assertThat(data.get("citations").size()).isGreaterThanOrEqualTo(1);
                assertThat(data.get("replyMarkdown").asText()).contains("未发生舱壁自锁");
            }
        }
    }

    @Test
    void shouldOrchestrateToolsAndAgenticRagLiveWithRealModelsWhenKeysConfigured() throws Exception {
        String chatKey = firstNonBlank(resolveConfig("AI_OPENAI_CHAT_API_KEY"), resolveConfig("AI_OPENAI_API_KEY"));
        String embeddingKey = firstNonBlank(resolveConfig("AI_OPENAI_EMBEDDING_API_KEY"), resolveConfig("AI_OPENAI_API_KEY"));
        Assumptions.assumeTrue(
                isRealApiKey(chatKey) && isRealApiKey(embeddingKey),
                "Skipping V1c2 live Study Orchestrator test: chat or embedding API key not configured"
        );

        invocation.enableLiveMode();
        try {
            String token = registerAndLogin("agent_live", "agent_live@example.com");
            long enrollmentId = enroll(token, 1L);

            // Seed 1 AWAITING_CONFIRM material directly in DB
            long studentId = jdbcTemplate.queryForObject(
                    "SELECT student_id FROM student_enrollments WHERE enrollment_id = ?",
                    Long.class,
                    enrollmentId
            );
            Long awaitingMatId = jdbcTemplate.queryForObject(
                    """
                    INSERT INTO materials (
                        enrollment_id, student_id, title, file_type, file_size_bytes, file_sha256, storage_uri,
                        user_initial_tag, ai_inferred_tag, ai_confidence, ai_infer_reason,
                        classification_status, parsing_status, version_no
                    )
                    VALUES (?, ?, '二叉树高频复习提纲', 'MD', 256, 'live-awaiting-sha256', 'materials/live/awaiting.md',
                            'OTHER', 'LECTURE_NOTES', 0.52, '含概念讲解与题型提示',
                            'AWAITING_CONFIRM', 'AWAITING_CONFIRM', 1)
                    RETURNING material_id
                    """,
                    Long.class,
                    enrollmentId,
                    studentId
            );
            assertThat(awaitingMatId).isNotNull();

            // Seed 1 COMPLETED material with real DeepSeek + SiliconFlow 1024-dim embedding
            long completedMatId = uploadMaterial(
                    token,
                    enrollmentId,
                    MaterialTag.LECTURE_NOTES,
                    "跳表原理实时讲义",
                    "live-skiplist.md",
                    """
                    # 数据结构课外拓展：Skip List 跳表
                    跳表是一种基于多层有序链表的概率平衡数据结构，通过抛硬币决定节点晋升层高。
                    Redis 的有序集合 ZSet 底层采用跳表配合哈希表，实现 O(log n) 范围查询与按分值排序。
                    """
            );
            assertThat(asyncJobWorker.pollAndProcessOnce("v1c2-live-worker")).isTrue();
            Material processed = materialRepositoryPort.findById(completedMatId).orElseThrow();
            assertThat(processed.parsingStatus()).isEqualTo(ParsingStatus.COMPLETED);

            // Ensure at least one PENDING concept candidate exists for live adopt test
            List<Long> pendingCandIds = jdbcTemplate.queryForList(
                    "SELECT candidate_id FROM concept_candidates WHERE enrollment_id = ? AND status = 'PENDING'",
                    Long.class,
                    enrollmentId
            );
            if (pendingCandIds.isEmpty()) {
                Long insertedCandId = jdbcTemplate.queryForObject(
                        """
                        INSERT INTO concept_candidates
                            (enrollment_id, student_id, source_material_id, suggested_title, suggested_description, status)
                        VALUES (?, ?, ?, 'Skip List 跳表', '多层有序链表概率平衡结构，用于 Redis ZSet', 'PENDING')
                        RETURNING candidate_id
                        """,
                        Long.class,
                        enrollmentId,
                        studentId,
                        completedMatId
                );
                pendingCandIds = List.of(insertedCandId);
            }
            long targetCandidateId = pendingCandIds.getFirst();

            // Turn 1: Ask agent to inspect pending items
            MvcResult turn1 = mockMvc.perform(post("/api/v1/enrollments/{id}/agent/chat", enrollmentId)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"message\":\"请帮我查询当前选课下有哪些待确认分类的资料，以及有哪些待处理的超纲候选概念（列出它们的 ID 和名称）。\",\"sessionId\":\"live-s1\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value("OK"))
                    .andReturn();
            JsonNode turn1Data = objectMapper.readTree(turn1.getResponse().getContentAsString()).get("data");
            assertThat(turn1Data.get("toolRoundsUsed").asInt()).isGreaterThanOrEqualTo(1);
            assertThat(turn1Data.get("replyMarkdown").asText()).isNotBlank();

            // Turn 2: Instruct agent to confirm classification, adopt candidate, and answer via personal notes RAG
            String commandMsg = String.format(
                    "请执行以下三件事：1) 把 materialId=%d 确认分类为 LECTURE_NOTES；"
                            + "2) 把 candidateId=%d 采纳为 INDEPENDENT_ROOT 独立根节点；"
                            + "3) 搜索我的个人笔记，结合笔记原文简要解释跳表为什么适合 Redis ZSet。",
                    awaitingMatId,
                    targetCandidateId
            );
            MvcResult turn2 = mockMvc.perform(post("/api/v1/enrollments/{id}/agent/chat", enrollmentId)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "message", commandMsg,
                                    "sessionId", "live-s1"
                            ))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value("OK"))
                    .andReturn();
            JsonNode turn2Data = objectMapper.readTree(turn2.getResponse().getContentAsString()).get("data");
            assertThat(turn2Data.get("toolRoundsUsed").asInt()).isGreaterThanOrEqualTo(1);
            assertThat(turn2Data.get("executedActions").size()).isGreaterThanOrEqualTo(2);
            assertThat(turn2Data.get("citations").size()).isGreaterThanOrEqualTo(1);

            Material confirmedAwaiting = materialRepositoryPort.findById(awaitingMatId).orElseThrow();
            assertThat(confirmedAwaiting.classificationStatus()).isEqualTo(ClassificationStatus.USER_CONFIRMED);
            assertThat(confirmedAwaiting.confirmedTag()).isEqualTo(MaterialTag.LECTURE_NOTES);

            String candStatus = jdbcTemplate.queryForObject(
                    "SELECT status FROM concept_candidates WHERE candidate_id = ?",
                    String.class,
                    targetCandidateId
            );
            assertThat(candStatus).isEqualTo(ConceptCandidateStatus.CONFIRMED.name());
        } finally {
            invocation.resetToStubMode();
        }
    }

    private String registerAndLogin(String username, String email) throws Exception {
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", username,
                                "email", email,
                                "password", "Password123!"
                        ))))
                .andExpect(status().isCreated());
        MvcResult loginRes = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", username,
                                "password", "Password123!"
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(loginRes.getResponse().getContentAsString())
                .get("data").get("accessToken").asText();
    }

    private long enroll(String token, long courseInstanceId) throws Exception {
        MvcResult enrollRes = mockMvc.perform(post("/api/v1/enrollments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"courseInstanceId\":" + courseInstanceId + "}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(enrollRes.getResponse().getContentAsString())
                .get("data").get("enrollmentId").asLong();
    }

    private long uploadMaterial(
            String token,
            long enrollmentId,
            MaterialTag initialTag,
            String title,
            String fileName,
            String content
    ) throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file",
                fileName,
                "text/markdown",
                content.getBytes(StandardCharsets.UTF_8)
        );
        MvcResult res = mockMvc.perform(multipart("/api/v1/enrollments/{id}/materials", enrollmentId)
                        .file(file)
                        .param("userInitialTag", initialTag.name())
                        .param("title", title)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isAccepted())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString())
                .get("data").get("materialId").asLong();
    }

    private static float[] topicVector(String text) {
        float[] vec = new float[1024];
        String lower = text == null ? "" : text.toLowerCase();
        if (lower.contains("skip") || lower.contains("跳表") || lower.contains("zset")) {
            vec[0] = 0.95f;
            vec[1] = 0.25f;
        } else if (lower.contains("kruskal") || lower.contains("prim") || lower.contains("生成树")) {
            vec[2] = 0.95f;
            vec[3] = 0.25f;
        } else {
            vec[4] = 0.90f;
            vec[5] = 0.20f;
        }
        return vec;
    }

    private static void registerIfPresent(DynamicPropertyRegistry registry, String springKey, String envKey) {
        String val = resolveConfig(envKey);
        if (val != null && !val.isBlank()) {
            registry.add(springKey, () -> val);
        }
    }

    private static String resolveConfig(String key) {
        String env = System.getenv(key);
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        return DOTENV.get(key);
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a.trim();
        }
        return b == null ? null : b.trim();
    }

    private static boolean isRealApiKey(String key) {
        return key != null && !key.isBlank() && !key.startsWith("sk-placeholder");
    }

    private static Map<String, String> loadLocalDotEnv() {
        Map<String, String> map = new HashMap<>();
        for (Path candidate : List.of(Path.of(".env"), Path.of("..", ".env"))) {
            if (!Files.isRegularFile(candidate)) {
                continue;
            }
            try {
                for (String rawLine : Files.readAllLines(candidate, StandardCharsets.UTF_8)) {
                    String line = rawLine.trim();
                    if (line.isEmpty() || line.startsWith("#")) {
                        continue;
                    }
                    int eq = line.indexOf('=');
                    if (eq <= 0) {
                        continue;
                    }
                    String k = line.substring(0, eq).trim();
                    String v = line.substring(eq + 1).trim();
                    if ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'"))) {
                        v = v.substring(1, v.length() - 1);
                    }
                    if (!k.isEmpty() && !v.isEmpty()) {
                        map.putIfAbsent(k, v);
                    }
                }
            } catch (IOException ignored) {
                // ignore unreadable .env
            }
        }
        return map;
    }
}
