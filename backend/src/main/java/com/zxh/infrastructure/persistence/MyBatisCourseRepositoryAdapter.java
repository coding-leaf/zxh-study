package com.zxh.infrastructure.persistence;

import com.zxh.domain.course.CourseInstance;
import com.zxh.domain.course.CourseNode;
import com.zxh.domain.course.CourseNodeType;
import com.zxh.domain.course.CourseStatus;
import com.zxh.domain.course.SpaceType;
import com.zxh.domain.port.CourseRepositoryPort;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

@Component
public class MyBatisCourseRepositoryAdapter implements CourseRepositoryPort {

    private final CourseMapper courseMapper;

    public MyBatisCourseRepositoryAdapter(CourseMapper courseMapper) {
        this.courseMapper = courseMapper;
    }

    @Override
    public List<CourseInstance> findPublishedPublicCourses() {
        List<CourseInstanceRecord> records = courseMapper.findPublishedPublicCourses();
        if (records == null || records.isEmpty()) {
            return List.of();
        }
        return records.stream().map(MyBatisCourseRepositoryAdapter::toCourseDomain).toList();
    }

    @Override
    public Optional<CourseInstance> findById(long courseInstanceId) {
        CourseInstanceRecord record = courseMapper.findById(courseInstanceId);
        return record == null ? Optional.empty() : Optional.of(toCourseDomain(record));
    }

    @Override
    public List<CourseNode> findActiveNodesByCourseInstanceId(long courseInstanceId) {
        List<CourseNodeRecord> records = courseMapper.findActiveNodesByCourseInstanceId(courseInstanceId);
        if (records == null || records.isEmpty()) {
            return List.of();
        }
        return records.stream().map(MyBatisCourseRepositoryAdapter::toNodeDomain).toList();
    }

    private static CourseInstance toCourseDomain(CourseInstanceRecord record) {
        return new CourseInstance(
                record.getCourseInstanceId(),
                SpaceType.valueOf(record.getSpaceType()),
                record.getInstitutionId(),
                record.getTemplateCourseId(),
                record.getTitle(),
                CourseStatus.valueOf(record.getStatus()),
                record.getCreatedAt(),
                record.getUpdatedAt()
        );
    }

    private static CourseNode toNodeDomain(CourseNodeRecord record) {
        return new CourseNode(
                record.getCourseNodeId(),
                record.getCourseInstanceId(),
                record.getParentCourseNodeId(),
                CourseNodeType.valueOf(record.getNodeType()),
                record.getTitle(),
                record.getDescription(),
                record.getSortOrder(),
                record.isArchived(),
                record.getArchivedAt(),
                record.getCreatedAt(),
                record.getUpdatedAt()
        );
    }
}
