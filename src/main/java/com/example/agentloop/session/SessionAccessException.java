package com.example.agentloop.session;

public final class SessionAccessException extends RuntimeException {
    public SessionAccessException() {
        super("无权访问该会话");
    }
}
