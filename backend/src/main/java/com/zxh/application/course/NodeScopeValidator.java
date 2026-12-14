package com.zxh.application.course;

import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.common.NodeRef;
import com.zxh.domain.course.CourseNode;
import com.zxh.domain.course.PersonalExtensionNode;
import com.zxh.domain.course.StudentEnrollment;
import com.zxh.domain.port.CourseRepositoryPort;
import com.zxh.domain.port.EnrollmentRepositoryPort;
import com.zxh.domain.port.PersonalExtensionNodeRepositoryPort;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Validates knowledge-node references (both COURSE_NODE and PERSONAL_EXT_NODE) against an enrollment's scope.
 */
@Component
public class NodeScopeValidator {

    private final CourseRepositoryPort courseRepositoryPort;
    private final EnrollmentRepositoryPort enrollmentRepositoryPort;
    private final PersonalExtensionNodeRepositoryPort personalExtensionNodeRepositoryPort;

    public NodeScopeValidator(
            CourseRepositoryPort courseRepositoryPort,
            EnrollmentRepositoryPort enrollmentRepositoryPort,
            PersonalExtensionNodeRepositoryPort personalExtensionNodeRepositoryPort
    ) {
        this.courseRepositoryPort = courseRepositoryPort;
        this.enrollmentRepositoryPort = enrollmentRepositoryPort;
        this.personalExtensionNodeRepositoryPort = personalExtensionNodeRepositoryPort;
    }

    public void validateNodeRef(long enrollmentId, NodeRef nodeRef) {
        if (enrollmentId <= 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "选课记录 ID 无效", "enrollmentId=" + enrollmentId);
        }
        StudentEnrollment enrollment = enrollmentRepositoryPort.findById(enrollmentId)
                .orElseThrow(() -> new BizException(
                        ErrorCode.NOT_FOUND,
                        "选课记录不存在",
                        "Enrollment not found during NodeScopeValidator check: enrollmentId=" + enrollmentId
                ));
        validateNodeRef(enrollment, nodeRef);
    }

    public void validateNodeRef(StudentEnrollment enrollment, NodeRef nodeRef) {
        Objects.requireNonNull(enrollment, "enrollment must not be null");
        if (nodeRef == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "目标知识节点不能为空", "nodeRef is null");
        }
        switch (nodeRef.type()) {
            case COURSE_NODE -> {
                List<CourseNode> activeNodes = loadActiveCourseNodes(enrollment.courseInstanceId());
                boolean matched = activeNodes.stream()
                        .anyMatch(node -> node.courseNodeId() == nodeRef.id());
                if (!matched) {
                    throw new BizException(
                            ErrorCode.BAD_REQUEST,
                            "目标课程知识节点不存在、已归档或不属于当前课程",
                            "Out-of-scope or inactive COURSE_NODE: nodeId=" + nodeRef.id()
                                    + ", courseInstanceId=" + enrollment.courseInstanceId()
                                    + ", enrollmentId=" + enrollment.enrollmentId()
                    );
                }
            }
            case PERSONAL_EXT_NODE -> {
                PersonalExtensionNode extNode = personalExtensionNodeRepositoryPort.findById(nodeRef.id())
                        .orElse(null);
                if (extNode == null
                        || extNode.archived()
                        || extNode.enrollmentId() != enrollment.enrollmentId()) {
                    throw new BizException(
                            ErrorCode.BAD_REQUEST,
                            "目标个人拓展节点不存在、已归档或不属于当前选课",
                            "Out-of-scope or inactive PERSONAL_EXT_NODE: extNodeId=" + nodeRef.id()
                                    + ", enrollmentId=" + enrollment.enrollmentId()
                    );
                }
            }
        }
    }

    public List<CourseNode> loadActiveCourseNodes(long courseInstanceId) {
        if (courseInstanceId <= 0) {
            return List.of();
        }
        List<CourseNode> rawNodes = courseRepositoryPort.findActiveNodesByCourseInstanceId(courseInstanceId);
        if (rawNodes == null || rawNodes.isEmpty()) {
            return List.of();
        }
        List<CourseNode> active = new ArrayList<>(rawNodes.size());
        for (CourseNode node : rawNodes) {
            if (node != null && !node.archived() && node.courseInstanceId() == courseInstanceId) {
                active.add(node);
            }
        }
        return List.copyOf(active);
    }

    public List<Long> filterValidCourseNodeIds(long courseInstanceId, Collection<Long> candidateNodeIds) {
        if (candidateNodeIds == null || candidateNodeIds.isEmpty()) {
            return List.of();
        }
        List<CourseNode> activeNodes = loadActiveCourseNodes(courseInstanceId);
        return filterValidCourseNodeIds(activeNodes, candidateNodeIds);
    }

    public List<Long> filterValidCourseNodeIds(
            List<CourseNode> activeCourseNodes,
            Collection<Long> candidateNodeIds
    ) {
        if (activeCourseNodes == null || activeCourseNodes.isEmpty()
                || candidateNodeIds == null || candidateNodeIds.isEmpty()) {
            return List.of();
        }
        Set<Long> allowedIds = new HashSet<>(activeCourseNodes.size());
        for (CourseNode node : activeCourseNodes) {
            if (node != null && !node.archived() && node.courseNodeId() > 0) {
                allowedIds.add(node.courseNodeId());
            }
        }
        if (allowedIds.isEmpty()) {
            return List.of();
        }
        Set<Long> filtered = new LinkedHashSet<>();
        for (Long candidateId : candidateNodeIds) {
            if (candidateId != null && allowedIds.contains(candidateId)) {
                filtered.add(candidateId);
            }
        }
        return List.copyOf(filtered);
    }
}
