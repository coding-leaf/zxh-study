package com.zxh.infrastructure.ai;

import com.zxh.domain.port.AiPort;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public class SpringAiModelInvoker implements SpringAiInvocation {

    private final ChatClient chatClient;
    private final ChatModel chatModel;
    private final EmbeddingModel embeddingModel;

    public SpringAiModelInvoker(ChatClient.Builder chatClientBuilder, EmbeddingModel embeddingModel) {
        this(chatClientBuilder, null, embeddingModel);
    }

    public SpringAiModelInvoker(
            ChatClient.Builder chatClientBuilder,
            ChatModel chatModel,
            EmbeddingModel embeddingModel
    ) {
        this.chatClient = Objects.requireNonNull(chatClientBuilder, "chatClientBuilder must not be null").build();
        this.chatModel = chatModel;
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

    @Override
    public AiPort.AiChatTurnResult chatTurn(AiPort.AiChatTurnRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        if (chatModel == null) {
            throw new IllegalStateException("ChatModel must be configured for chatTurn");
        }

        List<Message> springMessages = new ArrayList<>();
        if (request.systemPrompt() != null && !request.systemPrompt().isBlank()) {
            springMessages.add(new SystemMessage(request.systemPrompt()));
        }
        for (AiPort.AiChatMessage msg : request.messages()) {
            springMessages.add(toSpringMessage(msg));
        }

        List<ToolCallback> schemaCallbacks = request.tools().stream()
                .<ToolCallback>map(SchemaOnlyToolCallback::new)
                .toList();

        ChatOptions defaultOptions = chatModel.getOptions();
        ToolCallingChatOptions.Builder<?> optionsBuilder = (defaultOptions instanceof ToolCallingChatOptions toolDefaults)
                ? toolDefaults.mutate()
                : ToolCallingChatOptions.builder();
        optionsBuilder.toolCallbacks(schemaCallbacks);
        if (request.temperature() != null) {
            optionsBuilder.temperature(request.temperature());
        }
        if (request.maxTokens() != null) {
            optionsBuilder.maxTokens(request.maxTokens());
        }

        ChatResponse response = chatModel.call(new Prompt(springMessages, optionsBuilder.build()));
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            return null;
        }

        AssistantMessage output = response.getResult().getOutput();
        String content = output.getText() == null ? "" : output.getText();
        List<AiPort.AiToolCall> toolCalls = output.getToolCalls().stream()
                .map(tc -> new AiPort.AiToolCall(tc.id(), tc.name(), tc.arguments()))
                .toList();
        return new AiPort.AiChatTurnResult(content, toolCalls);
    }

    private static Message toSpringMessage(AiPort.AiChatMessage msg) {
        return switch (msg.role()) {
            case SYSTEM -> new SystemMessage(msg.content() == null ? "" : msg.content());
            case USER -> new UserMessage(msg.content() == null ? "" : msg.content());
            case ASSISTANT -> {
                List<AssistantMessage.ToolCall> toolCalls = msg.toolCalls().stream()
                        .map(tc -> new AssistantMessage.ToolCall(
                                tc.id(),
                                "function",
                                tc.name(),
                                tc.argumentsJson() == null ? "{}" : tc.argumentsJson()
                        ))
                        .toList();
                yield AssistantMessage.builder()
                        .content(msg.content() == null ? "" : msg.content())
                        .toolCalls(toolCalls)
                        .build();
            }
            case TOOL -> {
                List<ToolResponseMessage.ToolResponse> responses = msg.toolResponses().stream()
                        .map(tr -> new ToolResponseMessage.ToolResponse(
                                tr.toolCallId(),
                                tr.toolName(),
                                tr.responseJson() == null ? "" : tr.responseJson()
                        ))
                        .toList();
                yield ToolResponseMessage.builder()
                        .responses(responses)
                        .build();
            }
        };
    }

    private static final class SchemaOnlyToolCallback implements ToolCallback {

        private final ToolDefinition toolDefinition;

        private SchemaOnlyToolCallback(AiPort.AiToolSpec spec) {
            this.toolDefinition = DefaultToolDefinition.builder()
                    .name(spec.name())
                    .description(spec.description())
                    .inputSchema(spec.inputJsonSchema())
                    .build();
        }

        @Override
        public ToolDefinition getToolDefinition() {
            return toolDefinition;
        }

        @Override
        public String call(String toolInput) {
            throw new UnsupportedOperationException(
                    "Schema-only tool callback must not be executed inside ChatModel: " + toolDefinition.name()
            );
        }
    }
}
