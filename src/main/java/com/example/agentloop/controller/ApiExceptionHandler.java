package com.example.agentloop.controller;

import com.example.agentloop.session.SessionAccessException;
import com.example.agentloop.session.SessionNotFoundException;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class ApiExceptionHandler {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ErrorResponse(@JsonProperty("error_code") String errorCode, @JsonProperty("message") String message,
                                @JsonProperty("run_id") String runId) {
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<ErrorResponse> invalidInput() {
        return response(HttpStatus.BAD_REQUEST, "invalid_input", "请求体只接受非空字符串字段 message", null);
    }

    @ExceptionHandler(SessionAccessException.class)
    public ResponseEntity<ErrorResponse> forbidden(SessionAccessException exception) {
        return response(HttpStatus.FORBIDDEN, "session_forbidden", exception.getMessage(), null);
    }

    @ExceptionHandler(SessionNotFoundException.class)
    public ResponseEntity<ErrorResponse> notFound(SessionNotFoundException exception) {
        return response(HttpStatus.NOT_FOUND, "session_not_found", exception.getMessage(), null);
    }

    @ExceptionHandler(AgentRequestFailedException.class)
    public ResponseEntity<ErrorResponse> agentFailure(AgentRequestFailedException exception) {
        String code = exception.errorCode();
        String runId = exception.runId();
        return switch (code) {
            case "tool_limit_exceeded" -> response(HttpStatus.TOO_MANY_REQUESTS, code, "本轮工具调用次数已达上限", runId);
            case "step_limit_exceeded" -> response(HttpStatus.TOO_MANY_REQUESTS, code, "本轮模型决策次数已达上限", runId);
            case "output_parse_failed" -> response(HttpStatus.BAD_GATEWAY, code, "模型修正后仍未返回有效格式", runId);
            case "model_transport_failed" -> response(HttpStatus.BAD_GATEWAY, code, "模型服务请求失败", runId);
            case "context_too_long" -> response(HttpStatus.UNPROCESSABLE_ENTITY, code, "本轮上下文超出预算", runId);
            default -> response(HttpStatus.INTERNAL_SERVER_ERROR, code, "本轮请求失败", runId);
        };
    }

    private static ResponseEntity<ErrorResponse> response(
            HttpStatus status, String code, String message, String runId) {
        return ResponseEntity.status(status).body(new ErrorResponse(code, message, runId));
    }
}
