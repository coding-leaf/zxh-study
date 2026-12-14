package com.zxh.application.material;

import com.zxh.application.course.CourseEnrollmentService;
import com.zxh.application.course.NodeScopeValidator;
import com.zxh.domain.auth.AuthenticatedUser;
import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.common.NodeRef;
import com.zxh.domain.common.NodeType;
import com.zxh.domain.course.StudentEnrollment;
import com.zxh.domain.material.HybridSearchHit;
import com.zxh.domain.material.Material;
import com.zxh.domain.port.AiPort;
import com.zxh.domain.port.MaterialChunkRepositoryPort;
import com.zxh.domain.port.MaterialRepositoryPort;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;

@Service
public class MaterialSearchService {

    public static final int DEFAULT_TOP_K = 5;
    public static final int MAX_TOP_K = 20;
    public static final int MAX_QUERY_LENGTH = 500;

    private final CourseEnrollmentService courseEnrollmentService;
    private final NodeScopeValidator nodeScopeValidator;
    private final MaterialRepositoryPort materialRepositoryPort;
    private final MaterialChunkRepositoryPort materialChunkRepositoryPort;
    private final AiPort aiPort;

    public MaterialSearchService(
            CourseEnrollmentService courseEnrollmentService,
            NodeScopeValidator nodeScopeValidator,
            MaterialRepositoryPort materialRepositoryPort,
            MaterialChunkRepositoryPort materialChunkRepositoryPort,
            AiPort aiPort
    ) {
        this.courseEnrollmentService = courseEnrollmentService;
        this.nodeScopeValidator = nodeScopeValidator;
        this.materialRepositoryPort = materialRepositoryPort;
        this.materialChunkRepositoryPort = materialChunkRepositoryPort;
        this.aiPort = aiPort;
    }

    public SearchResult search(
            AuthenticatedUser currentUser,
            long enrollmentId,
            String rawQuery,
            Integer topK,
            Long materialId,
            NodeType targetNodeType,
            Long targetNodeId
    ) {
        Objects.requireNonNull(currentUser, "currentUser must not be null");
        StudentEnrollment enrollment = courseEnrollmentService.requireOwnedEnrollment(currentUser, enrollmentId);

        if (rawQuery == null || rawQuery.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "检索问题不能为空", "query is blank");
        }
        String query = rawQuery.trim();
        if (query.length() > MAX_QUERY_LENGTH) {
            throw new BizException(
                    ErrorCode.BAD_REQUEST,
                    "检索问题长度不能超过 " + MAX_QUERY_LENGTH + " 字",
                    "query length " + query.length() + " exceeds max " + MAX_QUERY_LENGTH
            );
        }

        int effectiveTopK = topK == null ? DEFAULT_TOP_K : topK;
        if (effectiveTopK < 1 || effectiveTopK > MAX_TOP_K) {
            throw new BizException(
                    ErrorCode.BAD_REQUEST,
                    "topK 必须在 1 到 " + MAX_TOP_K + " 之间",
                    "Invalid topK=" + effectiveTopK
            );
        }

        if (materialId != null) {
            if (materialId <= 0) {
                throw new BizException(ErrorCode.BAD_REQUEST, "资料 ID 无效", "materialId=" + materialId);
            }
            Material material = materialRepositoryPort.findById(materialId)
                    .orElseThrow(() -> new BizException(
                            ErrorCode.NOT_FOUND,
                            "资料不存在",
                            "Material not found during search: materialId=" + materialId
                    ));
            if (material.studentId() != currentUser.userId()) {
                throw new BizException(
                        ErrorCode.FORBIDDEN,
                        ErrorCode.FORBIDDEN.userMessage(),
                        "IDOR blocked during search: studentId=" + currentUser.userId()
                                + " attempted to filter by materialId=" + materialId
                                + " owned by studentId=" + material.studentId()
                );
            }
            if (material.enrollmentId() != enrollment.enrollmentId()) {
                throw new BizException(
                        ErrorCode.BAD_REQUEST,
                        "指定资料不属于当前选课",
                        "Material enrollment mismatch: materialId=" + materialId
                                + ", material.enrollmentId=" + material.enrollmentId()
                                + ", request.enrollmentId=" + enrollment.enrollmentId()
                );
            }
        }

        NodeRef nodeFilter = null;
        if (targetNodeType != null || targetNodeId != null) {
            if (targetNodeType == null || targetNodeId == null) {
                throw new BizException(
                        ErrorCode.BAD_REQUEST,
                        "targetNodeType 与 targetNodeId 必须同时提供",
                        "Incomplete node filter: targetNodeType=" + targetNodeType + ", targetNodeId=" + targetNodeId
                );
            }
            if (targetNodeId <= 0) {
                throw new BizException(
                        ErrorCode.BAD_REQUEST,
                        "目标知识节点 ID 无效",
                        "Invalid targetNodeId=" + targetNodeId
                );
            }
            nodeFilter = new NodeRef(targetNodeType, targetNodeId);
            nodeScopeValidator.validateNodeRef(enrollment, nodeFilter);
        }

        String escapedLikeQuery = escapeLikePattern(query);

        // External Embedding call strictly outside any DB transaction.
        float[] queryVector = aiPort.embed(query);

        // Repository adapter already batch-enriches mountedCourseNodeIds on TopK hits without multiplying rows.
        List<HybridSearchHit> hits = materialChunkRepositoryPort.hybridSearch(
                enrollment.enrollmentId(),
                query,
                escapedLikeQuery,
                queryVector,
                effectiveTopK,
                materialId,
                nodeFilter
        );

        return new SearchResult(query, effectiveTopK, List.copyOf(hits));
    }

    public static String escapeLikePattern(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length() + 8);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\' || c == '%' || c == '_') {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }

    public record SearchResult(
            String query,
            int topK,
            List<HybridSearchHit> hits
    ) {
    }
}
