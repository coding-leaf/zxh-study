package com.zxh.interfaces.material;

import com.zxh.application.material.MaterialQueryService;
import com.zxh.application.material.MaterialSearchService;
import com.zxh.application.material.MaterialUploadService;
import com.zxh.domain.auth.AuthenticatedUser;
import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.common.NodeType;
import com.zxh.domain.course.CourseNodeType;
import com.zxh.domain.material.ClassificationStatus;
import com.zxh.domain.material.ConceptCandidate;
import com.zxh.domain.material.ConceptCandidateStatus;
import com.zxh.domain.material.HybridSearchHit;
import com.zxh.domain.material.Material;
import com.zxh.domain.material.MaterialFileType;
import com.zxh.domain.material.MaterialItem;
import com.zxh.domain.material.MaterialItemType;
import com.zxh.domain.material.MaterialTag;
import com.zxh.domain.material.NodeRelationSource;
import com.zxh.domain.material.ParsingStatus;
import com.zxh.interfaces.common.ApiResponse;
import com.zxh.interfaces.common.AuthContextHolder;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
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
import java.util.List;

@RestController
@RequestMapping("/api/v1")
public class MaterialController {

    private final MaterialUploadService materialUploadService;
    private final MaterialQueryService materialQueryService;
    private final MaterialSearchService materialSearchService;

    public MaterialController(
            MaterialUploadService materialUploadService,
            MaterialQueryService materialQueryService,
            MaterialSearchService materialSearchService
    ) {
        this.materialUploadService = materialUploadService;
        this.materialQueryService = materialQueryService;
        this.materialSearchService = materialSearchService;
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

    @GetMapping("/enrollments/{enrollmentId}/materials")
    public ApiResponse<List<MaterialDetailResponse>> listEnrollmentMaterials(
            @PathVariable("enrollmentId") long enrollmentId
    ) {
        AuthenticatedUser currentUser = AuthContextHolder.requireCurrentUser();
        List<MaterialDetailResponse> materials = materialQueryService
                .listEnrollmentMaterials(currentUser, enrollmentId)
                .stream()
                .map(MaterialController::toDetailResponse)
                .toList();
        return ApiResponse.ok(materials);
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

    @GetMapping("/materials/{materialId}/items")
    public ApiResponse<List<MaterialItemResponse>> listMaterialItems(@PathVariable("materialId") long materialId) {
        AuthenticatedUser currentUser = AuthContextHolder.requireCurrentUser();
        List<MaterialItemResponse> items = materialQueryService.listMaterialItems(currentUser, materialId).stream()
                .map(MaterialController::toItemResponse)
                .toList();
        return ApiResponse.ok(items);
    }

    @GetMapping("/enrollments/{enrollmentId}/concept-candidates")
    public ApiResponse<List<ConceptCandidateResponse>> listConceptCandidates(
            @PathVariable("enrollmentId") long enrollmentId
    ) {
        AuthenticatedUser currentUser = AuthContextHolder.requireCurrentUser();
        List<ConceptCandidateResponse> candidates = materialQueryService
                .listPendingConceptCandidates(currentUser, enrollmentId)
                .stream()
                .map(MaterialController::toCandidateResponse)
                .toList();
        return ApiResponse.ok(candidates);
    }

    @PostMapping("/enrollments/{enrollmentId}/materials/search")
    public ApiResponse<MaterialSearchResponse> searchMaterials(
            @PathVariable("enrollmentId") long enrollmentId,
            @Valid @RequestBody MaterialSearchRequest request
    ) {
        AuthenticatedUser currentUser = AuthContextHolder.requireCurrentUser();
        MaterialSearchService.SearchResult result = materialSearchService.search(
                currentUser,
                enrollmentId,
                request.query(),
                request.topK(),
                request.materialId(),
                request.targetNodeType(),
                request.targetNodeId()
        );
        List<MaterialSearchHitResponse> hits = result.hits().stream()
                .map(MaterialController::toSearchHitResponse)
                .toList();
        return ApiResponse.ok(new MaterialSearchResponse(result.query(), result.topK(), hits));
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

    private static MaterialItemResponse toItemResponse(MaterialQueryService.MaterialItemDetail detail) {
        MaterialItem item = detail.item();
        List<MountedNodeResponse> nodes = detail.mountedNodes().stream()
                .map(n -> new MountedNodeResponse(
                        n.targetNodeType(),
                        n.targetNodeId(),
                        n.title(),
                        n.courseNodeType(),
                        n.relationSource(),
                        n.relevanceWeight()
                ))
                .toList();
        return new MaterialItemResponse(
                item.itemId(),
                item.materialId(),
                item.enrollmentId(),
                item.itemSeq(),
                item.itemType(),
                item.sourceLocator(),
                item.rawContent(),
                item.hasIdentifiableAttempt(),
                nodes,
                item.createdAt(),
                item.updatedAt()
        );
    }

    private static ConceptCandidateResponse toCandidateResponse(ConceptCandidate c) {
        return new ConceptCandidateResponse(
                c.candidateId(),
                c.enrollmentId(),
                c.sourceMaterialId(),
                c.sourceItemId(),
                c.suggestedTitle(),
                c.suggestedDescription(),
                c.status(),
                c.resolvedExtNodeId(),
                c.createdAt(),
                c.updatedAt()
        );
    }

    private static MaterialSearchHitResponse toSearchHitResponse(HybridSearchHit hit) {
        return new MaterialSearchHitResponse(
                hit.chunkId(),
                hit.materialId(),
                hit.materialTitle(),
                hit.itemId(),
                hit.sourceLocator(),
                hit.chunkText(),
                hit.vectorScore(),
                hit.lexicalScore(),
                hit.rrfScore(),
                hit.mountedCourseNodeIds(),
                hit.mountedExtensionNodeIds()
        );
    }

    public record ConfirmClassificationRequest(
            @NotNull MaterialTag confirmedTag
    ) {
    }

    public record MaterialSearchRequest(
            @NotBlank String query,
            @Min(1) @Max(20) Integer topK,
            Long materialId,
            NodeType targetNodeType,
            Long targetNodeId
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

    public record MaterialItemResponse(
            long itemId,
            long materialId,
            long enrollmentId,
            int itemSeq,
            MaterialItemType itemType,
            String sourceLocator,
            String rawContent,
            boolean hasIdentifiableAttempt,
            List<MountedNodeResponse> mountedNodes,
            Instant createdAt,
            Instant updatedAt
    ) {
    }

    public record MountedNodeResponse(
            NodeType targetNodeType,
            long targetNodeId,
            String title,
            CourseNodeType courseNodeType,
            NodeRelationSource relationSource,
            BigDecimal relevanceWeight
    ) {
    }

    public record ConceptCandidateResponse(
            long candidateId,
            long enrollmentId,
            long sourceMaterialId,
            Long sourceItemId,
            String suggestedTitle,
            String suggestedDescription,
            ConceptCandidateStatus status,
            Long resolvedExtNodeId,
            Instant createdAt,
            Instant updatedAt
    ) {
    }

    public record MaterialSearchResponse(
            String query,
            int topK,
            List<MaterialSearchHitResponse> hits
    ) {
    }

    public record MaterialSearchHitResponse(
            long chunkId,
            long materialId,
            String materialTitle,
            long itemId,
            String sourceLocator,
            String chunkText,
            double vectorScore,
            double lexicalScore,
            double rrfScore,
            List<Long> mountedCourseNodeIds,
            List<Long> mountedExtensionNodeIds
    ) {
    }
}
