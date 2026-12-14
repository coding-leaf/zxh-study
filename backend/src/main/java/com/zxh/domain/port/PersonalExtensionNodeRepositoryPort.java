package com.zxh.domain.port;

import com.zxh.domain.course.PersonalExtensionNode;

import java.util.List;
import java.util.Optional;

public interface PersonalExtensionNodeRepositoryPort {

    /**
     * Inserts a new active C_Ext node, or atomically reuses the existing active node if another
     * transaction already inserted the same normalized title {@code lower(btrim(title))} under
     * the same enrollment.
     */
    PersonalExtensionNode insertOrReuseActive(PersonalExtensionNode node);

    Optional<PersonalExtensionNode> findById(long extNodeId);

    Optional<PersonalExtensionNode> findActiveByEnrollmentAndNormalizedTitle(long enrollmentId, String title);

    /**
     * Finds all non-archived C_Ext nodes under an enrollment (used to compose active personal knowledge tree).
     */
    List<PersonalExtensionNode> findActiveByEnrollmentId(long enrollmentId);

    /**
     * Finds all C_Ext nodes (including soft-archived ones) under an enrollment (used to backfill historical
     * mounted node titles without breaking references).
     */
    List<PersonalExtensionNode> findAllByEnrollmentId(long enrollmentId);

    /**
     * Soft-archives a C_Ext node belonging to the given enrollment (idempotent if already archived).
     * Returns empty if no node exists with the given (enrollmentId, extNodeId).
     */
    Optional<PersonalExtensionNode> archive(long enrollmentId, long extNodeId);
}
