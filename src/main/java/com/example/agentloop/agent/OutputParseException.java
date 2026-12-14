package com.example.agentloop.agent;

public final class OutputParseException extends IllegalArgumentException {
    private final String path;

    public OutputParseException(String path, String problem) {
        super(path + " " + problem);
        this.path = path;
    }

    public String path() {
        return path;
    }
}
