package com.zxh.infrastructure;

import com.zxh.application.job.AsyncJobWorker;
import com.zxh.application.material.MaterialIngestionGraph;
import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.job.AsyncJob;
import com.zxh.domain.job.JobStatus;
import com.zxh.domain.material.ClassificationStatus;
import com.zxh.domain.material.Material;
import com.zxh.domain.material.MaterialFileType;
import com.zxh.domain.material.MaterialTag;
import com.zxh.domain.material.ParsedDocument;
import com.zxh.domain.material.ParsingStatus;
import com.zxh.domain.port.AiPort;
import com.zxh.domain.port.AsyncJobRepositoryPort;
import com.zxh.domain.port.MaterialRepositoryPort;
import com.zxh.domain.port.ParserPort;
import com.zxh.domain.port.StoragePort;
import com.zxh.infrastructure.parser.ApacheDocumentParserAdapter;
import com.zxh.interfaces.common.GlobalExceptionHandler;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.stream.Stream;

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
class V1aMaterialIngestionIntegrationTest {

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

    static final class ControllableAiPort implements AiPort {
        final AtomicInteger chatCallCount = new AtomicInteger();
        final AtomicInteger classifyCallCount = new AtomicInteger();
        final AtomicInteger decomposeCallCount = new AtomicInteger();
        final AtomicInteger embedBatchCallCount = new AtomicInteger();
        final AtomicReference<BiFunction<String, String, Object>> responder = new AtomicReference<>(
                (sys, user) -> new MaterialIngestionGraph.ClassificationAiReply(
                        MaterialTag.LECTURE_NOTES.name(),
                        new BigDecimal("0.91"),
                        "文档以概念与原理解释为主，符合讲义笔记特征"
                )
        );
        final AtomicReference<BiFunction<String, String, MaterialIngestionGraph.DecomposeAiReply>> decomposeResponder =
                new AtomicReference<>((sys, user) -> new MaterialIngestionGraph.DecomposeAiReply(
                        List.of(new MaterialIngestionGraph.DecomposeItemPlan(
                                "CONTENT_SECTION",
                                0,
                                0,
                                false,
                                List.of(2L),
                                List.of()
                        ))
                ));

        @Override
        @SuppressWarnings("unchecked")
        public <T> T chatForObject(String systemPrompt, String userPrompt, Class<T> responseType) {
            chatCallCount.incrementAndGet();
            if (responseType == MaterialIngestionGraph.DecomposeAiReply.class) {
                decomposeCallCount.incrementAndGet();
                return (T) decomposeResponder.get().apply(systemPrompt, userPrompt);
            }
            classifyCallCount.incrementAndGet();
            Object reply = responder.get().apply(systemPrompt, userPrompt);
            return (T) reply;
        }

        @Override
        public List<float[]> embedBatch(List<String> texts) {
            embedBatchCallCount.incrementAndGet();
            return texts.stream().map(ControllableAiPort::deterministicVector).toList();
        }

        @Override
        public String embeddingModelVersion() {
            return "test-stub-bge-m3-1024";
        }

        private static float[] deterministicVector(String text) {
            float[] vec = new float[1024];
            int bucket = Math.floorMod(text != null ? text.hashCode() : 0, 1024);
            vec[bucket] = 1.0f;
            return vec;
        }

        void reset() {
            chatCallCount.set(0);
            classifyCallCount.set(0);
            decomposeCallCount.set(0);
            embedBatchCallCount.set(0);
            responder.set((sys, user) -> new MaterialIngestionGraph.ClassificationAiReply(
                    MaterialTag.LECTURE_NOTES.name(),
                    new BigDecimal("0.91"),
                    "文档以概念与原理解释为主，符合讲义笔记特征"
            ));
            decomposeResponder.set((sys, user) -> new MaterialIngestionGraph.DecomposeAiReply(
                    List.of(new MaterialIngestionGraph.DecomposeItemPlan(
                            "CONTENT_SECTION",
                            0,
                            0,
                            false,
                            List.of(2L),
                            List.of()
                    ))
            ));
        }
    }

    @TestConfiguration
    static class V1aTestAdaptersConfig {

        @Bean
        @Primary
        CountingRealParserPort countingRealParserPort(ApacheDocumentParserAdapter realAdapter) {
            return new CountingRealParserPort(realAdapter);
        }

        @Bean
        @Primary
        ControllableAiPort controllableAiPort() {
            return new ControllableAiPort();
        }
    }

    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    private final AsyncJobWorker asyncJobWorker;
    private final AsyncJobRepositoryPort asyncJobRepositoryPort;
    private final MaterialRepositoryPort materialRepositoryPort;
    private final StoragePort storagePort;
    private final CountingRealParserPort parserPort;
    private final ControllableAiPort aiPort;
    private final GlobalExceptionHandler globalExceptionHandler;
    private final MaterialIngestionGraph materialIngestionGraph;

    @Autowired
    V1aMaterialIngestionIntegrationTest(
            MockMvc mockMvc,
            ObjectMapper objectMapper,
            JdbcTemplate jdbcTemplate,
            StringRedisTemplate redisTemplate,
            AsyncJobWorker asyncJobWorker,
            AsyncJobRepositoryPort asyncJobRepositoryPort,
            MaterialRepositoryPort materialRepositoryPort,
            StoragePort storagePort,
            CountingRealParserPort parserPort,
            ControllableAiPort aiPort,
            GlobalExceptionHandler globalExceptionHandler,
            MaterialIngestionGraph materialIngestionGraph
    ) {
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
        this.asyncJobWorker = asyncJobWorker;
        this.asyncJobRepositoryPort = asyncJobRepositoryPort;
        this.materialRepositoryPort = materialRepositoryPort;
        this.storagePort = storagePort;
        this.parserPort = parserPort;
        this.aiPort = aiPort;
        this.globalExceptionHandler = globalExceptionHandler;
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
        if (!Files.exists(materialsDir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(materialsDir)) {
            walk.sorted(Comparator.reverseOrder())
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (IOException ignored) {
                            // best-effort test cleanup
                        }
                    });
        } catch (IOException ignored) {
            // best-effort test cleanup
        }
    }

    @Test
    void shouldQueryB0TreeEnrollIdempotentlyAndBlockCrossUserIdor() throws Exception {
        String tokenA = registerAndLogin("alice_v1a", "alice_v1a@example.com");
        String tokenB = registerAndLogin("bob_v1a", "bob_v1a@example.com");

        // 1. Public B0 course tree query
        mockMvc.perform(get("/api/v1/courses/public")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data[0].courseInstanceId").value(1))
                .andExpect(jsonPath("$.data[0].title").value("计算机核心基础与数据结构"))
                .andExpect(jsonPath("$.data[0].nodes.length()").value(3))
                .andExpect(jsonPath("$.data[0].nodes[0].children.length()").value(2));

        // 2. Idempotent enrollment into B0
        long enrollmentA1 = enroll(tokenA, 1L);
        long enrollmentA2 = enroll(tokenA, 1L);
        assertThat(enrollmentA2).isEqualTo(enrollmentA1);

        // 3. Student B cannot upload into Student A's enrollment (403 FORBIDDEN)
        MockMultipartFile mdFile = new MockMultipartFile(
                "file",
                "notes.md",
                MediaType.TEXT_MARKDOWN_VALUE,
                "# 链表讲义\n单向链表插入删除平均时间复杂度为 O(1)，随机访问为 O(n)。".getBytes(StandardCharsets.UTF_8)
        );
        mockMvc.perform(multipart("/api/v1/enrollments/{id}/materials", enrollmentA1)
                        .file(mdFile)
                        .param("userInitialTag", MaterialTag.LECTURE_NOTES.name())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenB))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.code()));

        // 4. Student A uploads material -> Student B cannot read or confirm it (403)
        long materialId = uploadMaterial(tokenA, enrollmentA1, mdFile, MaterialTag.LECTURE_NOTES, "链表讲义").materialId();
        mockMvc.perform(get("/api/v1/materials/{id}", materialId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenB))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.code()));

        mockMvc.perform(post("/api/v1/materials/{id}/confirm-classification", materialId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"confirmedTag\":\"LECTURE_NOTES\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.code()));

        // 5. Non-existent enrollment / material returns 404
        mockMvc.perform(get("/api/v1/materials/999999")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ErrorCode.NOT_FOUND.code()));
    }

    @Test
    void shouldPreserveOriginalFileOnDuplicateUploadAfterLockExpiryAndCleanOrphanOnDbFailure() throws Exception {
        String token = registerAndLogin("dedup_user", "dedup@example.com");
        long enrollmentId = enroll(token, 1L);

        byte[] contentBytes = "# 哈希表冲突解决\n链地址法与开放寻址法详细对比，以及负载因子超过 0.75 时的扩容策略。".getBytes(StandardCharsets.UTF_8);
        MockMultipartFile firstFile = new MockMultipartFile("file", "hash.md", "text/markdown", contentBytes);
        UploadedMaterial first = uploadMaterial(token, enrollmentId, firstFile, MaterialTag.LECTURE_NOTES, "哈希表笔记");

        Material saved = materialRepositoryPort.findById(first.materialId()).orElseThrow();
        assertThat(storagePort.exists(saved.storageUri())).isTrue();

        // Duplicate while Redis lock is still active -> 409 CONFLICT, original file intact
        MockMultipartFile immediateDup = new MockMultipartFile("file", "hash-copy.md", "text/markdown", contentBytes);
        mockMvc.perform(multipart("/api/v1/enrollments/{id}/materials", enrollmentId)
                        .file(immediateDup)
                        .param("userInitialTag", MaterialTag.LECTURE_NOTES.name())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCode.CONFLICT.code()));

        // Simulate Redis 10s lock expiry (next-day re-upload)
        Set<String> dedupKeys = redisTemplate.keys("zxh:material:upload:dedup:*");
        if (dedupKeys != null && !dedupKeys.isEmpty()) {
            redisTemplate.delete(dedupKeys);
        }

        // Duplicate after Redis lock expired -> PG dedup returns 409 CONFLICT, original disk file 100% intact, zero orphan left!
        MockMultipartFile nextDayDup = new MockMultipartFile("file", "hash-nextday.md", "text/markdown", contentBytes);
        mockMvc.perform(multipart("/api/v1/enrollments/{id}/materials", enrollmentId)
                        .file(nextDayDup)
                        .param("userInitialTag", MaterialTag.LECTURE_NOTES.name())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCode.CONFLICT.code()));

        assertThat(storagePort.exists(saved.storageUri())).isTrue();
        try (InputStream is = storagePort.openStream(saved.storageUri())) {
            assertThat(is.readAllBytes()).isEqualTo(contentBytes);
        }
        assertThat(countFilesUnderEnrollment(enrollmentId)).isEqualTo(1);

        // Simulate DB failure during upload TX using a temporary PG trigger -> orphan UUID file MUST be deleted cleanly!
        jdbcTemplate.execute("""
                CREATE OR REPLACE FUNCTION trg_fail_sentinel_material() RETURNS trigger AS $$
                BEGIN
                    IF NEW.title = 'SIMULATE_DB_TX_FAILURE' THEN
                        RAISE EXCEPTION 'simulated database transaction failure';
                    END IF;
                    RETURN NEW;
                END;
                $$ LANGUAGE plpgsql;
                CREATE TRIGGER fail_sentinel_material_trg
                BEFORE INSERT ON materials
                FOR EACH ROW EXECUTE FUNCTION trg_fail_sentinel_material();
                """);
        try {
            MockMultipartFile failingUpload = new MockMultipartFile(
                    "file",
                    "orphan-test.md",
                    "text/markdown",
                    "# 孤儿文件补偿测试\n若数据库写入异常，本次生成的 UUID 磁盘文件必须被彻底清理。".getBytes(StandardCharsets.UTF_8)
            );
            mockMvc.perform(multipart("/api/v1/enrollments/{id}/materials", enrollmentId)
                            .file(failingUpload)
                            .param("userInitialTag", MaterialTag.LECTURE_NOTES.name())
                            .param("title", "SIMULATE_DB_TX_FAILURE")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.code").value(ErrorCode.SYS_INTERNAL_ERROR.code()));

            // Still ONLY the original 1 file on disk; orphan UUID file was cleaned up!
            assertThat(countFilesUnderEnrollment(enrollmentId)).isEqualTo(1);
            assertThat(storagePort.exists(saved.storageUri())).isTrue();
        } finally {
            jdbcTemplate.execute("DROP TRIGGER IF EXISTS fail_sentinel_material_trg ON materials");
            jdbcTemplate.execute("DROP FUNCTION IF EXISTS trg_fail_sentinel_material()");
        }
    }

    @Test
    void shouldRejectOversizedUploadBlankPdfAndCorruptedDocxWithZeroLlmTokensAndNoRetry() throws Exception {
        String token = registerAndLogin("gate_user", "gate@example.com");
        long enrollmentId = enroll(token, 1L);

        // 1. > 10MB file -> 413 MATERIAL_TOO_LARGE (and GlobalExceptionHandler MaxUploadSizeExceededException -> 413)
        byte[] over10Mb = new byte[(int) (10L * 1024 * 1024 + 1024)];
        MockMultipartFile hugeFile = new MockMultipartFile("file", "huge.txt", "text/plain", over10Mb);
        mockMvc.perform(multipart("/api/v1/enrollments/{id}/materials", enrollmentId)
                        .file(hugeFile)
                        .param("userInitialTag", MaterialTag.LECTURE_NOTES.name())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.code").value(ErrorCode.MATERIAL_TOO_LARGE.code()));

        var maxUploadResponse = globalExceptionHandler.handleMaxUploadSizeExceeded(
                new MaxUploadSizeExceededException(10L * 1024 * 1024)
        );
        assertThat(maxUploadResponse.getStatusCode().value()).isEqualTo(413);
        assertThat(maxUploadResponse.getBody()).isNotNull();
        assertThat(maxUploadResponse.getBody().code()).isEqualTo(ErrorCode.MATERIAL_TOO_LARGE.code());

        // 2. Blank scanned PDF -> 0-Token MATERIAL_SCANNED_PDF_UNSUPPORTED, no retry
        byte[] blankPdfBytes = createBlankPdf();
        MockMultipartFile blankPdf = new MockMultipartFile("file", "scanned-blank.pdf", "application/pdf", blankPdfBytes);
        UploadedMaterial blankUploaded = uploadMaterial(token, enrollmentId, blankPdf, MaterialTag.LECTURE_NOTES, "扫描版讲义");

        assertThat(asyncJobWorker.pollAndProcessOnce("v1a-gate-worker")).isTrue();
        assertThat(aiPort.chatCallCount.get()).isZero();

        Material blankAfter = materialRepositoryPort.findById(blankUploaded.materialId()).orElseThrow();
        assertThat(blankAfter.parsingStatus()).isEqualTo(ParsingStatus.FAILED);
        assertThat(blankAfter.failureCode()).isEqualTo(ErrorCode.MATERIAL_SCANNED_PDF_UNSUPPORTED.code());

        AsyncJob blankJob = asyncJobRepositoryPort.findById(blankUploaded.jobId()).orElseThrow();
        assertThat(blankJob.attemptCount()).isEqualTo(1);
        assertThat(blankJob.status()).isNotEqualTo(JobStatus.PENDING);

        // 3. Fake/corrupted DOCX -> 0-Token MATERIAL_UNREADABLE_OR_CORRUPTED, no retry
        MockMultipartFile fakeDocx = new MockMultipartFile(
                "file",
                "fake-archive.docx",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "this is plain text disguised as a docx file".getBytes(StandardCharsets.UTF_8)
        );
        UploadedMaterial fakeUploaded = uploadMaterial(token, enrollmentId, fakeDocx, MaterialTag.LECTURE_NOTES, "伪造DOCX");

        assertThat(asyncJobWorker.pollAndProcessOnce("v1a-gate-worker")).isTrue();
        assertThat(aiPort.chatCallCount.get()).isZero();

        Material fakeAfter = materialRepositoryPort.findById(fakeUploaded.materialId()).orElseThrow();
        assertThat(fakeAfter.parsingStatus()).isEqualTo(ParsingStatus.FAILED);
        assertThat(fakeAfter.failureCode()).isEqualTo(ErrorCode.MATERIAL_UNREADABLE_OR_CORRUPTED.code());

        AsyncJob fakeJob = asyncJobRepositoryPort.findById(fakeUploaded.jobId()).orElseThrow();
        assertThat(fakeJob.attemptCount()).isEqualTo(1);
        assertThat(fakeJob.status()).isNotEqualTo(JobStatus.PENDING);
    }

    @Test
    void shouldAutoPassMatchingDocxAndResumeAwaitingConfirmPdfUsingParsedJsonSidecarWithoutReparsing() throws Exception {
        String token = registerAndLogin("flow_user", "flow@example.com");
        long enrollmentId = enroll(token, 1L);

        // Part A: Real DOCX + matching AI tag (>= 0.60) -> AUTO_PASSED -> DECOMPOSING -> EMBEDDING -> COMPLETED (.parsed.json cleaned)
        byte[] realDocxBytes = createRealDocx(
                "第一章 线性表与复杂度讲义",
                "数组在内存中连续存储，支持 O(1) 随机访问；链表通过指针串联节点，头插与已知前驱删除均为 O(1)。"
        );
        MockMultipartFile docxFile = new MockMultipartFile(
                "file",
                "chapter1-lecture.docx",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                realDocxBytes
        );
        aiPort.responder.set((sys, user) -> new MaterialIngestionGraph.ClassificationAiReply(
                MaterialTag.LECTURE_NOTES.name(),
                new BigDecimal("0.93"),
                "内容为系统化知识点讲解，属于讲义笔记"
        ));

        UploadedMaterial autoUploaded = uploadMaterial(token, enrollmentId, docxFile, MaterialTag.LECTURE_NOTES, "线性表讲义");
        assertThat(asyncJobWorker.pollAndProcessOnce("v1a-flow-worker")).isTrue();

        mockMvc.perform(get("/api/v1/materials/{id}", autoUploaded.materialId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.classificationStatus").value(ClassificationStatus.AUTO_PASSED.name()))
                .andExpect(jsonPath("$.data.confirmedTag").value(MaterialTag.LECTURE_NOTES.name()))
                .andExpect(jsonPath("$.data.parsingStatus").value(ParsingStatus.COMPLETED.name()));
        Material autoCompleted = materialRepositoryPort.findById(autoUploaded.materialId()).orElseThrow();
        assertThat(storagePort.exists(autoCompleted.storageUri() + MaterialIngestionGraph.PARSED_SIDECAR_SUFFIX)).isFalse();

        // Part B: Real PDF + mismatched AI tag -> AWAITING_CONFIRM -> immediate confirm-classification (v{newVer}) -> reuse .parsed.json (0 second parse!) -> COMPLETED
        parserPort.reset();
        aiPort.reset();

        byte[] realPdfBytes = createRealTextPdf(
                "Practice Exercise Set 1: Implement binary search tree insertion, deletion, and in-order traversal. Problem 2: Prove Dijkstra shortest path correctness for non-negative edge weights."
        );
        MockMultipartFile pdfFile = new MockMultipartFile("file", "quiz1.pdf", "application/pdf", realPdfBytes);
        aiPort.responder.set((sys, user) -> new MaterialIngestionGraph.ClassificationAiReply(
                MaterialTag.EXERCISE_SET.name(),
                new BigDecimal("0.88"),
                "文档包含练习题与证明题，应归类为练习题集"
        ));

        UploadedMaterial mismatchUploaded = uploadMaterial(token, enrollmentId, pdfFile, MaterialTag.LECTURE_NOTES, "数据结构习题集");
        assertThat(asyncJobWorker.pollAndProcessOnce("v1a-flow-worker")).isTrue();
        assertThat(parserPort.callCount.get()).isEqualTo(1);
        assertThat(aiPort.classifyCallCount.get()).isEqualTo(1);
        assertThat(aiPort.decomposeCallCount.get()).isZero();

        Material awaiting = materialRepositoryPort.findById(mismatchUploaded.materialId()).orElseThrow();
        assertThat(awaiting.classificationStatus()).isEqualTo(ClassificationStatus.AWAITING_CONFIRM);
        assertThat(awaiting.parsingStatus()).isEqualTo(ParsingStatus.AWAITING_CONFIRM);
        assertThat(awaiting.aiInferredTag()).isEqualTo(MaterialTag.EXERCISE_SET);
        assertThat(awaiting.confirmedTag()).isNull();
        assertThat(storagePort.exists(awaiting.storageUri() + MaterialIngestionGraph.PARSED_SIDECAR_SUFFIX)).isTrue();

        // Simulate immediate confirm-classification (even while v1 job could still be finishing!) -> new bizKey v{newVer}
        MvcResult confirmResult = mockMvc.perform(post("/api/v1/materials/{id}/confirm-classification", mismatchUploaded.materialId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"confirmedTag\":\"EXERCISE_SET\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.classificationStatus").value(ClassificationStatus.USER_CONFIRMED.name()))
                .andExpect(jsonPath("$.data.confirmedTag").value(MaterialTag.EXERCISE_SET.name()))
                .andExpect(jsonPath("$.data.parsingStatus").value(ParsingStatus.QUEUED.name()))
                .andReturn();

        JsonNode confirmBody = objectMapper.readTree(confirmResult.getResponse().getContentAsString()).get("data");
        long resumeJobId = confirmBody.get("jobId").asLong();
        int newVersionNo = confirmBody.get("versionNo").asInt();
        assertThat(resumeJobId).isGreaterThan(mismatchUploaded.jobId());
        assertThat(newVersionNo).isEqualTo(awaiting.versionNo() + 1);

        AsyncJob resumedJob = asyncJobRepositoryPort.findById(resumeJobId).orElseThrow();
        assertThat(resumedJob.bizKey()).isEqualTo("material:" + mismatchUploaded.materialId() + ":v" + newVersionNo);

        // Worker resumes -> MUST hit .parsed.json sidecar (parserPort NOT called again, Stage 2 classify NOT called again!) and complete Stage 3 + 4
        assertThat(asyncJobWorker.pollAndProcessOnce("v1a-resume-worker")).isTrue();
        assertThat(parserPort.callCount.get()).isEqualTo(1);
        assertThat(aiPort.classifyCallCount.get()).isEqualTo(1);
        assertThat(aiPort.decomposeCallCount.get()).isEqualTo(1);
        assertThat(aiPort.embedBatchCallCount.get()).isEqualTo(1);

        Material completed = materialRepositoryPort.findById(mismatchUploaded.materialId()).orElseThrow();
        assertThat(completed.classificationStatus()).isEqualTo(ClassificationStatus.USER_CONFIRMED);
        assertThat(completed.confirmedTag()).isEqualTo(MaterialTag.EXERCISE_SET);
        assertThat(completed.parsingStatus()).isEqualTo(ParsingStatus.COMPLETED);
        assertThat(storagePort.exists(completed.storageUri() + MaterialIngestionGraph.PARSED_SIDECAR_SUFFIX)).isFalse();
    }

    @Test
    void shouldMarkMaterialFailedViaOnDeadLetterOnRetryExhaustionAndLeaseExpiry() throws Exception {
        String token = registerAndLogin("dlq_mat_user", "dlq_mat@example.com");
        long enrollmentId = enroll(token, 1L);

        // Path 1: AI keeps timing out -> 3 attempts exhausted -> DEAD_LETTER -> onDeadLetter marks material FAILED
        aiPort.responder.set((sys, user) -> {
            throw new BizException(ErrorCode.AI_UPSTREAM_TIMEOUT, "DeepSeek read timed out");
        });
        MockMultipartFile md1 = new MockMultipartFile(
                "file",
                "dlq-retry.md",
                "text/markdown",
                "# 平衡树讲义\nAVL 树通过左旋与右旋维持任意节点左右子树高度差不超过 1，保证 O(log n) 查询性能。".getBytes(StandardCharsets.UTF_8)
        );
        UploadedMaterial uploaded1 = uploadMaterial(token, enrollmentId, md1, MaterialTag.LECTURE_NOTES, "AVL树讲义");

        for (int attempt = 1; attempt <= 3; attempt++) {
            jdbcTemplate.update("UPDATE async_jobs SET next_run_at = NOW() - INTERVAL '1 second' WHERE job_id = ?", uploaded1.jobId());
            assertThat(asyncJobWorker.pollAndProcessOnce("dlq-mat-worker")).isTrue();
        }

        AsyncJob deadJob1 = asyncJobRepositoryPort.findById(uploaded1.jobId()).orElseThrow();
        assertThat(deadJob1.status()).isEqualTo(JobStatus.DEAD_LETTER);

        Material failedMat1 = materialRepositoryPort.findById(uploaded1.materialId()).orElseThrow();
        assertThat(failedMat1.parsingStatus()).isEqualTo(ParsingStatus.FAILED);
        assertThat(failedMat1.failureCode()).isEqualTo(ErrorCode.AI_UPSTREAM_TIMEOUT.code());

        // Path 2: Worker crashes on last attempt -> reclaimExpiredLeases moves to DEAD_LETTER -> onDeadLetter marks material FAILED
        MockMultipartFile md2 = new MockMultipartFile(
                "file",
                "dlq-lease.md",
                "text/markdown",
                "# 图论最短路径\nDijkstra 算法使用优先队列按贪心策略逐步确定源点到其余各顶点的最短路径。".getBytes(StandardCharsets.UTF_8)
        );
        UploadedMaterial uploaded2 = uploadMaterial(token, enrollmentId, md2, MaterialTag.LECTURE_NOTES, "Dijkstra讲义");
        jdbcTemplate.update("UPDATE async_jobs SET max_attempts = 1 WHERE job_id = ?", uploaded2.jobId());
        assertThat(asyncJobRepositoryPort.claimNextPendingJob("crashed-v1a-worker", Duration.ofSeconds(60))).isPresent();
        jdbcTemplate.update("UPDATE async_jobs SET lease_until = NOW() - INTERVAL '15 seconds' WHERE job_id = ?", uploaded2.jobId());

        assertThat(asyncJobWorker.reclaimExpiredLeases()).isEqualTo(1);

        AsyncJob deadJob2 = asyncJobRepositoryPort.findById(uploaded2.jobId()).orElseThrow();
        assertThat(deadJob2.status()).isEqualTo(JobStatus.DEAD_LETTER);

        Material failedMat2 = materialRepositoryPort.findById(uploaded2.materialId()).orElseThrow();
        assertThat(failedMat2.parsingStatus()).isEqualTo(ParsingStatus.FAILED);
        assertThat(failedMat2.failureCode()).isEqualTo(ErrorCode.JOB_LEASE_EXPIRED.code());
    }

    @Test
    void shouldProtectSettledStatesFromDeadLetterAndPreventAwaitingConfirmRegressionOnCrashReentry() throws Exception {
        String token = registerAndLogin("guard_user", "guard@example.com");
        long enrollmentId = enroll(token, 1L);

        // Case 1: Material already reached COMPLETED -> dead-letter callback MUST NOT overwrite it to FAILED
        aiPort.responder.set((sys, user) -> new MaterialIngestionGraph.ClassificationAiReply(
                MaterialTag.LECTURE_NOTES.name(),
                new BigDecimal("0.95"),
                "标准讲义笔记"
        ));
        MockMultipartFile readyMd = new MockMultipartFile(
                "file",
                "ready-guard.md",
                "text/markdown",
                "# 堆与优先队列\n二叉堆是一棵完全二叉树，父节点优先级总是高于子节点，插入与弹出堆顶时间复杂度为 O(log n)。".getBytes(StandardCharsets.UTF_8)
        );
        UploadedMaterial readyUploaded = uploadMaterial(token, enrollmentId, readyMd, MaterialTag.LECTURE_NOTES, "堆讲义");
        assertThat(asyncJobWorker.pollAndProcessOnce("guard-worker-1")).isTrue();
        assertThat(materialRepositoryPort.findById(readyUploaded.materialId()).orElseThrow().parsingStatus())
                .isEqualTo(ParsingStatus.COMPLETED);

        // Simulate crash before markSucceeded on last attempt -> lease expiry moves job to DEAD_LETTER & calls onDeadLetter
        jdbcTemplate.update(
                "UPDATE async_jobs SET status = 'RUNNING', attempt_count = 3, max_attempts = 3, lease_until = NOW() - INTERVAL '10 seconds', locked_by = 'crashed-before-ack' WHERE job_id = ?",
                readyUploaded.jobId()
        );
        assertThat(asyncJobWorker.reclaimExpiredLeases()).isEqualTo(1);
        assertThat(asyncJobRepositoryPort.findById(readyUploaded.jobId()).orElseThrow().status())
                .isEqualTo(JobStatus.DEAD_LETTER);

        Material stillCompleted = materialRepositoryPort.findById(readyUploaded.materialId()).orElseThrow();
        assertThat(stillCompleted.parsingStatus()).isEqualTo(ParsingStatus.COMPLETED);
        assertThat(stillCompleted.failureCode()).isNull();

        // Case 2: Material already in AWAITING_CONFIRM -> crash re-entry MUST skip (0 AI calls, no EXTRACTING regression)
        // AND dead-letter callback MUST NOT overwrite AWAITING_CONFIRM to FAILED
        aiPort.reset();
        aiPort.responder.set((sys, user) -> new MaterialIngestionGraph.ClassificationAiReply(
                MaterialTag.EXERCISE_SET.name(),
                new BigDecimal("0.91"),
                "这是一套练习题"
        ));
        MockMultipartFile awaitingMd = new MockMultipartFile(
                "file",
                "awaiting-guard.md",
                "text/markdown",
                "# 练习题集\n1. 证明快速排序平均时间复杂度为 O(n log n)。\n2. 写出非递归中序遍历代码并分析空间复杂度。".getBytes(StandardCharsets.UTF_8)
        );
        UploadedMaterial awaitingUploaded = uploadMaterial(token, enrollmentId, awaitingMd, MaterialTag.LECTURE_NOTES, "待确认练习");
        assertThat(asyncJobWorker.pollAndProcessOnce("guard-worker-2")).isTrue();
        assertThat(aiPort.chatCallCount.get()).isEqualTo(1);

        Material awaitingBefore = materialRepositoryPort.findById(awaitingUploaded.materialId()).orElseThrow();
        assertThat(awaitingBefore.parsingStatus()).isEqualTo(ParsingStatus.AWAITING_CONFIRM);

        // Re-entering MaterialIngestionGraph after crash before markSucceeded MUST NOT regress status or call AI again
        materialIngestionGraph.execute(awaitingUploaded.materialId());
        assertThat(aiPort.chatCallCount.get()).isEqualTo(1);
        Material awaitingAfterReentry = materialRepositoryPort.findById(awaitingUploaded.materialId()).orElseThrow();
        assertThat(awaitingAfterReentry.parsingStatus()).isEqualTo(ParsingStatus.AWAITING_CONFIRM);
        assertThat(awaitingAfterReentry.versionNo()).isEqualTo(awaitingBefore.versionNo());

        // Lease expiry into DEAD_LETTER MUST NOT overwrite AWAITING_CONFIRM to FAILED
        jdbcTemplate.update(
                "UPDATE async_jobs SET status = 'RUNNING', attempt_count = 3, max_attempts = 3, lease_until = NOW() - INTERVAL '10 seconds', locked_by = 'crashed-before-ack' WHERE job_id = ?",
                awaitingUploaded.jobId()
        );
        assertThat(asyncJobWorker.reclaimExpiredLeases()).isEqualTo(1);

        Material stillAwaiting = materialRepositoryPort.findById(awaitingUploaded.materialId()).orElseThrow();
        assertThat(stillAwaiting.parsingStatus()).isEqualTo(ParsingStatus.AWAITING_CONFIRM);
        assertThat(stillAwaiting.failureCode()).isNull();
    }

    @Test
    void shouldShortCircuitClassifyOnCasConflictAndStrictlyCapMultiBlockDocxAt200kChars() throws Exception {
        String token = registerAndLogin("cas_cap_user", "cas_cap@example.com");
        long enrollmentId = enroll(token, 1L);

        // Part A: Concurrent version bump between extract_and_gate and classify_and_triage MUST short-circuit without calling AiPort
        MockMultipartFile md = new MockMultipartFile(
                "file",
                "cas-conflict.md",
                "text/markdown",
                "# 操作系统进程调度\n时间片轮转算法为每个就绪进程分配固定时间片，兼顾响应时间与公平性，避免饥饿现象。".getBytes(StandardCharsets.UTF_8)
        );
        UploadedMaterial uploaded = uploadMaterial(token, enrollmentId, md, MaterialTag.LECTURE_NOTES, "进程调度讲义");
        parserPort.afterExtractHook.set(() ->
                jdbcTemplate.update("UPDATE materials SET version_no = version_no + 1 WHERE material_id = ?", uploaded.materialId())
        );

        assertThat(asyncJobWorker.pollAndProcessOnce("cas-worker")).isTrue();
        assertThat(aiPort.chatCallCount.get()).isZero();
        Material afterCasSkip = materialRepositoryPort.findById(uploaded.materialId()).orElseThrow();
        assertThat(afterCasSkip.parsingStatus()).isEqualTo(ParsingStatus.EXTRACTING);

        // Part B: Multi-paragraph DOCX exceeding 200,000 chars MUST strictly truncate to <= 200,000 chars (no off-by-1)
        String block1 = generatePseudoRandomText(120_000, 42L);
        String block2 = generatePseudoRandomText(120_000, 99L);
        byte[] largeDocxBytes = createRealDocx(block1, block2);
        ParsedDocument parsed = parserPort.extract(MaterialFileType.DOCX, new ByteArrayInputStream(largeDocxBytes));
        assertThat(parsed.truncated()).isTrue();
        assertThat(parsed.totalChars()).isEqualTo(ApacheDocumentParserAdapter.MAX_EXTRACTED_CHARS);
        assertThat(parsed.fullText().length()).isEqualTo(ApacheDocumentParserAdapter.MAX_EXTRACTED_CHARS);
    }

    private static String generatePseudoRandomText(int length, long seed) {
        String alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789 ";
        Random random = new Random(seed);
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        return sb.toString().trim().length() == length
                ? sb.toString()
                : "X" + sb.substring(1, length - 1) + "Z";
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
                .andExpect(jsonPath("$.data.classificationStatus").value(ClassificationStatus.PENDING_CHECK.name()))
                .andExpect(jsonPath("$.data.parsingStatus").value(ParsingStatus.QUEUED.name()))
                .andReturn();
        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).get("data");
        return new UploadedMaterial(data.get("materialId").asLong(), data.get("jobId").asLong());
    }

    private long countFilesUnderEnrollment(long enrollmentId) throws IOException {
        Path dir = storageTempDir.resolve("materials").resolve(Long.toString(enrollmentId));
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        try (Stream<Path> stream = Files.list(dir)) {
            return stream.filter(Files::isRegularFile).count();
        }
    }

    private static byte[] createBlankPdf() throws IOException {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.addPage(new PDPage());
            doc.save(out);
            return out.toByteArray();
        }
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

    private static byte[] createRealDocx(String heading, String body) throws IOException {
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XWPFParagraph p1 = doc.createParagraph();
            p1.createRun().setText(heading);
            XWPFParagraph p2 = doc.createParagraph();
            p2.createRun().setText(body);
            doc.write(out);
            return out.toByteArray();
        }
    }

    private record UploadedMaterial(long materialId, long jobId) {
    }
}
