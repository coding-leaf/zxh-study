package com.zxh.infrastructure.persistence;

import org.apache.ibatis.annotations.Param;

public interface EnrollmentMapper {

    EnrollmentRecord insertIfAbsent(
            @Param("studentId") long studentId,
            @Param("courseInstanceId") long courseInstanceId
    );

    EnrollmentRecord findById(@Param("enrollmentId") long enrollmentId);

    EnrollmentRecord findByStudentAndCourse(
            @Param("studentId") long studentId,
            @Param("courseInstanceId") long courseInstanceId
    );
}
