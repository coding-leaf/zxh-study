package com.zxh.infrastructure;

import com.zxh.application.job.AsyncJobWorker;
import com.zxh.domain.material.ClassificationStatus;
import com.zxh.domain.material.Material;
import com.zxh.domain.material.MaterialTag;
import com.zxh.domain.material.ParsingStatus;
import com.zxh.domain.port.MaterialRepositoryPort;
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
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Testcontainers
@SpringBootTest(properties = {
        "zxh.async-jobs.scheduler.enabled=false"
})
@AutoConfigureMockMvc
class V1aMaterialLiveClassificationSmokeTest {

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

    @Autowired
    V1aMaterialLiveClassificationSmokeTest(
            MockMvc mockMvc,
            ObjectMapper objectMapper,
            JdbcTemplate jdbcTemplate,
            AsyncJobWorker asyncJobWorker,
            MaterialRepositoryPort materialRepositoryPort
    ) {
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
        this.jdbcTemplate = jdbcTemplate;
        this.asyncJobWorker = asyncJobWorker;
        this.materialRepositoryPort = materialRepositoryPort;
    }

    @BeforeEach
    void cleanDb() {
        jdbcTemplate.execute("TRUNCATE TABLE materials, student_enrollments, async_jobs, users RESTART IDENTITY CASCADE");
    }

    @Test
    void shouldClassifyRealMaterialEndToEndViaDeepSeekWhenKeyConfigured() throws Exception {
        String chatKey = firstNonBlank(resolveConfig("AI_OPENAI_CHAT_API_KEY"), resolveConfig("AI_OPENAI_API_KEY"));
        String embeddingKey = firstNonBlank(resolveConfig("AI_OPENAI_EMBEDDING_API_KEY"), resolveConfig("AI_OPENAI_API_KEY"));
        Assumptions.assumeTrue(
                isRealApiKey(chatKey) && isRealApiKey(embeddingKey),
                "Skipping V1a live DeepSeek + Embedding smoke test: chat or embedding API key not configured"
        );

        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"v1a_live_user","email":"v1a_live@example.com","password":"Password123!"}
                                """))
                .andExpect(status().isCreated());

        MvcResult loginRes = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"v1a_live_user","password":"Password123!"}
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

        String lectureContent = """
                # 数据结构课堂讲义：二叉搜索树与平衡二叉树
                ## 1. 二叉搜索树 (BST) 定义
                二叉搜索树是一棵空树，或者具有下列性质的二叉树：
                - 若左子树不空，则左子树上所有结点的值均小于它的根结点的值；
                - 若右子树不空，则右子树上所有结点的值均大于它的根结点的值；
                - 左、右子树也分别为二叉搜索树。
                ## 2. 查找与插入复杂度原理
                在平衡状态下树高为 O(log n)，因此查找、插入与删除的时间复杂度均为 O(log n)；
                若输入序列单调有序，BST 会退化为单链表，最坏时间复杂度退化为 O(n)。
                ## 3. AVL 树旋转平衡原理
                为了避免退化，AVL 树要求每个结点的平衡因子绝对值不超过 1，通过 LL、RR、LR、RL 四种旋转恢复平衡。
                """;
        MockMultipartFile file = new MockMultipartFile(
                "file",
                "bst-avl-lecture.md",
                "text/markdown",
                lectureContent.getBytes(StandardCharsets.UTF_8)
        );

        MvcResult uploadRes = mockMvc.perform(multipart("/api/v1/enrollments/{id}/materials", enrollmentId)
                        .file(file)
                        .param("userInitialTag", MaterialTag.LECTURE_NOTES.name())
                        .param("title", "二叉搜索树与AVL课堂讲义")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isAccepted())
                .andReturn();
        long materialId = objectMapper.readTree(uploadRes.getResponse().getContentAsString())
                .get("data").get("materialId").asLong();

        assertThat(asyncJobWorker.pollAndProcessOnce("v1a-live-worker")).isTrue();

        Material processed = materialRepositoryPort.findById(materialId).orElseThrow();
        assertThat(processed.aiInferredTag()).isEqualTo(MaterialTag.LECTURE_NOTES);
        assertThat(processed.aiConfidence()).isGreaterThanOrEqualTo(new BigDecimal("0.60"));
        assertThat(processed.aiInferReason()).isNotBlank();
        assertThat(processed.classificationStatus()).isEqualTo(ClassificationStatus.AUTO_PASSED);
        assertThat(processed.confirmedTag()).isEqualTo(MaterialTag.LECTURE_NOTES);
        assertThat(processed.parsingStatus()).isEqualTo(ParsingStatus.COMPLETED);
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
