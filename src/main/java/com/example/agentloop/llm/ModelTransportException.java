package com.example.agentloop.llm;

public final class ModelTransportException extends RuntimeException {
    public ModelTransportException(String message, Throwable cause) {
        super(message, cause);
    }

    public ModelTransportException(String message) {
        super(message);
    }
}
