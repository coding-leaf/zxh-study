package com.zxh.interfaces.course;

import com.zxh.application.course.CourseEnrollmentService;
import com.zxh.domain.auth.AuthenticatedUser;
import com.zxh.domain.course.CourseNodeType;
import com.zxh.domain.course.CourseStatus;
import com.zxh.domain.course.EnrollStatus;
import com.zxh.domain.course.SpaceType;
import com.zxh.domain.course.StudentEnrollment;
import com.zxh.interfaces.common.ApiResponse;
import com.zxh.interfaces.common.AuthContextHolder;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

@RestController
@RequestMapping("/api/v1")
public class CourseController {

    private final CourseEnrollmentService courseEnrollmentService;

    public CourseController(CourseEnrollmentService courseEnrollmentService) {
        this.courseEnrollmentService = courseEnrollmentService;
    }

    @GetMapping("/courses/public")
    public ApiResponse<List<PublicCourseResponse>> listPublicCourses() {
        AuthContextHolder.requireCurrentUser();
        List<PublicCourseResponse> courses = courseEnrollmentService.listPublicCourses().stream()
                .map(CourseController::toPublicCourseResponse)
                .toList();
        return ApiResponse.ok(courses);
    }

    @PostMapping("/enrollments")
    public ApiResponse<EnrollmentResponse> enroll(@Valid @RequestBody EnrollRequest request) {
        AuthenticatedUser currentUser = AuthContextHolder.requireCurrentUser();
        StudentEnrollment enrollment = courseEnrollmentService.enroll(currentUser, request.courseInstanceId());
        return ApiResponse.ok(new EnrollmentResponse(
                enrollment.enrollmentId(),
                enrollment.studentId(),
                enrollment.courseInstanceId(),
                enrollment.enrollStatus(),
                enrollment.enrolledAt()
        ));
    }

    private static PublicCourseResponse toPublicCourseResponse(CourseEnrollmentService.PublicCourseTree tree) {
        return new PublicCourseResponse(
                tree.course().courseInstanceId(),
                tree.course().spaceType(),
                tree.course().title(),
                tree.course().status(),
                tree.nodes().stream().map(CourseController::toNodeResponse).toList()
        );
    }

    private static CourseNodeResponse toNodeResponse(CourseEnrollmentService.CourseNodeTree node) {
        return new CourseNodeResponse(
                node.courseNodeId(),
                node.parentCourseNodeId(),
                node.nodeType(),
                node.title(),
                node.description(),
                node.sortOrder(),
                node.children().stream().map(CourseController::toNodeResponse).toList()
        );
    }

    public record EnrollRequest(
            @NotNull @Positive Long courseInstanceId
    ) {
    }

    public record EnrollmentResponse(
            long enrollmentId,
            long studentId,
            long courseInstanceId,
            EnrollStatus enrollStatus,
            Instant enrolledAt
    ) {
    }

    public record PublicCourseResponse(
            long courseInstanceId,
            SpaceType spaceType,
            String title,
            CourseStatus status,
            List<CourseNodeResponse> nodes
    ) {
    }

    public record CourseNodeResponse(
            long courseNodeId,
            Long parentCourseNodeId,
            CourseNodeType nodeType,
            String title,
            String description,
            int sortOrder,
            List<CourseNodeResponse> children
    ) {
    }
}
