package com.zxh.infrastructure.persistence;

import java.time.Instant;

public class PersonalExtensionNodeRecord {

    private Long extNodeId;
    private Long enrollmentId;
    private Long studentId;
    private String title;
    private String description;
    private String mountType;
    private Long anchorCourseNodeId;
    private boolean archived;
    private Instant archivedAt;
    private Instant createdAt;
    private Instant updatedAt;

    public PersonalExtensionNodeRecord() {
    }

    public Long getExtNodeId() {
        return extNodeId;
    }

    public void setExtNodeId(Long extNodeId) {
        this.extNodeId = extNodeId;
    }

    public Long getEnrollmentId() {
        return enrollmentId;
    }

    public void setEnrollmentId(Long enrollmentId) {
        this.enrollmentId = enrollmentId;
    }

    public Long getStudentId() {
        return studentId;
    }

    public void setStudentId(Long studentId) {
        this.studentId = studentId;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getMountType() {
        return mountType;
    }

    public void setMountType(String mountType) {
        this.mountType = mountType;
    }

    public Long getAnchorCourseNodeId() {
        return anchorCourseNodeId;
    }

    public void setAnchorCourseNodeId(Long anchorCourseNodeId) {
        this.anchorCourseNodeId = anchorCourseNodeId;
    }

    public boolean isArchived() {
        return archived;
    }

    public void setArchived(boolean archived) {
        this.archived = archived;
    }

    public Instant getArchivedAt() {
        return archivedAt;
    }

    public void setArchivedAt(Instant archivedAt) {
        this.archivedAt = archivedAt;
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
