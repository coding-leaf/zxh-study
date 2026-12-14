package com.zxh.domain.material;

import java.time.Instant;
import java.util.Objects;

public record MaterialChunk(
        long chunkId,
        long materialId,
        long itemId,
        long enrollmentId,
        long studentId,
        int chunkIndex,
        String chunkText,
        int charLength,
        float[] embedding,
        String embeddingModelVersion,
        Instant createdAt
) {

    public MaterialChunk {
        Objects.requireNonNull(chunkText, "chunkText must not be null");
        Objects.requireNonNull(embeddingModelVersion, "embeddingModelVersion must not be null");
        if (chunkIndex < 0) {
            throw new IllegalArgumentException("chunkIndex must be non-negative, got: " + chunkIndex);
        }
        if (charLength <= 0) {
            throw new IllegalArgumentException("charLength must be positive, got: " + charLength);
        }
    }
}
