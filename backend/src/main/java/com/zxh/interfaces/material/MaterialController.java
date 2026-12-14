package com.zxh.interfaces.material;

import com.zxh.application.material.MaterialUploadService;
import com.zxh.domain.auth.AuthenticatedUser;
import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.material.ClassificationStatus;
import com.zxh.domain.material.Material;
import com.zxh.domain.material.MaterialFileType;
import com.zxh.domain.material.MaterialTag;
import com.zxh.domain.material.ParsingStatus;
import com.zxh.interfaces.common.ApiResponse;
import com.zxh.interfaces.common.AuthContextHolder;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.Instant;

@RestController
@RequestMapping("/api/v1")
public class MaterialController {

    private final MaterialUploadService materialUploadService;

    public MaterialController(MaterialUploadService materialUploadService) {
        this.materialUploadService = materialUploadService;
    }

    @PostMapping(
            value = "/enrollments/{enrollmentId}/materials",
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE
    )
    public ResponseEntity<ApiResponse<MaterialUploadResponse>> uploadMaterial(
            @PathVariable("enrollmentId") long enrollmentId,
            @RequestPart("file") MultipartFile file,
            @RequestParam("userInitialTag") MaterialTag userInitialTag,
            @RequestParam(value = "title", required = false) String title
    ) {
        AuthenticatedUser currentUser = AuthContextHolder.requireCurrentUser();
        if (file == null || file.isEmpty()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "上传文件不能为空", "Multipart file is empty");
        }
        try (InputStream contentStream = file.getInputStream()) {
            MaterialUploadService.UploadResult result = materialUploadService.upload(
                    currentUser,
                    enrollmentId,
                    file.getOriginalFilename(),
                    title,
                    file.getSize(),
                    userInitialTag,
                    contentStream
            );
            Material m = result.material();
            MaterialUploadResponse body = new MaterialUploadResponse(
                    m.materialId(),
                    m.enrollmentId(),
                    m.title(),
                    m.fileType(),
                    m.fileSizeBytes(),
                    m.userInitialTag(),
                    m.classificationStatus(),
                    m.parsingStatus(),
                    m.versionNo(),
                    result.jobId(),
                    m.createdAt()
            );
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.ok(body));
        } catch (IOException ex) {
            throw new BizException(
                    ErrorCode.BAD_REQUEST,
                    "读取上传文件失败，请重试",
                    "Failed to open multipart file stream: " + ex.getMessage(),
                    ex
            );
        }
    }

    @GetMapping("/materials/{materialId}")
    public ApiResponse<MaterialDetailResponse> getMaterial(@PathVariable("materialId") long materialId) {
        AuthenticatedUser currentUser = AuthContextHolder.requireCurrentUser();
        Material m = materialUploadService.getMaterial(currentUser, materialId);
        return ApiResponse.ok(toDetailResponse(m));
    }

    @PostMapping("/materials/{materialId}/confirm-classification")
    public ResponseEntity<ApiResponse<MaterialConfirmResponse>> confirmClassification(
            @PathVariable("materialId") long materialId,
            @Valid @RequestBody ConfirmClassificationRequest request
    ) {
        AuthenticatedUser currentUser = AuthContextHolder.requireCurrentUser();
        MaterialUploadService.ConfirmResult result = materialUploadService.confirmClassification(
                currentUser,
                materialId,
                request.confirmedTag()
        );
        Material m = result.material();
        MaterialConfirmResponse body = new MaterialConfirmResponse(
                m.materialId(),
                m.confirmedTag(),
                m.classificationStatus(),
                m.parsingStatus(),
                m.versionNo(),
                result.jobId(),
                m.updatedAt()
        );
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.ok(body));
    }

    private static MaterialDetailResponse toDetailResponse(Material m) {
        return new MaterialDetailResponse(
                m.materialId(),
                m.enrollmentId(),
                m.title(),
                m.fileType(),
                m.fileSizeBytes(),
                m.fileSha256(),
                m.userInitialTag(),
                m.aiInferredTag(),
                m.aiConfidence(),
                m.aiInferReason(),
                m.confirmedTag(),
                m.classificationStatus(),
                m.parsingStatus(),
                m.failureCode(),
                m.failureReason(),
                m.versionNo(),
                m.createdAt(),
                m.updatedAt()
        );
    }

    public record ConfirmClassificationRequest(
            @NotNull MaterialTag confirmedTag
    ) {
    }

    public record MaterialUploadResponse(
            long materialId,
            long enrollmentId,
            String title,
            MaterialFileType fileType,
            long fileSizeBytes,
            MaterialTag userInitialTag,
            ClassificationStatus classificationStatus,
            ParsingStatus parsingStatus,
            int versionNo,
            long jobId,
            Instant createdAt
    ) {
    }

    public record MaterialDetailResponse(
            long materialId,
            long enrollmentId,
            String title,
            MaterialFileType fileType,
            long fileSizeBytes,
            String fileSha256,
            MaterialTag userInitialTag,
            MaterialTag aiInferredTag,
            BigDecimal aiConfidence,
            String aiInferReason,
            MaterialTag confirmedTag,
            ClassificationStatus classificationStatus,
            ParsingStatus parsingStatus,
            String failureCode,
            String failureReason,
            int versionNo,
            Instant createdAt,
            Instant updatedAt
    ) {
    }

    public record MaterialConfirmResponse(
            long materialId,
            MaterialTag confirmedTag,
            ClassificationStatus classificationStatus,
            ParsingStatus parsingStatus,
            int versionNo,
            long jobId,
            Instant updatedAt
    ) {
    }
}
