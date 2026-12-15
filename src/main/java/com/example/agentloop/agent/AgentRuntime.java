package com.example.agentloop.agent;

import com.example.agentloop.llm.LlmClient;
import com.example.agentloop.llm.ModelTransportException;
import com.example.agentloop.model.AgentOutput;
import com.example.agentloop.model.ChatMessage;
import com.example.agentloop.model.FinalAnswer;
import com.example.agentloop.model.ToolCall;
import com.example.agentloop.repository.TraceRepository;
import com.example.agentloop.repository.TraceRepository.Step;
import com.example.agentloop.session.Session;
import com.example.agentloop.session.SessionService;
import com.example.agentloop.tool.ToolExecution;
import com.example.agentloop.tool.ToolExecutor;
import com.example.agentloop.tool.ToolResult;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class AgentRuntime {
    private static final String OUTPUT_PARSE_FAILED = "output_parse_failed";
    private static final String TOOL_LIMIT_EXCEEDED = "tool_limit_exceeded";
    private static final String STEP_LIMIT_EXCEEDED = "step_limit_exceeded";
    private static final String MODEL_TRANSPORT_FAILED = "model_transport_failed";
    private static final String CONTEXT_TOO_LONG = "context_too_long";

    private final LlmClient client;
    private final OutputParser parser;
    private final ContextBuilder contextBuilder;
    private final SessionService sessions;
    private final TraceRepository traces;
    private final TransactionTemplate transactions;
    private final ToolExecutor tools;
    private final AgentRuntimeProperties properties;

    public AgentRuntime(LlmClient client, OutputParser parser, ContextBuilder contextBuilder,
                        SessionService sessions, TraceRepository traces, TransactionTemplate transactions,
                        ToolExecutor tools, AgentRuntimeProperties properties) {
        this.client = client;
        this.parser = parser;
        this.contextBuilder = contextBuilder;
        this.sessions = sessions;
        this.traces = traces;
        this.transactions = transactions;
        this.tools = tools;
        this.properties = properties;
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
        ContextBuilder.Request request = contextBuilder.start(context, session, input);
        List<ChatMessage> events = new ArrayList<>();
        Counters counts = new Counters();

        for (int step = 1; ; step++) {
            if (step > properties.maxSteps()) {
                traces.insert(context, new Step(step, "not_parsed", null, STEP_LIMIT_EXCEEDED));
                return counts.result(context, null, STEP_LIMIT_EXCEEDED);
            }
            var messages = request.build(events);
            if (messages.isEmpty()) {
                traces.insert(context, new Step(step, "not_parsed", null, CONTEXT_TOO_LONG));
                return counts.result(context, null, CONTEXT_TOO_LONG);
            }
            String raw;
            try {
                raw = client.chat(messages.get());
            } catch (ModelTransportException error) {
                traces.insert(context, new Step(step, "not_parsed", null, MODEL_TRANSPORT_FAILED));
                return counts.result(context, null, MODEL_TRANSPORT_FAILED);
            }

            AgentOutput output;
            try {
                output = parser.parse(raw);
            } catch (OutputParseException error) {
                if (counts.repairs == 0) {
                    counts.repairs++;
                    traces.insert(context, new Step(step, "error", error.path(), null));
                    events.add(new ChatMessage("system", "请修正 " + error.path()
                            + " 处的格式，按系统提示补全必填字段，只返回一个 JSON 对象。"));
                    continue;
                }
                traces.insert(context, new Step(step, "error", error.path(), OUTPUT_PARSE_FAILED));
                return counts.result(context, null, OUTPUT_PARSE_FAILED);
            }

            switch (output) {
                case FinalAnswer reply -> {
                    Step finalStep = Step.answer(step, reply.reasoningSummary());
                    transactions.executeWithoutResult(status -> {
                        sessions.saveTurn(context, input, reply.answer());
                        traces.insert(context, finalStep);
                    });
                    return counts.result(context, reply.answer(), null);
                }
                case ToolCall call -> {
                    counts.received++;
                    if (counts.accepted >= properties.maxToolCalls()) {
                        traces.insert(context, Step.tool(step, call, null, TOOL_LIMIT_EXCEEDED));
                        return counts.result(context, null, TOOL_LIMIT_EXCEEDED);
                    }

                    counts.accepted++;
                    ToolExecution execution = tools.executeDetailed(call.toolName(), call.arguments(), context);
                    if (execution.functionEntered()) {
                        counts.executed++;
                    }
                    Step toolStep = Step.tool(step, call, execution, null);
                    traces.insert(context, toolStep);
                    events.addAll(contextBuilder.toolEvents(context.runId(), toolStep));
                    continue;
                }
            }
        }
    }

    private static final class Counters {
        private int received;
        private int accepted;
        private int executed;
        private int repairs;

        private RunResult result(ExecutionContext context, String answer, String errorCode) {
            return new RunResult(context.runId(), answer, errorCode, received, accepted, executed, repairs);
        }
    }
}
