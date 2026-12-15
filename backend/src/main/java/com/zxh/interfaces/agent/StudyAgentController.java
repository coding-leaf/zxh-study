package com.zxh.interfaces.agent;

import com.zxh.application.agent.StudyOrchestratorGraph;
import com.zxh.application.agent.StudyWorkspaceTools;
import com.zxh.domain.auth.AuthenticatedUser;
import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.interfaces.common.ApiResponse;
import com.zxh.interfaces.common.AuthContextHolder;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1")
public class StudyAgentController {

    private final StudyOrchestratorGraph studyOrchestratorGraph;

    public StudyAgentController(StudyOrchestratorGraph studyOrchestratorGraph) {
        this.studyOrchestratorGraph = studyOrchestratorGraph;
    }

    @PostMapping("/enrollments/{enrollmentId}/agent/chat")
    public ApiResponse<AgentChatResponse> chat(
            @PathVariable("enrollmentId") long enrollmentId,
            @RequestBody(required = false) AgentChatRequest request
    ) {
        AuthenticatedUser currentUser = AuthContextHolder.requireCurrentUser();
        if (request == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "请求体不能为空", "AgentChatRequest body is null");
        }
        StudyOrchestratorGraph.AgentChatResult result = studyOrchestratorGraph.chat(
                currentUser,
                enrollmentId,
                request.message(),
                request.sessionId()
        );
        return ApiResponse.ok(new AgentChatResponse(
                result.sessionId(),
                result.enrollmentId(),
                result.replyMarkdown(),
                result.executedActions(),
                result.citations(),
                result.toolRoundsUsed()
        ));
    }

    public record AgentChatRequest(String message, String sessionId) {
    }

    public record AgentChatResponse(
            String sessionId,
            long enrollmentId,
            String replyMarkdown,
            List<StudyWorkspaceTools.ExecutedAction> executedActions,
            List<StudyWorkspaceTools.Citation> citations,
            int toolRoundsUsed
    ) {
    }
}
