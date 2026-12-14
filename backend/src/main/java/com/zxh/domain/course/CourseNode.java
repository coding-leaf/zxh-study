package com.zxh.domain.course;

import java.time.Instant;

public record CourseNode(
        long courseNodeId,
        long courseInstanceId,
        Long parentCourseNodeId,
        CourseNodeType nodeType,
        String title,
        String description,
        int sortOrder,
        boolean archived,
        Instant archivedAt,
        Instant createdAt,
        Instant updatedAt
) {
}
