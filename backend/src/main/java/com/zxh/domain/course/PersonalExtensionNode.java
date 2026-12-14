package com.zxh.domain.course;

import java.time.Instant;
import java.util.Objects;

public record PersonalExtensionNode(
        long extNodeId,
        long enrollmentId,
        long studentId,
        String title,
        String description,
        PersonalExtensionMountType mountType,
        Long anchorCourseNodeId,
        boolean archived,
        Instant archivedAt,
        Instant createdAt,
        Instant updatedAt
) {

    public PersonalExtensionNode {
        Objects.requireNonNull(title, "title must not be null");
        Objects.requireNonNull(mountType, "mountType must not be null");
        if (title.isBlank()) {
            throw new IllegalArgumentException("title must not be blank");
        }
        if (mountType == PersonalExtensionMountType.ON_COURSE_NODE && anchorCourseNodeId == null) {
            throw new IllegalArgumentException("anchorCourseNodeId must not be null for ON_COURSE_NODE");
        }
        if (mountType == PersonalExtensionMountType.INDEPENDENT_ROOT && anchorCourseNodeId != null) {
            throw new IllegalArgumentException("anchorCourseNodeId must be null for INDEPENDENT_ROOT");
        }
        if (archived && archivedAt == null) {
            throw new IllegalArgumentException("archivedAt must not be null when archived is true");
        }
        if (!archived && archivedAt != null) {
            throw new IllegalArgumentException("archivedAt must be null when archived is false");
        }
    }
}
