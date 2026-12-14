package com.zxh.domain.port;

import com.zxh.domain.material.Material;
import com.zxh.domain.material.MaterialTag;
import com.zxh.domain.material.ParsingStatus;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

public interface MaterialRepositoryPort {

    Optional<Material> findById(long materialId);

    Optional<Material> findByEnrollmentAndSha256(long enrollmentId, String fileSha256);

    List<Material> findByEnrollmentId(long enrollmentId);

    Material insert(Material material);

    boolean casUpdateParsingStatus(long materialId, int expectedVersionNo, ParsingStatus newParsingStatus);

    boolean casMarkAutoPassed(
            long materialId,
            int expectedVersionNo,
            MaterialTag aiInferredTag,
            BigDecimal aiConfidence,
            String aiInferReason,
            MaterialTag confirmedTag
    );

    boolean casMarkAwaitingConfirm(
            long materialId,
            int expectedVersionNo,
            MaterialTag aiInferredTag,
            BigDecimal aiConfidence,
            String aiInferReason
    );

    boolean casConfirmClassification(
            long materialId,
            int expectedVersionNo,
            MaterialTag confirmedTag
    );

    boolean casMarkClassificationReady(long materialId, int expectedVersionNo);

    boolean casMarkFailed(
            long materialId,
            int expectedVersionNo,
            String failureCode,
            String failureReason
    );

    boolean markFailedIfNotTerminal(
            long materialId,
            String failureCode,
            String failureReason
    );
}
