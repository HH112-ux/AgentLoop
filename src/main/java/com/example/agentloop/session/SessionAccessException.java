package com.example.agentloop.session;

public final class SessionAccessException extends RuntimeException {
    public SessionAccessException() {
        super("会话不存在或无权访问");
    }
}
