package com.zxh.application.material;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.KeyStrategyFactory;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.AsyncEdgeAction;
import com.alibaba.cloud.ai.graph.action.AsyncNodeAction;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.zxh.application.course.NodeScopeValidator;
import com.zxh.application.job.AsyncJobProperties;
import com.zxh.domain.algorithm.TextChunker;
import com.zxh.domain.algorithm.TextQualityGate;
import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.common.NodeRef;
import com.zxh.domain.common.NodeType;
import com.zxh.domain.course.CourseNode;
import com.zxh.domain.course.StudentEnrollment;
import com.zxh.domain.material.ClassificationStatus;
import com.zxh.domain.material.ConceptCandidate;
import com.zxh.domain.material.ConceptCandidateStatus;
import com.zxh.domain.material.Material;
import com.zxh.domain.material.MaterialChunk;
import com.zxh.domain.material.MaterialItem;
import com.zxh.domain.material.MaterialItemNodeRef;
import com.zxh.domain.material.MaterialItemType;
import com.zxh.domain.material.MaterialTag;
import com.zxh.domain.material.NodeRelationSource;
import com.zxh.domain.material.ParsedDocument;
import com.zxh.domain.material.ParsedSection;
import com.zxh.domain.material.ParsingStatus;
import com.zxh.domain.port.AiPort;
import com.zxh.domain.port.AsyncJobRepositoryPort;
import com.zxh.domain.port.ConceptCandidateRepositoryPort;
import com.zxh.domain.port.EnrollmentRepositoryPort;
import com.zxh.domain.port.MaterialChunkRepositoryPort;
import com.zxh.domain.port.MaterialItemRepositoryPort;
import com.zxh.domain.port.MaterialRepositoryPort;
import com.zxh.domain.port.ParserPort;
import com.zxh.domain.port.StoragePort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionException;

@Component
public class MaterialIngestionGraph {

    public static final String NODE_ROUTE_ENTRY = "route_entry";
    public static final String NODE_EXTRACT_AND_GATE = "extract_and_gate";
    public static final String NODE_CLASSIFY_AND_TRIAGE = "classify_and_triage";
    public static final String NODE_MARK_AUTO_PASSED = "mark_auto_passed";
    public static final String NODE_PAUSE_AWAITING_CONFIRM = "pause_awaiting_confirm";
    public static final String NODE_MARK_CLASSIFICATION_READY = "mark_classification_ready";
    public static final String NODE_MARK_FAILED = "mark_failed";
    public static final String NODE_SEMANTIC_DECOMPOSE = "semantic_decompose";
    public static final String NODE_CHUNK_AND_EMBED = "chunk_and_embed";

    public static final BigDecimal AUTO_PASS_CONFIDENCE_THRESHOLD = new BigDecimal("0.60");
    public static final String PARSED_SIDECAR_SUFFIX = ".parsed.json";
    public static final int EMBED_BATCH_SIZE = 16;
    public static final int MAX_CONTEXT_PREFIX_CHARS = 150;
    public static final int MAX_CONTEXT_NODE_TITLES = 3;

    private static final BigDecimal DEFAULT_RELEVANCE_WEIGHT = new BigDecimal("1.0000");
    private static final int MAX_REASON_LENGTH = 1000;
    private static final int MAX_CANDIDATE_TITLE_LENGTH = 200;
    private static final int MAX_CANDIDATE_DESC_LENGTH = 2000;
    private static final int MAX_MODEL_VERSION_LENGTH = 128;

    private static final String KEY_MATERIAL_ID = "materialId";
    private static final String KEY_JOB_ID = "jobId";
    private static final String KEY_WORKER_ID = "workerId";
    private static final String KEY_ATTEMPT_COUNT = "attemptCount";
    private static final String KEY_VERSION_NO = "versionNo";
    private static final String KEY_TITLE = "title";
    private static final String KEY_USER_INITIAL_TAG = "userInitialTag";
    private static final String KEY_CLASSIFICATION_STATUS = "classificationStatus";
    private static final String KEY_SIDECAR_KEY = "sidecarKey";
    private static final String KEY_ROUTE = "route";
    private static final String KEY_FAILURE_CODE = "failureCode";
    private static final String KEY_FAILURE_REASON = "failureReason";
    private static final String KEY_AI_INFERRED_TAG = "aiInferredTag";
    private static final String KEY_AI_CONFIDENCE = "aiConfidence";
    private static final String KEY_AI_INFER_REASON = "aiInferReason";
    private static final String KEY_AUTO_PASSED = "autoPassed";
    private static final String KEY_FINAL_PARSING_STATUS = "finalParsingStatus";

    private static final Logger log = LoggerFactory.getLogger(MaterialIngestionGraph.class);

    private static final String CLASSIFICATION_SYSTEM_PROMPT = """
            You are an academic study-material classifier for a computer science learning platform.
            Classify the uploaded study material into EXACTLY ONE of these enum values for "tag":
            - LECTURE_NOTES: lecture notes, course handouts, textbook chapters, concept explanations
            - EXERCISE_SET: practice problems, homework assignments, quiz or exam papers
            - MISTAKE_BOOK: wrong-answer collections, error analysis notes, mistake notebooks
            - CHEAT_SHEET: concise summaries, revision outlines, formula sheets, mind-map outlines
            - OTHER: any other study material that does not clearly fit the categories above
            Respond strictly as JSON with fields:
            - tag: one of [LECTURE_NOTES, EXERCISE_SET, MISTAKE_BOOK, CHEAT_SHEET, OTHER]
            - confidence: decimal number between 0.0 and 1.0
            - reason: concise Chinese explanation (<= 120 chars)
            """;

    private static final String DECOMPOSE_SYSTEM_PROMPT = """
            You are an academic study-material analyzer for a computer science learning platform.
            You are given:
            1. A course knowledge-node catalog (with numeric id, nodeType: CHAPTER or KNOWLEDGE_POINT, title, description).
            2. A list of numbered atomic document sections indexed from 0 to N-1.

            Your task:
            - Partition the atomic sections [0 .. N-1] into coherent, non-overlapping study items covering every section once.
            - Do NOT copy or rewrite raw text; return ONLY index ranges [startSectionIdx, endSectionIdx] and structured metadata.
            - For each item:
              - itemType: "CONTENT_SECTION" (explanations, definitions, derivations, code examples, summaries) or "EXERCISE_ITEM" (practice problems, exam questions, homework/mistake items).
              - startSectionIdx / endSectionIdx: inclusive 0-based integers within [0, N-1], with startSectionIdx <= endSectionIdx.
              - hasIdentifiableAttempt: true ONLY when itemType is "EXERCISE_ITEM" AND the section clearly contains the student's own attempt, answer, solution steps, or error analysis. MUST be false for "CONTENT_SECTION".
              - matchedCourseNodeIds: array of numeric courseNodeId values from the provided catalog that this item teaches or exercises.
                CRITICAL MOUNTING RULE: Prefer mounting specific KNOWLEDGE_POINT nodes whenever applicable; fall back to a CHAPTER node ONLY for whole-chapter overviews or cross-knowledge-point summaries. NEVER invent IDs that are not in the provided catalog.
            - Also extract outOfSyllabusConcepts: important CS concepts appearing in the sections that are clearly NOT covered by any node in the provided course catalog (empty array if none).
              - suggestedTitle: concise concept name (<= 120 chars)
              - suggestedDescription: brief Chinese explanation of the concept in this context (<= 300 chars)
              - sourceItemIndex: optional 0-based index into your returned "items" array where this concept appears (or null)

            Respond strictly as JSON with fields:
            {
              "items": [
                {
                  "itemType": "CONTENT_SECTION",
                  "startSectionIdx": 0,
                  "endSectionIdx": 0,
                  "hasIdentifiableAttempt": false,
                  "matchedCourseNodeIds": [101]
                }
              ],
              "outOfSyllabusConcepts": [
                {
                  "suggestedTitle": "Skip List 跳表",
                  "suggestedDescription": "基于多层有序链表的概率平衡数据结构",
                  "sourceItemIndex": 0
                }
              ]
            }
            """;

    private final MaterialRepositoryPort materialRepositoryPort;
    private final EnrollmentRepositoryPort enrollmentRepositoryPort;
    private final MaterialItemRepositoryPort materialItemRepositoryPort;
    private final MaterialChunkRepositoryPort materialChunkRepositoryPort;
    private final ConceptCandidateRepositoryPort conceptCandidateRepositoryPort;
    private final AsyncJobRepositoryPort asyncJobRepositoryPort;
    private final AsyncJobProperties asyncJobProperties;
    private final NodeScopeValidator nodeScopeValidator;
    private final StoragePort storagePort;
    private final ParserPort parserPort;
    private final AiPort aiPort;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper objectMapper;
    private final CompiledGraph compiledGraph;

    public MaterialIngestionGraph(
            MaterialRepositoryPort materialRepositoryPort,
            EnrollmentRepositoryPort enrollmentRepositoryPort,
            MaterialItemRepositoryPort materialItemRepositoryPort,
            MaterialChunkRepositoryPort materialChunkRepositoryPort,
            ConceptCandidateRepositoryPort conceptCandidateRepositoryPort,
            AsyncJobRepositoryPort asyncJobRepositoryPort,
            AsyncJobProperties asyncJobProperties,
            NodeScopeValidator nodeScopeValidator,
            StoragePort storagePort,
            ParserPort parserPort,
            AiPort aiPort,
            TransactionTemplate transactionTemplate,
            ObjectMapper objectMapper
    ) {
        this.materialRepositoryPort = materialRepositoryPort;
        this.enrollmentRepositoryPort = enrollmentRepositoryPort;
        this.materialItemRepositoryPort = materialItemRepositoryPort;
        this.materialChunkRepositoryPort = materialChunkRepositoryPort;
        this.conceptCandidateRepositoryPort = conceptCandidateRepositoryPort;
        this.asyncJobRepositoryPort = asyncJobRepositoryPort;
        this.asyncJobProperties = asyncJobProperties;
        this.nodeScopeValidator = nodeScopeValidator;
        this.storagePort = storagePort;
        this.parserPort = parserPort;
        this.aiPort = aiPort;
        this.transactionTemplate = transactionTemplate;
        this.objectMapper = objectMapper;
        this.compiledGraph = buildCompiledGraph();
    }

    public OverAllState execute(long materialId) {
        return execute(materialId, null, null, 0);
    }

    public OverAllState execute(long materialId, Long jobId, String workerId, int attemptCount) {
        Map<String, Object> initialState = new HashMap<>();
        initialState.put(KEY_MATERIAL_ID, materialId);
        if (jobId != null && jobId > 0 && workerId != null && !workerId.isBlank() && attemptCount > 0) {
            initialState.put(KEY_JOB_ID, jobId);
            initialState.put(KEY_WORKER_ID, workerId);
            initialState.put(KEY_ATTEMPT_COUNT, (long) attemptCount);
        }
        try {
            return compiledGraph.invoke(initialState)
                    .orElseThrow(() -> new BizException(
                            ErrorCode.SYS_INTERNAL_ERROR,
                            ErrorCode.SYS_INTERNAL_ERROR.userMessage(),
                            "MaterialIngestionGraph returned empty state for materialId=" + materialId
                    ));
        } catch (RuntimeException ex) {
            BizException biz = unwrapBizException(ex);
            if (biz != null) {
                throw biz;
            }
            if (ex instanceof CompletionException && ex.getCause() instanceof RuntimeException runtimeCause) {
                throw runtimeCause;
            }
            throw ex;
        }
    }

    private CompiledGraph buildCompiledGraph() {
        KeyStrategyFactory strategyFactory = () -> {
            Map<String, KeyStrategy> strategies = new HashMap<>();
            strategies.put(KEY_MATERIAL_ID, new ReplaceStrategy());
            strategies.put(KEY_JOB_ID, new ReplaceStrategy());
            strategies.put(KEY_WORKER_ID, new ReplaceStrategy());
            strategies.put(KEY_ATTEMPT_COUNT, new ReplaceStrategy());
            strategies.put(KEY_VERSION_NO, new ReplaceStrategy());
            strategies.put(KEY_TITLE, new ReplaceStrategy());
            strategies.put(KEY_USER_INITIAL_TAG, new ReplaceStrategy());
            strategies.put(KEY_CLASSIFICATION_STATUS, new ReplaceStrategy());
            strategies.put(KEY_SIDECAR_KEY, new ReplaceStrategy());
            strategies.put(KEY_ROUTE, new ReplaceStrategy());
            strategies.put(KEY_FAILURE_CODE, new ReplaceStrategy());
            strategies.put(KEY_FAILURE_REASON, new ReplaceStrategy());
            strategies.put(KEY_AI_INFERRED_TAG, new ReplaceStrategy());
            strategies.put(KEY_AI_CONFIDENCE, new ReplaceStrategy());
            strategies.put(KEY_AI_INFER_REASON, new ReplaceStrategy());
            strategies.put(KEY_AUTO_PASSED, new ReplaceStrategy());
            strategies.put(KEY_FINAL_PARSING_STATUS, new ReplaceStrategy());
            return strategies;
        };

        try {
            StateGraph graph = new StateGraph("material-ingestion-v1b", strategyFactory)
                    .addNode(NODE_ROUTE_ENTRY, AsyncNodeAction.node_async(this::routeEntry))
                    .addNode(NODE_EXTRACT_AND_GATE, AsyncNodeAction.node_async(this::extractAndGate))
                    .addNode(NODE_CLASSIFY_AND_TRIAGE, AsyncNodeAction.node_async(this::classifyAndTriage))
                    .addNode(NODE_MARK_AUTO_PASSED, AsyncNodeAction.node_async(this::markAutoPassed))
                    .addNode(NODE_PAUSE_AWAITING_CONFIRM, AsyncNodeAction.node_async(this::pauseAwaitingConfirm))
                    .addNode(NODE_MARK_CLASSIFICATION_READY, AsyncNodeAction.node_async(this::markClassificationReady))
                    .addNode(NODE_MARK_FAILED, AsyncNodeAction.node_async(this::markFailed))
                    .addNode(NODE_SEMANTIC_DECOMPOSE, AsyncNodeAction.node_async(this::semanticDecompose))
                    .addNode(NODE_CHUNK_AND_EMBED, AsyncNodeAction.node_async(this::chunkAndEmbed))
                    .addEdge(StateGraph.START, NODE_ROUTE_ENTRY)
                    .addConditionalEdges(
                            NODE_ROUTE_ENTRY,
                            AsyncEdgeAction.edge_async(this::routeByState),
                            Map.of(
                                    NODE_EXTRACT_AND_GATE, NODE_EXTRACT_AND_GATE,
                                    NODE_SEMANTIC_DECOMPOSE, NODE_SEMANTIC_DECOMPOSE,
                                    NODE_CHUNK_AND_EMBED, NODE_CHUNK_AND_EMBED,
                                    StateGraph.END, StateGraph.END
                            )
                    )
                    .addConditionalEdges(
                            NODE_EXTRACT_AND_GATE,
                            AsyncEdgeAction.edge_async(this::routeByState),
                            Map.of(
                                    NODE_MARK_FAILED, NODE_MARK_FAILED,
                                    NODE_MARK_CLASSIFICATION_READY, NODE_MARK_CLASSIFICATION_READY,
                                    NODE_CLASSIFY_AND_TRIAGE, NODE_CLASSIFY_AND_TRIAGE,
                                    StateGraph.END, StateGraph.END
                            )
                    )
                    .addConditionalEdges(
                            NODE_CLASSIFY_AND_TRIAGE,
                            AsyncEdgeAction.edge_async(this::routeByState),
                            Map.of(
                                    NODE_MARK_AUTO_PASSED, NODE_MARK_AUTO_PASSED,
                                    NODE_PAUSE_AWAITING_CONFIRM, NODE_PAUSE_AWAITING_CONFIRM,
                                    StateGraph.END, StateGraph.END
                            )
                    )
                    .addConditionalEdges(
                            NODE_MARK_AUTO_PASSED,
                            AsyncEdgeAction.edge_async(this::routeByState),
                            Map.of(
                                    NODE_SEMANTIC_DECOMPOSE, NODE_SEMANTIC_DECOMPOSE,
                                    StateGraph.END, StateGraph.END
                            )
                    )
                    .addConditionalEdges(
                            NODE_MARK_CLASSIFICATION_READY,
                            AsyncEdgeAction.edge_async(this::routeByState),
                            Map.of(
                                    NODE_SEMANTIC_DECOMPOSE, NODE_SEMANTIC_DECOMPOSE,
                                    StateGraph.END, StateGraph.END
                            )
                    )
                    .addConditionalEdges(
                            NODE_SEMANTIC_DECOMPOSE,
                            AsyncEdgeAction.edge_async(this::routeByState),
                            Map.of(
                                    NODE_CHUNK_AND_EMBED, NODE_CHUNK_AND_EMBED,
                                    StateGraph.END, StateGraph.END
                            )
                    )
                    .addEdge(NODE_CHUNK_AND_EMBED, StateGraph.END)
                    .addEdge(NODE_PAUSE_AWAITING_CONFIRM, StateGraph.END)
                    .addEdge(NODE_MARK_FAILED, StateGraph.END);
            return graph.compile();
        } catch (GraphStateException ex) {
            throw new IllegalStateException("Failed to compile MaterialIngestionGraph", ex);
        }
    }

    private Map<String, Object> routeEntry(OverAllState state) {
        long materialId = requireLong(state, KEY_MATERIAL_ID);
        Material current = transactionTemplate.execute(tx ->
                materialRepositoryPort.findById(materialId).orElse(null)
        );
        if (current == null) {
            log.warn("Material not found during route_entry: materialId={}", materialId);
            return Map.of(
                    KEY_ROUTE, StateGraph.END,
                    KEY_FINAL_PARSING_STATUS, "NOT_FOUND"
            );
        }

        String nextRoute = switch (current.parsingStatus()) {
            case QUEUED, EXTRACTING, CLASSIFYING -> NODE_EXTRACT_AND_GATE;
            case CLASSIFICATION_READY, DECOMPOSING -> NODE_SEMANTIC_DECOMPOSE;
            case EMBEDDING -> NODE_CHUNK_AND_EMBED;
            case COMPLETED, FAILED, AWAITING_CONFIRM -> StateGraph.END;
        };

        Map<String, Object> nextState = new HashMap<>();
        nextState.put(KEY_VERSION_NO, (long) current.versionNo());
        nextState.put(KEY_ROUTE, nextRoute);
        if (StateGraph.END.equals(nextRoute)) {
            log.info("Material already in {} state, skipping ingestion at route_entry: materialId={}",
                    current.parsingStatus(), materialId);
            nextState.put(KEY_FINAL_PARSING_STATUS, current.parsingStatus().name());
        }
        return nextState;
    }

    private Map<String, Object> extractAndGate(OverAllState state) {
        long materialId = requireLong(state, KEY_MATERIAL_ID);

        // Short TX: load material and move parsing_status -> EXTRACTING before any disk/parser IO.
        Material prepared = transactionTemplate.execute(tx -> {
            Optional<Material> existingOpt = materialRepositoryPort.findById(materialId);
            if (existingOpt.isEmpty()) {
                return null;
            }
            Material current = existingOpt.get();
            if (isAlreadyPastExtractStage(current.parsingStatus())) {
                return current;
            }
            if (current.parsingStatus() != ParsingStatus.EXTRACTING) {
                materialRepositoryPort.casUpdateParsingStatus(
                        materialId,
                        current.versionNo(),
                        ParsingStatus.EXTRACTING
                );
                return materialRepositoryPort.findById(materialId).orElse(current);
            }
            return current;
        });

        if (prepared == null) {
            log.warn("Material not found during extract_and_gate: materialId={}", materialId);
            return Map.of(
                    KEY_ROUTE, StateGraph.END,
                    KEY_FINAL_PARSING_STATUS, "NOT_FOUND"
            );
        }
        if (isAlreadyPastExtractStage(prepared.parsingStatus())) {
            log.info("Material already in {} state, skipping extract_and_gate: materialId={}",
                    prepared.parsingStatus(), materialId);
            return Map.of(
                    KEY_VERSION_NO, (long) prepared.versionNo(),
                    KEY_ROUTE, StateGraph.END,
                    KEY_FINAL_PARSING_STATUS, prepared.parsingStatus().name()
            );
        }

        String sidecarKey = prepared.storageUri() + PARSED_SIDECAR_SUFFIX;

        // Reuse sidecar .parsed.json if already cached (zero re-parse on USER_CONFIRMED resume or AI retry!)
        ParsedDocument parsedDocument = tryReadSidecar(sidecarKey);
        if (parsedDocument != null) {
            log.info("Reused cached parsed sidecar for materialId={}, sidecarKey={}", materialId, sidecarKey);
        } else {
            try (InputStream content = storagePort.openStream(prepared.storageUri())) {
                parsedDocument = parserPort.extract(prepared.fileType(), content);
            } catch (BizException ex) {
                if (!ex.errorCode().retryable()) {
                    return buildGateFailureState(prepared.versionNo(), ex.errorCode().code(), resolveDetail(ex));
                }
                throw ex;
            } catch (IOException ex) {
                throw new BizException(
                        ErrorCode.SYS_INTERNAL_ERROR,
                        ErrorCode.SYS_INTERNAL_ERROR.userMessage(),
                        "Failed to close stored file stream for materialId=" + materialId,
                        ex
                );
            }

            TextQualityGate.QualityResult quality = TextQualityGate.evaluate(parsedDocument);
            if (!quality.passed()) {
                log.info("TextQualityGate rejected materialId={}: code={}, reason={}",
                        materialId, quality.failureCode().code(), quality.detailReason());
                return buildGateFailureState(
                        prepared.versionNo(),
                        quality.failureCode().code(),
                        quality.detailReason()
                );
            }

            // Persist .parsed.json sidecar for confirmation resume and V1b downstream reuse (Jackson 3)
            String serialized = objectMapper.writeValueAsString(parsedDocument);
            storagePort.writeText(sidecarKey, serialized);
        }

        String nextRoute = (prepared.classificationStatus() == ClassificationStatus.USER_CONFIRMED
                || prepared.classificationStatus() == ClassificationStatus.AUTO_PASSED)
                ? NODE_MARK_CLASSIFICATION_READY
                : NODE_CLASSIFY_AND_TRIAGE;

        Map<String, Object> nextState = new HashMap<>();
        nextState.put(KEY_VERSION_NO, (long) prepared.versionNo());
        nextState.put(KEY_TITLE, prepared.title());
        nextState.put(KEY_USER_INITIAL_TAG, prepared.userInitialTag().name());
        nextState.put(KEY_CLASSIFICATION_STATUS, prepared.classificationStatus().name());
        nextState.put(KEY_SIDECAR_KEY, sidecarKey);
        nextState.put(KEY_ROUTE, nextRoute);
        return nextState;
    }

    private Map<String, Object> classifyAndTriage(OverAllState state) {
        long materialId = requireLong(state, KEY_MATERIAL_ID);
        int expectedVersionNo = (int) requireLong(state, KEY_VERSION_NO);
        String title = state.value(KEY_TITLE, String.class).orElse("");
        String userInitialTagName = state.value(KEY_USER_INITIAL_TAG, String.class).orElse(MaterialTag.OTHER.name());
        String sidecarKey = state.value(KEY_SIDECAR_KEY, String.class)
                .orElseThrow(() -> new IllegalStateException("sidecarKey missing in state"));

        // Short TX: advance parsing_status -> CLASSIFYING BEFORE calling external AiPort.
        // If CAS fails (stale version), short-circuit immediately so we never burn AI tokens on stale state.
        boolean movedToClassifying = Boolean.TRUE.equals(transactionTemplate.execute(tx ->
                materialRepositoryPort.casUpdateParsingStatus(materialId, expectedVersionNo, ParsingStatus.CLASSIFYING)
        ));
        if (!movedToClassifying) {
            log.warn("CAS update to CLASSIFYING failed (stale version); short-circuiting without calling AiPort: materialId={}, expectedVersionNo={}",
                    materialId, expectedVersionNo);
            return Map.of(
                    KEY_VERSION_NO, (long) expectedVersionNo,
                    KEY_ROUTE, StateGraph.END,
                    KEY_FINAL_PARSING_STATUS, "CAS_SKIPPED"
            );
        }
        int currentVersionNo = expectedVersionNo + 1;

        ParsedDocument parsedDoc = tryReadSidecar(sidecarKey);
        if (parsedDoc == null) {
            throw new BizException(
                    ErrorCode.SYS_INTERNAL_ERROR,
                    ErrorCode.SYS_INTERNAL_ERROR.userMessage(),
                    "Parsed sidecar missing during classify_and_triage: sidecarKey=" + sidecarKey
            );
        }

        String sample = TextQualityGate.buildClassificationSample(
                parsedDoc,
                TextQualityGate.DEFAULT_CLASSIFICATION_SAMPLE_CHARS
        );
        String userPrompt = buildClassificationUserPrompt(title, userInitialTagName, sample);

        // External AI call strictly OUTSIDE any DB transaction
        ClassificationAiReply reply = aiPort.chatForObject(
                CLASSIFICATION_SYSTEM_PROMPT,
                userPrompt,
                ClassificationAiReply.class
        );

        MaterialTag inferredTag = parseInferredTag(reply != null ? reply.tag() : null);
        BigDecimal confidence = normalizeConfidence(reply != null ? reply.confidence() : null);
        String reason = truncate(
                reply != null && reply.reason() != null && !reply.reason().isBlank()
                        ? reply.reason().trim()
                        : "AI 未返回详细依据",
                MAX_REASON_LENGTH
        );

        boolean matchesUserTag = inferredTag != null && inferredTag.name().equals(userInitialTagName);
        boolean confidentEnough = confidence.compareTo(AUTO_PASS_CONFIDENCE_THRESHOLD) >= 0;
        boolean autoPass = matchesUserTag && confidentEnough;

        Map<String, Object> nextState = new HashMap<>();
        nextState.put(KEY_VERSION_NO, (long) currentVersionNo);
        nextState.put(KEY_AI_INFERRED_TAG, inferredTag != null ? inferredTag.name() : MaterialTag.OTHER.name());
        nextState.put(KEY_AI_CONFIDENCE, confidence.toPlainString());
        nextState.put(KEY_AI_INFER_REASON, reason);
        nextState.put(KEY_AUTO_PASSED, autoPass);
        nextState.put(KEY_ROUTE, autoPass ? NODE_MARK_AUTO_PASSED : NODE_PAUSE_AWAITING_CONFIRM);
        return nextState;
    }

    private Map<String, Object> markAutoPassed(OverAllState state) {
        long materialId = requireLong(state, KEY_MATERIAL_ID);
        int expectedVersionNo = (int) requireLong(state, KEY_VERSION_NO);
        MaterialTag inferredTag = MaterialTag.valueOf(
                state.value(KEY_AI_INFERRED_TAG, String.class).orElse(MaterialTag.OTHER.name())
        );
        BigDecimal confidence = new BigDecimal(
                state.value(KEY_AI_CONFIDENCE, String.class).orElse("0.0000")
        );
        String reason = state.value(KEY_AI_INFER_REASON, String.class).orElse("");

        boolean updated = Boolean.TRUE.equals(transactionTemplate.execute(tx ->
                materialRepositoryPort.casMarkAutoPassed(
                        materialId,
                        expectedVersionNo,
                        inferredTag,
                        confidence,
                        reason,
                        inferredTag
                )
        ));
        if (!updated) {
            log.warn("CAS update skipped in mark_auto_passed; short-circuiting to END: materialId={}, expectedVersionNo={}",
                    materialId, expectedVersionNo);
            return Map.of(
                    KEY_VERSION_NO, (long) expectedVersionNo,
                    KEY_ROUTE, StateGraph.END,
                    KEY_FINAL_PARSING_STATUS, "CAS_SKIPPED"
            );
        }
        return Map.of(
                KEY_VERSION_NO, (long) (expectedVersionNo + 1),
                KEY_ROUTE, NODE_SEMANTIC_DECOMPOSE,
                KEY_FINAL_PARSING_STATUS, ParsingStatus.CLASSIFICATION_READY.name()
        );
    }

    private Map<String, Object> pauseAwaitingConfirm(OverAllState state) {
        long materialId = requireLong(state, KEY_MATERIAL_ID);
        int expectedVersionNo = (int) requireLong(state, KEY_VERSION_NO);
        MaterialTag inferredTag = MaterialTag.valueOf(
                state.value(KEY_AI_INFERRED_TAG, String.class).orElse(MaterialTag.OTHER.name())
        );
        BigDecimal confidence = new BigDecimal(
                state.value(KEY_AI_CONFIDENCE, String.class).orElse("0.0000")
        );
        String reason = state.value(KEY_AI_INFER_REASON, String.class).orElse("");

        boolean updated = Boolean.TRUE.equals(transactionTemplate.execute(tx ->
                materialRepositoryPort.casMarkAwaitingConfirm(
                        materialId,
                        expectedVersionNo,
                        inferredTag,
                        confidence,
                        reason
                )
        ));
        if (!updated) {
            log.warn("CAS update skipped in pause_awaiting_confirm: materialId={}, expectedVersionNo={}",
                    materialId, expectedVersionNo);
        }
        return Map.of(
                KEY_VERSION_NO, (long) (updated ? expectedVersionNo + 1 : expectedVersionNo),
                KEY_FINAL_PARSING_STATUS, ParsingStatus.AWAITING_CONFIRM.name()
        );
    }

    private Map<String, Object> markClassificationReady(OverAllState state) {
        long materialId = requireLong(state, KEY_MATERIAL_ID);
        int expectedVersionNo = (int) requireLong(state, KEY_VERSION_NO);

        boolean updated = Boolean.TRUE.equals(transactionTemplate.execute(tx ->
                materialRepositoryPort.casMarkClassificationReady(materialId, expectedVersionNo)
        ));
        if (!updated) {
            log.warn("CAS update skipped in mark_classification_ready; short-circuiting to END: materialId={}, expectedVersionNo={}",
                    materialId, expectedVersionNo);
            return Map.of(
                    KEY_VERSION_NO, (long) expectedVersionNo,
                    KEY_ROUTE, StateGraph.END,
                    KEY_FINAL_PARSING_STATUS, "CAS_SKIPPED"
            );
        }
        return Map.of(
                KEY_VERSION_NO, (long) (expectedVersionNo + 1),
                KEY_ROUTE, NODE_SEMANTIC_DECOMPOSE,
                KEY_FINAL_PARSING_STATUS, ParsingStatus.CLASSIFICATION_READY.name()
        );
    }

    private Map<String, Object> markFailed(OverAllState state) {
        long materialId = requireLong(state, KEY_MATERIAL_ID);
        int expectedVersionNo = (int) requireLong(state, KEY_VERSION_NO);
        String failureCode = state.value(KEY_FAILURE_CODE, String.class)
                .orElse(ErrorCode.MATERIAL_UNREADABLE_OR_CORRUPTED.code());
        String failureReason = truncate(
                state.value(KEY_FAILURE_REASON, String.class).orElse("Document validation failed"),
                MAX_REASON_LENGTH
        );

        boolean updated = Boolean.TRUE.equals(transactionTemplate.execute(tx -> {
            if (materialRepositoryPort.casMarkFailed(materialId, expectedVersionNo, failureCode, failureReason)) {
                return true;
            }
            return materialRepositoryPort.markFailedIfNotTerminal(materialId, failureCode, failureReason);
        }));
        if (!updated) {
            log.warn("Failed status write-back skipped (already terminal): materialId={}", materialId);
        }
        return Map.of(
                KEY_VERSION_NO, (long) (updated ? expectedVersionNo + 1 : expectedVersionNo),
                KEY_FINAL_PARSING_STATUS, ParsingStatus.FAILED.name()
        );
    }

    private Map<String, Object> semanticDecompose(OverAllState state) {
        long materialId = requireLong(state, KEY_MATERIAL_ID);

        // Short TX: load fresh Material, verify stage, CAS -> DECOMPOSING, load enrollment & active course nodes.
        DecomposePrep prep = transactionTemplate.execute(tx -> {
            Optional<Material> existingOpt = materialRepositoryPort.findById(materialId);
            if (existingOpt.isEmpty()) {
                return DecomposePrep.shortCircuit("NOT_FOUND", 0);
            }
            Material current = existingOpt.get();
            if (current.parsingStatus() != ParsingStatus.CLASSIFICATION_READY
                    && current.parsingStatus() != ParsingStatus.DECOMPOSING) {
                return DecomposePrep.shortCircuit(current.parsingStatus().name(), current.versionNo());
            }
            boolean moved = materialRepositoryPort.casUpdateParsingStatus(
                    materialId,
                    current.versionNo(),
                    ParsingStatus.DECOMPOSING
            );
            if (!moved) {
                return DecomposePrep.shortCircuit("CAS_SKIPPED", current.versionNo());
            }
            StudentEnrollment enrollment = enrollmentRepositoryPort.findById(current.enrollmentId())
                    .orElseThrow(() -> new BizException(
                            ErrorCode.NOT_FOUND,
                            "选课记录不存在",
                            "Enrollment not found during semantic_decompose: enrollmentId=" + current.enrollmentId()
                    ));
            List<CourseNode> activeNodes = nodeScopeValidator.loadActiveCourseNodes(enrollment.courseInstanceId());
            return DecomposePrep.ready(current, current.versionNo() + 1, activeNodes);
        });

        if (prep == null || prep.shortCircuitStatus() != null) {
            String status = prep == null ? "NOT_FOUND" : prep.shortCircuitStatus();
            int versionNo = prep == null ? 0 : prep.versionNo();
            log.info("Short-circuiting semantic_decompose without calling AI: materialId={}, reason={}", materialId, status);
            return Map.of(
                    KEY_VERSION_NO, (long) versionNo,
                    KEY_ROUTE, StateGraph.END,
                    KEY_FINAL_PARSING_STATUS, status
            );
        }

        // Renew lease before entering Stage 3 LLM windows; short-circuit immediately if fenced out.
        if (!renewLeaseOrStop(state, materialId, "before_semantic_decompose")) {
            return Map.of(
                    KEY_VERSION_NO, (long) prep.versionNo(),
                    KEY_ROUTE, StateGraph.END,
                    KEY_FINAL_PARSING_STATUS, "LEASE_LOST"
            );
        }

        Material material = prep.material();
        int currentVersionNo = prep.versionNo();
        List<CourseNode> activeNodes = prep.activeNodes();

        // Outside TX: read .parsed.json sidecar (zero re-parse) and partition into <= 6000-char windows.
        String sidecarKey = material.storageUri() + PARSED_SIDECAR_SUFFIX;
        ParsedDocument parsedDoc = tryReadSidecar(sidecarKey);
        if (parsedDoc == null) {
            throw new BizException(
                    ErrorCode.SYS_INTERNAL_ERROR,
                    ErrorCode.SYS_INTERNAL_ERROR.userMessage(),
                    "Parsed sidecar missing during semantic_decompose: sidecarKey=" + sidecarKey
            );
        }

        List<ParsedSection> atomicSections = TextChunker.normalizeAtomicSections(parsedDoc);
        List<List<ParsedSection>> windows = TextChunker.partitionIntoWindows(
                atomicSections,
                TextChunker.DEFAULT_DECOMPOSE_WINDOW_CHARS
        );

        String catalogContext = buildCourseCatalogContext(activeNodes);
        String effectiveTag = material.confirmedTag() != null
                ? material.confirmedTag().name()
                : material.userInitialTag().name();

        List<MaterialItemRepositoryPort.MaterialItemWithRefs> itemDrafts = new ArrayList<>();
        Map<String, ConceptCandidateDraft> dedupedCandidates = new LinkedHashMap<>();
        int nextItemSeq = 1;

        for (int windowIndex = 0; windowIndex < windows.size(); windowIndex++) {
            List<ParsedSection> window = windows.get(windowIndex);
            String userPrompt = buildDecomposeUserPrompt(
                    material.title(),
                    effectiveTag,
                    windowIndex + 1,
                    windows.size(),
                    catalogContext,
                    window
            );

            DecomposeAiReply reply = aiPort.chatForObject(
                    DECOMPOSE_SYSTEM_PROMPT,
                    userPrompt,
                    DecomposeAiReply.class
            );

            List<TextChunker.SectionRangePlan> rawRanges = new ArrayList<>();
            if (reply != null && reply.items() != null) {
                for (DecomposeItemPlan plan : reply.items()) {
                    if (plan == null) {
                        continue;
                    }
                    MaterialItemType itemType = parseItemType(plan.itemType());
                    boolean hasAttempt = itemType == MaterialItemType.EXERCISE_ITEM
                            && Boolean.TRUE.equals(plan.hasIdentifiableAttempt());
                    rawRanges.add(TextChunker.SectionRangePlan.of(
                            plan.startSectionIdx(),
                            plan.endSectionIdx(),
                            itemType,
                            hasAttempt,
                            plan.matchedCourseNodeIds()
                    ));
                }
            }

            List<TextChunker.SectionRangePlan> normalizedPlans =
                    TextChunker.normalizeSectionRanges(rawRanges, window.size());

            List<Integer> windowItemSeqs = new ArrayList<>(normalizedPlans.size());
            for (TextChunker.SectionRangePlan plan : normalizedPlans) {
                int itemSeq = nextItemSeq++;
                windowItemSeqs.add(itemSeq);

                String rawContent = TextChunker.joinSectionContents(window, plan.startIdx(), plan.endIdx());
                String sourceLocator = TextChunker.mergeSourceLocators(window, plan.startIdx(), plan.endIdx());
                boolean hasAttempt = plan.itemType() == MaterialItemType.EXERCISE_ITEM
                        && plan.hasIdentifiableAttempt();

                MaterialItem item = new MaterialItem(
                        0L,
                        materialId,
                        material.enrollmentId(),
                        material.studentId(),
                        itemSeq,
                        plan.itemType(),
                        sourceLocator,
                        rawContent,
                        hasAttempt,
                        null,
                        null
                );

                List<Long> validNodeIds = nodeScopeValidator.filterValidCourseNodeIds(
                        activeNodes,
                        plan.matchedCourseNodeIds()
                );
                List<MaterialItemNodeRef> nodeRefs = new ArrayList<>(validNodeIds.size());
                for (Long nodeId : validNodeIds) {
                    nodeRefs.add(new MaterialItemNodeRef(
                            0L,
                            0L,
                            material.enrollmentId(),
                            new NodeRef(NodeType.COURSE_NODE, nodeId),
                            NodeRelationSource.AI_MAPPED,
                            DEFAULT_RELEVANCE_WEIGHT,
                            null,
                            null
                    ));
                }
                itemDrafts.add(new MaterialItemRepositoryPort.MaterialItemWithRefs(item, nodeRefs));
            }

            if (reply != null && reply.outOfSyllabusConcepts() != null) {
                for (ConceptCandidatePlan concept : reply.outOfSyllabusConcepts()) {
                    if (concept == null || concept.suggestedTitle() == null || concept.suggestedTitle().isBlank()) {
                        continue;
                    }
                    String trimmedTitle = truncate(collapseWhitespace(concept.suggestedTitle()), MAX_CANDIDATE_TITLE_LENGTH);
                    if (trimmedTitle.isEmpty()) {
                        continue;
                    }
                    String normalizedKey = normalizeConceptTitleKey(trimmedTitle);
                    if (normalizedKey.isEmpty() || dedupedCandidates.containsKey(normalizedKey)) {
                        continue;
                    }
                    String description = concept.suggestedDescription() == null || concept.suggestedDescription().isBlank()
                            ? null
                            : truncate(concept.suggestedDescription().trim(), MAX_CANDIDATE_DESC_LENGTH);
                    Integer linkedItemSeq = null;
                    if (concept.sourceItemIndex() != null
                            && concept.sourceItemIndex() >= 0
                            && concept.sourceItemIndex() < windowItemSeqs.size()) {
                        linkedItemSeq = windowItemSeqs.get(concept.sourceItemIndex());
                    }
                    dedupedCandidates.put(normalizedKey, new ConceptCandidateDraft(
                            trimmedTitle,
                            description,
                            linkedItemSeq
                    ));
                }
            }

            // Renew lease after each window; if fenced out, stop immediately without burning further tokens.
            if (!renewLeaseOrStop(state, materialId, "semantic_decompose_window_" + (windowIndex + 1))) {
                return Map.of(
                        KEY_VERSION_NO, (long) currentVersionNo,
                        KEY_ROUTE, StateGraph.END,
                        KEY_FINAL_PARSING_STATUS, "LEASE_LOST"
                );
            }
        }

        // Single short TX: CAS -> EMBEDDING + atomically replace material_items, node_refs, and concept_candidates.
        boolean committed = Boolean.TRUE.equals(transactionTemplate.execute(tx -> {
            boolean casOk = materialRepositoryPort.casUpdateParsingStatus(
                    materialId,
                    currentVersionNo,
                    ParsingStatus.EMBEDDING
            );
            if (!casOk) {
                return false;
            }
            List<MaterialItemRepositoryPort.MaterialItemWithRefs> persistedItems =
                    materialItemRepositoryPort.replaceAllByMaterialId(materialId, itemDrafts);

            Map<Integer, Long> itemIdBySeq = new HashMap<>(persistedItems.size());
            for (MaterialItemRepositoryPort.MaterialItemWithRefs persisted : persistedItems) {
                itemIdBySeq.put(persisted.item().itemSeq(), persisted.item().itemId());
            }

            List<ConceptCandidate> candidates = new ArrayList<>(dedupedCandidates.size());
            for (ConceptCandidateDraft draft : dedupedCandidates.values()) {
                Long sourceItemId = draft.sourceItemSeq() != null
                        ? itemIdBySeq.get(draft.sourceItemSeq())
                        : null;
                candidates.add(new ConceptCandidate(
                        0L,
                        material.enrollmentId(),
                        material.studentId(),
                        materialId,
                        sourceItemId,
                        draft.suggestedTitle(),
                        draft.suggestedDescription(),
                        ConceptCandidateStatus.PENDING,
                        null,
                        null,
                        null
                ));
            }
            conceptCandidateRepositoryPort.replaceBySourceMaterialId(materialId, candidates);
            return true;
        }));

        if (!committed) {
            log.warn("CAS update to EMBEDDING failed in semantic_decompose; short-circuiting to END: materialId={}, expectedVersionNo={}",
                    materialId, currentVersionNo);
            return Map.of(
                    KEY_VERSION_NO, (long) currentVersionNo,
                    KEY_ROUTE, StateGraph.END,
                    KEY_FINAL_PARSING_STATUS, "CAS_SKIPPED"
            );
        }

        return Map.of(
                KEY_VERSION_NO, (long) (currentVersionNo + 1),
                KEY_ROUTE, NODE_CHUNK_AND_EMBED,
                KEY_FINAL_PARSING_STATUS, ParsingStatus.EMBEDDING.name()
        );
    }

    private Map<String, Object> chunkAndEmbed(OverAllState state) {
        long materialId = requireLong(state, KEY_MATERIAL_ID);

        // Short TX: load fresh Material, persisted material_items + node refs, and course node titles.
        EmbedPrep prep = transactionTemplate.execute(tx -> {
            Optional<Material> existingOpt = materialRepositoryPort.findById(materialId);
            if (existingOpt.isEmpty()) {
                return EmbedPrep.shortCircuit("NOT_FOUND", 0);
            }
            Material current = existingOpt.get();
            if (current.parsingStatus() != ParsingStatus.EMBEDDING) {
                return EmbedPrep.shortCircuit(current.parsingStatus().name(), current.versionNo());
            }
            List<MaterialItemRepositoryPort.MaterialItemWithRefs> itemsWithRefs =
                    materialItemRepositoryPort.findWithNodeRefsByMaterialId(materialId);

            Map<Long, String> nodeTitleById = new HashMap<>();
            enrollmentRepositoryPort.findById(current.enrollmentId()).ifPresent(enrollment -> {
                for (CourseNode node : nodeScopeValidator.loadActiveCourseNodes(enrollment.courseInstanceId())) {
                    nodeTitleById.put(node.courseNodeId(), node.title());
                }
            });
            return EmbedPrep.ready(current, itemsWithRefs, nodeTitleById);
        });

        if (prep == null || prep.shortCircuitStatus() != null) {
            String status = prep == null ? "NOT_FOUND" : prep.shortCircuitStatus();
            int versionNo = prep == null ? 0 : prep.versionNo();
            log.info("Short-circuiting chunk_and_embed without calling Embedding API: materialId={}, reason={}",
                    materialId, status);
            return Map.of(
                    KEY_VERSION_NO, (long) versionNo,
                    KEY_FINAL_PARSING_STATUS, status
            );
        }

        Material material = prep.material();
        int currentVersionNo = material.versionNo();

        // Outside TX: pure-Java sliding-window chunking + Contextual Embedding input preparation.
        List<ChunkDraft> chunkDrafts = new ArrayList<>();
        for (MaterialItemRepositoryPort.MaterialItemWithRefs itemWithRefs : prep.itemsWithRefs()) {
            MaterialItem item = itemWithRefs.item();
            List<String> cleanChunks = TextChunker.chunk(item.rawContent());
            if (cleanChunks.isEmpty()) {
                continue;
            }
            List<String> mountedTitles = new ArrayList<>();
            for (MaterialItemNodeRef ref : itemWithRefs.nodeRefs()) {
                if (ref.targetNodeType() == NodeType.COURSE_NODE) {
                    String nodeTitle = prep.nodeTitleById().get(ref.targetNodeId());
                    if (nodeTitle != null && !nodeTitle.isBlank()) {
                        mountedTitles.add(nodeTitle);
                    }
                }
            }
            String contextualPrefix = buildContextualPrefix(material.title(), item.sourceLocator(), mountedTitles);
            for (int chunkIdx = 0; chunkIdx < cleanChunks.size(); chunkIdx++) {
                String cleanText = cleanChunks.get(chunkIdx);
                String contextualInput = contextualPrefix + "\n" + cleanText;
                chunkDrafts.add(new ChunkDraft(item.itemId(), chunkIdx, cleanText, contextualInput));
            }
        }

        // Outside TX: batched AiPort.embedBatch (<= 16 per batch) + extendLease after each batch.
        String embeddingModelVersion = normalizeModelVersion(aiPort.embeddingModelVersion());
        List<MaterialChunk> chunksToPersist = new ArrayList<>(chunkDrafts.size());

        int batchNumber = 0;
        for (int start = 0; start < chunkDrafts.size(); start += EMBED_BATCH_SIZE) {
            batchNumber++;
            int end = Math.min(chunkDrafts.size(), start + EMBED_BATCH_SIZE);
            List<ChunkDraft> batch = chunkDrafts.subList(start, end);
            List<String> contextualInputs = batch.stream()
                    .map(ChunkDraft::contextualEmbeddingInput)
                    .toList();

            List<float[]> vectors = aiPort.embedBatch(contextualInputs);
            if (vectors == null || vectors.size() != batch.size()) {
                throw new BizException(
                        ErrorCode.AI_UPSTREAM_ERROR,
                        ErrorCode.AI_UPSTREAM_ERROR.userMessage(),
                        "Embedding batch size mismatch: expected=" + batch.size()
                                + ", actual=" + (vectors == null ? 0 : vectors.size())
                );
            }

            for (int i = 0; i < batch.size(); i++) {
                ChunkDraft draft = batch.get(i);
                chunksToPersist.add(new MaterialChunk(
                        0L,
                        materialId,
                        draft.itemId(),
                        material.enrollmentId(),
                        material.studentId(),
                        draft.chunkIndex(),
                        draft.cleanChunkText(),
                        draft.cleanChunkText().length(),
                        vectors.get(i),
                        embeddingModelVersion,
                        null
                ));
            }

            if (!renewLeaseOrStop(state, materialId, "chunk_and_embed_batch_" + batchNumber)) {
                return Map.of(
                        KEY_VERSION_NO, (long) currentVersionNo,
                        KEY_FINAL_PARSING_STATUS, "LEASE_LOST"
                );
            }
        }

        // Single short TX: CAS -> COMPLETED + atomically replace material_chunks.
        boolean committed = Boolean.TRUE.equals(transactionTemplate.execute(tx -> {
            boolean casOk = materialRepositoryPort.casUpdateParsingStatus(
                    materialId,
                    currentVersionNo,
                    ParsingStatus.COMPLETED
            );
            if (!casOk) {
                return false;
            }
            materialChunkRepositoryPort.replaceByMaterialId(materialId, chunksToPersist);
            return true;
        }));

        if (!committed) {
            log.warn("CAS update to COMPLETED failed in chunk_and_embed; skipping chunk write and sidecar cleanup: materialId={}, expectedVersionNo={}",
                    materialId, currentVersionNo);
            return Map.of(
                    KEY_VERSION_NO, (long) currentVersionNo,
                    KEY_FINAL_PARSING_STATUS, "CAS_SKIPPED"
            );
        }

        // Clean up .parsed.json sidecar strictly AFTER the COMPLETED transaction commits.
        String sidecarKey = material.storageUri() + PARSED_SIDECAR_SUFFIX;
        storagePort.deleteQuietly(sidecarKey);

        return Map.of(
                KEY_VERSION_NO, (long) (currentVersionNo + 1),
                KEY_FINAL_PARSING_STATUS, ParsingStatus.COMPLETED.name()
        );
    }

    private boolean renewLeaseOrStop(OverAllState state, long materialId, String phase) {
        Long jobId = optionalLong(state, KEY_JOB_ID);
        String workerId = state.value(KEY_WORKER_ID, String.class).orElse(null);
        Long attemptCountLong = optionalLong(state, KEY_ATTEMPT_COUNT);
        if (jobId == null || jobId <= 0 || workerId == null || workerId.isBlank()
                || attemptCountLong == null || attemptCountLong <= 0) {
            // Direct graph invocation without an AsyncJob lease -> no-op.
            return true;
        }
        int attemptCount = attemptCountLong.intValue();
        Duration leaseDuration = Duration.ofSeconds(asyncJobProperties.defaultLeaseSeconds());
        boolean extended = Boolean.TRUE.equals(transactionTemplate.execute(tx ->
                asyncJobRepositoryPort.extendLease(jobId, workerId, attemptCount, leaseDuration)
        ));
        if (!extended) {
            log.warn("Lease renewal rejected by fencing; short-circuiting MaterialIngestionGraph: materialId={}, jobId={}, workerId={}, attemptCount={}, phase={}",
                    materialId, jobId, workerId, attemptCount, phase);
        }
        return extended;
    }

    private String routeByState(OverAllState state) {
        return state.value(KEY_ROUTE, String.class).orElse(StateGraph.END);
    }

    private static boolean isAlreadyPastExtractStage(ParsingStatus status) {
        return status.isTerminal()
                || status == ParsingStatus.CLASSIFICATION_READY
                || status == ParsingStatus.AWAITING_CONFIRM
                || status == ParsingStatus.DECOMPOSING
                || status == ParsingStatus.EMBEDDING;
    }

    private ParsedDocument tryReadSidecar(String sidecarKey) {
        Optional<String> rawOpt = storagePort.readText(sidecarKey);
        if (rawOpt.isEmpty() || rawOpt.get().isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(rawOpt.get(), ParsedDocument.class);
        } catch (RuntimeException ex) {
            log.warn("Corrupted parsed sidecar ignored and will be regenerated: sidecarKey={}", sidecarKey, ex);
            return null;
        }
    }

    static String buildContextualPrefix(String materialTitle, String sourceLocator, List<String> mountedNodeTitles) {
        String safeTitle = sanitizeInline(materialTitle, 50);
        String safeLocator = sanitizeInline(sourceLocator, 40);
        StringBuilder sb = new StringBuilder("[资料: ");
        sb.append(safeTitle.isEmpty() ? "未命名资料" : safeTitle);
        if (!safeLocator.isEmpty()) {
            sb.append(" | 定位: ").append(safeLocator);
        }
        if (mountedNodeTitles != null && !mountedNodeTitles.isEmpty()) {
            List<String> top3 = mountedNodeTitles.stream()
                    .filter(t -> t != null && !t.isBlank())
                    .map(t -> sanitizeInline(t, 30))
                    .filter(t -> !t.isEmpty())
                    .distinct()
                    .limit(MAX_CONTEXT_NODE_TITLES)
                    .toList();
            if (!top3.isEmpty()) {
                sb.append(" | 知识点: ").append(String.join(", ", top3));
            }
        }
        if (sb.length() >= MAX_CONTEXT_PREFIX_CHARS) {
            sb.setLength(MAX_CONTEXT_PREFIX_CHARS - 1);
        }
        sb.append(']');
        return sb.toString();
    }

    static String normalizeConceptTitleKey(String title) {
        if (title == null) {
            return "";
        }
        return collapseWhitespace(title).toLowerCase(Locale.ROOT);
    }

    private static String collapseWhitespace(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.trim().replaceAll("\\s+", " ");
    }

    private static String sanitizeInline(String raw, int maxLen) {
        if (raw == null) {
            return "";
        }
        String collapsed = collapseWhitespace(raw);
        return collapsed.length() <= maxLen ? collapsed : collapsed.substring(0, maxLen);
    }

    private static String normalizeModelVersion(String raw) {
        if (raw == null || raw.isBlank()) {
            return "unknown";
        }
        return truncate(raw.trim(), MAX_MODEL_VERSION_LENGTH);
    }

    private static String buildCourseCatalogContext(List<CourseNode> activeNodes) {
        if (activeNodes == null || activeNodes.isEmpty()) {
            return "(empty course catalog)";
        }
        StringBuilder sb = new StringBuilder();
        for (CourseNode node : activeNodes) {
            sb.append("- id=").append(node.courseNodeId())
                    .append(" | type=").append(node.nodeType().name());
            if (node.parentCourseNodeId() != null) {
                sb.append(" | parentId=").append(node.parentCourseNodeId());
            }
            sb.append(" | title=").append(sanitizeInline(node.title(), 80));
            if (node.description() != null && !node.description().isBlank()) {
                sb.append(" | desc=").append(sanitizeInline(node.description(), 120));
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static String buildDecomposeUserPrompt(
            String title,
            String materialTag,
            int windowNo,
            int totalWindows,
            String catalogContext,
            List<ParsedSection> window
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("Material Title: ").append(title).append('\n');
        sb.append("Confirmed Material Tag: ").append(materialTag).append('\n');
        sb.append("Window: ").append(windowNo).append('/').append(totalWindows)
                .append(" (sections 0..").append(window.size() - 1).append(")\n\n");
        sb.append("Course Knowledge Node Catalog:\n");
        sb.append(catalogContext).append('\n');
        sb.append("Atomic Sections:\n");
        for (int i = 0; i < window.size(); i++) {
            ParsedSection sec = window.get(i);
            sb.append("[Section ").append(i).append(" | locator=")
                    .append(sec.sourceLocator() == null ? "section:" + (i + 1) : sec.sourceLocator())
                    .append("]\n")
                    .append(sec.content())
                    .append("\n\n");
        }
        sb.append("Return strict JSON covering all sections 0..").append(window.size() - 1)
                .append(" with KNOWLEDGE_POINT preferred over CHAPTER.");
        return sb.toString();
    }

    private static MaterialItemType parseItemType(String rawType) {
        if (rawType == null || rawType.isBlank()) {
            return MaterialItemType.CONTENT_SECTION;
        }
        String normalized = rawType.trim().toUpperCase(Locale.ROOT);
        if (MaterialItemType.EXERCISE_ITEM.name().equals(normalized)) {
            return MaterialItemType.EXERCISE_ITEM;
        }
        return MaterialItemType.CONTENT_SECTION;
    }

    private static Map<String, Object> buildGateFailureState(int versionNo, String failureCode, String failureReason) {
        Map<String, Object> map = new HashMap<>();
        map.put(KEY_VERSION_NO, (long) versionNo);
        map.put(KEY_ROUTE, NODE_MARK_FAILED);
        map.put(KEY_FAILURE_CODE, failureCode);
        map.put(KEY_FAILURE_REASON, truncate(failureReason, MAX_REASON_LENGTH));
        return map;
    }

    private static String buildClassificationUserPrompt(String title, String userInitialTag, String sample) {
        return """
                Material Title: %s
                User Initial Tag: %s
                Document Content Sample (head + middle + tail):
                ---
                %s
                ---
                Classify the material based primarily on the actual content sample (do not blindly agree with User Initial Tag).
                """.formatted(title, userInitialTag, sample);
    }

    private static MaterialTag parseInferredTag(String rawTag) {
        if (rawTag == null || rawTag.isBlank()) {
            return null;
        }
        String normalized = rawTag.trim().toUpperCase(Locale.ROOT);
        for (MaterialTag tag : MaterialTag.values()) {
            if (tag.name().equals(normalized)) {
                return tag;
            }
        }
        return null;
    }

    private static BigDecimal normalizeConfidence(BigDecimal raw) {
        if (raw == null) {
            return BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);
        }
        BigDecimal clamped = raw;
        if (clamped.compareTo(BigDecimal.ZERO) < 0) {
            clamped = BigDecimal.ZERO;
        } else if (clamped.compareTo(BigDecimal.ONE) > 0) {
            clamped = BigDecimal.ONE;
        }
        return clamped.setScale(4, RoundingMode.HALF_UP);
    }

    private static long requireLong(OverAllState state, String key) {
        Long value = optionalLong(state, key);
        if (value == null) {
            throw new IllegalStateException("Missing numeric scalar state key=" + key);
        }
        return value;
    }

    private static Long optionalLong(OverAllState state, String key) {
        Object val = state.data().get(key);
        if (val instanceof Number number) {
            return number.longValue();
        }
        if (val instanceof String str && !str.isBlank()) {
            return Long.parseLong(str.trim());
        }
        return null;
    }

    private static BizException unwrapBizException(Throwable ex) {
        Throwable cursor = ex;
        while (cursor != null) {
            if (cursor instanceof BizException biz) {
                return biz;
            }
            cursor = cursor.getCause();
        }
        return null;
    }

    private static String resolveDetail(BizException ex) {
        if (ex.detailMessage() != null && !ex.detailMessage().isBlank()) {
            return ex.detailMessage();
        }
        return ex.userMessage();
    }

    private static String truncate(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        return raw.length() <= maxLen ? raw : raw.substring(0, maxLen);
    }

    private record DecomposePrep(
            Material material,
            int versionNo,
            List<CourseNode> activeNodes,
            String shortCircuitStatus
    ) {
        static DecomposePrep ready(Material material, int versionNo, List<CourseNode> activeNodes) {
            return new DecomposePrep(material, versionNo, activeNodes, null);
        }

        static DecomposePrep shortCircuit(String status, int versionNo) {
            return new DecomposePrep(null, versionNo, List.of(), status);
        }
    }

    private record EmbedPrep(
            Material material,
            List<MaterialItemRepositoryPort.MaterialItemWithRefs> itemsWithRefs,
            Map<Long, String> nodeTitleById,
            String shortCircuitStatus,
            int versionNo
    ) {
        static EmbedPrep ready(
                Material material,
                List<MaterialItemRepositoryPort.MaterialItemWithRefs> itemsWithRefs,
                Map<Long, String> nodeTitleById
        ) {
            return new EmbedPrep(material, itemsWithRefs, nodeTitleById, null, material.versionNo());
        }

        static EmbedPrep shortCircuit(String status, int versionNo) {
            return new EmbedPrep(null, List.of(), Map.of(), status, versionNo);
        }
    }

    private record ConceptCandidateDraft(
            String suggestedTitle,
            String suggestedDescription,
            Integer sourceItemSeq
    ) {
    }

    private record ChunkDraft(
            long itemId,
            int chunkIndex,
            String cleanChunkText,
            String contextualEmbeddingInput
    ) {
    }

    public record ClassificationAiReply(
            String tag,
            BigDecimal confidence,
            String reason
    ) {
    }

    public record DecomposeAiReply(
            List<DecomposeItemPlan> items,
            List<ConceptCandidatePlan> outOfSyllabusConcepts
    ) {
    }

    public record DecomposeItemPlan(
            String itemType,
            int startSectionIdx,
            int endSectionIdx,
            Boolean hasIdentifiableAttempt,
            List<Long> matchedCourseNodeIds
    ) {
    }

    public record ConceptCandidatePlan(
            String suggestedTitle,
            String suggestedDescription,
            Integer sourceItemIndex
    ) {
    }
}
