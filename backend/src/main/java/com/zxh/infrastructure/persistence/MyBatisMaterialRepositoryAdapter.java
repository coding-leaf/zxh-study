package com.zxh.infrastructure.persistence;

import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.material.ClassificationStatus;
import com.zxh.domain.material.Material;
import com.zxh.domain.material.MaterialFileType;
import com.zxh.domain.material.MaterialTag;
import com.zxh.domain.material.ParsingStatus;
import com.zxh.domain.port.MaterialRepositoryPort;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Component
public class MyBatisMaterialRepositoryAdapter implements MaterialRepositoryPort {

    private final MaterialMapper materialMapper;

    public MyBatisMaterialRepositoryAdapter(MaterialMapper materialMapper) {
        this.materialMapper = materialMapper;
    }

    @Override
    public Optional<Material> findById(long materialId) {
        MaterialRecord record = materialMapper.findById(materialId);
        return record == null ? Optional.empty() : Optional.of(toDomain(record));
    }

    @Override
    public Optional<Material> findByEnrollmentAndSha256(long enrollmentId, String fileSha256) {
        MaterialRecord record = materialMapper.findByEnrollmentAndSha256(enrollmentId, fileSha256);
        return record == null ? Optional.empty() : Optional.of(toDomain(record));
    }

    @Override
    public List<Material> findByEnrollmentId(long enrollmentId) {
        List<MaterialRecord> records = materialMapper.findByEnrollmentId(enrollmentId);
        if (records == null || records.isEmpty()) {
            return List.of();
        }
        return records.stream().map(MyBatisMaterialRepositoryAdapter::toDomain).toList();
    }

    @Override
    public Material insert(Material material) {
        Objects.requireNonNull(material, "material must not be null");
        MaterialRecord record = new MaterialRecord();
        record.setEnrollmentId(material.enrollmentId());
        record.setStudentId(material.studentId());
        record.setTitle(material.title());
        record.setFileType(material.fileType().name());
        record.setFileSizeBytes(material.fileSizeBytes());
        record.setFileSha256(material.fileSha256());
        record.setStorageUri(material.storageUri());
        record.setUserInitialTag(material.userInitialTag().name());
        record.setClassificationStatus(material.classificationStatus().name());
        record.setParsingStatus(material.parsingStatus().name());
        record.setVersionNo(material.versionNo());

        try {
            MaterialRecord inserted = materialMapper.insert(record);
            if (inserted == null) {
                throw new IllegalStateException("MaterialMapper.insert returned null");
            }
            return toDomain(inserted);
        } catch (DuplicateKeyException ex) {
            throw new BizException(
                    ErrorCode.CONFLICT,
                    "该课程下已上传过相同内容的资料，请勿重复上传",
                    "Duplicate (enrollment_id=" + material.enrollmentId() + ", sha256=" + material.fileSha256() + ")",
                    ex
            );
        }
    }

    @Override
    public boolean casUpdateParsingStatus(long materialId, int expectedVersionNo, ParsingStatus newParsingStatus) {
        Objects.requireNonNull(newParsingStatus, "newParsingStatus must not be null");
        return materialMapper.casUpdateParsingStatus(materialId, expectedVersionNo, newParsingStatus.name()) > 0;
    }

    @Override
    public boolean casMarkAutoPassed(
            long materialId,
            int expectedVersionNo,
            MaterialTag aiInferredTag,
            BigDecimal aiConfidence,
            String aiInferReason,
            MaterialTag confirmedTag
    ) {
        Objects.requireNonNull(aiInferredTag, "aiInferredTag must not be null");
        Objects.requireNonNull(confirmedTag, "confirmedTag must not be null");
        return materialMapper.casMarkAutoPassed(
                materialId,
                expectedVersionNo,
                aiInferredTag.name(),
                aiConfidence,
                aiInferReason,
                confirmedTag.name()
        ) > 0;
    }

    @Override
    public boolean casMarkAwaitingConfirm(
            long materialId,
            int expectedVersionNo,
            MaterialTag aiInferredTag,
            BigDecimal aiConfidence,
            String aiInferReason
    ) {
        return materialMapper.casMarkAwaitingConfirm(
                materialId,
                expectedVersionNo,
                aiInferredTag != null ? aiInferredTag.name() : null,
                aiConfidence,
                aiInferReason
        ) > 0;
    }

    @Override
    public boolean casConfirmClassification(
            long materialId,
            int expectedVersionNo,
            MaterialTag confirmedTag
    ) {
        Objects.requireNonNull(confirmedTag, "confirmedTag must not be null");
        return materialMapper.casConfirmClassification(materialId, expectedVersionNo, confirmedTag.name()) > 0;
    }

    @Override
    public boolean casMarkClassificationReady(long materialId, int expectedVersionNo) {
        return materialMapper.casMarkClassificationReady(materialId, expectedVersionNo) > 0;
    }

    @Override
    public boolean casMarkFailed(
            long materialId,
            int expectedVersionNo,
            String failureCode,
            String failureReason
    ) {
        return materialMapper.casMarkFailed(materialId, expectedVersionNo, failureCode, failureReason) > 0;
    }

    @Override
    public boolean markFailedIfNotTerminal(
            long materialId,
            String failureCode,
            String failureReason
    ) {
        return materialMapper.markFailedIfNotTerminal(materialId, failureCode, failureReason) > 0;
    }

    private static Material toDomain(MaterialRecord record) {
        return new Material(
                record.getMaterialId(),
                record.getEnrollmentId(),
                record.getStudentId(),
                record.getTitle(),
                MaterialFileType.valueOf(record.getFileType()),
                record.getFileSizeBytes(),
                record.getFileSha256(),
                record.getStorageUri(),
                MaterialTag.valueOf(record.getUserInitialTag()),
                record.getAiInferredTag() != null ? MaterialTag.valueOf(record.getAiInferredTag()) : null,
                record.getAiConfidence(),
                record.getAiInferReason(),
                record.getConfirmedTag() != null ? MaterialTag.valueOf(record.getConfirmedTag()) : null,
                ClassificationStatus.valueOf(record.getClassificationStatus()),
                ParsingStatus.valueOf(record.getParsingStatus()),
                record.getFailureCode(),
                record.getFailureReason(),
                record.getVersionNo(),
                record.getCreatedAt(),
                record.getUpdatedAt()
        );
    }
}
