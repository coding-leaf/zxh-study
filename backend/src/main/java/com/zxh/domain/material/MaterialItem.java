package com.zxh.domain.material;

import java.time.Instant;
import java.util.Objects;

public record MaterialItem(
        long itemId,
        long materialId,
        long enrollmentId,
        long studentId,
        int itemSeq,
        MaterialItemType itemType,
        String sourceLocator,
        String rawContent,
        boolean hasIdentifiableAttempt,
        Instant createdAt,
        Instant updatedAt
) {

    public MaterialItem {
        Objects.requireNonNull(itemType, "itemType must not be null");
        Objects.requireNonNull(rawContent, "rawContent must not be null");
        if (itemSeq < 0) {
            throw new IllegalArgumentException("itemSeq must be non-negative, got: " + itemSeq);
        }
        if (itemType != MaterialItemType.EXERCISE_ITEM && hasIdentifiableAttempt) {
            throw new IllegalArgumentException("hasIdentifiableAttempt can only be true when itemType is EXERCISE_ITEM");
        }
    }
}
