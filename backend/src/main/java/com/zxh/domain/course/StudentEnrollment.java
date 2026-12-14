package com.zxh.domain.course;

import java.time.Instant;

public record StudentEnrollment(
        long enrollmentId,
        long studentId,
        long courseInstanceId,
        EnrollStatus enrollStatus,
        String preferenceJson,
        Instant enrolledAt,
        Instant updatedAt
) {
}
