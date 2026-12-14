package com.zxh.infrastructure.ai;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.embedding.EmbeddingModel;

import java.util.List;
import java.util.Objects;

public class SpringAiModelInvoker implements SpringAiInvocation {

    private final ChatClient chatClient;
    private final EmbeddingModel embeddingModel;

    public SpringAiModelInvoker(ChatClient.Builder chatClientBuilder, EmbeddingModel embeddingModel) {
        this.chatClient = Objects.requireNonNull(chatClientBuilder, "chatClientBuilder must not be null").build();
        this.embeddingModel = Objects.requireNonNull(embeddingModel, "embeddingModel must not be null");
    }

    @Override
    public <T> T chatForObject(String systemPrompt, String userPrompt, Class<T> responseType) {
        ChatClient.ChatClientRequestSpec requestSpec = chatClient.prompt();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            requestSpec = requestSpec.system(systemPrompt);
        }
        return requestSpec
                .user(userPrompt)
                .call()
                .entity(responseType);
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        return embeddingModel.embed(texts);
    }
}
