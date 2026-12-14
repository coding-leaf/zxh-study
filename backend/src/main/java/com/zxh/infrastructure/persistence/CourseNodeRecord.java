package com.zxh.infrastructure.persistence;

import java.time.Instant;

public class CourseNodeRecord {

    private Long courseNodeId;
    private Long courseInstanceId;
    private Long parentCourseNodeId;
    private String nodeType;
    private String title;
    private String description;
    private int sortOrder;
    private boolean archived;
    private Instant archivedAt;
    private Instant createdAt;
    private Instant updatedAt;

    public CourseNodeRecord() {
    }

    public Long getCourseNodeId() {
        return courseNodeId;
    }

    public void setCourseNodeId(Long courseNodeId) {
        this.courseNodeId = courseNodeId;
    }

    public Long getCourseInstanceId() {
        return courseInstanceId;
    }

    public void setCourseInstanceId(Long courseInstanceId) {
        this.courseInstanceId = courseInstanceId;
    }

    public Long getParentCourseNodeId() {
        return parentCourseNodeId;
    }

    public void setParentCourseNodeId(Long parentCourseNodeId) {
        this.parentCourseNodeId = parentCourseNodeId;
    }

    public String getNodeType() {
        return nodeType;
    }

    public void setNodeType(String nodeType) {
        this.nodeType = nodeType;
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

    public int getSortOrder() {
        return sortOrder;
    }

    public void setSortOrder(int sortOrder) {
        this.sortOrder = sortOrder;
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
