package com.zxh.infrastructure;

import com.zxh.application.job.AsyncJobWorker;
import com.zxh.application.material.MaterialIngestionGraph;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.common.NodeType;
import com.zxh.domain.course.PersonalExtensionMountType;
import com.zxh.domain.material.ClassificationStatus;
import com.zxh.domain.material.ConceptCandidateStatus;
import com.zxh.domain.material.Material;
import com.zxh.domain.material.MaterialItemType;
import com.zxh.domain.material.MaterialTag;
import com.zxh.domain.material.NodeRelationSource;
import com.zxh.domain.material.ParsingStatus;
import com.zxh.domain.port.AiPort;
import com.zxh.domain.port.MaterialRepositoryPort;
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

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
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
class V1c1CextAndKnowledgeTreeIntegrationTest {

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

    static final class ControllableV1c1AiPort implements AiPort {
        final AtomicReference<BiFunction<String, String, MaterialIngestionGraph.DecomposeAiReply>> decomposeResponder =
                new AtomicReference<>(defaultDecomposeResponder());
        final AtomicReference<Function<List<String>, List<float[]>>> embedBatchResponder =
                new AtomicReference<>(texts -> texts.stream().map(V1c1CextAndKnowledgeTreeIntegrationTest::topicVector).toList());

        @Override
        @SuppressWarnings("unchecked")
        public <T> T chatForObject(String systemPrompt, String userPrompt, Class<T> responseType) {
            if (responseType == MaterialIngestionGraph.ClassificationAiReply.class) {
                return (T) new MaterialIngestionGraph.ClassificationAiReply(
                        MaterialTag.LECTURE_NOTES.name(),
                        new BigDecimal("0.95"),
                        "计算机核心课程讲义"
                );
            }
            if (responseType == MaterialIngestionGraph.DecomposeAiReply.class) {
                return (T) decomposeResponder.get().apply(systemPrompt, userPrompt);
            }
            throw new UnsupportedOperationException("Unexpected responseType: " + responseType);
        }

        @Override
        public List<float[]> embedBatch(List<String> texts) {
            return embedBatchResponder.get().apply(texts);
        }

        @Override
        public String embeddingModelVersion() {
            return "stub-bge-m3-v1c1";
        }

        void reset() {
            decomposeResponder.set(defaultDecomposeResponder());
            embedBatchResponder.set(texts -> texts.stream().map(V1c1CextAndKnowledgeTreeIntegrationTest::topicVector).toList());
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
    }

    @TestConfiguration
    static class V1c1TestAiConfig {

        @Bean
        @Primary
        ControllableV1c1AiPort controllableV1c1AiPort() {
            return new ControllableV1c1AiPort();
        }
    }

    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    private final AsyncJobWorker asyncJobWorker;
    private final MaterialRepositoryPort materialRepositoryPort;
    private final ControllableV1c1AiPort aiPort;

    @Autowired
    V1c1CextAndKnowledgeTreeIntegrationTest(
            MockMvc mockMvc,
            ObjectMapper objectMapper,
            JdbcTemplate jdbcTemplate,
            StringRedisTemplate redisTemplate,
            AsyncJobWorker asyncJobWorker,
            MaterialRepositoryPort materialRepositoryPort,
            ControllableV1c1AiPort aiPort
    ) {
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
        this.asyncJobWorker = asyncJobWorker;
        this.materialRepositoryPort = materialRepositoryPort;
        this.aiPort = aiPort;
    }

    @BeforeEach
    void resetWorkspace() {
        jdbcTemplate.execute(
                "TRUNCATE TABLE personal_extension_nodes, materials, student_enrollments, async_jobs, users RESTART IDENTITY CASCADE"
        );
        Set<String> keys = redisTemplate.keys("zxh:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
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
    void shouldEnforceV6DatabaseConstraintsUniqueActiveTitleAndResolvedExtNodeForeignKey() throws Exception {
        String token = registerAndLogin("v6_ck_user", "v6_ck@example.com");
        long enrollmentId = enroll(token, 1L);
        long studentId = jdbcTemplate.queryForObject(
                "SELECT student_id FROM student_enrollments WHERE enrollment_id = ?",
                Long.class,
                enrollmentId
        );

        // 1. ON_COURSE_NODE without anchor_course_node_id -> ck_personal_ext_nodes_mount_anchor
        assertThatThrownBy(() -> jdbcTemplate.update(
                """
                INSERT INTO personal_extension_nodes
                    (enrollment_id, student_id, title, mount_type, anchor_course_node_id)
                VALUES (?, ?, 'Bad On Course', 'ON_COURSE_NODE', NULL)
                """,
                enrollmentId, studentId
        ))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_personal_ext_nodes_mount_anchor");

        // 2. INDEPENDENT_ROOT with non-null anchor_course_node_id -> ck_personal_ext_nodes_mount_anchor
        assertThatThrownBy(() -> jdbcTemplate.update(
                """
                INSERT INTO personal_extension_nodes
                    (enrollment_id, student_id, title, mount_type, anchor_course_node_id)
                VALUES (?, ?, 'Bad Independent', 'INDEPENDENT_ROOT', 2)
                """,
                enrollmentId, studentId
        ))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_personal_ext_nodes_mount_anchor");

        // 3. is_archived = TRUE without archived_at -> ck_personal_ext_nodes_archived_at
        assertThatThrownBy(() -> jdbcTemplate.update(
                """
                INSERT INTO personal_extension_nodes
                    (enrollment_id, student_id, title, mount_type, anchor_course_node_id, is_archived, archived_at)
                VALUES (?, ?, 'Bad Archived', 'INDEPENDENT_ROOT', NULL, TRUE, NULL)
                """,
                enrollmentId, studentId
        ))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_personal_ext_nodes_archived_at");

        // 4. uq_personal_ext_nodes_active_title blocks duplicate active normalized titles in same enrollment
        Long firstExtId = jdbcTemplate.queryForObject(
                """
                INSERT INTO personal_extension_nodes
                    (enrollment_id, student_id, title, mount_type, anchor_course_node_id)
                VALUES (?, ?, '  Skip List 跳表  ', 'ON_COURSE_NODE', 2)
                RETURNING ext_node_id
                """,
                Long.class,
                enrollmentId, studentId
        );
        assertThat(firstExtId).isNotNull();

        assertThatThrownBy(() -> jdbcTemplate.update(
                """
                INSERT INTO personal_extension_nodes
                    (enrollment_id, student_id, title, mount_type, anchor_course_node_id)
                VALUES (?, ?, 'skip list 跳表', 'INDEPENDENT_ROOT', NULL)
                """,
                enrollmentId, studentId
        ))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("uq_personal_ext_nodes_active_title");

        // Once soft-archived, creating a new active node with the same title succeeds
        jdbcTemplate.update(
                "UPDATE personal_extension_nodes SET is_archived = TRUE, archived_at = NOW() WHERE ext_node_id = ?",
                firstExtId
        );
        Long recreatedId = jdbcTemplate.queryForObject(
                """
                INSERT INTO personal_extension_nodes
                    (enrollment_id, student_id, title, mount_type, anchor_course_node_id)
                VALUES (?, ?, 'skip list 跳表', 'INDEPENDENT_ROOT', NULL)
                RETURNING ext_node_id
                """,
                Long.class,
                enrollmentId, studentId
        );
        assertThat(recreatedId).isNotNull().isNotEqualTo(firstExtId);

        // 5. fk_concept_candidates_resolved_ext_node rejects non-existent resolved_ext_node_id
        UploadedMaterial mat = uploadMaterial(
                token,
                enrollmentId,
                "fk-check.md",
                "# 外键验证\n验证 V6 对 concept_candidates.resolved_ext_node_id 补齐的外键约束。",
                "外键测试"
        );
        assertThatThrownBy(() -> jdbcTemplate.update(
                """
                INSERT INTO concept_candidates
                    (enrollment_id, student_id, source_material_id, suggested_title, status, resolved_ext_node_id)
                VALUES (?, ?, ?, 'Missing Ref', 'CONFIRMED', 999999)
                """,
                enrollmentId, studentId, mat.materialId()
        ))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("fk_concept_candidates_resolved_ext_node");
    }

    @Test
    void shouldAdoptCandidatesReuseSameNameAcrossMaterialsBackMountAndServeTreeItemsAndHybridSearch() throws Exception {
        String token = registerAndLogin("cext_alice", "cext_alice@example.com");
        long enrollmentId = enroll(token, 1L);

        // Material 1: produces 2 out-of-syllabus candidates (Skip List + LSM-Tree)
        aiPort.decomposeResponder.set((sys, user) -> new MaterialIngestionGraph.DecomposeAiReply(
                List.of(new MaterialIngestionGraph.DecomposeItemPlan(
                        MaterialItemType.CONTENT_SECTION.name(),
                        0,
                        0,
                        false,
                        List.of(2L),
                        List.of(
                                new MaterialIngestionGraph.ConceptCandidatePlan(
                                        "Skip List 跳表",
                                        "多层有序链表概率平衡结构，用于 Redis ZSet"
                                ),
                                new MaterialIngestionGraph.ConceptCandidatePlan(
                                        "LSM-Tree 存储引擎",
                                        "顺序写日志结构合并树，RocksDB 与 LevelDB 核心结构"
                                )
                        )
                ))
        ));
        UploadedMaterial mat1 = uploadMaterial(
                token,
                enrollmentId,
                "mat1-skiplist.md",
                "# 跳表与存储引擎笔记\nSkip List 跳表通过多层链表实现 O(log n) 范围查找；LSM-Tree 通过顺序写盘显著提升写吞吐。",
                "跳表与LSM笔记"
        );
        assertThat(asyncJobWorker.pollAndProcessOnce("v1c1-worker")).isTrue();
        assertThat(materialRepositoryPort.findById(mat1.materialId()).orElseThrow().parsingStatus())
                .isEqualTo(ParsingStatus.COMPLETED);

        // Material 2: produces a cross-material same-name candidate ("  skip list 跳表  ") with different case/whitespace
        aiPort.decomposeResponder.set((sys, user) -> new MaterialIngestionGraph.DecomposeAiReply(
                List.of(new MaterialIngestionGraph.DecomposeItemPlan(
                        MaterialItemType.CONTENT_SECTION.name(),
                        0,
                        0,
                        false,
                        List.of(5L),
                        List.of(new MaterialIngestionGraph.ConceptCandidatePlan(
                                "  skip list 跳表  ",
                                "Redis 跳表源码与层高随机算法分析"
                        ))
                ))
        ));
        UploadedMaterial mat2 = uploadMaterial(
                token,
                enrollmentId,
                "mat2-redis-zset.md",
                "# Redis ZSet 跳表实战\nRedis 使用 Skip List 跳表结合哈希表同时实现 O(1) 单点查分与 O(log n) 区间排名。",
                "Redis跳表实战"
        );
        assertThat(asyncJobWorker.pollAndProcessOnce("v1c1-worker")).isTrue();
        assertThat(materialRepositoryPort.findById(mat2.materialId()).orElseThrow().parsingStatus())
                .isEqualTo(ParsingStatus.COMPLETED);

        // Fetch PENDING candidates -> 3 candidates total (2 from mat1, 1 from mat2)
        JsonNode pendingCandidates = listPendingCandidates(token, enrollmentId);
        assertThat(pendingCandidates.size()).isEqualTo(3);

        long skipListCand1 = findCandidateId(pendingCandidates, mat1.materialId(), "Skip List 跳表");
        long lsmCand1 = findCandidateId(pendingCandidates, mat1.materialId(), "LSM-Tree 存储引擎");
        long skipListCand2 = findCandidateId(pendingCandidates, mat2.materialId(), "skip list 跳表");

        // 1. Adopt mat1's Skip List as ON_COURSE_NODE(anchor=2) with blank title (verifies fallback to candidate.suggestedTitle)
        MvcResult adoptSkip1Res = mockMvc.perform(post(
                        "/api/v1/enrollments/{eId}/concept-candidates/{cId}/adopt",
                        enrollmentId,
                        skipListCand1
                )
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"mountType":"ON_COURSE_NODE","anchorCourseNodeId":2,"title":"   "}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.status").value(ConceptCandidateStatus.CONFIRMED.name()))
                .andExpect(jsonPath("$.data.reusedExistingNode").value(false))
                .andExpect(jsonPath("$.data.sourceItemMounted").value(true))
                .andExpect(jsonPath("$.data.extensionNode.title").value("Skip List 跳表"))
                .andExpect(jsonPath("$.data.extensionNode.mountType").value(PersonalExtensionMountType.ON_COURSE_NODE.name()))
                .andExpect(jsonPath("$.data.extensionNode.anchorCourseNodeId").value(2))
                .andReturn();
        long skipExtNodeId = objectMapper.readTree(adoptSkip1Res.getResponse().getContentAsString())
                .get("data").get("resolvedExtNodeId").asLong();
        assertThat(skipExtNodeId).isPositive();

        // Verify material_item_node_refs back-mount row in real PG16
        Integer backMountedCount1 = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM material_item_node_refs
                WHERE enrollment_id = ?
                  AND target_node_type = 'PERSONAL_EXT_NODE'
                  AND target_node_id = ?
                  AND relation_source = 'USER_ADJUSTED'
                """,
                Integer.class,
                enrollmentId, skipExtNodeId
        );
        assertThat(backMountedCount1).isEqualTo(1);

        // 2. Adopt mat1's LSM-Tree as INDEPENDENT_ROOT
        MvcResult adoptLsmRes = mockMvc.perform(post(
                        "/api/v1/enrollments/{eId}/concept-candidates/{cId}/adopt",
                        enrollmentId,
                        lsmCand1
                )
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"mountType":"INDEPENDENT_ROOT","title":"LSM-Tree 存储引擎"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value(ConceptCandidateStatus.CONFIRMED.name()))
                .andExpect(jsonPath("$.data.reusedExistingNode").value(false))
                .andExpect(jsonPath("$.data.sourceItemMounted").value(true))
                .andExpect(jsonPath("$.data.extensionNode.mountType").value(PersonalExtensionMountType.INDEPENDENT_ROOT.name()))
                .andReturn();
        long lsmExtNodeId = objectMapper.readTree(adoptLsmRes.getResponse().getContentAsString())
                .get("data").get("resolvedExtNodeId").asLong();

        // 3. Adopt mat2's same-name "skip list 跳表" -> MUST reuse existing skipExtNodeId & back-mount mat2's source_item_id!
        mockMvc.perform(post(
                        "/api/v1/enrollments/{eId}/concept-candidates/{cId}/adopt",
                        enrollmentId,
                        skipListCand2
                )
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"mountType":"ON_COURSE_NODE","anchorCourseNodeId":2}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value(ConceptCandidateStatus.CONFIRMED.name()))
                .andExpect(jsonPath("$.data.resolvedExtNodeId").value(skipExtNodeId))
                .andExpect(jsonPath("$.data.reusedExistingNode").value(true))
                .andExpect(jsonPath("$.data.sourceItemMounted").value(true));

        // Zero twin C_Ext rows: still only 2 personal_extension_nodes in enrollment
        Integer totalExtNodes = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM personal_extension_nodes WHERE enrollment_id = ?",
                Integer.class,
                enrollmentId
        );
        assertThat(totalExtNodes).isEqualTo(2);

        // Both mat1 and mat2 items are now back-mounted to skipExtNodeId
        Integer backMountedCount2 = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*) FROM material_item_node_refs
                WHERE enrollment_id = ?
                  AND target_node_type = 'PERSONAL_EXT_NODE'
                  AND target_node_id = ?
                """,
                Integer.class,
                enrollmentId, skipExtNodeId
        );
        assertThat(backMountedCount2).isEqualTo(2);

        // 4. GET /api/v1/materials/{mat1Id}/items -> PERSONAL_EXT_NODE title properly backfilled!
        MvcResult itemsRes = mockMvc.perform(get("/api/v1/materials/{id}/items", mat1.materialId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode mat1Items = objectMapper.readTree(itemsRes.getResponse().getContentAsString()).get("data");
        assertThat(mat1Items.size()).isEqualTo(1);
        JsonNode mountedNodes = mat1Items.get(0).get("mountedNodes");
        boolean foundSkipExt = false;
        boolean foundLsmExt = false;
        for (JsonNode mn : mountedNodes) {
            if (NodeType.PERSONAL_EXT_NODE.name().equals(mn.get("targetNodeType").asText())) {
                long targetId = mn.get("targetNodeId").asLong();
                assertThat(mn.get("courseNodeType").isNull()).isTrue();
                assertThat(mn.get("relationSource").asText()).isEqualTo(NodeRelationSource.USER_ADJUSTED.name());
                if (targetId == skipExtNodeId) {
                    assertThat(mn.get("title").asText()).isEqualTo("Skip List 跳表");
                    foundSkipExt = true;
                } else if (targetId == lsmExtNodeId) {
                    assertThat(mn.get("title").asText()).isEqualTo("LSM-Tree 存储引擎");
                    foundLsmExt = true;
                }
            }
        }
        assertThat(foundSkipExt).isTrue();
        assertThat(foundLsmExt).isTrue();

        // 5. POST /api/v1/enrollments/{enrollmentId}/materials/search filtered by PERSONAL_EXT_NODE
        MvcResult searchRes = mockMvc.perform(post("/api/v1/enrollments/{id}/materials/search", enrollmentId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"query":"Skip List 跳表","topK":5,"targetNodeType":"PERSONAL_EXT_NODE","targetNodeId":%d}
                                """.formatted(skipExtNodeId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andReturn();
        JsonNode hits = objectMapper.readTree(searchRes.getResponse().getContentAsString()).get("data").get("hits");
        assertThat(hits.size()).isEqualTo(2);
        for (JsonNode hit : hits) {
            assertThat(toLongList(hit.get("mountedExtensionNodeIds"))).contains(skipExtNodeId);
            assertThat(hit.get("chunkText").asText()).contains("跳表");
        }

        // 6. GET /api/v1/enrollments/{enrollmentId}/knowledge-tree -> accurate hierarchy, single-layer C_Ext, counts, UNASSESSED
        MvcResult treeRes = mockMvc.perform(get("/api/v1/enrollments/{id}/knowledge-tree", enrollmentId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.enrollmentId").value(enrollmentId))
                .andExpect(jsonPath("$.data.courseInstanceId").value(1))
                .andReturn();
        JsonNode tree = objectMapper.readTree(treeRes.getResponse().getContentAsString()).get("data");

        JsonNode node2 = findCourseNodeInTree(tree.get("courseNodes"), 2L);
        assertThat(node2).isNotNull();
        assertThat(node2.get("mountedItemCount").asInt()).isEqualTo(1);
        assertThat(node2.get("masteryLevel").asText()).isEqualTo("UNASSESSED");
        assertThat(node2.get("extensionNodes").size()).isEqualTo(1);
        JsonNode skipTreeExt = node2.get("extensionNodes").get(0);
        assertThat(skipTreeExt.get("extNodeId").asLong()).isEqualTo(skipExtNodeId);
        assertThat(skipTreeExt.get("title").asText()).isEqualTo("Skip List 跳表");
        assertThat(skipTreeExt.get("mountedItemCount").asInt()).isEqualTo(2);
        assertThat(skipTreeExt.get("masteryLevel").asText()).isEqualTo("UNASSESSED");

        JsonNode independentNodes = tree.get("independentExtensionNodes");
        assertThat(independentNodes.size()).isEqualTo(1);
        assertThat(independentNodes.get(0).get("extNodeId").asLong()).isEqualTo(lsmExtNodeId);
        assertThat(independentNodes.get(0).get("title").asText()).isEqualTo("LSM-Tree 存储引擎");
        assertThat(independentNodes.get(0).get("mountedItemCount").asInt()).isEqualTo(1);
        assertThat(independentNodes.get(0).get("masteryLevel").asText()).isEqualTo("UNASSESSED");

        // 7. GET /api/v1/enrollments/{enrollmentId}/materials -> returns both materials in descending order with full status
        MvcResult materialsRes = mockMvc.perform(get("/api/v1/enrollments/{id}/materials", enrollmentId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andReturn();
        JsonNode materialsList = objectMapper.readTree(materialsRes.getResponse().getContentAsString()).get("data");
        assertThat(materialsList.size()).isEqualTo(2);
        assertThat(materialsList.get(0).get("materialId").asLong()).isEqualTo(mat2.materialId());
        assertThat(materialsList.get(1).get("materialId").asLong()).isEqualTo(mat1.materialId());
        for (JsonNode m : materialsList) {
            assertThat(m.get("parsingStatus").asText()).isEqualTo(ParsingStatus.COMPLETED.name());
            assertThat(m.get("classificationStatus").asText()).isEqualTo(ClassificationStatus.AUTO_PASSED.name());
            assertThat(m.get("confirmedTag").asText()).isEqualTo(MaterialTag.LECTURE_NOTES.name());
        }
    }

    @Test
    void shouldValidateAdoptBoundariesFallbackOrphanArchivedAnchorAndSerializeConcurrentAdopt() throws Exception {
        String token = registerAndLogin("edge_user", "edge@example.com");
        long enrollmentId = enroll(token, 1L);

        aiPort.decomposeResponder.set((sys, user) -> new MaterialIngestionGraph.DecomposeAiReply(
                List.of(new MaterialIngestionGraph.DecomposeItemPlan(
                        MaterialItemType.CONTENT_SECTION.name(),
                        0,
                        0,
                        false,
                        List.of(2L),
                        List.of(
                                new MaterialIngestionGraph.ConceptCandidatePlan(
                                        "Consistent Hashing 一致性哈希",
                                        "分布式缓存节点缩扩容低迁移率哈希环"
                                ),
                                new MaterialIngestionGraph.ConceptCandidatePlan(
                                        "B+ Tree 索引结构",
                                        "数据库范围查询友好型多路平衡树"
                                )
                        )
                ))
        ));
        UploadedMaterial mat = uploadMaterial(
                token,
                enrollmentId,
                "edge-cases.md",
                "# 边界与并发测试讲义\n一致性哈希环减少节点变更时的数据迁移，B+树叶子节点通过双向链表串联支持高效范围扫描。",
                "边界测试讲义"
        );
        assertThat(asyncJobWorker.pollAndProcessOnce("v1c1-edge-worker")).isTrue();
        JsonNode candidates = listPendingCandidates(token, enrollmentId);
        long concurrentCandId = findCandidateId(candidates, mat.materialId(), "Consistent Hashing 一致性哈希");
        long orphanCandId = findCandidateId(candidates, mat.materialId(), "B+ Tree 索引结构");

        // 1. Parameter boundary validation -> 400 BAD_REQUEST (never PG 500!)
        // Missing mountType
        mockMvc.perform(post("/api/v1/enrollments/{eId}/concept-candidates/{cId}/adopt", enrollmentId, concurrentCandId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"anchorCourseNodeId\":2}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.BAD_REQUEST.code()));

        // title > 200 chars -> 400 BAD_REQUEST
        String over200Title = "A".repeat(201);
        mockMvc.perform(post("/api/v1/enrollments/{eId}/concept-candidates/{cId}/adopt", enrollmentId, concurrentCandId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"mountType":"INDEPENDENT_ROOT","title":"%s"}
                                """.formatted(over200Title)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.BAD_REQUEST.code()));

        // ON_COURSE_NODE missing anchorCourseNodeId -> 400
        mockMvc.perform(post("/api/v1/enrollments/{eId}/concept-candidates/{cId}/adopt", enrollmentId, concurrentCandId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mountType\":\"ON_COURSE_NODE\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.BAD_REQUEST.code()));

        // INDEPENDENT_ROOT with non-null anchorCourseNodeId -> 400
        mockMvc.perform(post("/api/v1/enrollments/{eId}/concept-candidates/{cId}/adopt", enrollmentId, concurrentCandId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mountType\":\"INDEPENDENT_ROOT\",\"anchorCourseNodeId\":2}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.BAD_REQUEST.code()));

        // Non-existent anchorCourseNodeId -> 400
        mockMvc.perform(post("/api/v1/enrollments/{eId}/concept-candidates/{cId}/adopt", enrollmentId, concurrentCandId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mountType\":\"ON_COURSE_NODE\",\"anchorCourseNodeId\":999999}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.BAD_REQUEST.code()));

        // 2. Multi-threaded concurrent POST /adopt on the same candidateId -> exactly 1x 200 OK & Nx 409 CONFLICT
        int threads = 6;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<Integer>> tasks = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                tasks.add(() -> {
                    ready.countDown();
                    start.await();
                    MvcResult res = mockMvc.perform(post(
                                    "/api/v1/enrollments/{eId}/concept-candidates/{cId}/adopt",
                                    enrollmentId,
                                    concurrentCandId
                            )
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"mountType\":\"INDEPENDENT_ROOT\"}"))
                            .andReturn();
                    return res.getResponse().getStatus();
                });
            }
            List<Future<Integer>> futures = new ArrayList<>();
            for (Callable<Integer> task : tasks) {
                futures.add(pool.submit(task));
            }
            ready.await();
            start.countDown();

            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> future : futures) {
                statuses.add(future.get());
            }
            assertThat(statuses.stream().filter(s -> s == 200).count()).isEqualTo(1);
            assertThat(statuses.stream().filter(s -> s == 409).count()).isEqualTo(threads - 1);
        } finally {
            pool.shutdownNow();
        }

        Integer extCountForConcurrent = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM personal_extension_nodes WHERE enrollment_id = ? AND lower(btrim(title)) = lower(?)",
                Integer.class,
                enrollmentId, "Consistent Hashing 一致性哈希"
        );
        assertThat(extCountForConcurrent).isEqualTo(1);

        // 3. Orphan anchor fallback: insert temporary B0 course node, anchor C_Ext on it, then soft-archive the course node
        Long tempCourseNodeId = jdbcTemplate.queryForObject(
                """
                INSERT INTO course_nodes (course_instance_id, parent_course_node_id, node_type, title, description, sort_order)
                VALUES (1, 4, 'KNOWLEDGE_POINT', '临时测试知识点', '用于验证孤儿锚点兜底', 99)
                RETURNING course_node_id
                """,
                Long.class
        );
        assertThat(tempCourseNodeId).isNotNull();
        try {
            MvcResult adoptOrphanRes = mockMvc.perform(post(
                            "/api/v1/enrollments/{eId}/concept-candidates/{cId}/adopt",
                            enrollmentId,
                            orphanCandId
                    )
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"mountType":"ON_COURSE_NODE","anchorCourseNodeId":%d}
                                    """.formatted(tempCourseNodeId)))
                    .andExpect(status().isOk())
                    .andReturn();
            long orphanExtNodeId = objectMapper.readTree(adoptOrphanRes.getResponse().getContentAsString())
                    .get("data").get("resolvedExtNodeId").asLong();

            // Soft-archive the anchor course node -> active C_Ext MUST fall back into independentExtensionNodes (zero NPE, zero drop!)
            jdbcTemplate.update(
                    "UPDATE course_nodes SET is_archived = TRUE, archived_at = NOW() WHERE course_node_id = ?",
                    tempCourseNodeId
            );

            MvcResult treeRes = mockMvc.perform(get("/api/v1/enrollments/{id}/knowledge-tree", enrollmentId)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode tree = objectMapper.readTree(treeRes.getResponse().getContentAsString()).get("data");
            assertThat(findCourseNodeInTree(tree.get("courseNodes"), tempCourseNodeId)).isNull();

            List<Long> independentIds = new ArrayList<>();
            for (JsonNode ext : tree.get("independentExtensionNodes")) {
                independentIds.add(ext.get("extNodeId").asLong());
            }
            assertThat(independentIds).contains(orphanExtNodeId);
        } finally {
            // Clean up dependent rows first, then remove temporary course node so B0 seed stays pristine
            jdbcTemplate.update("DELETE FROM concept_candidates WHERE enrollment_id = ?", enrollmentId);
            jdbcTemplate.update("DELETE FROM personal_extension_nodes WHERE enrollment_id = ?", enrollmentId);
            jdbcTemplate.update("DELETE FROM course_nodes WHERE course_node_id = ?", tempCourseNodeId);
        }
    }

    @Test
    void shouldHandleIgnoreSoftArchiveIdempotencyHistoricalTitlePreservationAndCrossUserIdor() throws Exception {
        String tokenA = registerAndLogin("sec_alice", "sec_alice@example.com");
        String tokenB = registerAndLogin("sec_bob", "sec_bob@example.com");
        long enrollmentA = enroll(tokenA, 1L);
        long enrollmentB = enroll(tokenB, 1L);

        aiPort.decomposeResponder.set((sys, user) -> new MaterialIngestionGraph.DecomposeAiReply(
                List.of(new MaterialIngestionGraph.DecomposeItemPlan(
                        MaterialItemType.CONTENT_SECTION.name(),
                        0,
                        0,
                        false,
                        List.of(2L),
                        List.of(
                                new MaterialIngestionGraph.ConceptCandidatePlan(
                                        "HyperLogLog 基数估算",
                                        "概率型极低内存 UV 统计结构"
                                ),
                                new MaterialIngestionGraph.ConceptCandidatePlan(
                                        "Count-Min Sketch 频率估算",
                                        "流式大数据近似频次统计结构"
                                )
                        )
                ))
        ));
        UploadedMaterial matA = uploadMaterial(
                tokenA,
                enrollmentA,
                "probabilistic-ds.md",
                "# 概率数据结构讲义\nHyperLogLog 以 12KB 内存估算亿级去重基数；Count-Min Sketch 使用多哈希行估算数据流频次。",
                "概率数据结构"
        );
        assertThat(asyncJobWorker.pollAndProcessOnce("v1c1-sec-worker")).isTrue();

        JsonNode candidates = listPendingCandidates(tokenA, enrollmentA);
        long adoptCandId = findCandidateId(candidates, matA.materialId(), "HyperLogLog 基数估算");
        long ignoreCandId = findCandidateId(candidates, matA.materialId(), "Count-Min Sketch 频率估算");

        // 1. Ignore flow: PENDING -> IGNORED; repeat ignore or subsequent adopt -> 409 CONFLICT
        mockMvc.perform(post("/api/v1/enrollments/{eId}/concept-candidates/{cId}/ignore", enrollmentA, ignoreCandId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value(ConceptCandidateStatus.IGNORED.name()));

        mockMvc.perform(post("/api/v1/enrollments/{eId}/concept-candidates/{cId}/ignore", enrollmentA, ignoreCandId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCode.CONFLICT.code()));

        mockMvc.perform(post("/api/v1/enrollments/{eId}/concept-candidates/{cId}/adopt", enrollmentA, ignoreCandId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mountType\":\"INDEPENDENT_ROOT\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ErrorCode.CONFLICT.code()));

        // 2. Adopt HyperLogLog, verify cross-enrollment search rejection & IDOR 403
        MvcResult adoptRes = mockMvc.perform(post(
                        "/api/v1/enrollments/{eId}/concept-candidates/{cId}/adopt",
                        enrollmentA,
                        adoptCandId
                )
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mountType\":\"ON_COURSE_NODE\",\"anchorCourseNodeId\":2}"))
                .andExpect(status().isOk())
                .andReturn();
        long extNodeId = objectMapper.readTree(adoptRes.getResponse().getContentAsString())
                .get("data").get("resolvedExtNodeId").asLong();

        // Cross-user IDOR checks -> ALL 403 FORBIDDEN
        mockMvc.perform(post("/api/v1/enrollments/{eId}/concept-candidates/{cId}/adopt", enrollmentA, adoptCandId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mountType\":\"INDEPENDENT_ROOT\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.code()));
        mockMvc.perform(post("/api/v1/enrollments/{eId}/concept-candidates/{cId}/ignore", enrollmentA, ignoreCandId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenB))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.code()));
        mockMvc.perform(delete("/api/v1/enrollments/{eId}/extension-nodes/{extId}", enrollmentA, extNodeId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenB))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.code()));
        mockMvc.perform(get("/api/v1/enrollments/{eId}/knowledge-tree", enrollmentA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenB))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.code()));
        mockMvc.perform(get("/api/v1/enrollments/{eId}/materials", enrollmentA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenB))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ErrorCode.FORBIDDEN.code()));

        // Student B cannot use Student A's extNodeId to search inside enrollmentB (400 BAD_REQUEST from NodeScopeValidator)
        mockMvc.perform(post("/api/v1/enrollments/{eId}/materials/search", enrollmentB)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"query":"HyperLogLog","targetNodeType":"PERSONAL_EXT_NODE","targetNodeId":%d}
                                """.formatted(extNodeId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.BAD_REQUEST.code()));

        // 3. Soft archive C_Ext: idempotent, removed from active tree, blocked in search (400), historical GET /items title preserved!
        MvcResult archiveRes1 = mockMvc.perform(delete(
                        "/api/v1/enrollments/{eId}/extension-nodes/{extId}",
                        enrollmentA,
                        extNodeId
                )
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.archived").value(true))
                .andExpect(jsonPath("$.data.archivedAt").isNotEmpty())
                .andReturn();
        String firstArchivedAt = objectMapper.readTree(archiveRes1.getResponse().getContentAsString())
                .get("data").get("archivedAt").asText();

        // Idempotent second DELETE preserves archivedAt
        mockMvc.perform(delete("/api/v1/enrollments/{eId}/extension-nodes/{extId}", enrollmentA, extNodeId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.archived").value(true))
                .andExpect(jsonPath("$.data.archivedAt").value(firstArchivedAt));

        // Non-existent extNodeId -> 404 NOT_FOUND
        mockMvc.perform(delete("/api/v1/enrollments/{eId}/extension-nodes/999999", enrollmentA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ErrorCode.NOT_FOUND.code()));

        // Disappeared from active knowledge tree
        MvcResult treeAfterArchive = mockMvc.perform(get("/api/v1/enrollments/{id}/knowledge-tree", enrollmentA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode treeData = objectMapper.readTree(treeAfterArchive.getResponse().getContentAsString()).get("data");
        JsonNode node2 = findCourseNodeInTree(treeData.get("courseNodes"), 2L);
        assertThat(node2).isNotNull();
        assertThat(node2.get("extensionNodes").size()).isZero();
        assertThat(treeData.get("independentExtensionNodes").size()).isZero();

        // Search by archived PERSONAL_EXT_NODE rejected with 400 BAD_REQUEST
        mockMvc.perform(post("/api/v1/enrollments/{id}/materials/search", enrollmentA)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"query":"HyperLogLog","targetNodeType":"PERSONAL_EXT_NODE","targetNodeId":%d}
                                """.formatted(extNodeId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.BAD_REQUEST.code()));

        // Historical GET /materials/{id}/items STILL backfills archived C_Ext's title (zero broken link!)
        MvcResult itemsAfterArchive = mockMvc.perform(get("/api/v1/materials/{id}/items", matA.materialId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenA))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode mountedNodes = objectMapper.readTree(itemsAfterArchive.getResponse().getContentAsString())
                .get("data").get(0).get("mountedNodes");
        boolean foundArchivedExtTitle = false;
        for (JsonNode mn : mountedNodes) {
            if (NodeType.PERSONAL_EXT_NODE.name().equals(mn.get("targetNodeType").asText())
                    && mn.get("targetNodeId").asLong() == extNodeId) {
                assertThat(mn.get("title").asText()).isEqualTo("HyperLogLog 基数估算");
                foundArchivedExtTitle = true;
            }
        }
        assertThat(foundArchivedExtTitle).isTrue();
    }

    private JsonNode listPendingCandidates(String token, long enrollmentId) throws Exception {
        MvcResult res = mockMvc.perform(get("/api/v1/enrollments/{id}/concept-candidates", enrollmentId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("data");
    }

    private static long findCandidateId(JsonNode candidates, long materialId, String title) {
        for (JsonNode c : candidates) {
            if (c.get("sourceMaterialId").asLong() == materialId
                    && title.equalsIgnoreCase(c.get("suggestedTitle").asText().trim())) {
                return c.get("candidateId").asLong();
            }
        }
        throw new AssertionError("Candidate not found: materialId=" + materialId + ", title=" + title);
    }

    private static JsonNode findCourseNodeInTree(JsonNode nodes, long targetCourseNodeId) {
        if (nodes == null || !nodes.isArray()) {
            return null;
        }
        for (JsonNode node : nodes) {
            if (node.get("courseNodeId").asLong() == targetCourseNodeId) {
                return node;
            }
            JsonNode childMatch = findCourseNodeInTree(node.get("children"), targetCourseNodeId);
            if (childMatch != null) {
                return childMatch;
            }
        }
        return null;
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
        float[] vec = new float[1024];
        if (text != null && (text.contains("跳表") || text.contains("Skip List"))) {
            vec[10] = 1.0f;
        } else if (text != null && text.contains("LSM")) {
            vec[20] = 1.0f;
        } else {
            vec[30] = 1.0f;
        }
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
            String filename,
            String content,
            String title
    ) throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file",
                filename,
                MediaType.TEXT_MARKDOWN_VALUE,
                content.getBytes(StandardCharsets.UTF_8)
        );
        MvcResult result = mockMvc.perform(multipart("/api/v1/enrollments/{id}/materials", enrollmentId)
                        .file(file)
                        .param("userInitialTag", MaterialTag.LECTURE_NOTES.name())
                        .param("title", title)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.code").value("OK"))
                .andReturn();
        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).get("data");
        return new UploadedMaterial(data.get("materialId").asLong(), data.get("jobId").asLong());
    }

    private record UploadedMaterial(long materialId, long jobId) {
    }
}
