package com.zxh.application.course;

import com.zxh.domain.auth.AuthenticatedUser;
import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.common.NodeRef;
import com.zxh.domain.common.NodeType;
import com.zxh.domain.course.CourseInstance;
import com.zxh.domain.course.CourseNode;
import com.zxh.domain.course.CourseNodeType;
import com.zxh.domain.course.PersonalExtensionMountType;
import com.zxh.domain.course.PersonalExtensionNode;
import com.zxh.domain.course.StudentEnrollment;
import com.zxh.domain.material.ConceptCandidate;
import com.zxh.domain.material.ConceptCandidateStatus;
import com.zxh.domain.material.MaterialItemNodeRef;
import com.zxh.domain.material.NodeRelationSource;
import com.zxh.domain.port.ConceptCandidateRepositoryPort;
import com.zxh.domain.port.CourseRepositoryPort;
import com.zxh.domain.port.MaterialItemRepositoryPort;
import com.zxh.domain.port.PersonalExtensionNodeRepositoryPort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

@Service
public class PersonalKnowledgeService {

    public static final int MAX_EXTENSION_TITLE_LENGTH = 200;
    public static final String DEFAULT_MASTERY_LEVEL = "UNASSESSED";
    private static final BigDecimal DEFAULT_RELEVANCE_WEIGHT = new BigDecimal("1.0000");

    private final CourseEnrollmentService courseEnrollmentService;
    private final NodeScopeValidator nodeScopeValidator;
    private final CourseRepositoryPort courseRepositoryPort;
    private final PersonalExtensionNodeRepositoryPort personalExtensionNodeRepositoryPort;
    private final ConceptCandidateRepositoryPort conceptCandidateRepositoryPort;
    private final MaterialItemRepositoryPort materialItemRepositoryPort;
    private final TransactionTemplate transactionTemplate;

    public PersonalKnowledgeService(
            CourseEnrollmentService courseEnrollmentService,
            NodeScopeValidator nodeScopeValidator,
            CourseRepositoryPort courseRepositoryPort,
            PersonalExtensionNodeRepositoryPort personalExtensionNodeRepositoryPort,
            ConceptCandidateRepositoryPort conceptCandidateRepositoryPort,
            MaterialItemRepositoryPort materialItemRepositoryPort,
            TransactionTemplate transactionTemplate
    ) {
        this.courseEnrollmentService = courseEnrollmentService;
        this.nodeScopeValidator = nodeScopeValidator;
        this.courseRepositoryPort = courseRepositoryPort;
        this.personalExtensionNodeRepositoryPort = personalExtensionNodeRepositoryPort;
        this.conceptCandidateRepositoryPort = conceptCandidateRepositoryPort;
        this.materialItemRepositoryPort = materialItemRepositoryPort;
        this.transactionTemplate = transactionTemplate;
    }

    public AdoptConceptResult adoptConceptCandidate(
            AuthenticatedUser currentUser,
            long enrollmentId,
            long candidateId,
            AdoptConceptCommand command
    ) {
        Objects.requireNonNull(currentUser, "currentUser must not be null");
        StudentEnrollment enrollment = courseEnrollmentService.requireOwnedEnrollment(currentUser, enrollmentId);

        if (candidateId <= 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "候选概念 ID 无效", "candidateId=" + candidateId);
        }
        if (command == null || command.mountType() == null) {
            throw new BizException(
                    ErrorCode.BAD_REQUEST,
                    "请指定拓展节点的挂载方式（ON_COURSE_NODE 或 INDEPENDENT_ROOT）",
                    "mountType is required"
            );
        }

        PersonalExtensionMountType mountType = command.mountType();
        Long anchorCourseNodeId = command.anchorCourseNodeId();
        if (mountType == PersonalExtensionMountType.ON_COURSE_NODE) {
            if (anchorCourseNodeId == null || anchorCourseNodeId <= 0) {
                throw new BizException(
                        ErrorCode.BAD_REQUEST,
                        "挂载到课程节点时必须提供有效的 anchorCourseNodeId",
                        "Missing or invalid anchorCourseNodeId for ON_COURSE_NODE: " + anchorCourseNodeId
                );
            }
            nodeScopeValidator.validateNodeRef(enrollment, new NodeRef(NodeType.COURSE_NODE, anchorCourseNodeId));
        } else {
            if (anchorCourseNodeId != null) {
                throw new BizException(
                        ErrorCode.BAD_REQUEST,
                        "独立顶层拓展节点不能指定 anchorCourseNodeId",
                        "anchorCourseNodeId must be null for INDEPENDENT_ROOT, got: " + anchorCourseNodeId
                );
            }
        }

        String requestedTitle = command.title() == null ? "" : command.title().trim();
        if (requestedTitle.length() > MAX_EXTENSION_TITLE_LENGTH) {
            throw new BizException(
                    ErrorCode.BAD_REQUEST,
                    "拓展节点标题长度不能超过 " + MAX_EXTENSION_TITLE_LENGTH + " 字",
                    "Extension title length " + requestedTitle.length() + " exceeds max " + MAX_EXTENSION_TITLE_LENGTH
            );
        }

        AdoptConceptResult result = transactionTemplate.execute(tx -> {
            ConceptCandidate candidate = conceptCandidateRepositoryPort
                    .findByIdForUpdate(enrollment.enrollmentId(), candidateId)
                    .orElseThrow(() -> new BizException(
                            ErrorCode.NOT_FOUND,
                            "候选概念不存在",
                            "ConceptCandidate not found: enrollmentId=" + enrollment.enrollmentId()
                                    + ", candidateId=" + candidateId
                    ));
            if (candidate.status() != ConceptCandidateStatus.PENDING) {
                throw new BizException(
                        ErrorCode.CONFLICT,
                        "该候选概念已被处理，请刷新后查看",
                        "ConceptCandidate is not PENDING: candidateId=" + candidateId
                                + ", status=" + candidate.status()
                );
            }

            String effectiveTitle = !requestedTitle.isEmpty()
                    ? requestedTitle
                    : (candidate.suggestedTitle() == null ? "" : candidate.suggestedTitle().trim());
            if (effectiveTitle.isEmpty()) {
                throw new BizException(
                        ErrorCode.BAD_REQUEST,
                        "拓展节点标题不能为空",
                        "Both requested title and candidate suggestedTitle are blank: candidateId=" + candidateId
                );
            }
            if (effectiveTitle.length() > MAX_EXTENSION_TITLE_LENGTH) {
                throw new BizException(
                        ErrorCode.BAD_REQUEST,
                        "拓展节点标题长度不能超过 " + MAX_EXTENSION_TITLE_LENGTH + " 字",
                        "Effective title length " + effectiveTitle.length() + " exceeds max " + MAX_EXTENSION_TITLE_LENGTH
                );
            }

            String effectiveDescription = (command.description() != null && !command.description().isBlank())
                    ? command.description().trim()
                    : candidate.suggestedDescription();

            Optional<PersonalExtensionNode> existingActive = personalExtensionNodeRepositoryPort
                    .findActiveByEnrollmentAndNormalizedTitle(enrollment.enrollmentId(), effectiveTitle);

            PersonalExtensionNode resolvedNode;
            boolean reusedExistingNode;
            if (existingActive.isPresent()) {
                resolvedNode = existingActive.get();
                reusedExistingNode = true;
            } else {
                PersonalExtensionNode toCreate = new PersonalExtensionNode(
                        0L,
                        enrollment.enrollmentId(),
                        currentUser.userId(),
                        effectiveTitle,
                        effectiveDescription,
                        mountType,
                        anchorCourseNodeId,
                        false,
                        null,
                        null,
                        null
                );
                resolvedNode = personalExtensionNodeRepositoryPort.insertOrReuseActive(toCreate);
                reusedExistingNode = false;
            }

            boolean confirmed = conceptCandidateRepositoryPort.markConfirmed(candidateId, resolvedNode.extNodeId());
            if (!confirmed) {
                throw new BizException(
                        ErrorCode.CONFLICT,
                        "该候选概念状态已被其他请求更新，请刷新后重试",
                        "Concurrent update prevented confirming candidateId=" + candidateId
                );
            }

            boolean sourceItemMounted = false;
            if (candidate.sourceItemId() != null && candidate.sourceItemId() > 0) {
                materialItemRepositoryPort.insertNodeRefIfAbsent(new MaterialItemNodeRef(
                        0L,
                        candidate.sourceItemId(),
                        enrollment.enrollmentId(),
                        new NodeRef(NodeType.PERSONAL_EXT_NODE, resolvedNode.extNodeId()),
                        NodeRelationSource.USER_ADJUSTED,
                        DEFAULT_RELEVANCE_WEIGHT,
                        null,
                        null
                ));
                sourceItemMounted = true;
            }

            ConceptCandidate confirmedCandidate = new ConceptCandidate(
                    candidate.candidateId(),
                    candidate.enrollmentId(),
                    candidate.studentId(),
                    candidate.sourceMaterialId(),
                    candidate.sourceItemId(),
                    candidate.suggestedTitle(),
                    candidate.suggestedDescription(),
                    ConceptCandidateStatus.CONFIRMED,
                    resolvedNode.extNodeId(),
                    candidate.createdAt(),
                    Instant.now()
            );
            return new AdoptConceptResult(confirmedCandidate, resolvedNode, reusedExistingNode, sourceItemMounted);
        });

        if (result == null) {
            throw new BizException(
                    ErrorCode.SYS_INTERNAL_ERROR,
                    ErrorCode.SYS_INTERNAL_ERROR.userMessage(),
                    "adoptConceptCandidate transaction returned null"
            );
        }
        return result;
    }

    public ConceptCandidate ignoreConceptCandidate(
            AuthenticatedUser currentUser,
            long enrollmentId,
            long candidateId
    ) {
        Objects.requireNonNull(currentUser, "currentUser must not be null");
        StudentEnrollment enrollment = courseEnrollmentService.requireOwnedEnrollment(currentUser, enrollmentId);

        if (candidateId <= 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "候选概念 ID 无效", "candidateId=" + candidateId);
        }

        ConceptCandidate result = transactionTemplate.execute(tx -> {
            ConceptCandidate candidate = conceptCandidateRepositoryPort
                    .findByIdForUpdate(enrollment.enrollmentId(), candidateId)
                    .orElseThrow(() -> new BizException(
                            ErrorCode.NOT_FOUND,
                            "候选概念不存在",
                            "ConceptCandidate not found for ignore: enrollmentId=" + enrollment.enrollmentId()
                                    + ", candidateId=" + candidateId
                    ));
            if (candidate.status() != ConceptCandidateStatus.PENDING) {
                throw new BizException(
                        ErrorCode.CONFLICT,
                        "该候选概念已被处理，请刷新后查看",
                        "ConceptCandidate is not PENDING for ignore: candidateId=" + candidateId
                                + ", status=" + candidate.status()
                );
            }
            boolean ignored = conceptCandidateRepositoryPort.markIgnored(candidateId);
            if (!ignored) {
                throw new BizException(
                        ErrorCode.CONFLICT,
                        "该候选概念状态已被其他请求更新，请刷新后重试",
                        "Concurrent update prevented ignoring candidateId=" + candidateId
                );
            }
            return new ConceptCandidate(
                    candidate.candidateId(),
                    candidate.enrollmentId(),
                    candidate.studentId(),
                    candidate.sourceMaterialId(),
                    candidate.sourceItemId(),
                    candidate.suggestedTitle(),
                    candidate.suggestedDescription(),
                    ConceptCandidateStatus.IGNORED,
                    candidate.resolvedExtNodeId(),
                    candidate.createdAt(),
                    Instant.now()
            );
        });

        if (result == null) {
            throw new BizException(
                    ErrorCode.SYS_INTERNAL_ERROR,
                    ErrorCode.SYS_INTERNAL_ERROR.userMessage(),
                    "ignoreConceptCandidate transaction returned null"
            );
        }
        return result;
    }

    public PersonalExtensionNode archiveExtensionNode(
            AuthenticatedUser currentUser,
            long enrollmentId,
            long extNodeId
    ) {
        Objects.requireNonNull(currentUser, "currentUser must not be null");
        StudentEnrollment enrollment = courseEnrollmentService.requireOwnedEnrollment(currentUser, enrollmentId);

        if (extNodeId <= 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "拓展节点 ID 无效", "extNodeId=" + extNodeId);
        }

        Optional<PersonalExtensionNode> archived = transactionTemplate.execute(tx ->
                personalExtensionNodeRepositoryPort.archive(enrollment.enrollmentId(), extNodeId)
        );
        if (archived == null || archived.isEmpty()) {
            throw new BizException(
                    ErrorCode.NOT_FOUND,
                    "个人拓展节点不存在",
                    "PersonalExtensionNode not found: enrollmentId=" + enrollment.enrollmentId()
                            + ", extNodeId=" + extNodeId
            );
        }
        return archived.get();
    }

    public PersonalKnowledgeTree getPersonalKnowledgeTree(AuthenticatedUser currentUser, long enrollmentId) {
        Objects.requireNonNull(currentUser, "currentUser must not be null");
        StudentEnrollment enrollment = courseEnrollmentService.requireOwnedEnrollment(currentUser, enrollmentId);

        CourseInstance course = courseRepositoryPort.findById(enrollment.courseInstanceId())
                .orElseThrow(() -> new BizException(
                        ErrorCode.NOT_FOUND,
                        "课程不存在",
                        "Course not found for enrollmentId=" + enrollment.enrollmentId()
                                + ", courseInstanceId=" + enrollment.courseInstanceId()
                ));

        List<CourseNode> activeCourseNodes = nodeScopeValidator.loadActiveCourseNodes(enrollment.courseInstanceId());
        List<PersonalExtensionNode> activeExtNodes =
                personalExtensionNodeRepositoryPort.findActiveByEnrollmentId(enrollment.enrollmentId());
        Map<NodeRef, Integer> mountedCounts =
                materialItemRepositoryPort.countMountedItemsByEnrollmentId(enrollment.enrollmentId());

        Set<Long> activeCourseNodeIds = new HashSet<>(activeCourseNodes.size());
        for (CourseNode node : activeCourseNodes) {
            activeCourseNodeIds.add(node.courseNodeId());
        }

        Map<Long, List<ExtensionKnowledgeNode>> extensionsByAnchorId = new LinkedHashMap<>();
        List<ExtensionKnowledgeNode> independentExtensions = new ArrayList<>();

        for (PersonalExtensionNode ext : activeExtNodes) {
            int count = mountedCounts.getOrDefault(new NodeRef(NodeType.PERSONAL_EXT_NODE, ext.extNodeId()), 0);
            ExtensionKnowledgeNode extView = new ExtensionKnowledgeNode(
                    ext.extNodeId(),
                    ext.title(),
                    ext.description(),
                    ext.mountType(),
                    ext.anchorCourseNodeId(),
                    count,
                    DEFAULT_MASTERY_LEVEL,
                    ext.createdAt(),
                    ext.updatedAt()
            );
            // Orphan anchor fallback: if anchorCourseNodeId is soft-archived / missing from active course tree,
            // surface the active C_Ext node in independentExtensionNodes instead of dropping it or throwing NPE.
            if (ext.mountType() == PersonalExtensionMountType.ON_COURSE_NODE
                    && ext.anchorCourseNodeId() != null
                    && activeCourseNodeIds.contains(ext.anchorCourseNodeId())) {
                extensionsByAnchorId
                        .computeIfAbsent(ext.anchorCourseNodeId(), ignored -> new ArrayList<>())
                        .add(extView);
            } else {
                independentExtensions.add(extView);
            }
        }

        List<CourseKnowledgeNode> courseTree = buildCourseTree(
                activeCourseNodes,
                activeCourseNodeIds,
                extensionsByAnchorId,
                mountedCounts
        );

        return new PersonalKnowledgeTree(
                enrollment.enrollmentId(),
                course.courseInstanceId(),
                course.title(),
                courseTree,
                List.copyOf(independentExtensions)
        );
    }

    private static List<CourseKnowledgeNode> buildCourseTree(
            List<CourseNode> activeCourseNodes,
            Set<Long> activeCourseNodeIds,
            Map<Long, List<ExtensionKnowledgeNode>> extensionsByAnchorId,
            Map<NodeRef, Integer> mountedCounts
    ) {
        if (activeCourseNodes.isEmpty()) {
            return List.of();
        }
        Map<Long, List<CourseNode>> childrenByParent = new LinkedHashMap<>();
        List<CourseNode> roots = new ArrayList<>();
        for (CourseNode node : activeCourseNodes) {
            if (node.parentCourseNodeId() == null || !activeCourseNodeIds.contains(node.parentCourseNodeId())) {
                roots.add(node);
            } else {
                childrenByParent
                        .computeIfAbsent(node.parentCourseNodeId(), ignored -> new ArrayList<>())
                        .add(node);
            }
        }
        List<CourseKnowledgeNode> result = new ArrayList<>(roots.size());
        for (CourseNode root : roots) {
            result.add(toCourseKnowledgeNode(root, childrenByParent, extensionsByAnchorId, mountedCounts));
        }
        return List.copyOf(result);
    }

    private static CourseKnowledgeNode toCourseKnowledgeNode(
            CourseNode node,
            Map<Long, List<CourseNode>> childrenByParent,
            Map<Long, List<ExtensionKnowledgeNode>> extensionsByAnchorId,
            Map<NodeRef, Integer> mountedCounts
    ) {
        List<CourseNode> directChildren = childrenByParent.getOrDefault(node.courseNodeId(), List.of());
        List<CourseKnowledgeNode> childViews = new ArrayList<>(directChildren.size());
        for (CourseNode child : directChildren) {
            childViews.add(toCourseKnowledgeNode(child, childrenByParent, extensionsByAnchorId, mountedCounts));
        }
        int mountedCount = mountedCounts.getOrDefault(new NodeRef(NodeType.COURSE_NODE, node.courseNodeId()), 0);
        List<ExtensionKnowledgeNode> attachedExtensions =
                List.copyOf(extensionsByAnchorId.getOrDefault(node.courseNodeId(), List.of()));

        return new CourseKnowledgeNode(
                node.courseNodeId(),
                node.parentCourseNodeId(),
                node.nodeType(),
                node.title(),
                node.description(),
                node.sortOrder(),
                mountedCount,
                DEFAULT_MASTERY_LEVEL,
                attachedExtensions,
                List.copyOf(childViews)
        );
    }

    public record AdoptConceptCommand(
            PersonalExtensionMountType mountType,
            Long anchorCourseNodeId,
            String title,
            String description
    ) {
    }

    public record AdoptConceptResult(
            ConceptCandidate candidate,
            PersonalExtensionNode extensionNode,
            boolean reusedExistingNode,
            boolean sourceItemMounted
    ) {
    }

    public record PersonalKnowledgeTree(
            long enrollmentId,
            long courseInstanceId,
            String courseTitle,
            List<CourseKnowledgeNode> courseNodes,
            List<ExtensionKnowledgeNode> independentExtensionNodes
    ) {
    }

    public record CourseKnowledgeNode(
            long courseNodeId,
            Long parentCourseNodeId,
            CourseNodeType nodeType,
            String title,
            String description,
            int sortOrder,
            int mountedItemCount,
            String masteryLevel,
            List<ExtensionKnowledgeNode> extensionNodes,
            List<CourseKnowledgeNode> children
    ) {
    }

    public record ExtensionKnowledgeNode(
            long extNodeId,
            String title,
            String description,
            PersonalExtensionMountType mountType,
            Long anchorCourseNodeId,
            int mountedItemCount,
            String masteryLevel,
            Instant createdAt,
            Instant updatedAt
    ) {
    }
}
