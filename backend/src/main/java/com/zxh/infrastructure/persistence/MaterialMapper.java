package com.zxh.infrastructure.persistence;

import org.apache.ibatis.annotations.Param;

import java.math.BigDecimal;
import java.util.List;

public interface MaterialMapper {

    MaterialRecord findById(@Param("materialId") long materialId);

    MaterialRecord findByEnrollmentAndSha256(
            @Param("enrollmentId") long enrollmentId,
            @Param("fileSha256") String fileSha256
    );

    List<MaterialRecord> findByEnrollmentId(@Param("enrollmentId") long enrollmentId);

    MaterialRecord insert(MaterialRecord record);

    int casUpdateParsingStatus(
            @Param("materialId") long materialId,
            @Param("expectedVersionNo") int expectedVersionNo,
            @Param("newParsingStatus") String newParsingStatus
    );

    int casMarkAutoPassed(
            @Param("materialId") long materialId,
            @Param("expectedVersionNo") int expectedVersionNo,
            @Param("aiInferredTag") String aiInferredTag,
            @Param("aiConfidence") BigDecimal aiConfidence,
            @Param("aiInferReason") String aiInferReason,
            @Param("confirmedTag") String confirmedTag
    );

    int casMarkAwaitingConfirm(
            @Param("materialId") long materialId,
            @Param("expectedVersionNo") int expectedVersionNo,
            @Param("aiInferredTag") String aiInferredTag,
            @Param("aiConfidence") BigDecimal aiConfidence,
            @Param("aiInferReason") String aiInferReason
    );

    int casConfirmClassification(
            @Param("materialId") long materialId,
            @Param("expectedVersionNo") int expectedVersionNo,
            @Param("confirmedTag") String confirmedTag
    );

    int casMarkClassificationReady(
            @Param("materialId") long materialId,
            @Param("expectedVersionNo") int expectedVersionNo
    );

    int casMarkFailed(
            @Param("materialId") long materialId,
            @Param("expectedVersionNo") int expectedVersionNo,
            @Param("failureCode") String failureCode,
            @Param("failureReason") String failureReason
    );

    int markFailedIfNotTerminal(
            @Param("materialId") long materialId,
            @Param("failureCode") String failureCode,
            @Param("failureReason") String failureReason
    );
}
