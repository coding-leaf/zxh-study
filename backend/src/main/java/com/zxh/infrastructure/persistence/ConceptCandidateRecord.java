package com.zxh.infrastructure.persistence;

import java.time.Instant;

public class ConceptCandidateRecord {

    private Long candidateId;
    private Long enrollmentId;
    private Long studentId;
    private Long sourceMaterialId;
    private Long sourceItemId;
    private String suggestedTitle;
    private String suggestedDescription;
    private String status;
    private Long resolvedExtNodeId;
    private Instant createdAt;
    private Instant updatedAt;

    public ConceptCandidateRecord() {
    }

    public Long getCandidateId() {
        return candidateId;
    }

    public void setCandidateId(Long candidateId) {
        this.candidateId = candidateId;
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

    public Long getSourceMaterialId() {
        return sourceMaterialId;
    }

    public void setSourceMaterialId(Long sourceMaterialId) {
        this.sourceMaterialId = sourceMaterialId;
    }

    public Long getSourceItemId() {
        return sourceItemId;
    }

    public void setSourceItemId(Long sourceItemId) {
        this.sourceItemId = sourceItemId;
    }

    public String getSuggestedTitle() {
        return suggestedTitle;
    }

    public void setSuggestedTitle(String suggestedTitle) {
        this.suggestedTitle = suggestedTitle;
    }

    public String getSuggestedDescription() {
        return suggestedDescription;
    }

    public void setSuggestedDescription(String suggestedDescription) {
        this.suggestedDescription = suggestedDescription;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Long getResolvedExtNodeId() {
        return resolvedExtNodeId;
    }

    public void setResolvedExtNodeId(Long resolvedExtNodeId) {
        this.resolvedExtNodeId = resolvedExtNodeId;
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
