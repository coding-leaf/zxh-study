package com.zxh.domain.port;

import com.zxh.domain.course.CourseInstance;
import com.zxh.domain.course.CourseNode;

import java.util.List;
import java.util.Optional;

public interface CourseRepositoryPort {

    List<CourseInstance> findPublishedPublicCourses();

    Optional<CourseInstance> findById(long courseInstanceId);

    List<CourseNode> findActiveNodesByCourseInstanceId(long courseInstanceId);
}
