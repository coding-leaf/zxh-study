package com.zxh.infrastructure;

import com.zxh.application.job.AsyncJobWorker;
import com.zxh.application.material.MaterialIngestionGraph;
import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.common.NodeType;
import com.zxh.domain.job.AsyncJob;
import com.zxh.domain.job.JobStatus;
import com.zxh.domain.material.ClassificationStatus;
import com.zxh.domain.material.Material;
import com.zxh.domain.material.MaterialChunk;
import com.zxh.domain.material.MaterialFileType;
import com.zxh.domain.material.MaterialItem;
import com.zxh.domain.material.MaterialItemType;
import com.zxh.domain.material.MaterialTag;
import com.zxh.domain.material.ParsedDocument;
import com.zxh.domain.material.ParsingStatus;
import com.zxh.domain.port.AiPort;
import com.zxh.domain.port.AsyncJobRepositoryPort;
import com.zxh.domain.port.ConceptCandidateRepositoryPort;
import com.zxh.domain.port.MaterialChunkRepositoryPort;
import com.zxh.domain.port.MaterialItemRepositoryPort;
import com.zxh.domain.port.MaterialRepositoryPort;
import com.zxh.domain.port.ParserPort;
import com.zxh.domain.port.StoragePort;
import com.zxh.infrastructure.parser.ApacheDocumentParserAdapter;
import com.zxh.infrastructure.persistence.typehandler.PgVectorTypeHandler;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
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
class V1bDecomposeAndHybridRagIntegrationTest {

    private static final String STUB_EMBEDDING_MODEL = "stub-bge-m3-v1b-custom";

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
    }

    static final class CountingRealParserPort implements ParserPort {
        private final ApacheDocumentParserAdapter delegate;
        final AtomicInteger callCount = new AtomicInteger();
        final AtomicReference<Runnable> afterExtractHook = new AtomicReference<>();

        CountingRealParserPort(ApacheDocumentParserAdapter delegate) {
            this.delegate = delegate;
        }

        @Override
        public ParsedDocument extract(MaterialFileType fileType, InputStream content) {
            callCount.incrementAndGet();
            ParsedDocument result = delegate.extract(fileType, content);
            Runnable hook = afterExtractHook.getAndSet(null);
            if (hook != null) {
                hook.run();
            }
            return result;
        }

        void reset() {
            callCount.set(0);
            afterExtractHook.set(null);
        }
    }

    static final class ControllableV1bAiPort implements AiPort {
        final AtomicInteger classifyCallCount = new AtomicInteger();
        final AtomicInteger decomposeCallCount = new AtomicInteger();
        final AtomicInteger embedBatchCallCount = new AtomicInteger();
        final List<String> capturedEmbedInputs = new CopyOnWriteArrayList<>();

        final AtomicReference<BiFunction<String, String, MaterialIngestionGraph.ClassificationAiReply>> classifyResponder =
                new AtomicReference<>(defaultClassifyResponder());
        final AtomicReference<BiFunction<String, String, MaterialIngestionGraph.DecomposeAiReply>> decomposeResponder =
                new AtomicReference<>(defaultDecomposeResponder());
        final AtomicReference<Function<List<String>, List<float[]>>> embedBatchResponder =
                new AtomicReference<>(defaultEmbedBatchResponder());

        @Override
        @SuppressWarnings("unchecked")
        public <T> T chatForObject(String systemPrompt, String userPrompt, Class<T> responseType) {
            if (responseType == MaterialIngestionGraph.DecomposeAiReply.class) {
                decomposeCallCount.incrementAndGet();
                return (T) decomposeResponder.get().apply(systemPrompt, userPrompt);
            }
            if (responseType == MaterialIngestionGraph.ClassificationAiReply.class) {
                classifyCallCount.incrementAndGet();
                return (T) classifyResponder.get().apply(systemPrompt, userPrompt);
            }
            throw new UnsupportedOperationException("Unexpected responseType: " + responseType);
        }

        @Override
        public List<float[]> embedBatch(List<String> texts) {
            embedBatchCallCount.incrementAndGet();
            capturedEmbedInputs.addAll(texts);
            return embedBatchResponder.get().apply(texts);
        }

        @Override
        public String embeddingModelVersion() {
            return STUB_EMBEDDING_MODEL;
        }

        void reset() {
            classifyCallCount.set(0);
            decomposeCallCount.set(0);
            embedBatchCallCount.set(0);
            capturedEmbedInputs.clear();
            classifyResponder.set(defaultClassifyResponder());
            decomposeResponder.set(defaultDecomposeResponder());
            embedBatchResponder.set(defaultEmbedBatchResponder());
        }

        private static BiFunction<String, String, MaterialIngestionGraph.ClassificationAiReply> defaultClassifyResponder() {
            return (sys, user) -> new MaterialIngestionGraph.ClassificationAiReply(
                    MaterialTag.LECTURE_NOTES.name(),
                    new BigDecimal("0.94"),
                    "系统化计算机科学课程讲义"
            );
        }

        private static BiFunction<String, String, MaterialIngestionGraph.DecomposeAiReply> defaultDecomposeResponder() {
            return (sys, user) -> new MaterialIngestionGraph.DecomposeAiReply(
                    List.of(new MaterialIngestionGraph.DecomposeItemPlan(
                            MaterialItemType.CONTENT_SECTION.name(),
                            0,
                            0,
                            false,
                            List.of(2L),
                            List.of()
                    ))
            );
        }

        private static Function<List<String>, List<float[]>> defaultEmbedBatchResponder() {
            return texts -> texts.stream().map(text -> basisVector(Math.floorMod(text.hashCode(), 1024))).toList();
        }
    }

    @TestConfiguration
    static class V1bTestAdaptersConfig {

        @Bean
        @Primary
        CountingRealParserPort countingRealParserPort(ApacheDocumentParserAdapter realAdapter) {
            return new CountingRealParserPort(realAdapter);
        }

        @Bean
        @Primary
        ControllableV1bAiPort controllableV1bAiPort() {
            return new ControllableV1bAiPort();
        }
    }

    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    private final AsyncJobWorker asyncJobWorker;
    private final AsyncJobRepositoryPort asyncJobRepositoryPort;
    private final MaterialRepositoryPort materialRepositoryPort;
    private final MaterialItemRepositoryPort materialItemRepositoryPort;
    private final MaterialChunkRepositoryPort materialChunkRepositoryPort;
    private final ConceptCandidateRepositoryPort conceptCandidateRepositoryPort;
    private final StoragePort storagePort;
    private final CountingRealParserPort parserPort;
    private final ControllableV1bAiPort aiPort;
    private final MaterialIngestionGraph materialIngestionGraph;

    @Autowired
    V1bDecomposeAndHybridRagIntegrationTest(
            MockMvc mockMvc,
            ObjectMapper objectMapper,
            JdbcTemplate jdbcTemplate,
            StringRedisTemplate redisTemplate,
            AsyncJobWorker asyncJobWorker,
            AsyncJobRepositoryPort asyncJobRepositoryPort,
            MaterialRepositoryPort materialRepositoryPort,
            MaterialItemRepositoryPort materialItemRepositoryPort,
            MaterialChunkRepositoryPort materialChunkRepositoryPort,
            ConceptCandidateRepositoryPort conceptCandidateRepositoryPort,
            StoragePort storagePort,
            CountingRealParserPort parserPort,
            ControllableV1bAiPort aiPort,
            MaterialIngestionGraph materialIngestionGraph
    ) {
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
        this.asyncJobWorker = asyncJobWorker;
        this.asyncJobRepositoryPort = asyncJobRepositoryPort;
        this.materialRepositoryPort = materialRepositoryPort;
        this.materialItemRepositoryPort = materialItemRepositoryPort;
        this.materialChunkRepositoryPort = materialChunkRepositoryPort;
        this.conceptCandidateRepositoryPort = conceptCandidateRepositoryPort;
        this.storagePort = storagePort;
        this.parserPort = parserPort;
        this.aiPort = aiPort;
        this.materialIngestionGraph = materialIngestionGraph;
    }

    @BeforeEach
    void resetWorkspace() {
        jdbcTemplate.execute("TRUNCATE TABLE materials, student_enrollments, async_jobs, users RESTART IDENTITY CASCADE");
        Set<String> keys = redisTemplate.keys("zxh:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
        parserPort.reset();
        aiPort.reset();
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
    void shouldRoundTrip1024DimVectorViaPgVectorTypeHandlerAndRejectInvalidVectors() throws Exception {
        // 1. Strict write-side and parse-side validation
        assertThatThrownBy(() -> PgVectorTypeHandler.toVectorLiteral(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("null");
        assertThatThrownBy(() -> PgVectorTypeHandler.toVectorLiteral(new float[512]))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("1024");
        assertThatThrownBy(() -> PgVectorTypeHandler.toVectorLiteral(new float[1025]))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("1024");

        float[] withNaN = new float[1024];
        withNaN[7] = Float.NaN;
        assertThatThrownBy(() -> PgVectorTypeHandler.toVectorLiteral(withNaN))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("non-finite");

        float[] withInf = new float[1024];
        withInf[99] = Float.POSITIVE_INFINITY;
        assertThatThrownBy(() -> PgVectorTypeHandler.toVectorLiteral(withInf))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("non-finite");

        PgVectorTypeHandler handler = new PgVectorTypeHandler();
        assertThatThrownBy(() -> handler.setParameter(null, 1, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("null");

        assertThatThrownBy(() -> PgVectorTypeHandler.parseVector("[0.1,0.2]"))
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("1024");
        assertThatThrownBy(() -> PgVectorTypeHandler.parseVector("not-a-vector"))
                .isInstanceOf(SQLException.class);

        // 2. Verify V5 HNSW & GIN indexes exist in real PG16
        List<String> chunkIndexes = jdbcTemplate.queryForList(
                "SELECT indexname FROM pg_indexes WHERE tablename = 'material_chunks'",
                String.class
        );
        assertThat(chunkIndexes).contains(
                "ix_material_chunks_embedding_hnsw",
                "ix_material_chunks_tsv_gin",
                "ix_material_chunks_text_trgm_gin"
        );

        // 3. Real PG16 round-trip of 1024-dim vector through MyBatis PgVectorTypeHandler
        String token = registerAndLogin("vec_user", "vec@example.com");
        long enrollmentId = enroll(token, 1L);
        MockMultipartFile md = new MockMultipartFile(
                "file",
                "vec-roundtrip.md",
                "text/markdown",
                "# 向量读写测试\n验证 1024 维 pgvector 原生 MyBatis TypeHandler 读写精度与类型转换。".getBytes(StandardCharsets.UTF_8)
        );
        UploadedMaterial uploaded = uploadMaterial(token, enrollmentId, md, MaterialTag.LECTURE_NOTES, "向量测试");
        Material mat = materialRepositoryPort.findById(uploaded.materialId()).orElseThrow();

        MaterialItem item = new MaterialItem(
                0L, mat.materialId(), enrollmentId, mat.studentId(), 1,
                MaterialItemType.CONTENT_SECTION, "section:1", "pgvector 1024维精度校验原文", false, null, null
        );
        List<MaterialItemRepositoryPort.MaterialItemWithRefs> savedItems = materialItemRepositoryPort.replaceAllByMaterialId(
                mat.materialId(),
                List.of(new MaterialItemRepositoryPort.MaterialItemWithRefs(item, List.of()))
        );
        long itemId = savedItems.getFirst().item().itemId();

        float[] expectedVector = new float[1024];
        for (int i = 0; i < 1024; i++) {
            expectedVector[i] = (i % 2 == 0 ? 1.0f : -1.0f) * ((i % 17) / 100.0f);
        }
        expectedVector[0] = 0.0f;
        expectedVector[1023] = 0.98765f;

        MaterialChunk toInsert = new MaterialChunk(
                0L, mat.materialId(), itemId, enrollmentId, mat.studentId(), 0,
                "pgvector 1024维精度校验原文", "pgvector 1024维精度校验原文".length(),
                expectedVector, "bge-m3-roundtrip-check", null
        );
        materialChunkRepositoryPort.insertBatch(List.of(toInsert));

        List<MaterialChunk> loaded = materialChunkRepositoryPort.findByMaterialId(mat.materialId());
        assertThat(loaded).hasSize(1);
        MaterialChunk chunk = loaded.getFirst();
        assertThat(chunk.embeddingModelVersion()).isEqualTo("bge-m3-roundtrip-check");
        assertThat(chunk.embedding()).hasSize(1024);
        for (int i = 0; i < 1024; i++) {
            assertThat(chunk.embedding()[i]).isCloseTo(expectedVector[i], within(1e-5f));
        }
    }

    @Test
    void shouldEnforceV5DatabaseCheckConstraintsOnMaterialItemsAndConceptCandidates() throws Exception {
        String token = registerAndLogin("ck_user", "ck@example.com");
        long enrollmentId = enroll(token, 1L);
        MockMultipartFile md = new MockMultipartFile(
                "file",
                "check-constraint.md",
                "text/markdown",
                "# 约束验证\n验证 V5 迁移中的 CHECK 约束在真实 PostgreSQL 16 中严格生效。".getBytes(StandardCharsets.UTF_8)
        );
        UploadedMaterial uploaded = uploadMaterial(token, enrollmentId, md, MaterialTag.LECTURE_NOTES, "约束测试");
        Material mat = materialRepositoryPort.findById(uploaded.materialId()).orElseThrow();

        // 1. CONTENT_SECTION cannot have has_identifiable_attempt = TRUE
        assertThatThrownBy(() -> jdbcTemplate.update(
                """
                INSERT INTO material_items
                    (material_id, enrollment_id, student_id, item_seq, item_type, source_locator, raw_content, has_identifiable_attempt)
                VALUES (?, ?, ?, 1, 'CONTENT_SECTION', 'section:1', 'invalid content with attempt', TRUE)
                """,
                mat.materialId(), enrollmentId, mat.studentId()
        ))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_material_items_attempt_only_for_exercise");

        // EXERCISE_ITEM with has_identifiable_attempt = TRUE is allowed
        jdbcTemplate.update(
                """
                INSERT INTO material_items
                    (material_id, enrollment_id, student_id, item_seq, item_type, source_locator, raw_content, has_identifiable_attempt)
                VALUES (?, ?, ?, 1, 'EXERCISE_ITEM', 'section:1', 'valid exercise with attempt', TRUE)
                """,
                mat.materialId(), enrollmentId, mat.studentId()
        );

        // 2. concept_candidates CONFIRMED requires non-null resolved_ext_node_id
        assertThatThrownBy(() -> jdbcTemplate.update(
                """
                INSERT INTO concept_candidates
                    (enrollment_id, student_id, source_material_id, suggested_title, suggested_description, status, resolved_ext_node_id)
                VALUES (?, ?, ?, 'Skip List', '超纲概念', 'CONFIRMED', NULL)
                """,
                enrollmentId, mat.studentId(), mat.materialId()
        ))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_concept_candidates_confirmed_resolved");

        // CONFIRMED with non-null resolved_ext_node_id pointing to a real personal_extension_nodes row succeeds (satisfies V6 FK)
        Long extNodeId = jdbcTemplate.queryForObject(
                """
                INSERT INTO personal_extension_nodes
                    (enrollment_id, student_id, title, description, mount_type, anchor_course_node_id)
                VALUES (?, ?, 'Skip List', '超纲概念', 'INDEPENDENT_ROOT', NULL)
                RETURNING ext_node_id
                """,
                Long.class,
                enrollmentId, mat.studentId()
        );
        assertThat(extNodeId).isNotNull();
        jdbcTemplate.update(
                """
                INSERT INTO concept_candidates
                    (enrollment_id, student_id, source_material_id, suggested_title, suggested_description, status, resolved_ext_node_id)
                VALUES (?, ?, ?, 'Skip List', '超纲概念', 'CONFIRMED', ?)
                """,
                enrollmentId, mat.studentId(), mat.materialId(), extNodeId
        );
    }

    @Test
    void shouldRunFullEndToEndMarkdownAndPdfIngestionWithLosslessItemsHallucinationFilterCrossWindowDedupAndCleanChunks()
            throws Exception {
        String tokenA = registerAndLogin("e2e_alice", "e2e_alice@example.com");
        String tokenB = registerAndLogin("e2e_bob", "e2e_bob@example.com");
        long enrollmentA = enroll(tokenA, 1L);

        // Build multi-window Markdown (> 6500 chars across distinct sections) to exercise cross-window dedup & lossless fallback
        StringBuilder longMd = new StringBuilder();
        for (int s = 1; s <= 7; s++) {
            longMd.append("# 第").append(s).append("节 专题MARKER_SEC_").append(s).append("\n");
            longMd.append("本节核心讲解数据结构专题 MARKER_SEC_").append(s).append("：");
            longMd.append("数组随机访问与链表指针操作对比分析，结合 Skip List 跳表与 Bloom Filter 布隆过滤器工程实践。".repeat(22));
            longMd.append("\n\n");
        }
        String fullMdText = longMd.toString();
        assertThat(fullMdText.length()).isGreaterThan(7000);

        AtomicInteger windowCallIdx = new AtomicInteger();
        aiPort.decomposeResponder.set((sys, user) -> {
            int call = windowCallIdx.incrementAndGet();
            if (call == 1) {
                // Intentionally leave section 1 uncovered (gap fallback must recover it losslessly!)
                // Intentionally return hasIdentifiableAttempt=true on CONTENT_SECTION (must be forced false!)
                // Intentionally inject hallucinated node IDs (999999L, -5L) alongside valid B0 node 2L
                return new MaterialIngestionGraph.DecomposeAiReply(
                        List.of(new MaterialIngestionGraph.DecomposeItemPlan(
                                MaterialItemType.CONTENT_SECTION.name(),
                                0,
                                0,
                                true,
                                List.of(2L, 999999L, -5L),
                                List.of(
                                        new MaterialIngestionGraph.ConceptCandidatePlan(
                                                "  Skip   List 跳表 ",
                                                "多层有序链表概率平衡结构"
                                        ),
                                        new MaterialIngestionGraph.ConceptCandidatePlan(
                                                "Bloom Filter 布隆过滤器",
                                                "基于多哈希函数与位数组的空间高效成员判定结构"
                                        )
                                )
                        ))
                );
            }
            // Window 2+: return EXERCISE_ITEM with hasIdentifiableAttempt=true + duplicate Skip List (case/spacing variant) + blank title
            return new MaterialIngestionGraph.DecomposeAiReply(
                    List.of(new MaterialIngestionGraph.DecomposeItemPlan(
                            MaterialItemType.EXERCISE_ITEM.name(),
                            0,
                            0,
                            true,
                            List.of(5L, 888888L),
                            List.of(
                                    new MaterialIngestionGraph.ConceptCandidatePlan(
                                            "skip list 跳表",
                                            "重复出现的超纲概念应当被跨窗去重"
                                    ),
                                    new MaterialIngestionGraph.ConceptCandidatePlan(
                                            "   ",
                                            "空白标题应当被丢弃"
                                    )
                            )
                    ))
            );
        });

        MockMultipartFile mdFile = new MockMultipartFile(
                "file",
                "multi-window-notes.md",
                MediaType.TEXT_MARKDOWN_VALUE,
                fullMdText.getBytes(StandardCharsets.UTF_8)
        );
        UploadedMaterial uploadedMd = uploadMaterial(tokenA, enrollmentA, mdFile, MaterialTag.LECTURE_NOTES, "数据结构长讲义");

        assertThat(asyncJobWorker.pollAndProcessOnce("v1b-e2e-worker")).isTrue();
        assertThat(aiPort.classifyCallCount.get()).isEqualTo(1);
        assertThat(aiPort.decomposeCallCount.get()).isGreaterThanOrEqualTo(2);
        assertThat(aiPort.embedBatchCallCount.get()).isGreaterThanOrEqualTo(1);

        Material completedMd = materialRepositoryPort.findById(uploadedMd.materialId()).orElseThrow();
        assertThat(completedMd.parsingStatus()).isEqualTo(ParsingStatus.COMPLETED);
        assertThat(completedMd.classificationStatus()).isEqualTo(ClassificationStatus.AUTO_PASSED);
        // .parsed.json sidecar MUST be cleaned after COMPLETED commit
        assertThat(storagePort.exists(completedMd.storageUri() + MaterialIngestionGraph.PARSED_SIDECAR_SUFFIX)).isFalse();

        // Verify GET /api/v1/materials/{materialId}/items
        MvcResult itemsResult = mockMvc.perform(get("/api/v1/materials/{id}/items", uploadedMd.materialId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andReturn();
        JsonNode itemsJson = objectMapper.readTree(itemsResult.getResponse().getContentAsString()).get("data");
        assertThat(itemsJson.size()).isGreaterThanOrEqualTo(3);

        StringBuilder joinedRawContent = new StringBuilder();
        boolean sawExerciseWithAttempt = false;
        Set<Long> allMountedNodeIds = new HashSet<>();
        for (JsonNode itemNode : itemsJson) {
            String rawContent = itemNode.get("rawContent").asText();
            joinedRawContent.append(rawContent).append('\n');
            String itemType = itemNode.get("itemType").asText();
            boolean hasAttempt = itemNode.get("hasIdentifiableAttempt").asBoolean();
            if ("CONTENT_SECTION".equals(itemType)) {
                assertThat(hasAttempt).isFalse();
            } else if ("EXERCISE_ITEM".equals(itemType) && hasAttempt) {
                sawExerciseWithAttempt = true;
            }
            for (JsonNode mounted : itemNode.get("mountedNodes")) {
                long nodeId = mounted.get("targetNodeId").asLong();
                allMountedNodeIds.add(nodeId);
                assertThat(mounted.get("targetNodeType").asText()).isEqualTo(NodeType.COURSE_NODE.name());
                assertThat(mounted.get("title").asText()).isNotBlank();
            }
        }
        // Lossless check: every section marker 1..7 MUST exist in persisted raw_content
        for (int s = 1; s <= 7; s++) {
            assertThat(joinedRawContent.toString()).contains("MARKER_SEC_" + s);
        }
        assertThat(sawExerciseWithAttempt).isTrue();
        // Hallucinated IDs 999999, -5, 888888 MUST be stripped; valid B0 nodes 2 & 5 retained
        assertThat(allMountedNodeIds).contains(2L, 5L);
        assertThat(allMountedNodeIds).doesNotContain(999999L, -5L, 888888L);

        // Verify GET /api/v1/enrollments/{enrollmentId}/concept-candidates (cross-window deduped PENDING)
        MvcResult candidatesResult = mockMvc.perform(get("/api/v1/enrollments/{id}/concept-candidates", enrollmentA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andReturn();
        JsonNode candidatesJson = objectMapper.readTree(candidatesResult.getResponse().getContentAsString()).get("data");
        assertThat(candidatesJson.size()).isEqualTo(2);
        List<String> candidateTitles = new ArrayList<>();
        for (JsonNode cand : candidatesJson) {
            assertThat(cand.get("status").asText()).isEqualTo("PENDING");
            assertThat(cand.get("resolvedExtNodeId").isNull()).isTrue();
            candidateTitles.add(cand.get("suggestedTitle").asText());
        }
        assertThat(candidateTitles).containsExactlyInAnyOrder("Skip List 跳表", "Bloom Filter 布隆过滤器");

        // Verify material_chunks stored clean chunk_text (NO contextual prefix leaked) & AiPort embedding_model_version
        List<MaterialChunk> persistedChunks = materialChunkRepositoryPort.findByMaterialId(uploadedMd.materialId());
        assertThat(persistedChunks).isNotEmpty();
        for (MaterialChunk chunk : persistedChunks) {
            assertThat(chunk.chunkText()).doesNotStartWith("[资料:");
            assertThat(chunk.chunkText()).doesNotContain("| 知识点:");
            assertThat(chunk.charLength()).isEqualTo(chunk.chunkText().length());
            assertThat(chunk.embeddingModelVersion()).isEqualTo(STUB_EMBEDDING_MODEL);
            assertThat(chunk.embedding()).hasSize(1024);
        }
        // Verify inputs actually sent to AiPort.embedBatch DID include contextual prefix <= 150 chars
        assertThat(aiPort.capturedEmbedInputs).isNotEmpty();
        assertThat(aiPort.capturedEmbedInputs).allSatisfy(input -> {
            assertThat(input).startsWith("[资料: 数据结构长讲义");
            int newline = input.indexOf('\n');
            assertThat(newline).isGreaterThan(0);
            assertThat(newline).isLessThanOrEqualTo(MaterialIngestionGraph.MAX_CONTEXT_PREFIX_CHARS);
        });
        assertThat(aiPort.capturedEmbedInputs).anyMatch(input -> input.contains("| 知识点: "));

        // Verify IDOR ownership checks for Student B on all new V1b endpoints
        mockMvc.perform(get("/api/v1/materials/{id}/items", uploadedMd.materialId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenB))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.code()));
        mockMvc.perform(get("/api/v1/enrollments/{id}/concept-candidates", enrollmentA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenB))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.code()));
        mockMvc.perform(post("/api/v1/enrollments/{id}/materials/search", enrollmentA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"链表\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.code()));

        // Also verify real PDF end-to-end ingestion -> COMPLETED -> .parsed.json deleted
        aiPort.reset();
        byte[] realPdfBytes = createRealTextPdf(
                "Binary Search Tree Lecture: Every left child key is strictly smaller than its parent key, and AVL rotations rebalance height in O(log n) time."
        );
        MockMultipartFile pdfFile = new MockMultipartFile("file", "bst-notes.pdf", "application/pdf", realPdfBytes);
        UploadedMaterial uploadedPdf = uploadMaterial(tokenA, enrollmentA, pdfFile, MaterialTag.LECTURE_NOTES, "BST PDF讲义");
        assertThat(asyncJobWorker.pollAndProcessOnce("v1b-e2e-pdf-worker")).isTrue();

        Material completedPdf = materialRepositoryPort.findById(uploadedPdf.materialId()).orElseThrow();
        assertThat(completedPdf.parsingStatus()).isEqualTo(ParsingStatus.COMPLETED);
        assertThat(storagePort.exists(completedPdf.storageUri() + MaterialIngestionGraph.PARSED_SIDECAR_SUFFIX)).isFalse();
        assertThat(materialItemRepositoryPort.findByMaterialId(uploadedPdf.materialId())).isNotEmpty();
        assertThat(materialChunkRepositoryPort.findByMaterialId(uploadedPdf.materialId())).isNotEmpty();
    }

    @Test
    void shouldBindConceptCandidateSourceItemIdAccuratelyAcrossLeadingGapOutOfOrderAndOverlapMerge() throws Exception {
        String token = registerAndLogin("attr_user", "attr@example.com");
        long enrollmentId = enroll(token, 1L);

        // 4 atomic sections (indices 0, 1, 2, 3) in a single decompose window
        String mdContent = """
                # 导言部分
                MARKER_GAP_0：这是第 0 节导言内容，故意不被 LLM 覆盖以触发前端空洞兜底打包为 item_seq=1。

                # 核心一：跳表与多层链表
                MARKER_RANGE_1：这是第 1 节跳表核心原理讲解，支持 O(log n) 期望查询。

                # 核心二：字典树与前缀匹配
                MARKER_RANGE_2：这是第 2 节字典树结构，将被重叠区间 [2,2] 引用并合并到 [1,2]。

                # 核心三：布隆过滤器
                MARKER_RANGE_3：这是第 3 节布隆过滤器，在 LLM 响应中被故意乱序放在数组首位。
                """;

        aiPort.decomposeResponder.set((sys, user) -> new MaterialIngestionGraph.DecomposeAiReply(
                List.of(
                        // Out-of-order: section [3,3] returned FIRST by LLM
                        new MaterialIngestionGraph.DecomposeItemPlan(
                                MaterialItemType.CONTENT_SECTION.name(),
                                3,
                                3,
                                false,
                                List.of(7L),
                                List.of(new MaterialIngestionGraph.ConceptCandidatePlan(
                                        "Bloom Filter 布隆过滤器",
                                        "应精准归属到包含 MARKER_RANGE_3 的 item"
                                ))
                        ),
                        // Completely OOB range -> MUST be dropped along with its ghost concept
                        new MaterialIngestionGraph.DecomposeItemPlan(
                                MaterialItemType.CONTENT_SECTION.name(),
                                99,
                                100,
                                false,
                                List.of(2L),
                                List.of(new MaterialIngestionGraph.ConceptCandidatePlan(
                                        "Ghost Concept 幻觉概念",
                                        "越界区间的概念必须被丢弃"
                                ))
                        ),
                        // Range [1,2] (section 0 intentionally omitted -> leading fallback gap inserted at item_seq=1!)
                        new MaterialIngestionGraph.DecomposeItemPlan(
                                MaterialItemType.CONTENT_SECTION.name(),
                                1,
                                2,
                                false,
                                List.of(2L),
                                List.of(new MaterialIngestionGraph.ConceptCandidatePlan(
                                        "Skip List 跳表",
                                        "应精准归属到包含 MARKER_RANGE_1/2 的 item"
                                ))
                        ),
                        // Overlapping pushed-empty range [2,2] inside [1,2] -> its concept MUST merge onto [1,2]'s item!
                        new MaterialIngestionGraph.DecomposeItemPlan(
                                MaterialItemType.CONTENT_SECTION.name(),
                                2,
                                2,
                                false,
                                List.of(5L),
                                List.of(new MaterialIngestionGraph.ConceptCandidatePlan(
                                        "Trie 字典树",
                                        "被覆盖推空区间的概念必须合并归属到前一个涵盖区间 [1,2] 的 item"
                                ))
                        )
                )
        ));

        MockMultipartFile mdFile = new MockMultipartFile(
                "file",
                "concept-attribution.md",
                MediaType.TEXT_MARKDOWN_VALUE,
                mdContent.getBytes(StandardCharsets.UTF_8)
        );
        UploadedMaterial uploaded = uploadMaterial(token, enrollmentId, mdFile, MaterialTag.LECTURE_NOTES, "概念归属测试讲义");

        assertThat(asyncJobWorker.pollAndProcessOnce("v1b-attr-worker")).isTrue();
        assertThat(materialRepositoryPort.findById(uploaded.materialId()).orElseThrow().parsingStatus())
                .isEqualTo(ParsingStatus.COMPLETED);

        // Verify persisted items in PG16:
        // item_seq=1 -> fallback gap [0,0] (MARKER_GAP_0)
        // item_seq=2 -> [1,2] (MARKER_RANGE_1 + MARKER_RANGE_2)
        // item_seq=3 -> [3,3] (MARKER_RANGE_3)
        List<MaterialItem> persistedItems = materialItemRepositoryPort.findByMaterialId(uploaded.materialId());
        assertThat(persistedItems).hasSize(3);

        MaterialItem gapItem = persistedItems.get(0);
        MaterialItem range12Item = persistedItems.get(1);
        MaterialItem range3Item = persistedItems.get(2);

        assertThat(gapItem.itemSeq()).isEqualTo(1);
        assertThat(gapItem.rawContent()).contains("MARKER_GAP_0").doesNotContain("MARKER_RANGE_1");

        assertThat(range12Item.itemSeq()).isEqualTo(2);
        assertThat(range12Item.rawContent()).contains("MARKER_RANGE_1", "MARKER_RANGE_2");

        assertThat(range3Item.itemSeq()).isEqualTo(3);
        assertThat(range3Item.rawContent()).contains("MARKER_RANGE_3");

        // Verify concept_candidates.source_item_id via REST endpoint (backed by real PG16)
        MvcResult candidatesRes = mockMvc.perform(get("/api/v1/enrollments/{id}/concept-candidates", enrollmentId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andReturn();
        JsonNode candidates = objectMapper.readTree(candidatesRes.getResponse().getContentAsString()).get("data");
        assertThat(candidates.size()).isEqualTo(3);

        java.util.Map<String, Long> sourceItemIdByTitle = new java.util.HashMap<>();
        for (JsonNode c : candidates) {
            assertThat(c.get("sourceItemId").isNull()).isFalse();
            long sourceItemId = c.get("sourceItemId").asLong();
            // NEVER misattributed to the leading fallback gap item!
            assertThat(sourceItemId).isNotEqualTo(gapItem.itemId());
            sourceItemIdByTitle.put(c.get("suggestedTitle").asText(), sourceItemId);
        }

        assertThat(sourceItemIdByTitle)
                .containsOnlyKeys("Skip List 跳表", "Trie 字典树", "Bloom Filter 布隆过滤器")
                .doesNotContainKey("Ghost Concept 幻觉概念");
        assertThat(sourceItemIdByTitle.get("Skip List 跳表")).isEqualTo(range12Item.itemId());
        assertThat(sourceItemIdByTitle.get("Trie 字典树")).isEqualTo(range12Item.itemId());
        assertThat(sourceItemIdByTitle.get("Bloom Filter 布隆过滤器")).isEqualTo(range3Item.itemId());
    }

    @Test
    void shouldRecoverStage4EmbeddingFailureDirectlyWithoutReRunningStage3AndRecoverClassifyingRetry() throws Exception {
        String token = registerAndLogin("retry_user", "retry@example.com");
        long enrollmentId = enroll(token, 1L);

        // Subcase A: Stage 4 embedBatch fails on first attempt -> retry jumps directly via route_entry -> EMBEDDING (0 Stage 3 re-calls, 0 re-parse, 0 duplicates!)
        AtomicInteger embedAttempt = new AtomicInteger();
        aiPort.embedBatchResponder.set(texts -> {
            if (embedAttempt.incrementAndGet() == 1) {
                throw new BizException(ErrorCode.AI_UPSTREAM_TIMEOUT, "SiliconFlow embedding read timeout");
            }
            return texts.stream().map(t -> basisVector(11)).toList();
        });

        MockMultipartFile mdA = new MockMultipartFile(
                "file",
                "stage4-retry.md",
                "text/markdown",
                "# 栈与单调栈\n单调栈用于线性时间 O(n) 求解下一个更大元素以及柱状图最大矩形面积问题。\n\n## 循环队列\n使用取模运算实现队尾回绕。".getBytes(StandardCharsets.UTF_8)
        );
        UploadedMaterial uploadedA = uploadMaterial(token, enrollmentId, mdA, MaterialTag.LECTURE_NOTES, "栈与队列讲义");

        // Attempt 1: Stage 1-3 succeed (material -> EMBEDDING), Stage 4 throws retryable timeout -> job back to PENDING
        assertThat(asyncJobWorker.pollAndProcessOnce("stage4-retry-worker-1")).isTrue();
        Material afterAttempt1 = materialRepositoryPort.findById(uploadedA.materialId()).orElseThrow();
        assertThat(afterAttempt1.parsingStatus()).isEqualTo(ParsingStatus.EMBEDDING);
        assertThat(parserPort.callCount.get()).isEqualTo(1);
        assertThat(aiPort.classifyCallCount.get()).isEqualTo(1);
        assertThat(aiPort.decomposeCallCount.get()).isEqualTo(1);
        assertThat(aiPort.embedBatchCallCount.get()).isEqualTo(1);
        int itemCountAfterStage3 = materialItemRepositoryPort.findByMaterialId(uploadedA.materialId()).size();
        assertThat(itemCountAfterStage3).isGreaterThanOrEqualTo(1);

        AsyncJob jobAfterAttempt1 = asyncJobRepositoryPort.findById(uploadedA.jobId()).orElseThrow();
        assertThat(jobAfterAttempt1.status()).isEqualTo(JobStatus.PENDING);

        // Attempt 2: route_entry jumps straight to chunk_and_embed!
        jdbcTemplate.update("UPDATE async_jobs SET next_run_at = NOW() - INTERVAL '1 second' WHERE job_id = ?", uploadedA.jobId());
        assertThat(asyncJobWorker.pollAndProcessOnce("stage4-retry-worker-2")).isTrue();

        Material afterAttempt2 = materialRepositoryPort.findById(uploadedA.materialId()).orElseThrow();
        assertThat(afterAttempt2.parsingStatus()).isEqualTo(ParsingStatus.COMPLETED);
        assertThat(storagePort.exists(afterAttempt2.storageUri() + MaterialIngestionGraph.PARSED_SIDECAR_SUFFIX)).isFalse();

        // Critical invariant: ZERO re-parse, ZERO re-classify, ZERO Stage 3 LLM re-call!
        assertThat(parserPort.callCount.get()).isEqualTo(1);
        assertThat(aiPort.classifyCallCount.get()).isEqualTo(1);
        assertThat(aiPort.decomposeCallCount.get()).isEqualTo(1);
        assertThat(aiPort.embedBatchCallCount.get()).isEqualTo(2);

        // Zero duplicate items or chunks
        assertThat(materialItemRepositoryPort.findByMaterialId(uploadedA.materialId())).hasSize(itemCountAfterStage3);
        List<MaterialChunk> chunksA = materialChunkRepositoryPort.findByMaterialId(uploadedA.materialId());
        assertThat(chunksA).isNotEmpty();
        assertThat(chunksA.stream().map(c -> c.itemId() + ":" + c.chunkIndex()).distinct().count())
                .isEqualTo(chunksA.size());

        // Subcase B: Stage 2 CLASSIFYING timeout retry -> route_entry routes CLASSIFYING -> extract_and_gate (reuses .parsed.json!) -> COMPLETED
        parserPort.reset();
        aiPort.reset();
        AtomicInteger classifyAttempt = new AtomicInteger();
        aiPort.classifyResponder.set((sys, user) -> {
            if (classifyAttempt.incrementAndGet() == 1) {
                throw new BizException(ErrorCode.AI_UPSTREAM_TIMEOUT, "DeepSeek classify read timeout");
            }
            return new MaterialIngestionGraph.ClassificationAiReply(
                    MaterialTag.LECTURE_NOTES.name(),
                    new BigDecimal("0.92"),
                    "图论与最短路径课程讲义"
            );
        });

        MockMultipartFile mdB = new MockMultipartFile(
                "file",
                "classifying-retry.md",
                "text/markdown",
                "# 图论最短路径\nDijkstra 算法结合二叉堆实现 O((V+E) log V) 最短路径求解，要求所有边权非负。".getBytes(StandardCharsets.UTF_8)
        );
        UploadedMaterial uploadedB = uploadMaterial(token, enrollmentId, mdB, MaterialTag.LECTURE_NOTES, "图论讲义");

        // Attempt 1 fails inside classify_and_triage -> status stays CLASSIFYING, .parsed.json cached
        assertThat(asyncJobWorker.pollAndProcessOnce("classify-retry-worker-1")).isTrue();
        Material classifyingMat = materialRepositoryPort.findById(uploadedB.materialId()).orElseThrow();
        assertThat(classifyingMat.parsingStatus()).isEqualTo(ParsingStatus.CLASSIFYING);
        assertThat(storagePort.exists(classifyingMat.storageUri() + MaterialIngestionGraph.PARSED_SIDECAR_SUFFIX)).isTrue();
        assertThat(parserPort.callCount.get()).isEqualTo(1);

        // Attempt 2 recovers cleanly via route_entry -> reuses .parsed.json (0 re-parse!) -> COMPLETED
        jdbcTemplate.update("UPDATE async_jobs SET next_run_at = NOW() - INTERVAL '1 second' WHERE job_id = ?", uploadedB.jobId());
        assertThat(asyncJobWorker.pollAndProcessOnce("classify-retry-worker-2")).isTrue();

        Material recoveredB = materialRepositoryPort.findById(uploadedB.materialId()).orElseThrow();
        assertThat(recoveredB.parsingStatus()).isEqualTo(ParsingStatus.COMPLETED);
        assertThat(parserPort.callCount.get()).isEqualTo(1);
        assertThat(aiPort.classifyCallCount.get()).isEqualTo(2);
        assertThat(aiPort.decomposeCallCount.get()).isEqualTo(1);
        assertThat(storagePort.exists(recoveredB.storageUri() + MaterialIngestionGraph.PARSED_SIDECAR_SUFFIX)).isFalse();
    }

    @Test
    void shouldShortCircuitOnCasFailureAtMarkAutoPassedAndMarkClassificationReadyWithoutEnteringStage3() throws Exception {
        String token = registerAndLogin("cas_v1b_user", "cas_v1b@example.com");
        long enrollmentId = enroll(token, 1L);

        // Case A: mark_auto_passed CAS failure short-circuits to END without entering Stage 3
        MockMultipartFile mdAuto = new MockMultipartFile(
                "file",
                "cas-auto-passed.md",
                "text/markdown",
                "# 归并排序稳定性\n归并排序采用分治思想，时间复杂度恒为 O(n log n)，空间复杂度为 O(n)，是稳定排序算法。".getBytes(StandardCharsets.UTF_8)
        );
        UploadedMaterial uploadedAuto = uploadMaterial(token, enrollmentId, mdAuto, MaterialTag.LECTURE_NOTES, "归并排序讲义");

        aiPort.classifyResponder.set((sys, user) -> {
            // Bump version_no concurrently right before mark_auto_passed executes CAS
            jdbcTemplate.update(
                    "UPDATE materials SET version_no = version_no + 1 WHERE material_id = ?",
                    uploadedAuto.materialId()
            );
            return new MaterialIngestionGraph.ClassificationAiReply(
                    MaterialTag.LECTURE_NOTES.name(),
                    new BigDecimal("0.96"),
                    "讲义笔记"
            );
        });

        assertThat(asyncJobWorker.pollAndProcessOnce("cas-auto-worker")).isTrue();
        assertThat(aiPort.classifyCallCount.get()).isEqualTo(1);
        assertThat(aiPort.decomposeCallCount.get()).isZero();
        assertThat(aiPort.embedBatchCallCount.get()).isZero();
        assertThat(materialItemRepositoryPort.findByMaterialId(uploadedAuto.materialId())).isEmpty();
        assertThat(materialRepositoryPort.findById(uploadedAuto.materialId()).orElseThrow().parsingStatus())
                .isEqualTo(ParsingStatus.CLASSIFYING);

        // Case B: mark_classification_ready CAS failure short-circuits to END without entering Stage 3
        parserPort.reset();
        aiPort.reset();
        MockMultipartFile mdReady = new MockMultipartFile(
                "file",
                "cas-class-ready.md",
                "text/markdown",
                "# 动态规划状态转移\n背包问题通过二维或一维滚动数组记录子问题最优解，避免重复子问题计算。".getBytes(StandardCharsets.UTF_8)
        );
        UploadedMaterial uploadedReady = uploadMaterial(token, enrollmentId, mdReady, MaterialTag.LECTURE_NOTES, "动规讲义");

        // Pre-mark as USER_CONFIRMED (still QUEUED) so extract_and_gate routes directly to mark_classification_ready
        jdbcTemplate.update(
                "UPDATE materials SET classification_status = 'USER_CONFIRMED', confirmed_tag = 'LECTURE_NOTES' WHERE material_id = ?",
                uploadedReady.materialId()
        );
        // Bump version_no right after extraction so mark_classification_ready CAS fails
        parserPort.afterExtractHook.set(() ->
                jdbcTemplate.update(
                        "UPDATE materials SET version_no = version_no + 1 WHERE material_id = ?",
                        uploadedReady.materialId()
                )
        );

        assertThat(asyncJobWorker.pollAndProcessOnce("cas-ready-worker")).isTrue();
        assertThat(aiPort.classifyCallCount.get()).isZero();
        assertThat(aiPort.decomposeCallCount.get()).isZero();
        assertThat(aiPort.embedBatchCallCount.get()).isZero();
        assertThat(materialItemRepositoryPort.findByMaterialId(uploadedReady.materialId())).isEmpty();
        assertThat(materialRepositoryPort.findById(uploadedReady.materialId()).orElseThrow().parsingStatus())
                .isEqualTo(ParsingStatus.EXTRACTING);
    }

    @Test
    void shouldEnforceFencedExtendLeaseShortCircuitOnPreemptionAndMarkClassificationReadyFailedOnDeadLetter()
            throws Exception {
        String token = registerAndLogin("lease_user", "lease@example.com");
        long enrollmentId = enroll(token, 1L);

        // Part 1: Direct extendLease fencing verification
        MockMultipartFile mdLease = new MockMultipartFile(
                "file",
                "lease-check.md",
                "text/markdown",
                "# 租约续期测试\n验证 extendLease 严格按 job_id + RUNNING + locked_by + attempt_count 栅栏续租。".getBytes(StandardCharsets.UTF_8)
        );
        UploadedMaterial leaseUploaded = uploadMaterial(token, enrollmentId, mdLease, MaterialTag.LECTURE_NOTES, "租约测试");
        AsyncJob claimed = asyncJobRepositoryPort.claimNextPendingJob("lease-worker-1", Duration.ofSeconds(60)).orElseThrow();
        assertThat(claimed.jobId()).isEqualTo(leaseUploaded.jobId());

        jdbcTemplate.update(
                "UPDATE async_jobs SET lease_until = NOW() + INTERVAL '5 seconds' WHERE job_id = ?",
                claimed.jobId()
        );
        Instant leaseBefore = jdbcTemplate.queryForObject(
                "SELECT lease_until FROM async_jobs WHERE job_id = ?",
                Timestamp.class,
                claimed.jobId()
        ).toInstant();

        // Matching owner + attempt -> returns true & extends lease_until
        assertThat(asyncJobRepositoryPort.extendLease(
                claimed.jobId(), "lease-worker-1", claimed.attemptCount(), Duration.ofSeconds(180)
        )).isTrue();
        Instant leaseAfter = jdbcTemplate.queryForObject(
                "SELECT lease_until FROM async_jobs WHERE job_id = ?",
                Timestamp.class,
                claimed.jobId()
        ).toInstant();
        assertThat(leaseAfter).isAfter(leaseBefore.plusSeconds(100));

        // Wrong workerId or wrong attemptCount -> fenced out (returns false)
        assertThat(asyncJobRepositoryPort.extendLease(
                claimed.jobId(), "wrong-worker", claimed.attemptCount(), Duration.ofSeconds(180)
        )).isFalse();
        assertThat(asyncJobRepositoryPort.extendLease(
                claimed.jobId(), "lease-worker-1", claimed.attemptCount() + 1, Duration.ofSeconds(180)
        )).isFalse();

        // Preempted by another worker -> original worker returns false
        jdbcTemplate.update(
                "UPDATE async_jobs SET locked_by = 'lease-worker-2', attempt_count = attempt_count + 1 WHERE job_id = ?",
                claimed.jobId()
        );
        assertThat(asyncJobRepositoryPort.extendLease(
                claimed.jobId(), "lease-worker-1", claimed.attemptCount(), Duration.ofSeconds(180)
        )).isFalse();

        // Mark this test job succeeded so it doesn't interfere with Part 2
        asyncJobRepositoryPort.markSucceeded(claimed.jobId(), "lease-worker-2", claimed.attemptCount() + 1);

        // Part 2: Graph short-circuit when lease is preempted mid-Stage 3 (stops before Window 2 & Stage 4!)
        StringBuilder twoWindowMd = new StringBuilder();
        for (int s = 1; s <= 7; s++) {
            twoWindowMd.append("# 抢占测试节 ").append(s).append("\n");
            twoWindowMd.append("用于构造多窗口语义拆解，当窗口 1 完成后租约被其他 Worker 抢占时应立刻短路退出。".repeat(25));
            twoWindowMd.append("\n\n");
        }
        MockMultipartFile mdPreempt = new MockMultipartFile(
                "file",
                "preempt-mid-stage3.md",
                "text/markdown",
                twoWindowMd.toString().getBytes(StandardCharsets.UTF_8)
        );
        UploadedMaterial preemptUploaded = uploadMaterial(token, enrollmentId, mdPreempt, MaterialTag.LECTURE_NOTES, "抢占短路讲义");
        AsyncJob preemptJob = asyncJobRepositoryPort.claimNextPendingJob("worker-preempted", Duration.ofSeconds(60)).orElseThrow();
        assertThat(preemptJob.jobId()).isEqualTo(preemptUploaded.jobId());

        aiPort.decomposeResponder.set((sys, user) -> {
            // Simulate lease expiry + preemption during window 1 LLM call
            jdbcTemplate.update(
                    "UPDATE async_jobs SET locked_by = 'worker-takeover', attempt_count = attempt_count + 1 WHERE job_id = ?",
                    preemptJob.jobId()
            );
            return new MaterialIngestionGraph.DecomposeAiReply(
                    List.of(new MaterialIngestionGraph.DecomposeItemPlan(
                            MaterialItemType.CONTENT_SECTION.name(), 0, 0, false, List.of(2L), List.of()
                    ))
            );
        });

        var finalState = materialIngestionGraph.execute(
                preemptUploaded.materialId(),
                preemptJob.jobId(),
                "worker-preempted",
                preemptJob.attemptCount()
        );
        assertThat(finalState.value("finalParsingStatus", String.class)).contains("LEASE_LOST");
        // Window 2 MUST NOT run and Stage 4 embedBatch MUST NOT run!
        assertThat(aiPort.decomposeCallCount.get()).isEqualTo(1);
        assertThat(aiPort.embedBatchCallCount.get()).isZero();
        assertThat(materialRepositoryPort.findById(preemptUploaded.materialId()).orElseThrow().parsingStatus())
                .isEqualTo(ParsingStatus.DECOMPOSING);

        // Clean up preemptJob so Part 3 reclaimExpiredLeases only sees Part 3's job
        asyncJobRepositoryPort.markSucceeded(preemptJob.jobId(), "worker-takeover", preemptJob.attemptCount() + 1);

        // Part 3: Dead-letter while in CLASSIFICATION_READY MUST mark material FAILED (no zombie!)
        MockMultipartFile mdZombie = new MockMultipartFile(
                "file",
                "class-ready-dlq.md",
                "text/markdown",
                "# 僵尸单防控测试\n当资料处于 CLASSIFICATION_READY 时任务进入死信，必须正确置为 FAILED。".getBytes(StandardCharsets.UTF_8)
        );
        UploadedMaterial zombieUploaded = uploadMaterial(token, enrollmentId, mdZombie, MaterialTag.LECTURE_NOTES, "僵尸单防控");
        jdbcTemplate.update(
                """
                UPDATE materials
                SET classification_status = 'AUTO_PASSED',
                    confirmed_tag = 'LECTURE_NOTES',
                    parsing_status = 'CLASSIFICATION_READY',
                    version_no = version_no + 1
                WHERE material_id = ?
                """,
                zombieUploaded.materialId()
        );
        jdbcTemplate.update(
                """
                UPDATE async_jobs
                SET status = 'RUNNING',
                    attempt_count = 3,
                    max_attempts = 3,
                    lease_until = NOW() - INTERVAL '15 seconds',
                    locked_by = 'crashed-before-stage3'
                WHERE job_id = ?
                """,
                zombieUploaded.jobId()
        );

        assertThat(asyncJobWorker.reclaimExpiredLeases()).isEqualTo(1);
        assertThat(asyncJobRepositoryPort.findById(zombieUploaded.jobId()).orElseThrow().status())
                .isEqualTo(JobStatus.DEAD_LETTER);

        Material failedMaterial = materialRepositoryPort.findById(zombieUploaded.materialId()).orElseThrow();
        assertThat(failedMaterial.parsingStatus()).isEqualTo(ParsingStatus.FAILED);
        assertThat(failedMaterial.failureCode()).isEqualTo(ErrorCode.JOB_LEASE_EXPIRED.code());
    }

    @Test
    void shouldPerformHybridRrfSearchWithSemanticLexicalMultiNodeExistsFilterAndCrossTenantIsolation() throws Exception {
        String tokenA = registerAndLogin("rag_alice", "rag_alice@example.com");
        String tokenB = registerAndLogin("rag_bob", "rag_bob@example.com");
        long enrollmentA = enroll(tokenA, 1L);
        long enrollmentB = enroll(tokenB, 1L);

        // Deterministic orthogonal topic vectors so semantic HNSW and lexical recall are independently verifiable
        aiPort.embedBatchResponder.set(texts -> texts.stream().map(V1bDecomposeAndHybridRagIntegrationTest::topicVector).toList());

        // Material 1 (Student A): Section 0 -> Red-Black Tree (mounted to BOTH node 5 & node 6!), Section 1 -> HashMap putVal & 链地址法 (node 7)
        String mat1Content = """
                # 红黑树自平衡机制
                红黑树通过节点着色与左旋右旋维护任意路径黑高一致，保证最坏查找与插入时间复杂度为 O(log n)。

                # 哈希表与 ConcurrentHashMap 源码
                哈希表采用链地址法解决散列冲突；在 Java ConcurrentHashMap 的 putVal 方法中通过 CAS 与 synchronized 锁桶头节点保证并发安全。
                """;
        aiPort.decomposeResponder.set((sys, user) -> new MaterialIngestionGraph.DecomposeAiReply(
                List.of(
                        new MaterialIngestionGraph.DecomposeItemPlan(
                                MaterialItemType.CONTENT_SECTION.name(), 0, 0, false, List.of(5L, 6L), List.of()
                        ),
                        new MaterialIngestionGraph.DecomposeItemPlan(
                                MaterialItemType.CONTENT_SECTION.name(), 1, 1, false, List.of(7L), List.of()
                        )
                )
        ));
        UploadedMaterial mat1 = uploadMaterial(
                tokenA,
                enrollmentA,
                new MockMultipartFile("file", "tree-hash.md", "text/markdown", mat1Content.getBytes(StandardCharsets.UTF_8)),
                MaterialTag.LECTURE_NOTES,
                "树与哈希讲义"
        );
        assertThat(asyncJobWorker.pollAndProcessOnce("rag-worker")).isTrue();
        assertThat(materialRepositoryPort.findById(mat1.materialId()).orElseThrow().parsingStatus())
                .isEqualTo(ParsingStatus.COMPLETED);

        // Material 2 (Student A): Dijkstra with literal "100%" non-negative edge weights (node 9)
        String mat2Content = """
                # Dijkstra 最短路径算法
                Dijkstra 算法使用优先队列贪心松弛邻接边，要求图边权 100% 非负，否则贪心选择性质失效。
                """;
        aiPort.decomposeResponder.set((sys, user) -> new MaterialIngestionGraph.DecomposeAiReply(
                List.of(new MaterialIngestionGraph.DecomposeItemPlan(
                        MaterialItemType.CONTENT_SECTION.name(), 0, 0, false, List.of(9L), List.of()
                ))
        ));
        UploadedMaterial mat2 = uploadMaterial(
                tokenA,
                enrollmentA,
                new MockMultipartFile("file", "dijkstra.md", "text/markdown", mat2Content.getBytes(StandardCharsets.UTF_8)),
                MaterialTag.LECTURE_NOTES,
                "图论最短路径讲义"
        );
        assertThat(asyncJobWorker.pollAndProcessOnce("rag-worker")).isTrue();
        assertThat(materialRepositoryPort.findById(mat2.materialId()).orElseThrow().parsingStatus())
                .isEqualTo(ParsingStatus.COMPLETED);

        // Material 3 (Student B in enrollmentB): Secret content that MUST NEVER leak to Student A
        String mat3Content = """
                # 个人机密笔记
                独有秘籍XYZ999：这是学生 B 专属的红黑树自平衡机制总结，严禁跨租户泄露给学生 A。
                """;
        aiPort.decomposeResponder.set((sys, user) -> new MaterialIngestionGraph.DecomposeAiReply(
                List.of(new MaterialIngestionGraph.DecomposeItemPlan(
                        MaterialItemType.CONTENT_SECTION.name(), 0, 0, false, List.of(5L), List.of()
                ))
        ));
        UploadedMaterial mat3Bob = uploadMaterial(
                tokenB,
                enrollmentB,
                new MockMultipartFile("file", "bob-secret.md", "text/markdown", mat3Content.getBytes(StandardCharsets.UTF_8)),
                MaterialTag.LECTURE_NOTES,
                "Bob机密讲义"
        );
        assertThat(asyncJobWorker.pollAndProcessOnce("rag-worker")).isTrue();
        assertThat(materialRepositoryPort.findById(mat3Bob.materialId()).orElseThrow().parsingStatus())
                .isEqualTo(ParsingStatus.COMPLETED);

        // 1. Semantic HNSW hit (zero lexical overlap, vector matches dim 10 -> Red-Black Tree)
        JsonNode semanticHits = search(tokenA, enrollmentA, """
                {"query":"SEMANTIC_RBT_QUERY","topK":5}
                """);
        assertThat(semanticHits.size()).isGreaterThanOrEqualTo(1);
        assertThat(semanticHits.get(0).get("chunkText").asText()).contains("红黑树");
        assertThat(semanticHits.get(0).get("vectorScore").asDouble()).isGreaterThan(0.95);
        assertThat(semanticHits.get(0).get("rrfScore").asDouble()).isGreaterThan(0.0);
        // Multi-node mounted item (mounted to 5 and 6) MUST appear ONCE without duplicate rows
        assertDistinctChunkIds(semanticHits);
        assertThat(toLongList(semanticHits.get(0).get("mountedCourseNodeIds"))).containsExactlyInAnyOrder(5L, 6L);

        // 2. Exact code keyword lexical hit ("putVal" with orthogonal query vector -> lexical recall!)
        JsonNode codeHits = search(tokenA, enrollmentA, """
                {"query":"putVal","topK":5}
                """);
        assertThat(codeHits.size()).isGreaterThanOrEqualTo(1);
        assertThat(codeHits.get(0).get("chunkText").asText()).contains("putVal");
        assertThat(codeHits.get(0).get("lexicalScore").asDouble()).isGreaterThan(0.0);

        // 3. Short Chinese lexical hit ("链地址" with orthogonal query vector -> ILIKE + word_similarity boost!)
        JsonNode chineseHits = search(tokenA, enrollmentA, """
                {"query":"链地址","topK":5}
                """);
        assertThat(chineseHits.size()).isGreaterThanOrEqualTo(1);
        assertThat(chineseHits.get(0).get("chunkText").asText()).contains("链地址法");
        assertThat(chineseHits.get(0).get("lexicalScore").asDouble()).isGreaterThan(0.0);

        // 4. SQL LIKE wildcard escaping: "100%" MUST match literal "100%" in Dijkstra chunk, NOT wildcard-match other chunks!
        JsonNode wildcardHits = search(tokenA, enrollmentA, """
                {"query":"100%","topK":5}
                """);
        assertThat(wildcardHits.size()).isGreaterThanOrEqualTo(1);
        assertThat(wildcardHits.get(0).get("chunkText").asText()).contains("100%");
        assertThat(wildcardHits.get(0).get("materialId").asLong()).isEqualTo(mat2.materialId());
        assertThat(wildcardHits.get(0).get("lexicalScore").asDouble()).isGreaterThan(0.0);

        // 5. Multi-node mounted item filtered by (COURSE_NODE, 6) via EXISTS -> ZERO duplicate rows, excludes node 7 & 9!
        JsonNode node6Hits = search(tokenA, enrollmentA, """
                {"query":"SEMANTIC_RBT_QUERY","topK":5,"targetNodeType":"COURSE_NODE","targetNodeId":6}
                """);
        assertThat(node6Hits.size()).isEqualTo(1);
        assertDistinctChunkIds(node6Hits);
        assertThat(node6Hits.get(0).get("chunkText").asText()).contains("红黑树");
        assertThat(toLongList(node6Hits.get(0).get("mountedCourseNodeIds"))).containsExactlyInAnyOrder(5L, 6L);

        // Also filter by (COURSE_NODE, 5) -> returns exact same single chunk once
        JsonNode node5Hits = search(tokenA, enrollmentA, """
                {"query":"SEMANTIC_RBT_QUERY","topK":5,"targetNodeType":"COURSE_NODE","targetNodeId":5}
                """);
        assertThat(node5Hits.size()).isEqualTo(1);
        assertThat(node5Hits.get(0).get("chunkId").asLong()).isEqualTo(node6Hits.get(0).get("chunkId").asLong());

        // 6. materialId filter scopes hits strictly to Material 2
        JsonNode mat2OnlyHits = search(tokenA, enrollmentA, """
                {"query":"Dijkstra","topK":5,"materialId":%d}
                """.formatted(mat2.materialId()));
        assertThat(mat2OnlyHits.size()).isEqualTo(1);
        assertThat(mat2OnlyHits.get(0).get("materialId").asLong()).isEqualTo(mat2.materialId());

        // 7. Cross-user / cross-enrollment isolation: Student A NEVER sees Student B's "独有秘籍XYZ999"
        JsonNode isolationHits = search(tokenA, enrollmentA, """
                {"query":"独有秘籍XYZ999","topK":5}
                """);
        for (JsonNode hit : isolationHits) {
            assertThat(hit.get("materialId").asLong()).isNotEqualTo(mat3Bob.materialId());
            assertThat(hit.get("chunkText").asText()).doesNotContain("独有秘籍XYZ999");
        }

        // Student A cannot search Student B's enrollment (403)
        mockMvc.perform(post("/api/v1/enrollments/{id}/materials/search", enrollmentB)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"独有秘籍XYZ999\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.code()));

        // Student A cannot filter by Student B's materialId inside Student A's enrollment (403)
        mockMvc.perform(post("/api/v1/enrollments/{id}/materials/search", enrollmentA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"红黑树\",\"materialId\":" + mat3Bob.materialId() + "}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.code()));

        // Student B CAN find their own secret material
        JsonNode bobHits = search(tokenB, enrollmentB, """
                {"query":"独有秘籍XYZ999","topK":5}
                """);
        assertThat(bobHits.size()).isEqualTo(1);
        assertThat(bobHits.get(0).get("materialId").asLong()).isEqualTo(mat3Bob.materialId());
        assertThat(bobHits.get(0).get("chunkText").asText()).contains("独有秘籍XYZ999");
    }

    private JsonNode search(String token, long enrollmentId, String requestBody) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/enrollments/{id}/materials/search", enrollmentId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("data").get("hits");
    }

    private static void assertDistinctChunkIds(JsonNode hits) {
        Set<Long> seen = new HashSet<>();
        for (JsonNode hit : hits) {
            long chunkId = hit.get("chunkId").asLong();
            assertThat(seen.add(chunkId)).as("Duplicate chunkId %s returned in search hits", chunkId).isTrue();
        }
    }

    private static List<Long> toLongList(JsonNode arrayNode) {
        List<Long> result = new ArrayList<>();
        if (arrayNode != null && arrayNode.isArray()) {
            for (JsonNode n : arrayNode) {
                result.add(n.asLong());
            }
        }
        return result;
    }

    private static float[] topicVector(String text) {
        if (text == null) {
            return basisVector(500);
        }
        if (text.contains("红黑树") || text.contains("SEMANTIC_RBT_QUERY")) {
            return basisVector(10);
        }
        if (text.contains("ConcurrentHashMap") || text.contains("散列冲突")) {
            return basisVector(20);
        }
        if (text.contains("Dijkstra") || text.contains("最短路径")) {
            return basisVector(30);
        }
        // Pure lexical test queries ("putVal", "链地址", "100%", "独有秘籍XYZ999") get an orthogonal vector
        return basisVector(500);
    }

    private static float[] basisVector(int axis) {
        float[] vec = new float[1024];
        vec[Math.floorMod(axis, 1024)] = 1.0f;
        return vec;
    }

    private String registerAndLogin(String username, String email) throws Exception {
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"%s","email":"%s","password":"Password123!"}
                                """.formatted(username, email)))
                .andExpect(status().isCreated());

        MvcResult loginResult = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"%s","password":"Password123!"}
                                """.formatted(username)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(loginResult.getResponse().getContentAsString())
                .get("data").get("accessToken").asText();
    }

    private long enroll(String token, long courseInstanceId) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/enrollments")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"courseInstanceId\":" + courseInstanceId + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .get("data").get("enrollmentId").asLong();
    }

    private UploadedMaterial uploadMaterial(
            String token,
            long enrollmentId,
            MockMultipartFile file,
            MaterialTag initialTag,
            String title
    ) throws Exception {
        MvcResult result = mockMvc.perform(multipart("/api/v1/enrollments/{id}/materials", enrollmentId)
                        .file(file)
                        .param("userInitialTag", initialTag.name())
                        .param("title", title)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.parsingStatus").value(ParsingStatus.QUEUED.name()))
                .andReturn();
        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).get("data");
        return new UploadedMaterial(data.get("materialId").asLong(), data.get("jobId").asLong());
    }

    private static byte[] createRealTextPdf(String text) throws IOException {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 11);
                cs.newLineAtOffset(50, 720);
                cs.showText(text);
                cs.endText();
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    private record UploadedMaterial(long materialId, long jobId) {
    }
}
