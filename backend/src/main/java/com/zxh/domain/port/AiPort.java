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
}
