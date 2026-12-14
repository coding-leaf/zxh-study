package com.zxh.infrastructure.persistence;

import java.math.BigDecimal;
import java.time.Instant;

public class MaterialItemNodeRefRecord {

    private Long refId;
    private Long itemId;
    private Long enrollmentId;
    private String targetNodeType;
    private Long targetNodeId;
    private String relationSource;
    private BigDecimal relevanceWeight;
    private Instant createdAt;
    private Instant updatedAt;

    public MaterialItemNodeRefRecord() {
    }

    public Long getRefId() {
        return refId;
    }

    public void setRefId(Long refId) {
        this.refId = refId;
    }

    public Long getItemId() {
        return itemId;
    }

    public void setItemId(Long itemId) {
        this.itemId = itemId;
    }

    public Long getEnrollmentId() {
        return enrollmentId;
    }

    public void setEnrollmentId(Long enrollmentId) {
        this.enrollmentId = enrollmentId;
    }

    public String getTargetNodeType() {
        return targetNodeType;
    }

    public void setTargetNodeType(String targetNodeType) {
        this.targetNodeType = targetNodeType;
    }

    public Long getTargetNodeId() {
        return targetNodeId;
    }

    public void setTargetNodeId(Long targetNodeId) {
        this.targetNodeId = targetNodeId;
    }

    public String getRelationSource() {
        return relationSource;
    }

    public void setRelationSource(String relationSource) {
        this.relationSource = relationSource;
    }

    public BigDecimal getRelevanceWeight() {
        return relevanceWeight;
    }

    public void setRelevanceWeight(BigDecimal relevanceWeight) {
        this.relevanceWeight = relevanceWeight;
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
