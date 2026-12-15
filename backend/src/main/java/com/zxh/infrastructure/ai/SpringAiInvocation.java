package com.zxh.infrastructure.ai;

import com.zxh.domain.port.AiPort;

import java.util.List;

/**
 * Thin internal delegate over Spring AI {@code ChatClient}, {@code ChatModel}, and {@code EmbeddingModel}.
 * Production has a single implementation ({@link SpringAiModelInvoker}); tests may inject
 * controlled fault stubs to exercise resilience invariants without real network calls.
 */
public interface SpringAiInvocation {

    <T> T chatForObject(String systemPrompt, String userPrompt, Class<T> responseType);

    List<float[]> embedBatch(List<String> texts);

    default AiPort.AiChatTurnResult chatTurn(AiPort.AiChatTurnRequest request) {
        throw new UnsupportedOperationException("chatTurn not implemented");
    }
}
