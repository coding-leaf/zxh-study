package com.zxh.infrastructure.ai;

import com.zxh.domain.port.AiPort;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.restclient.RestClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;

import java.net.http.HttpClient;
import java.time.Duration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AiProperties.class)
public class AiPortConfiguration {

    @Bean
    RestClientCustomizer aiRestClientTimeoutCustomizer(AiProperties properties) {
        return restClientBuilder -> {
            HttpClient httpClient = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(properties.httpConnectSeconds()))
                    .build();
            JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
            requestFactory.setReadTimeout(Duration.ofSeconds(properties.httpReadSeconds()));
            restClientBuilder.requestFactory(requestFactory);
        };
    }

    @Bean
    SpringAiInvocation springAiModelInvoker(ChatClient.Builder chatClientBuilder, EmbeddingModel embeddingModel) {
        return new SpringAiModelInvoker(chatClientBuilder, embeddingModel);
    }

    @Bean(destroyMethod = "close")
    AiPort resilientAiPortAdapter(SpringAiInvocation invocation, AiProperties properties) {
        return new ResilientAiPortAdapter(invocation, properties);
    }
}
