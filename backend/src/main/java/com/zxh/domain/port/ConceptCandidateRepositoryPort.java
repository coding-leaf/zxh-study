package com.zxh.domain.port;

import com.zxh.domain.material.ConceptCandidate;

import java.util.List;
import java.util.Optional;

public interface ConceptCandidateRepositoryPort {

    /**
     * Deletes all concept candidates previously extracted from the given sourceMaterialId.
     */
    int deleteBySourceMaterialId(long sourceMaterialId);

    /**
     * Batch inserts concept candidates.
     */
    void insertBatch(List<ConceptCandidate> candidates);

    /**
     * Atomically replaces all concept candidates for sourceMaterialId within the caller's active transaction.
     */
    default void replaceBySourceMaterialId(long sourceMaterialId, List<ConceptCandidate> candidates) {
        deleteBySourceMaterialId(sourceMaterialId);
        if (candidates != null && !candidates.isEmpty()) {
            insertBatch(candidates);
        }
    }

    /**
     * Finds all PENDING concept candidates for an enrollment ordered by created_at DESC, candidate_id DESC.
     */
    List<ConceptCandidate> findPendingByEnrollmentId(long enrollmentId);

    /**
     * Locks and returns a concept candidate row scoped to enrollmentId (SELECT ... FOR UPDATE)
     * inside an active short transaction to serialize concurrent adopt/ignore requests.
     */
    Optional<ConceptCandidate> findByIdForUpdate(long enrollmentId, long candidateId);

    /**
     * Transitions a PENDING concept candidate to CONFIRMED with resolved_ext_node_id.
     */
    boolean markConfirmed(long candidateId, long resolvedExtNodeId);

    /**
     * Transitions a PENDING concept candidate to IGNORED.
     */
    boolean markIgnored(long candidateId);
}
