package com.zxh.infrastructure.persistence;

import org.apache.ibatis.annotations.Param;

import java.util.List;

public interface ConceptCandidateMapper {

    int deleteBySourceMaterialId(@Param("sourceMaterialId") long sourceMaterialId);

    int insertBatch(@Param("candidates") List<ConceptCandidateRecord> candidates);

    List<ConceptCandidateRecord> findPendingByEnrollmentId(@Param("enrollmentId") long enrollmentId);

    ConceptCandidateRecord findByIdForUpdate(
            @Param("enrollmentId") long enrollmentId,
            @Param("candidateId") long candidateId
    );

    int markConfirmed(
            @Param("candidateId") long candidateId,
            @Param("resolvedExtNodeId") long resolvedExtNodeId
    );

    int markIgnored(@Param("candidateId") long candidateId);
}
