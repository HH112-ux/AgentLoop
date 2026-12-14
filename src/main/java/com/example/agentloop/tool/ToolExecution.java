package com.example.agentloop.tool;

/** ToolExecutor 的执行结果及是否进入业务工具函数。 */
public record ToolExecution(ToolResult result, boolean functionEntered, long durationMillis) {
}
