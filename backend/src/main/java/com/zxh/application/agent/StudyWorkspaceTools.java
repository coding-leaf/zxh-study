package com.zxh.application.agent;

import com.zxh.application.course.PersonalKnowledgeService;
import com.zxh.application.material.MaterialQueryService;
import com.zxh.application.material.MaterialSearchService;
import com.zxh.application.material.MaterialUploadService;
import com.zxh.domain.auth.AuthenticatedUser;
import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.common.NodeType;
import com.zxh.domain.course.PersonalExtensionMountType;
import com.zxh.domain.material.ConceptCandidate;
import com.zxh.domain.material.HybridSearchHit;
import com.zxh.domain.material.Material;
import com.zxh.domain.material.MaterialTag;
import com.zxh.domain.material.ParsingStatus;
import com.zxh.domain.port.AiPort;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Controlled tool facade over existing Application Services for the Study Orchestrator Agent.
 * Identity ({@link AuthenticatedUser} and {@code enrollmentId}) is strictly injected via server-side
 * {@link ToolContext} and never exposed in LLM-facing JSON schemas.
 */
@Component
public class StudyWorkspaceTools {

    public static final String CTX_USER = "currentUser";
    public static final String CTX_ENROLLMENT_ID = "enrollmentId";
    public static final String CTX_COLLECTOR = "auditCollector";

    public static final int DEFAULT_SEARCH_TOP_K = 5;
    public static final int MAX_AGENT_SEARCH_TOP_K = 10;
    public static final int RAG_SNIPPET_MAX_CHARS = 400;

    public static final String TOOL_GET_KNOWLEDGE_TREE = "get_personal_knowledge_tree";
    public static final String TOOL_LIST_MATERIALS = "list_enrollment_materials";
    public static final String TOOL_LIST_CANDIDATES = "list_pending_concept_candidates";
    public static final String TOOL_SEARCH_NOTES = "search_personal_notes";
    public static final String TOOL_CONFIRM_CLASSIFICATION = "confirm_material_classification";
    public static final String TOOL_ADOPT_CANDIDATE = "adopt_concept_candidate";
    public static final String TOOL_IGNORE_CANDIDATE = "ignore_concept_candidate";

    private final PersonalKnowledgeService personalKnowledgeService;
    private final MaterialQueryService materialQueryService;
    private final MaterialSearchService materialSearchService;
    private final MaterialUploadService materialUploadService;
    private final ObjectMapper objectMapper;
    private final Map<String, RegisteredTool> registry;
    private final List<AiPort.AiToolSpec> toolSpecs;

    public StudyWorkspaceTools(
            PersonalKnowledgeService personalKnowledgeService,
            MaterialQueryService materialQueryService,
            MaterialSearchService materialSearchService,
            MaterialUploadService materialUploadService,
            ObjectMapper objectMapper
    ) {
        this.personalKnowledgeService = Objects.requireNonNull(personalKnowledgeService);
        this.materialQueryService = Objects.requireNonNull(materialQueryService);
        this.materialSearchService = Objects.requireNonNull(materialSearchService);
        this.materialUploadService = Objects.requireNonNull(materialUploadService);
        this.objectMapper = Objects.requireNonNull(objectMapper);
        this.registry = buildRegistry();
        this.toolSpecs = this.registry.values().stream()
                .map(RegisteredTool::spec)
                .toList();
    }

    public List<AiPort.AiToolSpec> toolSpecs() {
        return toolSpecs;
    }

    public RegisteredTool findTool(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        return registry.get(name.trim());
    }

    @Tool(
            name = TOOL_GET_KNOWLEDGE_TREE,
            description = "查询当前选课的个人知识树（包含标准课程章节/知识点、已采纳的个人拓展节点 C_Ext，以及每个节点下挂载的资料项数量）"
    )
    public String getPersonalKnowledgeTree(ToolContext toolContext) {
        AuthenticatedUser user = requireUser(toolContext);
        long enrollmentId = requireEnrollmentId(toolContext);
        PersonalKnowledgeService.PersonalKnowledgeTree tree =
                personalKnowledgeService.getPersonalKnowledgeTree(user, enrollmentId);
        return toJson(Map.of("ok", true, "knowledgeTree", tree));
    }

    @Tool(
            name = TOOL_LIST_MATERIALS,
            description = "查询当前选课下的所有学习资料、解析进度、AI 推荐标签与待人工确认分类断点"
    )
    public String listEnrollmentMaterials(
            @ToolParam(
                    description = "可选状态过滤：ALL、AWAITING_CONFIRM、COMPLETED、FAILED、PROCESSING；默认 ALL",
                    required = false
            ) String statusFilter,
            ToolContext toolContext
    ) {
        AuthenticatedUser user = requireUser(toolContext);
        long enrollmentId = requireEnrollmentId(toolContext);
        String normalizedFilter = (statusFilter == null || statusFilter.isBlank())
                ? "ALL"
                : statusFilter.trim().toUpperCase(Locale.ROOT);
        if (!List.of("ALL", "AWAITING_CONFIRM", "COMPLETED", "FAILED", "PROCESSING").contains(normalizedFilter)) {
            throw new BizException(
                    ErrorCode.BAD_REQUEST,
                    "不支持的资料状态过滤条件: " + normalizedFilter,
                    "Invalid statusFilter=" + statusFilter
            );
        }

        List<Material> materials = materialQueryService.listEnrollmentMaterials(user, enrollmentId);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Material m : materials) {
            if (!matchesFilter(m.parsingStatus(), normalizedFilter)) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("materialId", m.materialId());
            row.put("title", m.title());
            row.put("parsingStatus", m.parsingStatus().name());
            row.put("classificationStatus", m.classificationStatus().name());
            row.put("userInitialTag", m.userInitialTag() != null ? m.userInitialTag().name() : null);
            row.put("aiInferredTag", m.aiInferredTag() != null ? m.aiInferredTag().name() : null);
            row.put("aiConfidence", m.aiConfidence());
            row.put("aiInferReason", m.aiInferReason());
            row.put("confirmedTag", m.confirmedTag() != null ? m.confirmedTag().name() : null);
            row.put("failureCode", m.failureCode());
            row.put("failureReason", m.failureReason());
            items.add(row);
        }
        return toJson(Map.of(
                "ok", true,
                "statusFilter", normalizedFilter,
                "count", items.size(),
                "materials", items
        ));
    }

    @Tool(
            name = TOOL_LIST_CANDIDATES,
            description = "查询当前选课下 AI 从资料中挖掘出的待处理（PENDING）超纲候选概念列表"
    )
    public String listPendingConceptCandidates(ToolContext toolContext) {
        AuthenticatedUser user = requireUser(toolContext);
        long enrollmentId = requireEnrollmentId(toolContext);
        List<ConceptCandidate> candidates = materialQueryService.listPendingConceptCandidates(user, enrollmentId);
        List<Map<String, Object>> rows = new ArrayList<>(candidates.size());
        for (ConceptCandidate c : candidates) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("candidateId", c.candidateId());
            row.put("sourceMaterialId", c.sourceMaterialId());
            row.put("sourceItemId", c.sourceItemId());
            row.put("suggestedTitle", c.suggestedTitle());
            row.put("suggestedDescription", c.suggestedDescription());
            row.put("status", c.status().name());
            rows.add(row);
        }
        return toJson(Map.of(
                "ok", true,
                "count", rows.size(),
                "candidates", rows
        ));
    }

    @Tool(
            name = TOOL_SEARCH_NOTES,
            description = "按需在当前选课已解析完成的个人笔记与学习资料中进行向量+关键词双路混合检索（Agentic RAG），"
                    + "仅在需要查阅笔记原文或概念细节时调用"
    )
    public String searchPersonalNotes(
            @ToolParam(description = "检索问题或核心关键词，1-500 字") String query,
            @ToolParam(description = "返回条数，1-10，默认 5", required = false) Integer topK,
            @ToolParam(description = "可选限定单份资料 materialId", required = false) Long materialId,
            @ToolParam(description = "可选限定节点类型：COURSE_NODE 或 PERSONAL_EXT_NODE", required = false)
            String targetNodeType,
            @ToolParam(description = "可选限定节点 ID，需与 targetNodeType 同时提供", required = false)
            Long targetNodeId,
            ToolContext toolContext
    ) {
        AuthenticatedUser user = requireUser(toolContext);
        long enrollmentId = requireEnrollmentId(toolContext);
        TurnAuditCollector collector = requireCollector(toolContext);

        int effectiveTopK = topK == null
                ? DEFAULT_SEARCH_TOP_K
                : Math.max(1, Math.min(MAX_AGENT_SEARCH_TOP_K, topK));

        NodeType parsedNodeType = parseOptionalNodeType(targetNodeType);
        if ((parsedNodeType == null) != (targetNodeId == null)) {
            throw new BizException(
                    ErrorCode.BAD_REQUEST,
                    "按知识节点过滤检索时，targetNodeType 与 targetNodeId 必须同时提供",
                    "Mismatched node filter: targetNodeType=" + targetNodeType + ", targetNodeId=" + targetNodeId
            );
        }

        MaterialSearchService.SearchResult searchResult = materialSearchService.search(
                user,
                enrollmentId,
                query,
                effectiveTopK,
                materialId,
                parsedNodeType,
                targetNodeId
        );

        List<Map<String, Object>> hitSummaries = new ArrayList<>(searchResult.hits().size());
        for (HybridSearchHit hit : searchResult.hits()) {
            String snippet = truncate(hit.chunkText(), RAG_SNIPPET_MAX_CHARS);
            collector.recordCitation(new Citation(
                    hit.chunkId(),
                    hit.materialId(),
                    hit.materialTitle(),
                    hit.itemId(),
                    hit.sourceLocator(),
                    snippet,
                    hit.rrfScore()
            ));
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("chunkId", hit.chunkId());
            row.put("materialId", hit.materialId());
            row.put("materialTitle", hit.materialTitle());
            row.put("itemId", hit.itemId());
            row.put("sourceLocator", hit.sourceLocator());
            row.put("snippet", snippet);
            row.put("rrfScore", hit.rrfScore());
            row.put("mountedCourseNodeIds", hit.mountedCourseNodeIds());
            row.put("mountedExtensionNodeIds", hit.mountedExtensionNodeIds());
            hitSummaries.add(row);
        }

        return toJson(Map.of(
                "ok", true,
                "query", searchResult.query(),
                "hitCount", hitSummaries.size(),
                "hits", hitSummaries
        ));
    }

    @Tool(
            name = TOOL_CONFIRM_CLASSIFICATION,
            description = "仅在学生明确要求确认某份待确认（AWAITING_CONFIRM）资料的分类标签时调用，确认后触发后台继续拆解与向量化"
    )
    public String confirmMaterialClassification(
            @ToolParam(description = "待确认分类的资料 materialId") Long materialId,
            @ToolParam(description = "确认后的分类标签，必须为以下之一：LECTURE_NOTES、EXERCISE_SET、MISTAKE_BOOK、CHEAT_SHEET、OTHER")
            String confirmedTag,
            ToolContext toolContext
    ) {
        AuthenticatedUser user = requireUser(toolContext);
        long enrollmentId = requireEnrollmentId(toolContext);
        TurnAuditCollector collector = requireCollector(toolContext);

        if (materialId == null || materialId <= 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "资料 ID 无效", "materialId=" + materialId);
        }
        MaterialTag parsedTag = parseMaterialTag(confirmedTag);

        // Enforce enrollment boundary in addition to student ownership to prevent cross-course tampering.
        Material existing = materialUploadService.getMaterial(user, materialId);
        if (existing.enrollmentId() != enrollmentId) {
            throw new BizException(
                    ErrorCode.FORBIDDEN,
                    "该资料不属于当前选课，无法跨课程确认分类",
                    "Cross-enrollment classification blocked: currentEnrollmentId=" + enrollmentId
                            + ", materialEnrollmentId=" + existing.enrollmentId()
                            + ", materialId=" + materialId
            );
        }

        MaterialUploadService.ConfirmResult result =
                materialUploadService.confirmClassification(user, materialId, parsedTag);

        String summary = "已确认资料[" + result.material().title() + "]分类为 "
                + parsedTag.name() + "，后台解析任务 jobId=" + result.jobId() + " 已入队";
        collector.recordAction(new ExecutedAction(
                TOOL_CONFIRM_CLASSIFICATION,
                "MATERIAL",
                materialId,
                ActionStatus.SUCCEEDED,
                ErrorCode.OK.code(),
                summary
        ));

        return toJson(Map.of(
                "ok", true,
                "materialId", result.material().materialId(),
                "title", result.material().title(),
                "confirmedTag", parsedTag.name(),
                "parsingStatus", result.material().parsingStatus().name(),
                "jobId", result.jobId(),
                "summary", summary
        ));
    }

    @Tool(
            name = TOOL_ADOPT_CANDIDATE,
            description = "仅在学生明确指示采纳某个待处理（PENDING）超纲候选概念时调用，将其转正为个人拓展节点 C_Ext 并自动回挂原资料段落"
    )
    public String adoptConceptCandidate(
            @ToolParam(description = "待采纳的候选概念 candidateId") Long candidateId,
            @ToolParam(description = "挂载方式：ON_COURSE_NODE（挂在某课程节点下）或 INDEPENDENT_ROOT（独立顶层节点）")
            String mountType,
            @ToolParam(description = "当 mountType=ON_COURSE_NODE 时必填的目标课程节点 courseNodeId", required = false)
            Long anchorCourseNodeId,
            @ToolParam(description = "可选自定义节点标题（不超过 200 字），不填则沿用候选概念建议标题", required = false)
            String title,
            @ToolParam(description = "可选节点说明", required = false)
            String description,
            ToolContext toolContext
    ) {
        AuthenticatedUser user = requireUser(toolContext);
        long enrollmentId = requireEnrollmentId(toolContext);
        TurnAuditCollector collector = requireCollector(toolContext);

        if (candidateId == null || candidateId <= 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "候选概念 ID 无效", "candidateId=" + candidateId);
        }
        PersonalExtensionMountType parsedMountType = parseMountType(mountType);

        PersonalKnowledgeService.AdoptConceptResult result = personalKnowledgeService.adoptConceptCandidate(
                user,
                enrollmentId,
                candidateId,
                new PersonalKnowledgeService.AdoptConceptCommand(
                        parsedMountType,
                        anchorCourseNodeId,
                        title,
                        description
                )
        );

        String summary = "已采纳超纲概念[" + result.extensionNode().title()
                + "]为个人拓展节点 extNodeId=" + result.extensionNode().extNodeId()
                + (result.reusedExistingNode() ? "（复用同名已有节点）" : "")
                + (result.sourceItemMounted() ? "并已自动回挂原资料段落" : "");
        collector.recordAction(new ExecutedAction(
                TOOL_ADOPT_CANDIDATE,
                "CONCEPT_CANDIDATE",
                candidateId,
                ActionStatus.SUCCEEDED,
                ErrorCode.OK.code(),
                summary
        ));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", true);
        payload.put("candidateId", candidateId);
        payload.put("extNodeId", result.extensionNode().extNodeId());
        payload.put("title", result.extensionNode().title());
        payload.put("mountType", result.extensionNode().mountType().name());
        payload.put("anchorCourseNodeId", result.extensionNode().anchorCourseNodeId());
        payload.put("reusedExistingNode", result.reusedExistingNode());
        payload.put("sourceItemMounted", result.sourceItemMounted());
        payload.put("summary", summary);
        return toJson(payload);
    }

    @Tool(
            name = TOOL_IGNORE_CANDIDATE,
            description = "仅在学生明确指示忽略某个待处理（PENDING）超纲候选概念时调用"
    )
    public String ignoreConceptCandidate(
            @ToolParam(description = "待忽略的候选概念 candidateId") Long candidateId,
            ToolContext toolContext
    ) {
        AuthenticatedUser user = requireUser(toolContext);
        long enrollmentId = requireEnrollmentId(toolContext);
        TurnAuditCollector collector = requireCollector(toolContext);

        if (candidateId == null || candidateId <= 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "候选概念 ID 无效", "candidateId=" + candidateId);
        }
        ConceptCandidate ignored = personalKnowledgeService.ignoreConceptCandidate(user, enrollmentId, candidateId);

        String summary = "已忽略候选概念[" + ignored.suggestedTitle() + "]（candidateId=" + candidateId + "）";
        collector.recordAction(new ExecutedAction(
                TOOL_IGNORE_CANDIDATE,
                "CONCEPT_CANDIDATE",
                candidateId,
                ActionStatus.SUCCEEDED,
                ErrorCode.OK.code(),
                summary
        ));

        return toJson(Map.of(
                "ok", true,
                "candidateId", ignored.candidateId(),
                "suggestedTitle", ignored.suggestedTitle(),
                "status", ignored.status().name(),
                "summary", summary
        ));
    }

    private Map<String, RegisteredTool> buildRegistry() {
        ToolCallback[] callbacks = ToolCallbacks.from(this);
        Map<String, RegisteredTool> map = new LinkedHashMap<>();
        for (ToolCallback callback : callbacks) {
            String name = callback.getToolDefinition().name();
            ToolAccessMode mode = switch (name) {
                case TOOL_CONFIRM_CLASSIFICATION, TOOL_ADOPT_CANDIDATE, TOOL_IGNORE_CANDIDATE ->
                        ToolAccessMode.WRITE_MUTATION;
                default -> ToolAccessMode.READ_ONLY;
            };
            AiPort.AiToolSpec spec = new AiPort.AiToolSpec(
                    name,
                    callback.getToolDefinition().description(),
                    callback.getToolDefinition().inputSchema()
            );
            map.put(name, new RegisteredTool(name, AgentSkillGroup.KNOWLEDGE_AND_MATERIAL, mode, spec, callback));
        }
        return Collections.unmodifiableMap(map);
    }

    private static boolean matchesFilter(ParsingStatus status, String filter) {
        return switch (filter) {
            case "ALL" -> true;
            case "AWAITING_CONFIRM" -> status == ParsingStatus.AWAITING_CONFIRM;
            case "COMPLETED" -> status == ParsingStatus.COMPLETED;
            case "FAILED" -> status == ParsingStatus.FAILED;
            case "PROCESSING" -> status == ParsingStatus.QUEUED
                    || status == ParsingStatus.EXTRACTING
                    || status == ParsingStatus.CLASSIFYING
                    || status == ParsingStatus.CLASSIFICATION_READY
                    || status == ParsingStatus.DECOMPOSING
                    || status == ParsingStatus.EMBEDDING;
            default -> false;
        };
    }

    private static NodeType parseOptionalNodeType(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return NodeType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new BizException(
                    ErrorCode.BAD_REQUEST,
                    "不支持的知识节点类型: " + raw + "（仅支持 COURSE_NODE 或 PERSONAL_EXT_NODE）",
                    "Invalid targetNodeType=" + raw,
                    ex
            );
        }
    }

    private static MaterialTag parseMaterialTag(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "请指定确认后的资料分类标签", "confirmedTag is blank");
        }
        try {
            return MaterialTag.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new BizException(
                    ErrorCode.BAD_REQUEST,
                    "不支持的资料分类标签: " + raw,
                    "Invalid confirmedTag=" + raw,
                    ex
            );
        }
    }

    private static PersonalExtensionMountType parseMountType(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BizException(
                    ErrorCode.BAD_REQUEST,
                    "采纳超纲概念必须指定挂载方式（ON_COURSE_NODE 或 INDEPENDENT_ROOT）",
                    "mountType is blank"
            );
        }
        try {
            return PersonalExtensionMountType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new BizException(
                    ErrorCode.BAD_REQUEST,
                    "不支持的挂载方式: " + raw,
                    "Invalid mountType=" + raw,
                    ex
            );
        }
    }

    private static AuthenticatedUser requireUser(ToolContext toolContext) {
        Object user = toolContext != null ? toolContext.getContext().get(CTX_USER) : null;
        if (user instanceof AuthenticatedUser authUser) {
            return authUser;
        }
        throw new BizException(ErrorCode.UNAUTHORIZED, ErrorCode.UNAUTHORIZED.userMessage(), "Missing user in ToolContext");
    }

    private static long requireEnrollmentId(ToolContext toolContext) {
        Object value = toolContext != null ? toolContext.getContext().get(CTX_ENROLLMENT_ID) : null;
        if (value instanceof Long id && id > 0) {
            return id;
        }
        throw new BizException(ErrorCode.BAD_REQUEST, "选课 ID 缺失", "Missing enrollmentId in ToolContext");
    }

    private static TurnAuditCollector requireCollector(ToolContext toolContext) {
        Object value = toolContext != null ? toolContext.getContext().get(CTX_COLLECTOR) : null;
        if (value instanceof TurnAuditCollector collector) {
            return collector;
        }
        throw new IllegalStateException("Missing auditCollector in ToolContext");
    }

    private static String truncate(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars) + "...";
    }

    private String toJson(Object value) {
        return objectMapper.writeValueAsString(value);
    }

    public enum AgentSkillGroup {
        KNOWLEDGE_AND_MATERIAL
    }

    public enum ToolAccessMode {
        READ_ONLY,
        WRITE_MUTATION
    }

    public enum ActionStatus {
        SUCCEEDED,
        REJECTED
    }

    public record ExecutedAction(
            String toolName,
            String targetType,
            Long targetId,
            ActionStatus status,
            String resultCode,
            String summary
    ) {
    }

    public record Citation(
            long chunkId,
            long materialId,
            String materialTitle,
            long itemId,
            String sourceLocator,
            String snippet,
            double rrfScore
    ) {
    }

    public record RegisteredTool(
            String name,
            AgentSkillGroup skillGroup,
            ToolAccessMode accessMode,
            AiPort.AiToolSpec spec,
            ToolCallback callback
    ) {
    }

    public static final class TurnAuditCollector {
        private final List<ExecutedAction> actions = new ArrayList<>();
        private final Map<Long, Citation> citationsByChunkId = new LinkedHashMap<>();

        public void recordAction(ExecutedAction action) {
            if (action != null) {
                actions.add(action);
            }
        }

        public void recordCitation(Citation citation) {
            if (citation != null) {
                citationsByChunkId.putIfAbsent(citation.chunkId(), citation);
            }
        }

        public List<ExecutedAction> executedActions() {
            return List.copyOf(actions);
        }

        public List<Citation> citations() {
            return List.copyOf(citationsByChunkId.values());
        }
    }
}
