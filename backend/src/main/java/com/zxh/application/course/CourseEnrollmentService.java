package com.zxh.application.course;

import com.zxh.domain.auth.AuthenticatedUser;
import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.course.CourseInstance;
import com.zxh.domain.course.CourseNode;
import com.zxh.domain.course.CourseNodeType;
import com.zxh.domain.course.CourseStatus;
import com.zxh.domain.course.SpaceType;
import com.zxh.domain.course.StudentEnrollment;
import com.zxh.domain.port.CourseRepositoryPort;
import com.zxh.domain.port.EnrollmentRepositoryPort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Service
public class CourseEnrollmentService {

    private final CourseRepositoryPort courseRepositoryPort;
    private final EnrollmentRepositoryPort enrollmentRepositoryPort;
    private final TransactionTemplate transactionTemplate;

    public CourseEnrollmentService(
            CourseRepositoryPort courseRepositoryPort,
            EnrollmentRepositoryPort enrollmentRepositoryPort,
            TransactionTemplate transactionTemplate
    ) {
        this.courseRepositoryPort = courseRepositoryPort;
        this.enrollmentRepositoryPort = enrollmentRepositoryPort;
        this.transactionTemplate = transactionTemplate;
    }

    public List<PublicCourseTree> listPublicCourses() {
        List<CourseInstance> courses = courseRepositoryPort.findPublishedPublicCourses();
        List<PublicCourseTree> result = new ArrayList<>(courses.size());
        for (CourseInstance course : courses) {
            List<CourseNode> activeNodes = courseRepositoryPort.findActiveNodesByCourseInstanceId(course.courseInstanceId());
            result.add(new PublicCourseTree(course, buildNodeTree(activeNodes)));
        }
        return List.copyOf(result);
    }

    public StudentEnrollment enroll(AuthenticatedUser currentUser, long courseInstanceId) {
        Objects.requireNonNull(currentUser, "currentUser must not be null");
        if (courseInstanceId <= 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "课程 ID 无效", "courseInstanceId=" + courseInstanceId);
        }

        CourseInstance course = courseRepositoryPort.findById(courseInstanceId)
                .orElseThrow(() -> new BizException(
                        ErrorCode.NOT_FOUND,
                        "课程不存在",
                        "Course not found: courseInstanceId=" + courseInstanceId
                ));

        if (course.status() != CourseStatus.PUBLISHED) {
            throw new BizException(
                    ErrorCode.CONFLICT,
                    "当前课程未发布，暂不可选修",
                    "Course not published: courseInstanceId=" + courseInstanceId + ", status=" + course.status()
            );
        }

        if (course.spaceType() == SpaceType.INSTITUTION
                && !Objects.equals(currentUser.institutionId(), course.institutionId())) {
            throw new BizException(
                    ErrorCode.FORBIDDEN,
                    ErrorCode.FORBIDDEN.userMessage(),
                    "Cross-institution enrollment rejected: studentId=" + currentUser.userId()
                            + ", userInst=" + currentUser.institutionId()
                            + ", courseInst=" + course.institutionId()
            );
        }

        StudentEnrollment enrollment = transactionTemplate.execute(status ->
                enrollmentRepositoryPort.enrollIdempotent(currentUser.userId(), courseInstanceId)
        );
        if (enrollment == null) {
            throw new BizException(
                    ErrorCode.SYS_INTERNAL_ERROR,
                    ErrorCode.SYS_INTERNAL_ERROR.userMessage(),
                    "enrollIdempotent returned null for studentId=" + currentUser.userId()
                            + ", courseInstanceId=" + courseInstanceId
            );
        }
        return enrollment;
    }

    public StudentEnrollment requireOwnedEnrollment(AuthenticatedUser currentUser, long enrollmentId) {
        Objects.requireNonNull(currentUser, "currentUser must not be null");
        if (enrollmentId <= 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "选课记录 ID 无效", "enrollmentId=" + enrollmentId);
        }
        StudentEnrollment enrollment = enrollmentRepositoryPort.findById(enrollmentId)
                .orElseThrow(() -> new BizException(
                        ErrorCode.NOT_FOUND,
                        "选课记录不存在",
                        "Enrollment not found: enrollmentId=" + enrollmentId
                ));
        if (enrollment.studentId() != currentUser.userId()) {
            throw new BizException(
                    ErrorCode.FORBIDDEN,
                    ErrorCode.FORBIDDEN.userMessage(),
                    "IDOR blocked: studentId=" + currentUser.userId()
                            + " attempted to access enrollmentId=" + enrollmentId
                            + " owned by studentId=" + enrollment.studentId()
            );
        }
        return enrollment;
    }

    private static List<CourseNodeTree> buildNodeTree(List<CourseNode> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            return List.of();
        }
        Map<Long, List<CourseNode>> childrenByParent = new LinkedHashMap<>();
        List<CourseNode> roots = new ArrayList<>();
        for (CourseNode node : nodes) {
            if (node.parentCourseNodeId() == null) {
                roots.add(node);
            } else {
                childrenByParent
                        .computeIfAbsent(node.parentCourseNodeId(), ignored -> new ArrayList<>())
                        .add(node);
            }
        }
        List<CourseNodeTree> trees = new ArrayList<>(roots.size());
        for (CourseNode root : roots) {
            trees.add(toTreeNode(root, childrenByParent));
        }
        return List.copyOf(trees);
    }

    private static CourseNodeTree toTreeNode(CourseNode node, Map<Long, List<CourseNode>> childrenByParent) {
        List<CourseNode> directChildren = childrenByParent.getOrDefault(node.courseNodeId(), List.of());
        List<CourseNodeTree> childTrees = new ArrayList<>(directChildren.size());
        for (CourseNode child : directChildren) {
            childTrees.add(toTreeNode(child, childrenByParent));
        }
        return new CourseNodeTree(
                node.courseNodeId(),
                node.parentCourseNodeId(),
                node.nodeType(),
                node.title(),
                node.description(),
                node.sortOrder(),
                List.copyOf(childTrees)
        );
    }

    public record PublicCourseTree(
            CourseInstance course,
            List<CourseNodeTree> nodes
    ) {
    }

    public record CourseNodeTree(
            long courseNodeId,
            Long parentCourseNodeId,
            CourseNodeType nodeType,
            String title,
            String description,
            int sortOrder,
            List<CourseNodeTree> children
    ) {
    }
}
