package com.zxh.application.material;

import com.zxh.application.course.CourseEnrollmentService;
import com.zxh.application.course.NodeScopeValidator;
import com.zxh.domain.auth.AuthenticatedUser;
import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.common.NodeType;
import com.zxh.domain.course.CourseNode;
import com.zxh.domain.course.CourseNodeType;
import com.zxh.domain.course.PersonalExtensionNode;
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
import com.zxh.domain.port.PersonalExtensionNodeRepositoryPort;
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
    private final PersonalExtensionNodeRepositoryPort personalExtensionNodeRepositoryPort;

    public MaterialQueryService(
            CourseEnrollmentService courseEnrollmentService,
            EnrollmentRepositoryPort enrollmentRepositoryPort,
            NodeScopeValidator nodeScopeValidator,
            MaterialRepositoryPort materialRepositoryPort,
            MaterialItemRepositoryPort materialItemRepositoryPort,
            ConceptCandidateRepositoryPort conceptCandidateRepositoryPort,
            PersonalExtensionNodeRepositoryPort personalExtensionNodeRepositoryPort
    ) {
        this.courseEnrollmentService = courseEnrollmentService;
        this.enrollmentRepositoryPort = enrollmentRepositoryPort;
        this.nodeScopeValidator = nodeScopeValidator;
        this.materialRepositoryPort = materialRepositoryPort;
        this.materialItemRepositoryPort = materialItemRepositoryPort;
        this.conceptCandidateRepositoryPort = conceptCandidateRepositoryPort;
        this.personalExtensionNodeRepositoryPort = personalExtensionNodeRepositoryPort;
    }

    public List<Material> listEnrollmentMaterials(AuthenticatedUser currentUser, long enrollmentId) {
        Objects.requireNonNull(currentUser, "currentUser must not be null");
        StudentEnrollment enrollment = courseEnrollmentService.requireOwnedEnrollment(currentUser, enrollmentId);
        return materialRepositoryPort.findByEnrollmentId(enrollment.enrollmentId());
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

        // Single batch load including soft-archived C_Ext nodes so historical mounted titles never break.
        Map<Long, PersonalExtensionNode> extNodesById = new HashMap<>();
        for (PersonalExtensionNode extNode : personalExtensionNodeRepositoryPort.findAllByEnrollmentId(material.enrollmentId())) {
            extNodesById.put(extNode.extNodeId(), extNode);
        }

        List<MaterialItemDetail> result = new ArrayList<>(itemsWithRefs.size());
        for (MaterialItemRepositoryPort.MaterialItemWithRefs entry : itemsWithRefs) {
            List<MountedNodeDetail> mountedNodes = new ArrayList<>(entry.nodeRefs().size());
            for (MaterialItemNodeRef ref : entry.nodeRefs()) {
                String title;
                CourseNodeType courseNodeType;
                if (ref.targetNodeType() == NodeType.COURSE_NODE) {
                    CourseNode courseNode = courseNodesById.get(ref.targetNodeId());
                    title = courseNode != null ? courseNode.title() : null;
                    courseNodeType = courseNode != null ? courseNode.nodeType() : null;
                } else {
                    PersonalExtensionNode extNode = extNodesById.get(ref.targetNodeId());
                    title = extNode != null ? extNode.title() : null;
                    courseNodeType = null;
                }
                mountedNodes.add(new MountedNodeDetail(
                        ref.targetNodeType(),
                        ref.targetNodeId(),
                        title,
                        courseNodeType,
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
