package com.zxh.interfaces.course;

import com.zxh.application.course.PersonalKnowledgeService;
import com.zxh.domain.auth.AuthenticatedUser;
import com.zxh.domain.course.CourseNodeType;
import com.zxh.domain.course.PersonalExtensionMountType;
import com.zxh.domain.course.PersonalExtensionNode;
import com.zxh.domain.material.ConceptCandidate;
import com.zxh.domain.material.ConceptCandidateStatus;
import com.zxh.interfaces.common.ApiResponse;
import com.zxh.interfaces.common.AuthContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

@RestController
@RequestMapping("/api/v1")
public class KnowledgeTreeController {

    private final PersonalKnowledgeService personalKnowledgeService;

    public KnowledgeTreeController(PersonalKnowledgeService personalKnowledgeService) {
        this.personalKnowledgeService = personalKnowledgeService;
    }

    @PostMapping("/enrollments/{enrollmentId}/concept-candidates/{candidateId}/adopt")
    public ApiResponse<AdoptConceptResponse> adoptConceptCandidate(
            @PathVariable("enrollmentId") long enrollmentId,
            @PathVariable("candidateId") long candidateId,
            @RequestBody AdoptConceptRequest request
    ) {
        AuthenticatedUser currentUser = AuthContextHolder.requireCurrentUser();
        PersonalKnowledgeService.AdoptConceptCommand command = request == null
                ? null
                : new PersonalKnowledgeService.AdoptConceptCommand(
                        request.mountType(),
                        request.anchorCourseNodeId(),
                        request.title(),
                        request.description()
                );
        PersonalKnowledgeService.AdoptConceptResult result = personalKnowledgeService.adoptConceptCandidate(
                currentUser,
                enrollmentId,
                candidateId,
                command
        );
        return ApiResponse.ok(new AdoptConceptResponse(
                result.candidate().candidateId(),
                result.candidate().enrollmentId(),
                result.candidate().status(),
                result.candidate().resolvedExtNodeId(),
                result.reusedExistingNode(),
                result.sourceItemMounted(),
                toExtensionNodeResponse(result.extensionNode())
        ));
    }

    @PostMapping("/enrollments/{enrollmentId}/concept-candidates/{candidateId}/ignore")
    public ApiResponse<ConceptCandidateStatusResponse> ignoreConceptCandidate(
            @PathVariable("enrollmentId") long enrollmentId,
            @PathVariable("candidateId") long candidateId
    ) {
        AuthenticatedUser currentUser = AuthContextHolder.requireCurrentUser();
        ConceptCandidate ignored = personalKnowledgeService.ignoreConceptCandidate(
                currentUser,
                enrollmentId,
                candidateId
        );
        return ApiResponse.ok(new ConceptCandidateStatusResponse(
                ignored.candidateId(),
                ignored.enrollmentId(),
                ignored.status(),
                ignored.suggestedTitle()
        ));
    }

    @DeleteMapping("/enrollments/{enrollmentId}/extension-nodes/{extNodeId}")
    public ApiResponse<ExtensionNodeResponse> archiveExtensionNode(
            @PathVariable("enrollmentId") long enrollmentId,
            @PathVariable("extNodeId") long extNodeId
    ) {
        AuthenticatedUser currentUser = AuthContextHolder.requireCurrentUser();
        PersonalExtensionNode archived = personalKnowledgeService.archiveExtensionNode(
                currentUser,
                enrollmentId,
                extNodeId
        );
        return ApiResponse.ok(toExtensionNodeResponse(archived));
    }

    @GetMapping("/enrollments/{enrollmentId}/knowledge-tree")
    public ApiResponse<PersonalKnowledgeTreeResponse> getPersonalKnowledgeTree(
            @PathVariable("enrollmentId") long enrollmentId
    ) {
        AuthenticatedUser currentUser = AuthContextHolder.requireCurrentUser();
        PersonalKnowledgeService.PersonalKnowledgeTree tree =
                personalKnowledgeService.getPersonalKnowledgeTree(currentUser, enrollmentId);
        return ApiResponse.ok(new PersonalKnowledgeTreeResponse(
                tree.enrollmentId(),
                tree.courseInstanceId(),
                tree.courseTitle(),
                tree.courseNodes().stream().map(KnowledgeTreeController::toCourseNodeResponse).toList(),
                tree.independentExtensionNodes().stream().map(KnowledgeTreeController::toExtTreeNodeResponse).toList()
        ));
    }

    private static ExtensionNodeResponse toExtensionNodeResponse(PersonalExtensionNode node) {
        return new ExtensionNodeResponse(
                node.extNodeId(),
                node.enrollmentId(),
                node.title(),
                node.description(),
                node.mountType(),
                node.anchorCourseNodeId(),
                node.archived(),
                node.archivedAt(),
                node.createdAt(),
                node.updatedAt()
        );
    }

    private static CourseKnowledgeNodeResponse toCourseNodeResponse(
            PersonalKnowledgeService.CourseKnowledgeNode node
    ) {
        return new CourseKnowledgeNodeResponse(
                node.courseNodeId(),
                node.parentCourseNodeId(),
                node.nodeType(),
                node.title(),
                node.description(),
                node.sortOrder(),
                node.mountedItemCount(),
                node.masteryLevel(),
                node.extensionNodes().stream().map(KnowledgeTreeController::toExtTreeNodeResponse).toList(),
                node.children().stream().map(KnowledgeTreeController::toCourseNodeResponse).toList()
        );
    }

    private static ExtensionKnowledgeNodeResponse toExtTreeNodeResponse(
            PersonalKnowledgeService.ExtensionKnowledgeNode node
    ) {
        return new ExtensionKnowledgeNodeResponse(
                node.extNodeId(),
                node.title(),
                node.description(),
                node.mountType(),
                node.anchorCourseNodeId(),
                node.mountedItemCount(),
                node.masteryLevel(),
                node.createdAt(),
                node.updatedAt()
        );
    }

    public record AdoptConceptRequest(
            PersonalExtensionMountType mountType,
            Long anchorCourseNodeId,
            String title,
            String description
    ) {
    }

    public record AdoptConceptResponse(
            long candidateId,
            long enrollmentId,
            ConceptCandidateStatus status,
            Long resolvedExtNodeId,
            boolean reusedExistingNode,
            boolean sourceItemMounted,
            ExtensionNodeResponse extensionNode
    ) {
    }

    public record ConceptCandidateStatusResponse(
            long candidateId,
            long enrollmentId,
            ConceptCandidateStatus status,
            String suggestedTitle
    ) {
    }

    public record ExtensionNodeResponse(
            long extNodeId,
            long enrollmentId,
            String title,
            String description,
            PersonalExtensionMountType mountType,
            Long anchorCourseNodeId,
            boolean archived,
            Instant archivedAt,
            Instant createdAt,
            Instant updatedAt
    ) {
    }

    public record PersonalKnowledgeTreeResponse(
            long enrollmentId,
            long courseInstanceId,
            String courseTitle,
            List<CourseKnowledgeNodeResponse> courseNodes,
            List<ExtensionKnowledgeNodeResponse> independentExtensionNodes
    ) {
    }

    public record CourseKnowledgeNodeResponse(
            long courseNodeId,
            Long parentCourseNodeId,
            CourseNodeType nodeType,
            String title,
            String description,
            int sortOrder,
            int mountedItemCount,
            String masteryLevel,
            List<ExtensionKnowledgeNodeResponse> extensionNodes,
            List<CourseKnowledgeNodeResponse> children
    ) {
    }

    public record ExtensionKnowledgeNodeResponse(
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
