package com.zxh.infrastructure.persistence;

import java.math.BigDecimal;
import java.time.Instant;

public class MaterialRecord {

    private Long materialId;
    private Long enrollmentId;
    private Long studentId;
    private String title;
    private String fileType;
    private long fileSizeBytes;
    private String fileSha256;
    private String storageUri;
    private String userInitialTag;
    private String aiInferredTag;
    private BigDecimal aiConfidence;
    private String aiInferReason;
    private String confirmedTag;
    private String classificationStatus;
    private String parsingStatus;
    private String failureCode;
    private String failureReason;
    private int versionNo;
    private Instant createdAt;
    private Instant updatedAt;

    public MaterialRecord() {
    }

    public Long getMaterialId() {
        return materialId;
    }

    public void setMaterialId(Long materialId) {
        this.materialId = materialId;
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

    public String getFileType() {
        return fileType;
    }

    public void setFileType(String fileType) {
        this.fileType = fileType;
    }

    public long getFileSizeBytes() {
        return fileSizeBytes;
    }

    public void setFileSizeBytes(long fileSizeBytes) {
        this.fileSizeBytes = fileSizeBytes;
    }

    public String getFileSha256() {
        return fileSha256;
    }

    public void setFileSha256(String fileSha256) {
        this.fileSha256 = fileSha256;
    }

    public String getStorageUri() {
        return storageUri;
    }

    public void setStorageUri(String storageUri) {
        this.storageUri = storageUri;
    }

    public String getUserInitialTag() {
        return userInitialTag;
    }

    public void setUserInitialTag(String userInitialTag) {
        this.userInitialTag = userInitialTag;
    }

    public String getAiInferredTag() {
        return aiInferredTag;
    }

    public void setAiInferredTag(String aiInferredTag) {
        this.aiInferredTag = aiInferredTag;
    }

    public BigDecimal getAiConfidence() {
        return aiConfidence;
    }

    public void setAiConfidence(BigDecimal aiConfidence) {
        this.aiConfidence = aiConfidence;
    }

    public String getAiInferReason() {
        return aiInferReason;
    }

    public void setAiInferReason(String aiInferReason) {
        this.aiInferReason = aiInferReason;
    }

    public String getConfirmedTag() {
        return confirmedTag;
    }

    public void setConfirmedTag(String confirmedTag) {
        this.confirmedTag = confirmedTag;
    }

    public String getClassificationStatus() {
        return classificationStatus;
    }

    public void setClassificationStatus(String classificationStatus) {
        this.classificationStatus = classificationStatus;
    }

    public String getParsingStatus() {
        return parsingStatus;
    }

    public void setParsingStatus(String parsingStatus) {
        this.parsingStatus = parsingStatus;
    }

    public String getFailureCode() {
        return failureCode;
    }

    public void setFailureCode(String failureCode) {
        this.failureCode = failureCode;
    }

    public String getFailureReason() {
        return failureReason;
    }

    public void setFailureReason(String failureReason) {
        this.failureReason = failureReason;
    }

    public int getVersionNo() {
        return versionNo;
    }

    public void setVersionNo(int versionNo) {
        this.versionNo = versionNo;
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
