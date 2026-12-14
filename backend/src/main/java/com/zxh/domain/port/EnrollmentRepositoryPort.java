package com.zxh.domain.port;

import com.zxh.domain.course.StudentEnrollment;

import java.util.Optional;

public interface EnrollmentRepositoryPort {

    StudentEnrollment enrollIdempotent(long studentId, long courseInstanceId);

    Optional<StudentEnrollment> findById(long enrollmentId);

    Optional<StudentEnrollment> findByStudentAndCourse(long studentId, long courseInstanceId);
}
