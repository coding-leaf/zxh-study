package com.zxh.application.material;

import com.zxh.application.course.CourseEnrollmentService;
import com.zxh.application.course.NodeScopeValidator;
import com.zxh.domain.auth.AuthenticatedUser;
import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.common.NodeType;
import com.zxh.domain.course.CourseNode;
import com.zxh.domain.course.CourseNodeType;
import com.zxh.domain.course.StudentEnrollment;
import com.zxh.domain.material.ConceptCandidate;
import com.zxh.domain.material.Material;
import com.zxh.domain.material.MaterialItem;
import com.zxh.domain.material.MaterialItemNodeRef;
import com.zxh.domain.material.NodeRelationSource;
import com.zxh.domain.port.ConceptCandidateRepositoryPort;
import com.zxh.domain.port.EnrollmentRepositoryPort;
import com.zxh.domain.port.MaterialItemRepositoryPort;
import com.zxh.domain.port.MaterialRepositoryPort;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Service
public class MaterialQueryService {

    private final CourseEnrollmentService courseEnrollmentService;
    private final EnrollmentRepositoryPort enrollmentRepositoryPort;
    private final NodeScopeValidator nodeScopeValidator;
    private final MaterialRepositoryPort materialRepositoryPort;
    private final MaterialItemRepositoryPort materialItemRepositoryPort;
    private final ConceptCandidateRepositoryPort conceptCandidateRepositoryPort;

    public MaterialQueryService(
            CourseEnrollmentService courseEnrollmentService,
            EnrollmentRepositoryPort enrollmentRepositoryPort,
            NodeScopeValidator nodeScopeValidator,
            MaterialRepositoryPort materialRepositoryPort,
            MaterialItemRepositoryPort materialItemRepositoryPort,
            ConceptCandidateRepositoryPort conceptCandidateRepositoryPort
    ) {
        this.courseEnrollmentService = courseEnrollmentService;
        this.enrollmentRepositoryPort = enrollmentRepositoryPort;
        this.nodeScopeValidator = nodeScopeValidator;
        this.materialRepositoryPort = materialRepositoryPort;
        this.materialItemRepositoryPort = materialItemRepositoryPort;
        this.conceptCandidateRepositoryPort = conceptCandidateRepositoryPort;
    }

    public List<MaterialItemDetail> listMaterialItems(AuthenticatedUser currentUser, long materialId) {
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
                            + " attempted to read items of materialId=" + materialId
                            + " owned by studentId=" + material.studentId()
            );
        }

        List<MaterialItemRepositoryPort.MaterialItemWithRefs> itemsWithRefs =
                materialItemRepositoryPort.findWithNodeRefsByMaterialId(materialId);
        if (itemsWithRefs.isEmpty()) {
            return List.of();
        }

        Map<Long, CourseNode> courseNodesById = new HashMap<>();
        enrollmentRepositoryPort.findById(material.enrollmentId()).ifPresent(enrollment -> {
            for (CourseNode node : nodeScopeValidator.loadActiveCourseNodes(enrollment.courseInstanceId())) {
                courseNodesById.put(node.courseNodeId(), node);
            }
        });

        List<MaterialItemDetail> result = new ArrayList<>(itemsWithRefs.size());
        for (MaterialItemRepositoryPort.MaterialItemWithRefs entry : itemsWithRefs) {
            List<MountedNodeDetail> mountedNodes = new ArrayList<>(entry.nodeRefs().size());
            for (MaterialItemNodeRef ref : entry.nodeRefs()) {
                CourseNode courseNode = ref.targetNodeType() == NodeType.COURSE_NODE
                        ? courseNodesById.get(ref.targetNodeId())
                        : null;
                mountedNodes.add(new MountedNodeDetail(
                        ref.targetNodeType(),
                        ref.targetNodeId(),
                        courseNode != null ? courseNode.title() : null,
                        courseNode != null ? courseNode.nodeType() : null,
                        ref.relationSource(),
                        ref.relevanceWeight()
                ));
            }
            result.add(new MaterialItemDetail(entry.item(), List.copyOf(mountedNodes)));
        }
        return List.copyOf(result);
    }

    public List<ConceptCandidate> listPendingConceptCandidates(AuthenticatedUser currentUser, long enrollmentId) {
        Objects.requireNonNull(currentUser, "currentUser must not be null");
        StudentEnrollment enrollment = courseEnrollmentService.requireOwnedEnrollment(currentUser, enrollmentId);
        return conceptCandidateRepositoryPort.findPendingByEnrollmentId(enrollment.enrollmentId());
    }

    public record MaterialItemDetail(
            MaterialItem item,
            List<MountedNodeDetail> mountedNodes
    ) {
    }

    public record MountedNodeDetail(
            NodeType targetNodeType,
            long targetNodeId,
            String title,
            CourseNodeType courseNodeType,
            NodeRelationSource relationSource,
            BigDecimal relevanceWeight
    ) {
    }
}
