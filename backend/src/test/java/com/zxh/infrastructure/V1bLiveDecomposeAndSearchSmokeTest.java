package com.zxh.infrastructure;

import com.zxh.application.job.AsyncJobWorker;
import com.zxh.application.material.MaterialIngestionGraph;
import com.zxh.domain.material.ClassificationStatus;
import com.zxh.domain.material.Material;
import com.zxh.domain.material.MaterialChunk;
import com.zxh.domain.material.MaterialTag;
import com.zxh.domain.material.ParsingStatus;
import com.zxh.domain.port.MaterialChunkRepositoryPort;
import com.zxh.domain.port.MaterialRepositoryPort;
import com.zxh.domain.port.StoragePort;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Testcontainers
@SpringBootTest(properties = {
        "zxh.async-jobs.scheduler.enabled=false"
})
@AutoConfigureMockMvc
class V1bLiveDecomposeAndSearchSmokeTest {

    private static final Map<String, String> DOTENV = loadLocalDotEnv();

    @TempDir
    static Path liveStorageTempDir;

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
        registry.add("zxh.storage.local-root-dir", () -> liveStorageTempDir.toAbsolutePath().toString());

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

    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbcTemplate;
    private final AsyncJobWorker asyncJobWorker;
    private final MaterialRepositoryPort materialRepositoryPort;
    private final MaterialChunkRepositoryPort materialChunkRepositoryPort;
    private final StoragePort storagePort;

    @Autowired
    V1bLiveDecomposeAndSearchSmokeTest(
            MockMvc mockMvc,
            ObjectMapper objectMapper,
            JdbcTemplate jdbcTemplate,
            AsyncJobWorker asyncJobWorker,
            MaterialRepositoryPort materialRepositoryPort,
            MaterialChunkRepositoryPort materialChunkRepositoryPort,
            StoragePort storagePort
    ) {
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
        this.jdbcTemplate = jdbcTemplate;
        this.asyncJobWorker = asyncJobWorker;
        this.materialRepositoryPort = materialRepositoryPort;
        this.materialChunkRepositoryPort = materialChunkRepositoryPort;
        this.storagePort = storagePort;
    }

    @BeforeEach
    void cleanDb() {
        jdbcTemplate.execute("TRUNCATE TABLE materials, student_enrollments, async_jobs, users RESTART IDENTITY CASCADE");
    }

    @Test
    void shouldClassifyDecomposeEmbed1024AndHybridSearchLiveEndToEndWhenKeysConfigured() throws Exception {
        String chatKey = firstNonBlank(resolveConfig("AI_OPENAI_CHAT_API_KEY"), resolveConfig("AI_OPENAI_API_KEY"));
        String embeddingKey = firstNonBlank(resolveConfig("AI_OPENAI_EMBEDDING_API_KEY"), resolveConfig("AI_OPENAI_API_KEY"));
        Assumptions.assumeTrue(
                isRealApiKey(chatKey) && isRealApiKey(embeddingKey),
                "Skipping V1b live DeepSeek + SiliconFlow BGE-M3 smoke test: chat or embedding API key not configured"
        );

        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"v1b_live_user","email":"v1b_live@example.com","password":"Password123!"}
                                """))
                .andExpect(status().isCreated());

        MvcResult loginRes = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"v1b_live_user","password":"Password123!"}
                                """))
                .andExpect(status().isOk())
                .andReturn();
        String token = objectMapper.readTree(loginRes.getResponse().getContentAsString())
                .get("data").get("accessToken").asText();

        MvcResult enrollRes = mockMvc.perform(post("/api/v1/enrollments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"courseInstanceId\":1}"))
                .andExpect(status().isOk())
                .andReturn();
        long enrollmentId = objectMapper.readTree(enrollRes.getResponse().getContentAsString())
                .get("data").get("enrollmentId").asLong();

        String csNotes = """
                # 数据结构课堂核心讲义

                ## 1. 平衡二叉树（AVL 树）旋转恢复机制
                为了避免二叉搜索树在有序输入下退化为单链表，AVL 树严格要求任意节点的平衡因子（左子树高度减去右子树高度）绝对值不超过 1。
                当插入或删除破坏平衡时，通过四种经典旋转恢复高度平衡：
                - LL 型失衡执行右单旋；
                - RR 型失衡执行左单旋；
                - LR 型失衡先对左子树左旋再对根节点右旋；
                - RL 型失衡先对右子树右旋再对根节点左旋。

                ## 2. 哈希表散列冲突解决与扩容策略
                当不同关键字映射到相同桶位时会发生哈希冲突，工程上常见解法包括链地址法（拉链法）与开放寻址法（线性探测、二次探测）。
                当负载因子（元素数 / 桶数组长度）超过阈值 0.75 时，应触发两倍扩容并重新散列，以维持 O(1) 平均查询时间复杂度。

                ## 3. 课外拓展：Skip List 跳表
                跳表是一种基于多层有序链表的概率型数据结构，通过抛硬币决定节点层高，在 Redis ZSet 中广泛用于替代红黑树实现 O(log n) 区间查询。
                """;
        MockMultipartFile file = new MockMultipartFile(
                "file",
                "cs-live-notes.md",
                "text/markdown",
                csNotes.getBytes(StandardCharsets.UTF_8)
        );

        MvcResult uploadRes = mockMvc.perform(multipart("/api/v1/enrollments/{id}/materials", enrollmentId)
                        .file(file)
                        .param("userInitialTag", MaterialTag.LECTURE_NOTES.name())
                        .param("title", "AVL树与哈希表课堂讲义")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isAccepted())
                .andReturn();
        long materialId = objectMapper.readTree(uploadRes.getResponse().getContentAsString())
                .get("data").get("materialId").asLong();

        assertThat(asyncJobWorker.pollAndProcessOnce("v1b-live-worker")).isTrue();

        Material processed = materialRepositoryPort.findById(materialId).orElseThrow();
        assertThat(processed.classificationStatus()).isEqualTo(ClassificationStatus.AUTO_PASSED);
        assertThat(processed.confirmedTag()).isEqualTo(MaterialTag.LECTURE_NOTES);
        assertThat(processed.parsingStatus()).isEqualTo(ParsingStatus.COMPLETED);
        assertThat(storagePort.exists(processed.storageUri() + MaterialIngestionGraph.PARSED_SIDECAR_SUFFIX)).isFalse();

        // 1. Verify GET /items returns decomposed sections with B0 mounts
        MvcResult itemsRes = mockMvc.perform(get("/api/v1/materials/{id}/items", materialId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andReturn();
        JsonNode items = objectMapper.readTree(itemsRes.getResponse().getContentAsString()).get("data");
        assertThat(items.size()).isGreaterThanOrEqualTo(1);

        // 2. Verify real 1024-dim chunks persisted in PG16 with active model version and clean chunk_text
        List<MaterialChunk> chunks = materialChunkRepositoryPort.findByMaterialId(materialId);
        assertThat(chunks).isNotEmpty();
        for (MaterialChunk chunk : chunks) {
            assertThat(chunk.embedding()).hasSize(1024);
            assertThat(chunk.embeddingModelVersion()).isNotBlank().isNotEqualTo("unknown");
            assertThat(chunk.chunkText()).doesNotStartWith("[资料:");
        }

        // 3. Real Chinese natural-language hybrid RAG search hits the AVL rotation section!
        MvcResult searchRes = mockMvc.perform(post("/api/v1/enrollments/{id}/materials/search", enrollmentId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"AVL树失衡时如何通过旋转恢复平衡？\",\"topK\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andReturn();
        JsonNode hits = objectMapper.readTree(searchRes.getResponse().getContentAsString()).get("data").get("hits");
        assertThat(hits.size()).isGreaterThanOrEqualTo(1);
        JsonNode topHit = hits.get(0);
        assertThat(topHit.get("materialId").asLong()).isEqualTo(materialId);
        assertThat(topHit.get("rrfScore").asDouble()).isGreaterThan(0.0);
        assertThat(topHit.get("chunkText").asText()).contains("AVL");
    }

    private static String firstNonBlank(String primary, String fallback) {
        if (primary != null && !primary.isBlank()) {
            return primary;
        }
        return fallback;
    }

    private static void registerIfPresent(DynamicPropertyRegistry registry, String springProperty, String envKey) {
        String value = resolveConfig(envKey);
        if (value != null && !value.isBlank()) {
            registry.add(springProperty, () -> value);
        }
    }

    private static String resolveConfig(String key) {
        String fromEnv = System.getenv(key);
        if (fromEnv != null && !fromEnv.isBlank()) {
            return fromEnv.trim();
        }
        String fromDotEnv = DOTENV.get(key);
        return (fromDotEnv != null && !fromDotEnv.isBlank()) ? fromDotEnv.trim() : null;
    }

    private static boolean isRealApiKey(String key) {
        return key != null
                && !key.isBlank()
                && !key.startsWith("sk-placeholder")
                && !key.equalsIgnoreCase("changeme");
    }

    private static Map<String, String> loadLocalDotEnv() {
        Map<String, String> values = new HashMap<>();
        List<Path> candidates = List.of(Path.of("../.env"), Path.of(".env"));
        for (Path candidate : candidates) {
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
                    values.putIfAbsent(k, v);
                }
                break;
            } catch (IOException ignored) {
                // Fall back to process environment variables
            }
        }
        return Map.copyOf(values);
    }
}
