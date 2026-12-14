package com.zxh.infrastructure;

import com.zxh.domain.port.AiPort;
import com.zxh.infrastructure.ai.ResilientAiPortAdapter;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@SpringBootTest(properties = {
        "zxh.async-jobs.scheduler.enabled=false"
})
class M04AiLiveSmokeTest {

    private static final Map<String, String> DOTENV = loadLocalDotEnv();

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

        registerIfPresent(registry, "spring.ai.model.chat", "AI_CHAT_PROVIDER");
        registerIfPresent(registry, "spring.ai.model.embedding", "AI_EMBEDDING_PROVIDER");
        registerIfPresent(registry, "spring.ai.dashscope.enabled", "AI_DASHSCOPE_ENABLED");
        registerIfPresent(registry, "spring.ai.openai.chat.base-url", "AI_OPENAI_CHAT_BASE_URL");
        registerIfPresent(registry, "spring.ai.openai.chat.api-key", "AI_OPENAI_CHAT_API_KEY");
        registerIfPresent(registry, "spring.ai.openai.chat.options.model", "AI_OPENAI_CHAT_MODEL");
        registerIfPresent(registry, "spring.ai.openai.embedding.base-url", "AI_OPENAI_EMBEDDING_BASE_URL");
        registerIfPresent(registry, "spring.ai.openai.embedding.api-key", "AI_OPENAI_EMBEDDING_API_KEY");
        registerIfPresent(registry, "spring.ai.openai.embedding.options.model", "AI_OPENAI_EMBEDDING_MODEL");
    }

    public record LivePingReply(String status, int answer) {
    }

    private final AiPort aiPort;
    private final Environment environment;

    @Autowired
    M04AiLiveSmokeTest(AiPort aiPort, Environment environment) {
        this.aiPort = aiPort;
        this.environment = environment;
    }

    @Test
    void shouldWireUnifiedResilientAiPortWithSafeTimeoutAndNoRetries() {
        assertThat(aiPort).isInstanceOf(ResilientAiPortAdapter.class);
        assertThat(environment.getProperty("spring.ai.openai.timeout")).isEqualTo("25s");
        assertThat(environment.getProperty("spring.ai.openai.max-retries")).isEqualTo("0");
        assertThat(environment.getProperty("spring.ai.dashscope.enabled")).isEqualTo("false");
    }

    @Test
    void shouldExecuteRealChatForObjectAgainstDeepSeekWhenKeyConfigured() {
        String chatKey = resolveConfig("AI_OPENAI_CHAT_API_KEY");
        Assumptions.assumeTrue(isRealApiKey(chatKey), "Skipping live chat smoke test: no real chat API key configured");

        LivePingReply reply = aiPort.chatForObject(
                "You are a deterministic JSON assistant. Respond strictly with valid JSON matching the requested schema.",
                "Return status='ok' and answer=42.",
                LivePingReply.class
        );

        assertThat(reply).isNotNull();
        assertThat(reply.status()).isNotBlank();
        assertThat(reply.answer()).isEqualTo(42);
    }

    @Test
    void shouldExecuteRealEmbedBatch1024DimensionsAgainstSiliconFlowWhenKeyConfigured() {
        String embeddingKey = resolveConfig("AI_OPENAI_EMBEDDING_API_KEY");
        Assumptions.assumeTrue(isRealApiKey(embeddingKey), "Skipping live embedding smoke test: no real embedding API key configured");

        List<float[]> vectors = aiPort.embedBatch(List.of(
                "Spring AI 2.1 structured output and embeddings",
                "PostgreSQL pgvector HNSW 1024 dimension semantic search"
        ));

        assertThat(vectors).hasSize(2);
        for (float[] vector : vectors) {
            assertThat(vector).isNotNull().hasSize(1024);
            assertThat(isNonZero(vector)).isTrue();
        }
    }

    private static boolean isNonZero(float[] vector) {
        double sumAbs = 0.0;
        for (float v : vector) {
            sumAbs += Math.abs(v);
        }
        return sumAbs > 0.0;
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
                // Ignore unreadable local .env and fall back to process environment variables
            }
        }
        return Map.copyOf(values);
    }
}
