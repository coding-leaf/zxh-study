package com.zxh.infrastructure.persistence;

import com.zxh.domain.course.EnrollStatus;
import com.zxh.domain.course.StudentEnrollment;
import com.zxh.domain.port.EnrollmentRepositoryPort;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
public class MyBatisEnrollmentRepositoryAdapter implements EnrollmentRepositoryPort {

    private final EnrollmentMapper enrollmentMapper;

    public MyBatisEnrollmentRepositoryAdapter(EnrollmentMapper enrollmentMapper) {
        this.enrollmentMapper = enrollmentMapper;
    }

    @Override
    public StudentEnrollment enrollIdempotent(long studentId, long courseInstanceId) {
        EnrollmentRecord inserted = enrollmentMapper.insertIfAbsent(studentId, courseInstanceId);
        if (inserted != null) {
            return toDomain(inserted);
        }
        EnrollmentRecord existing = enrollmentMapper.findByStudentAndCourse(studentId, courseInstanceId);
        if (existing != null) {
            return toDomain(existing);
        }
        throw new IllegalStateException(
                "Unable to create or locate enrollment for studentId=" + studentId + ", courseInstanceId=" + courseInstanceId
        );
    }

    @Override
    public Optional<StudentEnrollment> findById(long enrollmentId) {
        EnrollmentRecord record = enrollmentMapper.findById(enrollmentId);
        return record == null ? Optional.empty() : Optional.of(toDomain(record));
    }

    @Override
    public Optional<StudentEnrollment> findByStudentAndCourse(long studentId, long courseInstanceId) {
        EnrollmentRecord record = enrollmentMapper.findByStudentAndCourse(studentId, courseInstanceId);
        return record == null ? Optional.empty() : Optional.of(toDomain(record));
    }

    private static StudentEnrollment toDomain(EnrollmentRecord record) {
        return new StudentEnrollment(
                record.getEnrollmentId(),
                record.getStudentId(),
                record.getCourseInstanceId(),
                EnrollStatus.valueOf(record.getEnrollStatus()),
                record.getPreferenceJson(),
                record.getEnrolledAt(),
                record.getUpdatedAt()
        );
    }
}
