package com.zxh.domain.material;

import java.math.BigDecimal;
import java.time.Instant;

public record Material(
        long materialId,
        long enrollmentId,
        long studentId,
        String title,
        MaterialFileType fileType,
        long fileSizeBytes,
        String fileSha256,
        String storageUri,
        MaterialTag userInitialTag,
        MaterialTag aiInferredTag,
        BigDecimal aiConfidence,
        String aiInferReason,
        MaterialTag confirmedTag,
        ClassificationStatus classificationStatus,
        ParsingStatus parsingStatus,
        String failureCode,
        String failureReason,
        int versionNo,
        Instant createdAt,
        Instant updatedAt
) {
}
