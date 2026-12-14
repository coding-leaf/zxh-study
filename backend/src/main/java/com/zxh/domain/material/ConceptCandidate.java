package com.zxh.domain.material;

import java.time.Instant;
import java.util.Objects;

public record ConceptCandidate(
        long candidateId,
        long enrollmentId,
        long studentId,
        long sourceMaterialId,
        Long sourceItemId,
        String suggestedTitle,
        String suggestedDescription,
        ConceptCandidateStatus status,
        Long resolvedExtNodeId,
        Instant createdAt,
        Instant updatedAt
) {

    public ConceptCandidate {
        Objects.requireNonNull(suggestedTitle, "suggestedTitle must not be null");
        Objects.requireNonNull(status, "status must not be null");
        if (status == ConceptCandidateStatus.CONFIRMED && resolvedExtNodeId == null) {
            throw new IllegalArgumentException("resolvedExtNodeId must not be null when status is CONFIRMED");
        }
    }
}
