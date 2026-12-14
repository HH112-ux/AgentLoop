package com.example.agentloop.controller;

import com.example.agentloop.agent.AgentRuntime;
import com.example.agentloop.agent.RunResult;
import com.example.agentloop.session.SessionService;
import com.example.agentloop.session.StoredMessage;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/sessions")
public class SessionController {
    private final CurrentUserProvider currentUser;
    private final SessionService sessions;
    private final AgentRuntime runtime;

    public SessionController(CurrentUserProvider currentUser, SessionService sessions, AgentRuntime runtime) {
        this.currentUser = currentUser;
        this.sessions = sessions;
        this.runtime = runtime;
    }

    public record CreateSessionResponse(@JsonProperty("session_id") String sessionId) {
    }

    public record SendMessageRequest(@JsonProperty("message") @NotBlank String message) {
        // 在 Jackson 将标量转换为字符串之前，限定请求只能有一个字符串字段。
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        static SendMessageRequest fromJson(JsonNode body) {
            JsonNode message = body.path("message");
            if (body.size() != 1 || !message.isTextual()) {
                throw new IllegalArgumentException("请求只能包含字符串字段 message");
            }
            return new SendMessageRequest(message.textValue());
        }
    }

    public record SendMessageResponse(@JsonProperty("answer") String answer, @JsonProperty("run_id") String runId) {
    }

    public record MessageResponse(@JsonProperty("role") String role, @JsonProperty("content") String content,
                                  @JsonProperty("run_id") String runId) {
        private static MessageResponse from(StoredMessage message) {
            return new MessageResponse(message.message().role(), message.message().content(), message.runId());
        }
    }

    public record MessagesResponse(@JsonProperty("session_id") String sessionId,
                                   @JsonProperty("messages") List<MessageResponse> messages) {
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public CreateSessionResponse createSession() {
        return new CreateSessionResponse(sessions.createSession(currentUser.userId()));
    }

    @PostMapping("/{sessionId}/messages")
    public SendMessageResponse sendMessage(@PathVariable String sessionId,
                                          @Valid @RequestBody SendMessageRequest request) {
        RunResult result = runtime.run(currentUser.userId(), sessionId, request.message());
        if (result.errorCode() != null) {
            throw new AgentRequestFailedException(result.errorCode(), result.runId());
        }
        return new SendMessageResponse(result.answer(), result.runId());
    }

    @GetMapping("/{sessionId}/messages")
    public MessagesResponse messages(@PathVariable String sessionId) {
        List<MessageResponse> history = sessions.history(currentUser.userId(), sessionId).stream()
                .map(MessageResponse::from)
                .toList();
        return new MessagesResponse(sessionId, history);
    }
}
