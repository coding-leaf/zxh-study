package com.zxh.domain.course;

import java.time.Instant;

public record CourseInstance(
        long courseInstanceId,
        SpaceType spaceType,
        Long institutionId,
        Long templateCourseId,
        String title,
        CourseStatus status,
        Instant createdAt,
        Instant updatedAt
) {
}
