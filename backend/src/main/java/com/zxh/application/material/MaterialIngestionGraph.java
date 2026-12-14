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
import com.zxh.domain.algorithm.TextQualityGate;
import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.material.ClassificationStatus;
import com.zxh.domain.material.Material;
import com.zxh.domain.material.MaterialTag;
import com.zxh.domain.material.ParsedDocument;
import com.zxh.domain.material.ParsingStatus;
import com.zxh.domain.port.AiPort;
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
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionException;

@Component
public class MaterialIngestionGraph {

    public static final String NODE_EXTRACT_AND_GATE = "extract_and_gate";
    public static final String NODE_CLASSIFY_AND_TRIAGE = "classify_and_triage";
    public static final String NODE_MARK_AUTO_PASSED = "mark_auto_passed";
    public static final String NODE_PAUSE_AWAITING_CONFIRM = "pause_awaiting_confirm";
    public static final String NODE_MARK_CLASSIFICATION_READY = "mark_classification_ready";
    public static final String NODE_MARK_FAILED = "mark_failed";

    public static final BigDecimal AUTO_PASS_CONFIDENCE_THRESHOLD = new BigDecimal("0.60");
    public static final String PARSED_SIDECAR_SUFFIX = ".parsed.json";

    private static final String KEY_MATERIAL_ID = "materialId";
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

    private static final int MAX_REASON_LENGTH = 1000;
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

    private final MaterialRepositoryPort materialRepositoryPort;
    private final StoragePort storagePort;
    private final ParserPort parserPort;
    private final AiPort aiPort;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper objectMapper;
    private final CompiledGraph compiledGraph;

    public MaterialIngestionGraph(
            MaterialRepositoryPort materialRepositoryPort,
            StoragePort storagePort,
            ParserPort parserPort,
            AiPort aiPort,
            TransactionTemplate transactionTemplate,
            ObjectMapper objectMapper
    ) {
        this.materialRepositoryPort = materialRepositoryPort;
        this.storagePort = storagePort;
        this.parserPort = parserPort;
        this.aiPort = aiPort;
        this.transactionTemplate = transactionTemplate;
        this.objectMapper = objectMapper;
        this.compiledGraph = buildCompiledGraph();
    }

    public OverAllState execute(long materialId) {
        try {
            return compiledGraph.invoke(Map.of(KEY_MATERIAL_ID, materialId))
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
            StateGraph graph = new StateGraph("material-ingestion-v1a", strategyFactory)
                    .addNode(NODE_EXTRACT_AND_GATE, AsyncNodeAction.node_async(this::extractAndGate))
                    .addNode(NODE_CLASSIFY_AND_TRIAGE, AsyncNodeAction.node_async(this::classifyAndTriage))
                    .addNode(NODE_MARK_AUTO_PASSED, AsyncNodeAction.node_async(this::markAutoPassed))
                    .addNode(NODE_PAUSE_AWAITING_CONFIRM, AsyncNodeAction.node_async(this::pauseAwaitingConfirm))
                    .addNode(NODE_MARK_CLASSIFICATION_READY, AsyncNodeAction.node_async(this::markClassificationReady))
                    .addNode(NODE_MARK_FAILED, AsyncNodeAction.node_async(this::markFailed))
                    .addEdge(StateGraph.START, NODE_EXTRACT_AND_GATE)
                    .addConditionalEdges(
                            NODE_EXTRACT_AND_GATE,
                            AsyncEdgeAction.edge_async(this::routeAfterExtract),
                            Map.of(
                                    NODE_MARK_FAILED, NODE_MARK_FAILED,
                                    NODE_MARK_CLASSIFICATION_READY, NODE_MARK_CLASSIFICATION_READY,
                                    NODE_CLASSIFY_AND_TRIAGE, NODE_CLASSIFY_AND_TRIAGE,
                                    StateGraph.END, StateGraph.END
                            )
                    )
                    .addConditionalEdges(
                            NODE_CLASSIFY_AND_TRIAGE,
                            AsyncEdgeAction.edge_async(this::routeAfterClassify),
                            Map.of(
                                    NODE_MARK_AUTO_PASSED, NODE_MARK_AUTO_PASSED,
                                    NODE_PAUSE_AWAITING_CONFIRM, NODE_PAUSE_AWAITING_CONFIRM,
                                    StateGraph.END, StateGraph.END
                            )
                    )
                    .addEdge(NODE_MARK_AUTO_PASSED, StateGraph.END)
                    .addEdge(NODE_PAUSE_AWAITING_CONFIRM, StateGraph.END)
                    .addEdge(NODE_MARK_CLASSIFICATION_READY, StateGraph.END)
                    .addEdge(NODE_MARK_FAILED, StateGraph.END);
            return graph.compile();
        } catch (GraphStateException ex) {
            throw new IllegalStateException("Failed to compile MaterialIngestionGraph", ex);
        }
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
            if (isAlreadySettledForV1a(current.parsingStatus())) {
                return current;
            }
            if (current.parsingStatus() != ParsingStatus.EXTRACTING) {
                boolean updated = materialRepositoryPort.casUpdateParsingStatus(
                        materialId,
                        current.versionNo(),
                        ParsingStatus.EXTRACTING
                );
                if (!updated) {
                    return materialRepositoryPort.findById(materialId).orElse(current);
                }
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
        if (isAlreadySettledForV1a(prepared.parsingStatus())) {
            log.info("Material already in {} state, skipping ingestion: materialId={}",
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

    private String routeAfterExtract(OverAllState state) {
        return state.value(KEY_ROUTE, String.class).orElse(StateGraph.END);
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

    private String routeAfterClassify(OverAllState state) {
        return state.value(KEY_ROUTE, String.class).orElse(StateGraph.END);
    }

    private static boolean isAlreadySettledForV1a(ParsingStatus status) {
        return status.isTerminal()
                || status == ParsingStatus.CLASSIFICATION_READY
                || status == ParsingStatus.AWAITING_CONFIRM;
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
            log.warn("CAS update skipped in mark_auto_passed: materialId={}, expectedVersionNo={}",
                    materialId, expectedVersionNo);
        }
        return Map.of(
                KEY_VERSION_NO, (long) (updated ? expectedVersionNo + 1 : expectedVersionNo),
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
            log.warn("CAS update skipped in mark_classification_ready: materialId={}, expectedVersionNo={}",
                    materialId, expectedVersionNo);
        }
        return Map.of(
                KEY_VERSION_NO, (long) (updated ? expectedVersionNo + 1 : expectedVersionNo),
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
        Object val = state.data().get(key);
        if (val instanceof Number number) {
            return number.longValue();
        }
        if (val instanceof String str && !str.isBlank()) {
            return Long.parseLong(str.trim());
        }
        throw new IllegalStateException("Missing numeric scalar state key=" + key);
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

    public record ClassificationAiReply(
            String tag,
            BigDecimal confidence,
            String reason
    ) {
    }
}
