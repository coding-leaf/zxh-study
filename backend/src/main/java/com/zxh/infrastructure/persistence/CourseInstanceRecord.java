package com.zxh.infrastructure.persistence;

import java.time.Instant;

public class CourseInstanceRecord {

    private Long courseInstanceId;
    private String spaceType;
    private Long institutionId;
    private Long templateCourseId;
    private String title;
    private String status;
    private Instant createdAt;
    private Instant updatedAt;

    public CourseInstanceRecord() {
    }

    public Long getCourseInstanceId() {
        return courseInstanceId;
    }

    public void setCourseInstanceId(Long courseInstanceId) {
        this.courseInstanceId = courseInstanceId;
    }

    public String getSpaceType() {
        return spaceType;
    }

    public void setSpaceType(String spaceType) {
        this.spaceType = spaceType;
    }

    public Long getInstitutionId() {
        return institutionId;
    }

    public void setInstitutionId(Long institutionId) {
        this.institutionId = institutionId;
    }

    public Long getTemplateCourseId() {
        return templateCourseId;
    }

    public void setTemplateCourseId(Long templateCourseId) {
        this.templateCourseId = templateCourseId;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
