package com.zxh.application.material;

import com.zxh.application.course.CourseEnrollmentService;
import com.zxh.application.job.AsyncJobService;
import com.zxh.domain.auth.AuthenticatedUser;
import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.course.StudentEnrollment;
import com.zxh.domain.job.EnqueueResult;
import com.zxh.domain.job.JobType;
import com.zxh.domain.material.ClassificationStatus;
import com.zxh.domain.material.Material;
import com.zxh.domain.material.MaterialFileType;
import com.zxh.domain.material.MaterialTag;
import com.zxh.domain.material.ParsingStatus;
import com.zxh.domain.material.StoredObject;
import com.zxh.domain.port.MaterialRepositoryPort;
import com.zxh.domain.port.StoragePort;
import com.zxh.domain.port.UploadDedupLockPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

@Service
public class MaterialUploadService {

    public static final long MAX_FILE_SIZE_BYTES = 10L * 1024 * 1024;
    public static final Duration DEDUP_LOCK_TTL = Duration.ofSeconds(10);
    private static final int MAX_TITLE_LENGTH = 255;
    private static final Logger log = LoggerFactory.getLogger(MaterialUploadService.class);

    private final CourseEnrollmentService courseEnrollmentService;
    private final MaterialRepositoryPort materialRepositoryPort;
    private final StoragePort storagePort;
    private final UploadDedupLockPort uploadDedupLockPort;
    private final AsyncJobService asyncJobService;
    private final TransactionTemplate transactionTemplate;

    public MaterialUploadService(
            CourseEnrollmentService courseEnrollmentService,
            MaterialRepositoryPort materialRepositoryPort,
            StoragePort storagePort,
            UploadDedupLockPort uploadDedupLockPort,
            AsyncJobService asyncJobService,
            TransactionTemplate transactionTemplate
    ) {
        this.courseEnrollmentService = courseEnrollmentService;
        this.materialRepositoryPort = materialRepositoryPort;
        this.storagePort = storagePort;
        this.uploadDedupLockPort = uploadDedupLockPort;
        this.asyncJobService = asyncJobService;
        this.transactionTemplate = transactionTemplate;
    }

    public UploadResult upload(
            AuthenticatedUser currentUser,
            long enrollmentId,
            String originalFilename,
            String title,
            long declaredSizeBytes,
            MaterialTag userInitialTag,
            InputStream contentStream
    ) {
        Objects.requireNonNull(currentUser, "currentUser must not be null");
        StudentEnrollment enrollment = courseEnrollmentService.requireOwnedEnrollment(currentUser, enrollmentId);

        if (userInitialTag == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "请选择资料初始分类标签", "userInitialTag is null");
        }
        if (contentStream == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "上传文件不能为空", "contentStream is null");
        }

        MaterialFileType fileType = MaterialFileType.fromFilename(originalFilename)
                .orElseThrow(() -> new BizException(
                        ErrorCode.BAD_REQUEST,
                        "仅支持 MD、TXT、PDF、DOCX 格式资料",
                        "Unsupported file extension for filename=" + originalFilename
                ));

        if (declaredSizeBytes > MAX_FILE_SIZE_BYTES) {
            throw new BizException(
                    ErrorCode.MATERIAL_TOO_LARGE,
                    ErrorCode.MATERIAL_TOO_LARGE.userMessage(),
                    "Declared file size " + declaredSizeBytes + " exceeds 10MB limit"
            );
        }
        if (declaredSizeBytes == 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "上传文件不能为空", "Declared file size is 0");
        }

        String effectiveTitle = resolveTitle(title, originalFilename);
        String uniqueObjectKey = buildUniqueObjectKey(enrollment.enrollmentId(), fileType);

        // Step 1 (OUTSIDE DB TX): single-pass streaming SHA-256 + persist to unique UUID path
        StoredObject stored = storagePort.storeStreamWithSha256(uniqueObjectKey, contentStream, MAX_FILE_SIZE_BYTES);

        // Step 2 & Step 3 inside a unified try/catch:
        // Any Redis/PG/TX failure cleans up ONLY this request's unique UUID file, and releases Redis lock on non-CONFLICT errors.
        String dedupKey = enrollment.enrollmentId() + ":" + stored.sha256Hex();
        boolean lockAcquired = false;
        try {
            // Step 2: Redis SET NX EX 10s anti-double-click + PG dedup pre-check
            lockAcquired = uploadDedupLockPort.tryAcquire(dedupKey, DEDUP_LOCK_TTL);
            if (!lockAcquired) {
                throw new BizException(
                        ErrorCode.CONFLICT,
                        "相同内容的资料正在提交，请勿重复上传",
                        "Redis dedup lock rejected duplicate upload: dedupKey=" + dedupKey
                );
            }

            if (materialRepositoryPort.findByEnrollmentAndSha256(enrollment.enrollmentId(), stored.sha256Hex()).isPresent()) {
                throw new BizException(
                        ErrorCode.CONFLICT,
                        "该课程下已上传过相同内容的资料，请勿重复上传",
                        "Duplicate material detected before TX: enrollmentId=" + enrollment.enrollmentId()
                                + ", sha256=" + stored.sha256Hex()
                );
            }

            // Step 3: Short DB TX inserting materials + async_jobs; compensate ONLY this request's UUID file on failure.
            UploadResult result = transactionTemplate.execute(status -> {
                Material toInsert = new Material(
                        0L,
                        enrollment.enrollmentId(),
                        currentUser.userId(),
                        effectiveTitle,
                        fileType,
                        stored.sizeBytes(),
                        stored.sha256Hex(),
                        stored.objectKey(),
                        userInitialTag,
                        null,
                        null,
                        null,
                        null,
                        ClassificationStatus.PENDING_CHECK,
                        ParsingStatus.QUEUED,
                        null,
                        null,
                        1,
                        null,
                        null
                );
                Material persisted = materialRepositoryPort.insert(toInsert);
                String bizKey = buildJobBizKey(persisted.materialId(), persisted.versionNo());
                String payloadJson = "{\"materialId\":" + persisted.materialId()
                        + ",\"versionNo\":" + persisted.versionNo() + "}";
                EnqueueResult enqueueResult = asyncJobService.enqueue(JobType.MATERIAL_PARSE, bizKey, payloadJson);
                return new UploadResult(persisted, enqueueResult.job().jobId());
            });
            if (result == null) {
                throw new BizException(
                        ErrorCode.SYS_INTERNAL_ERROR,
                        ErrorCode.SYS_INTERNAL_ERROR.userMessage(),
                        "Upload transaction returned null"
                );
            }
            return result;
        } catch (RuntimeException ex) {
            log.warn("Material upload failed after file write; cleaning up orphan UUID objectKey={}", uniqueObjectKey, ex);
            storagePort.deleteQuietly(uniqueObjectKey);
            if (lockAcquired && !(ex instanceof BizException biz && biz.errorCode() == ErrorCode.CONFLICT)) {
                uploadDedupLockPort.releaseQuietly(dedupKey);
            }
            throw ex;
        }
    }

    public Material getMaterial(AuthenticatedUser currentUser, long materialId) {
        Objects.requireNonNull(currentUser, "currentUser must not be null");
        if (materialId <= 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "资料 ID 无效", "materialId=" + materialId);
        }
        Material material = materialRepositoryPort.findById(materialId)
                .orElseThrow(() -> new BizException(
                        ErrorCode.NOT_FOUND,
                        "资料不存在",
                        "Material not found: materialId=" + materialId
                ));
        if (material.studentId() != currentUser.userId()) {
            throw new BizException(
                    ErrorCode.FORBIDDEN,
                    ErrorCode.FORBIDDEN.userMessage(),
                    "IDOR blocked: studentId=" + currentUser.userId()
                            + " attempted to read materialId=" + materialId
                            + " owned by studentId=" + material.studentId()
            );
        }
        return material;
    }

    public ConfirmResult confirmClassification(
            AuthenticatedUser currentUser,
            long materialId,
            MaterialTag confirmedTag
    ) {
        Objects.requireNonNull(currentUser, "currentUser must not be null");
        if (materialId <= 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "资料 ID 无效", "materialId=" + materialId);
        }
        if (confirmedTag == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "请选择确认后的分类标签", "confirmedTag is null");
        }

        ConfirmResult result = transactionTemplate.execute(status -> {
            Material material = materialRepositoryPort.findById(materialId)
                    .orElseThrow(() -> new BizException(
                            ErrorCode.NOT_FOUND,
                            "资料不存在",
                            "Material not found for confirmClassification: materialId=" + materialId
                    ));
            if (material.studentId() != currentUser.userId()) {
                throw new BizException(
                        ErrorCode.FORBIDDEN,
                        ErrorCode.FORBIDDEN.userMessage(),
                        "IDOR blocked on confirmClassification: studentId=" + currentUser.userId()
                                + ", materialId=" + materialId
                );
            }
            if (material.classificationStatus() != ClassificationStatus.AWAITING_CONFIRM
                    || material.parsingStatus() != ParsingStatus.AWAITING_CONFIRM) {
                throw new BizException(
                        ErrorCode.CONFLICT,
                        "当前资料不处于待人工确认状态",
                        "Material not awaiting confirmation: materialId=" + materialId
                                + ", classificationStatus=" + material.classificationStatus()
                                + ", parsingStatus=" + material.parsingStatus()
                );
            }

            boolean updated = materialRepositoryPort.casConfirmClassification(
                    materialId,
                    material.versionNo(),
                    confirmedTag
            );
            if (!updated) {
                throw new BizException(
                        ErrorCode.CONFLICT,
                        "资料状态已被其他请求更新，请刷新后重试",
                        "CAS conflict on confirmClassification: materialId=" + materialId
                                + ", expectedVersionNo=" + material.versionNo()
                );
            }

            int newVersionNo = material.versionNo() + 1;
            String bizKey = buildJobBizKey(materialId, newVersionNo);
            String payloadJson = "{\"materialId\":" + materialId
                    + ",\"versionNo\":" + newVersionNo + "}";
            EnqueueResult enqueueResult = asyncJobService.enqueue(JobType.MATERIAL_PARSE, bizKey, payloadJson);

            Material refreshed = materialRepositoryPort.findById(materialId)
                    .orElseThrow(() -> new IllegalStateException("Material disappeared after CAS update: " + materialId));
            return new ConfirmResult(refreshed, enqueueResult.job().jobId());
        });

        if (result == null) {
            throw new BizException(
                    ErrorCode.SYS_INTERNAL_ERROR,
                    ErrorCode.SYS_INTERNAL_ERROR.userMessage(),
                    "confirmClassification transaction returned null"
            );
        }
        return result;
    }

    public static String buildJobBizKey(long materialId, int versionNo) {
        return "material:" + materialId + ":v" + versionNo;
    }

    private static String buildUniqueObjectKey(long enrollmentId, MaterialFileType fileType) {
        return "materials/" + enrollmentId + "/" + UUID.randomUUID() + "." + fileType.extension();
    }

    private static String resolveTitle(String title, String originalFilename) {
        String candidate = (title != null && !title.isBlank()) ? title.trim() : "";
        if (candidate.isEmpty() && originalFilename != null && !originalFilename.isBlank()) {
            String normalized = originalFilename.replace('\\', '/');
            int slash = normalized.lastIndexOf('/');
            candidate = slash >= 0 ? normalized.substring(slash + 1).trim() : normalized.trim();
        }
        if (candidate.isEmpty()) {
            candidate = "未命名学习资料";
        }
        return candidate.length() <= MAX_TITLE_LENGTH ? candidate : candidate.substring(0, MAX_TITLE_LENGTH);
    }

    public record UploadResult(Material material, long jobId) {
    }

    public record ConfirmResult(Material material, long jobId) {
    }
}
