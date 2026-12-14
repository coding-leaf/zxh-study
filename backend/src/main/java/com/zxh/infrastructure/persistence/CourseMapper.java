package com.zxh.infrastructure.persistence;

import org.apache.ibatis.annotations.Param;

import java.util.List;

public interface CourseMapper {

    List<CourseInstanceRecord> findPublishedPublicCourses();

    CourseInstanceRecord findById(@Param("courseInstanceId") long courseInstanceId);

    List<CourseNodeRecord> findActiveNodesByCourseInstanceId(@Param("courseInstanceId") long courseInstanceId);
}
