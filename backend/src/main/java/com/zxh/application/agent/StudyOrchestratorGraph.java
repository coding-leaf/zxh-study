package com.zxh.application.agent;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.KeyStrategyFactory;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.AsyncEdgeAction;
import com.alibaba.cloud.ai.graph.action.AsyncNodeAction;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.zxh.application.course.CourseEnrollmentService;
import com.zxh.domain.auth.AuthenticatedUser;
import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.course.StudentEnrollment;
import com.zxh.domain.port.AgentMemoryPort;
import com.zxh.domain.port.AiPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Single-process Study Orchestrator Agent backed by Alibaba {@link StateGraph}.
 * Each LLM round enters {@link AiPort} independently and immediately releases the Resilience4j bulkhead
 * before tool execution runs outside the bulkhead, preventing reentrant deadlock on RAG embeddings.
 */
@Component
public class StudyOrchestratorGraph {

    public static final String NODE_LLM_REASON = "llm_reason";
    public static final String NODE_GUARD_AND_EXECUTE_TOOLS = "guard_and_execute_tools";

    private static final String KEY_TURN_ID = "turnId";
    private static final String KEY_ROUND = "round";
    private static final String KEY_ROUTE = "route";

    private static final Pattern SESSION_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,64}$");
    private static final long MIN_BUDGET_FOR_TOOLS_MS = 8_000L;
    private static final int MAX_CAUSE_DEPTH = 12;

    private static final String SYSTEM_PROMPT = """
            你是 ZXH-Study 的学习总控助手，负责协助学生管理当前选课（enrollmentId）的知识树、资料分类确认、超纲概念采纳与个人笔记问答。
            请严格遵守以下协作规则：
            1. 核实事实：回答前优先使用只读工具获取真实数据，严禁编造 materialId、candidateId、courseNodeId、extNodeId 或笔记引用。
            2. 按需检索（Agentic RAG）：仅当用户问题需要查阅课程讲义/笔记内容或概念细节时才调用 search_personal_notes；闲聊或纯状态查询/操作无需调用检索。
            3. 受控写操作：仅当学生在对话中明确下令确认资料分类、采纳或忽略超纲概念时，才调用 confirm_material_classification / adopt_concept_candidate / ignore_concept_candidate；切勿擅自篡改。
            4. 诚实汇报异常：若工具返回 ok=false，请如实向学生说明被拒原因与可行下一步，绝不可声称失败操作已完成。
            5. 回复使用清晰简洁的中文 Markdown。
            """;

    private static final Logger log = LoggerFactory.getLogger(StudyOrchestratorGraph.class);

    private final CourseEnrollmentService courseEnrollmentService;
    private final AiPort aiPort;
    private final AgentMemoryPort agentMemoryPort;
    private final StudyWorkspaceTools studyWorkspaceTools;
    private final ObjectMapper objectMapper;

    private final int maxUserMessageChars;
    private final int maxToolRounds;
    private final int maxTotalToolCalls;
    private final int maxWriteToolCalls;
    private final int turnBudgetSeconds;
    private final int sessionLockTtlSeconds;
    private final int memoryTtlSeconds;
    private final int memoryMaxTurns;
    private final int maxToolOutputChars;
    private final double temperature;
    private final int maxTokens;

    private final Map<String, TurnState> activeTurns = new ConcurrentHashMap<>();
    private final CompiledGraph compiledGraph;

    public StudyOrchestratorGraph(
            CourseEnrollmentService courseEnrollmentService,
            AiPort aiPort,
            AgentMemoryPort agentMemoryPort,
            StudyWorkspaceTools studyWorkspaceTools,
            ObjectMapper objectMapper,
            @Value("${zxh.agent.max-user-message-chars:1000}") int maxUserMessageChars,
            @Value("${zxh.agent.max-tool-rounds:4}") int maxToolRounds,
            @Value("${zxh.agent.max-total-tool-calls:6}") int maxTotalToolCalls,
            @Value("${zxh.agent.max-write-tool-calls:3}") int maxWriteToolCalls,
            @Value("${zxh.agent.turn-budget-seconds:55}") int turnBudgetSeconds,
            @Value("${zxh.agent.session-lock-ttl-seconds:60}") int sessionLockTtlSeconds,
            @Value("${zxh.agent.memory-ttl-seconds:1800}") int memoryTtlSeconds,
            @Value("${zxh.agent.memory-max-turns:10}") int memoryMaxTurns,
            @Value("${zxh.agent.max-tool-output-chars:4000}") int maxToolOutputChars,
            @Value("${zxh.agent.temperature:0.1}") double temperature,
            @Value("${zxh.agent.max-tokens:1024}") int maxTokens
    ) {
        this.courseEnrollmentService = Objects.requireNonNull(courseEnrollmentService);
        this.aiPort = Objects.requireNonNull(aiPort);
        this.agentMemoryPort = Objects.requireNonNull(agentMemoryPort);
        this.studyWorkspaceTools = Objects.requireNonNull(studyWorkspaceTools);
        this.objectMapper = Objects.requireNonNull(objectMapper);
        this.maxUserMessageChars = maxUserMessageChars;
        this.maxToolRounds = maxToolRounds;
        this.maxTotalToolCalls = maxTotalToolCalls;
        this.maxWriteToolCalls = maxWriteToolCalls;
        this.turnBudgetSeconds = turnBudgetSeconds;
        this.sessionLockTtlSeconds = sessionLockTtlSeconds;
        this.memoryTtlSeconds = memoryTtlSeconds;
        this.memoryMaxTurns = memoryMaxTurns;
        this.maxToolOutputChars = maxToolOutputChars;
        this.temperature = temperature;
        this.maxTokens = maxTokens;
        this.compiledGraph = buildCompiledGraph();
    }

    public AgentChatResult chat(
            AuthenticatedUser currentUser,
            long enrollmentId,
            String rawMessage,
            String rawSessionId
    ) {
        Objects.requireNonNull(currentUser, "currentUser must not be null");
        StudentEnrollment enrollment = courseEnrollmentService.requireOwnedEnrollment(currentUser, enrollmentId);

        if (rawMessage == null || rawMessage.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "对话内容不能为空", "agent message is blank");
        }
        String trimmedMessage = rawMessage.trim();
        if (trimmedMessage.length() > maxUserMessageChars) {
            throw new BizException(
                    ErrorCode.BAD_REQUEST,
                    "对话内容长度不能超过 " + maxUserMessageChars + " 字",
                    "agent message length " + trimmedMessage.length() + " exceeds max " + maxUserMessageChars
            );
        }

        String sessionId = normalizeSessionId(rawSessionId);
        String ownerToken = UUID.randomUUID().toString().replace("-", "");
        boolean lockAcquired = agentMemoryPort.tryAcquireSessionLock(
                currentUser.userId(),
                enrollment.enrollmentId(),
                sessionId,
                ownerToken,
                Duration.ofSeconds(sessionLockTtlSeconds)
        );
        if (!lockAcquired) {
            throw new BizException(
                    ErrorCode.CONFLICT,
                    "当前会话正在处理上一条消息，请稍候重试",
                    "Concurrent agent session lock hit: studentId=" + currentUser.userId()
                            + ", enrollmentId=" + enrollment.enrollmentId()
                            + ", sessionId=" + sessionId
            );
        }

        String turnId = UUID.randomUUID().toString().replace("-", "");
        try {
            List<AgentMemoryPort.ConversationTurn> history = agentMemoryPort.loadRecentTurns(
                    currentUser.userId(),
                    enrollment.enrollmentId(),
                    sessionId,
                    memoryMaxTurns
            );
            List<AiPort.AiChatMessage> messages = new ArrayList<>(history.size() * 2 + 1);
            for (AgentMemoryPort.ConversationTurn turn : history) {
                if (turn.userMessage() != null && !turn.userMessage().isBlank()) {
                    messages.add(AiPort.AiChatMessage.user(turn.userMessage()));
                }
                if (turn.assistantReply() != null && !turn.assistantReply().isBlank()) {
                    messages.add(AiPort.AiChatMessage.assistant(turn.assistantReply(), List.of()));
                }
            }
            messages.add(AiPort.AiChatMessage.user(trimmedMessage));

            TurnState turnState = new TurnState(
                    currentUser,
                    enrollment.enrollmentId(),
                    messages,
                    System.nanoTime() + Duration.ofSeconds(turnBudgetSeconds).toNanos()
            );
            activeTurns.put(turnId, turnState);

            Map<String, Object> initialState = new HashMap<>();
            initialState.put(KEY_TURN_ID, turnId);
            initialState.put(KEY_ROUND, 0);

            try {
                compiledGraph.invoke(initialState)
                        .orElseThrow(() -> new BizException(
                                ErrorCode.SYS_INTERNAL_ERROR,
                                ErrorCode.SYS_INTERNAL_ERROR.userMessage(),
                                "StudyOrchestratorGraph returned empty state for turnId=" + turnId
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

            String finalReply = (turnState.finalReply == null || turnState.finalReply.isBlank())
                    ? "已完成相关处理，请查看执行动作与引用明细。"
                    : turnState.finalReply.trim();

            try {
                agentMemoryPort.appendTurn(
                        currentUser.userId(),
                        enrollment.enrollmentId(),
                        sessionId,
                        new AgentMemoryPort.ConversationTurn(trimmedMessage, finalReply, Instant.now()),
                        memoryMaxTurns,
                        Duration.ofSeconds(memoryTtlSeconds)
                );
            } catch (RuntimeException ex) {
                log.warn("Failed to append short-term memory turn: studentId={}, enrollmentId={}, sessionId={}",
                        currentUser.userId(), enrollment.enrollmentId(), sessionId, ex);
            }

            return new AgentChatResult(
                    sessionId,
                    enrollment.enrollmentId(),
                    finalReply,
                    turnState.collector.executedActions(),
                    turnState.collector.citations(),
                    turnState.round
            );
        } finally {
            activeTurns.remove(turnId);
            agentMemoryPort.releaseSessionLockQuietly(
                    currentUser.userId(),
                    enrollment.enrollmentId(),
                    sessionId,
                    ownerToken
            );
        }
    }

    private Map<String, Object> llmReasonNode(OverAllState state) {
        String turnId = requireTurnId(state);
        TurnState turnState = requireTurnState(turnId);

        boolean allowTools = turnState.round < maxToolRounds
                && !turnState.forceFinalize
                && (turnState.round == 0 || turnState.remainingBudgetMillis() >= MIN_BUDGET_FOR_TOOLS_MS);

        List<AiPort.AiToolSpec> tools = allowTools ? studyWorkspaceTools.toolSpecs() : List.of();
        AiPort.AiChatTurnRequest request = new AiPort.AiChatTurnRequest(
                SYSTEM_PROMPT,
                turnState.messages,
                tools,
                temperature,
                maxTokens
        );

        AiPort.AiChatTurnResult result = aiPort.chatTurn(request);
        if (allowTools && result.hasToolCalls()) {
            turnState.pendingToolCalls = result.toolCalls();
            turnState.messages.add(AiPort.AiChatMessage.assistant(result.content(), result.toolCalls()));
            return Map.of(
                    KEY_ROUND, turnState.round,
                    KEY_ROUTE, NODE_GUARD_AND_EXECUTE_TOOLS
            );
        }

        turnState.finalReply = result.content();
        turnState.pendingToolCalls = List.of();
        return Map.of(
                KEY_ROUND, turnState.round,
                KEY_ROUTE, StateGraph.END
        );
    }

    private Map<String, Object> guardAndExecuteToolsNode(OverAllState state) {
        String turnId = requireTurnId(state);
        TurnState turnState = requireTurnState(turnId);

        turnState.round += 1;
        List<AiPort.AiToolCall> pendingCalls = turnState.pendingToolCalls;
        turnState.pendingToolCalls = List.of();

        ToolContext toolContext = new ToolContext(Map.of(
                StudyWorkspaceTools.CTX_USER, turnState.currentUser,
                StudyWorkspaceTools.CTX_ENROLLMENT_ID, turnState.enrollmentId,
                StudyWorkspaceTools.CTX_COLLECTOR, turnState.collector
        ));

        List<AiPort.AiToolResponse> toolResponses = new ArrayList<>(pendingCalls.size());
        for (AiPort.AiToolCall toolCall : pendingCalls) {
            String normalizedName = toolCall.name() == null ? "" : toolCall.name().trim();
            String responseJson = executeGuardedToolCall(turnState, toolCall, toolContext);
            toolResponses.add(new AiPort.AiToolResponse(
                    toolCall.id(),
                    normalizedName,
                    truncateOutput(responseJson, maxToolOutputChars)
            ));
        }
        turnState.messages.add(AiPort.AiChatMessage.toolResponses(toolResponses));

        return Map.of(
                KEY_ROUND, turnState.round,
                KEY_ROUTE, NODE_LLM_REASON
        );
    }

    private String executeGuardedToolCall(
            TurnState turnState,
            AiPort.AiToolCall toolCall,
            ToolContext toolContext
    ) {
        String toolName = toolCall.name() == null ? "" : toolCall.name().trim();
        StudyWorkspaceTools.RegisteredTool registered = studyWorkspaceTools.findTool(toolName);
        if (registered == null) {
            log.warn("Blocked unknown tool call: toolName={}", toolName);
            return errorPayload("UNKNOWN_TOOL", "未注册的工具: " + toolName);
        }

        boolean isWrite = registered.accessMode() == StudyWorkspaceTools.ToolAccessMode.WRITE_MUTATION;
        String rawArgs = (toolCall.argumentsJson() == null || toolCall.argumentsJson().isBlank())
                ? "{}"
                : toolCall.argumentsJson().trim();

        JsonNode parsedArgs;
        String canonicalArgs;
        try {
            parsedArgs = objectMapper.readTree(rawArgs);
            if (parsedArgs == null || !parsedArgs.isObject()) {
                if (isWrite) {
                    recordRejectedAction(turnState, toolName, null, "BAD_TOOL_ARGUMENTS", "工具参数必须是 JSON 对象");
                }
                return errorPayload("BAD_TOOL_ARGUMENTS", "工具参数必须是 JSON 对象");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> sorted = objectMapper.treeToValue(parsedArgs, TreeMap.class);
            canonicalArgs = objectMapper.writeValueAsString(sorted);
        } catch (JacksonException ex) {
            if (isWrite) {
                recordRejectedAction(turnState, toolName, null, "BAD_TOOL_ARGUMENTS", "工具参数 JSON 解析失败");
            }
            return errorPayload("BAD_TOOL_ARGUMENTS", "工具参数 JSON 格式非法");
        }

        String callSignature = toolName + ":" + canonicalArgs;
        if (turnState.executedSignatures.contains(callSignature)) {
            log.info("Blocked duplicate tool call in same turn: signature={}", callSignature);
            return errorPayload(
                    "DUPLICATE_TOOL_CALL",
                    "本轮已执行过相同参数的该工具调用，请勿重复调用，直接基于已有结果回复"
            );
        }

        if (turnState.totalToolCalls >= maxTotalToolCalls) {
            turnState.forceFinalize = true;
            if (isWrite) {
                recordRejectedAction(
                        turnState,
                        toolName,
                        parsedArgs,
                        "TOOL_CALL_LIMIT_EXCEEDED",
                        "超出单次对话最大工具调用次数上限(" + maxTotalToolCalls + ")"
                );
            }
            return errorPayload("TOOL_CALL_LIMIT_EXCEEDED", "已达到单次对话最大工具调用次数上限");
        }

        if (isWrite && turnState.writeToolCalls >= maxWriteToolCalls) {
            recordRejectedAction(
                    turnState,
                    toolName,
                    parsedArgs,
                    "WRITE_QUOTA_EXCEEDED",
                    "超出单次对话最大变更操作配额(" + maxWriteToolCalls + ")"
            );
            return errorPayload("WRITE_QUOTA_EXCEEDED", "单次对话最多执行 " + maxWriteToolCalls + " 次变更操作");
        }

        turnState.totalToolCalls += 1;
        if (isWrite) {
            turnState.writeToolCalls += 1;
        }
        turnState.executedSignatures.add(callSignature);

        try {
            return registered.callback().call(canonicalArgs, toolContext);
        } catch (RuntimeException ex) {
            BizException biz = unwrapBizException(ex);
            if (biz != null) {
                if (biz.errorCode().httpStatus() >= 500) {
                    throw biz;
                }
                log.info("Softened 4xx BizException from tool={} errorCode={} detail={}",
                        toolName, biz.errorCode().code(), biz.detailMessage());
                if (isWrite) {
                    recordRejectedAction(
                            turnState,
                            toolName,
                            parsedArgs,
                            biz.errorCode().code(),
                            biz.userMessage()
                    );
                }
                return errorPayload(biz.errorCode().code(), biz.userMessage());
            }

            if (ex instanceof ToolExecutionException
                    || ex instanceof IllegalArgumentException
                    || ex instanceof JacksonException
                    || (ex instanceof IllegalStateException && hasJacksonCause(ex))) {
                String msg = "工具调用参数不合法，请检查字段类型与枚举值";
                if (isWrite) {
                    recordRejectedAction(turnState, toolName, parsedArgs, "BAD_TOOL_ARGUMENTS", msg);
                }
                return errorPayload("BAD_TOOL_ARGUMENTS", msg);
            }
            throw ex;
        }
    }

    private void recordRejectedAction(
            TurnState turnState,
            String toolName,
            JsonNode parsedArgs,
            String errorCode,
            String summary
    ) {
        String targetType = switch (toolName) {
            case StudyWorkspaceTools.TOOL_CONFIRM_CLASSIFICATION -> "MATERIAL";
            case StudyWorkspaceTools.TOOL_ADOPT_CANDIDATE, StudyWorkspaceTools.TOOL_IGNORE_CANDIDATE ->
                    "CONCEPT_CANDIDATE";
            default -> "UNKNOWN";
        };
        Long targetId = extractTargetId(toolName, parsedArgs);
        turnState.collector.recordAction(new StudyWorkspaceTools.ExecutedAction(
                toolName,
                targetType,
                targetId,
                StudyWorkspaceTools.ActionStatus.REJECTED,
                errorCode,
                summary
        ));
    }

    private static Long extractTargetId(String toolName, JsonNode parsedArgs) {
        if (parsedArgs == null) {
            return null;
        }
        String field = StudyWorkspaceTools.TOOL_CONFIRM_CLASSIFICATION.equals(toolName)
                ? "materialId"
                : "candidateId";
        JsonNode node = parsedArgs.get(field);
        if (node != null && node.isIntegralNumber()) {
            return node.longValue();
        }
        return null;
    }

    private String errorPayload(String errorCode, String message) {
        return objectMapper.writeValueAsString(Map.of(
                "ok", false,
                "errorCode", errorCode,
                "message", message
        ));
    }

    private static String truncateOutput(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars) + "...[TRUNCATED]";
    }

    private static String normalizeSessionId(String rawSessionId) {
        if (rawSessionId == null || rawSessionId.isBlank()) {
            return UUID.randomUUID().toString().replace("-", "");
        }
        String trimmed = rawSessionId.trim();
        if (!SESSION_ID_PATTERN.matcher(trimmed).matches()) {
            throw new BizException(
                    ErrorCode.BAD_REQUEST,
                    "sessionId 格式不合法（仅允许 1-64 位字母、数字、下划线或连字符）",
                    "Invalid sessionId=" + rawSessionId
            );
        }
        return trimmed;
    }

    private CompiledGraph buildCompiledGraph() {
        KeyStrategyFactory strategyFactory = () -> {
            Map<String, KeyStrategy> strategies = new HashMap<>();
            strategies.put(KEY_TURN_ID, new ReplaceStrategy());
            strategies.put(KEY_ROUND, new ReplaceStrategy());
            strategies.put(KEY_ROUTE, new ReplaceStrategy());
            return strategies;
        };
        int recursionLimit = Math.max(12, maxToolRounds * 2 + 4);
        try {
            StateGraph graph = new StateGraph("study-orchestrator-v1c2", strategyFactory)
                    .addNode(NODE_LLM_REASON, AsyncNodeAction.node_async(this::llmReasonNode))
                    .addNode(NODE_GUARD_AND_EXECUTE_TOOLS, AsyncNodeAction.node_async(this::guardAndExecuteToolsNode))
                    .addEdge(StateGraph.START, NODE_LLM_REASON)
                    .addConditionalEdges(
                            NODE_LLM_REASON,
                            AsyncEdgeAction.edge_async(state -> state.value(KEY_ROUTE, String.class)
                                    .orElse(StateGraph.END)),
                            Map.of(
                                    NODE_GUARD_AND_EXECUTE_TOOLS, NODE_GUARD_AND_EXECUTE_TOOLS,
                                    StateGraph.END, StateGraph.END
                            )
                    )
                    .addEdge(NODE_GUARD_AND_EXECUTE_TOOLS, NODE_LLM_REASON);
            return graph.compile(CompileConfig.builder().recursionLimit(recursionLimit).build());
        } catch (GraphStateException ex) {
            throw new IllegalStateException("Failed to compile StudyOrchestratorGraph", ex);
        }
    }

    private static String requireTurnId(OverAllState state) {
        return state.value(KEY_TURN_ID, String.class)
                .orElseThrow(() -> new IllegalStateException("Missing turnId in graph state"));
    }

    private TurnState requireTurnState(String turnId) {
        TurnState turnState = activeTurns.get(turnId);
        if (turnState == null) {
            throw new IllegalStateException("Missing TurnState for turnId=" + turnId);
        }
        return turnState;
    }

    private static boolean hasJacksonCause(Throwable throwable) {
        Throwable current = throwable;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (current instanceof JacksonException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static BizException unwrapBizException(Throwable throwable) {
        Throwable current = throwable;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (current instanceof BizException biz) {
                return biz;
            }
            current = current.getCause();
        }
        return null;
    }

    public record AgentChatResult(
            String sessionId,
            long enrollmentId,
            String replyMarkdown,
            List<StudyWorkspaceTools.ExecutedAction> executedActions,
            List<StudyWorkspaceTools.Citation> citations,
            int toolRoundsUsed
    ) {
    }

    private static final class TurnState {
        final AuthenticatedUser currentUser;
        final long enrollmentId;
        final List<AiPort.AiChatMessage> messages;
        final long deadlineNanos;
        final StudyWorkspaceTools.TurnAuditCollector collector = new StudyWorkspaceTools.TurnAuditCollector();
        final Set<String> executedSignatures = new HashSet<>();

        int round = 0;
        int totalToolCalls = 0;
        int writeToolCalls = 0;
        boolean forceFinalize = false;
        List<AiPort.AiToolCall> pendingToolCalls = List.of();
        String finalReply = "";

        TurnState(
                AuthenticatedUser currentUser,
                long enrollmentId,
                List<AiPort.AiChatMessage> messages,
                long deadlineNanos
        ) {
            this.currentUser = currentUser;
            this.enrollmentId = enrollmentId;
            this.messages = messages;
            this.deadlineNanos = deadlineNanos;
        }

        long remainingBudgetMillis() {
            return (deadlineNanos - System.nanoTime()) / 1_000_000L;
        }
    }
}
