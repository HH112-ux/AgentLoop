package com.example.agentloop.session;

public final class SessionNotFoundException extends RuntimeException {
    public SessionNotFoundException() {
        super("会话不存在");
    }
}
