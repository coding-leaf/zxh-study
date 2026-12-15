package com.zxh.domain.port;

import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;

import java.util.List;

public interface AiPort {

    <T> T chatForObject(String systemPrompt, String userPrompt, Class<T> responseType);

    List<float[]> embedBatch(List<String> texts);

    default float[] embed(String text) {
        if (text == null || text.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "embed text must not be blank");
        }
        return embedBatch(List.of(text)).getFirst();
    }

    default String embeddingModelVersion() {
        return "unknown";
    }

    default AiChatTurnResult chatTurn(AiChatTurnRequest request) {
        throw new UnsupportedOperationException("chatTurn not implemented");
    }

    enum AiChatRole {
        SYSTEM,
        USER,
        ASSISTANT,
        TOOL
    }

    record AiToolCall(String id, String name, String argumentsJson) {
    }

    record AiToolResponse(String toolCallId, String toolName, String responseJson) {
    }

    record AiChatMessage(
            AiChatRole role,
            String content,
            List<AiToolCall> toolCalls,
            List<AiToolResponse> toolResponses
    ) {
        public AiChatMessage {
            toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
            toolResponses = toolResponses == null ? List.of() : List.copyOf(toolResponses);
        }

        public static AiChatMessage system(String content) {
            return new AiChatMessage(AiChatRole.SYSTEM, content, List.of(), List.of());
        }

        public static AiChatMessage user(String content) {
            return new AiChatMessage(AiChatRole.USER, content, List.of(), List.of());
        }

        public static AiChatMessage assistant(String content, List<AiToolCall> toolCalls) {
            return new AiChatMessage(AiChatRole.ASSISTANT, content, toolCalls, List.of());
        }

        public static AiChatMessage toolResponses(List<AiToolResponse> toolResponses) {
            return new AiChatMessage(AiChatRole.TOOL, null, List.of(), toolResponses);
        }
    }

    record AiToolSpec(String name, String description, String inputJsonSchema) {
    }

    record AiChatTurnRequest(
            String systemPrompt,
            List<AiChatMessage> messages,
            List<AiToolSpec> tools,
            Double temperature,
            Integer maxTokens
    ) {
        public AiChatTurnRequest {
            messages = messages == null ? List.of() : List.copyOf(messages);
            tools = tools == null ? List.of() : List.copyOf(tools);
        }
    }

    record AiChatTurnResult(String content, List<AiToolCall> toolCalls) {
        public AiChatTurnResult {
            toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        }

        public boolean hasToolCalls() {
            return !toolCalls.isEmpty();
        }
    }
}
