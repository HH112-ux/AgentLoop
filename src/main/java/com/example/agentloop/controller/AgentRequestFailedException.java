package com.example.agentloop.controller;

public final class AgentRequestFailedException extends RuntimeException {
    private final String errorCode;
    private final String runId;

    public AgentRequestFailedException(String errorCode, String runId) {
        super(errorCode);
        this.errorCode = errorCode;
        this.runId = runId;
    }

    public String errorCode() {
        return errorCode;
    }

    public String runId() {
        return runId;
    }
}
