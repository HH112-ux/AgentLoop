package com.example.agentloop.agent;

import com.example.agentloop.llm.LlmClient;
import com.example.agentloop.model.AgentOutput;
import com.example.agentloop.model.ChatMessage;
import com.example.agentloop.model.FinalAnswer;
import com.example.agentloop.model.ToolCall;
import com.example.agentloop.repository.TraceRepository;
import com.example.agentloop.repository.TraceRepository.Step;
import com.example.agentloop.session.Session;
import com.example.agentloop.session.SessionService;
import com.example.agentloop.tool.ToolExecutor;
import com.example.agentloop.tool.ToolResult;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

@Service
@Lazy // 只使用会话存储时，应用可以在未配置 LlmClient 的情况下启动。
public class AgentRuntime {
    private static final String OUTPUT_PARSE_FAILED = "output_parse_failed";
    private static final String TOOLS_UNAVAILABLE = "tools_unavailable";

    private final LlmClient client;
    private final OutputParser parser;
    private final ContextBuilder contextBuilder;
    private final SessionService sessions;
    private final TraceRepository traces;
    private final TransactionTemplate transactions;
    private final ToolExecutor tools;

    public AgentRuntime(LlmClient client, OutputParser parser, ContextBuilder contextBuilder,
                        SessionService sessions, TraceRepository traces, TransactionTemplate transactions,
                        ToolExecutor tools) {
        this.client = client;
        this.parser = parser;
        this.contextBuilder = contextBuilder;
        this.sessions = sessions;
        this.traces = traces;
        this.transactions = transactions;
        this.tools = tools;
    }

    /** 独立执行一次已解析的工具请求，归属取自服务端校验过的会话。 */
    public ToolResult executeTool(String userId, String sessionId, ToolCall call) {
        Session session = sessions.requireOwned(userId, sessionId);
        return tools.execute(call.toolName(), call.arguments(), newContext(session));
    }

    private static ExecutionContext newContext(Session session) {
        return new ExecutionContext(session.userId(), session.sessionId(), UUID.randomUUID().toString());
    }

    public RunResult run(String userId, String sessionId, String input) {
        Session session = sessions.requireOwned(userId, sessionId);
        ExecutionContext context = newContext(session);
        List<ChatMessage> messages = contextBuilder.build(session, input);

        for (int step = 1; ; step++) {
            String raw = client.chat(messages);
            AgentOutput output;
            try {
                output = parser.parse(raw);
            } catch (OutputParseException error) {
                if (step == 1) {
                    traces.insert(context, new Step(step, "error", error.path(), null));
                    messages.add(new ChatMessage("system", "请修正 " + error.path()
                            + " 处的格式，按系统提示补全必填字段，只返回一个 JSON 对象。"));
                    continue;
                }
                traces.insert(context, new Step(step, "error", error.path(), OUTPUT_PARSE_FAILED));
                return new RunResult(context.runId(), null, OUTPUT_PARSE_FAILED);
            }

            return switch (output) {
                case FinalAnswer reply -> {
                    Step finalStep = new Step(step, "ok", null, "final");
                    transactions.executeWithoutResult(status -> {
                        sessions.saveTurn(context.userId(), context.sessionId(), context.runId(), input, reply.answer());
                        traces.insert(context, finalStep);
                    });
                    yield new RunResult(context.runId(), reply.answer(), null);
                }
                case ToolCall call -> {
                    traces.insert(context, new Step(step, "ok", null, TOOLS_UNAVAILABLE));
                    yield new RunResult(context.runId(), null, TOOLS_UNAVAILABLE);
                }
            };
        }
    }
}
