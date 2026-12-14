package com.example.agentloop.agent;

import com.example.agentloop.memory.MemoryProperties;
import com.example.agentloop.memory.MemoryService;
import com.example.agentloop.memory.MemoryService.CompletedTurn;
import com.example.agentloop.model.ChatMessage;
import com.example.agentloop.repository.MessageRepository;
import com.example.agentloop.repository.MessageRepository.Turn;
import com.example.agentloop.repository.TraceRepository;
import com.example.agentloop.repository.TraceRepository.Step;
import com.example.agentloop.session.Session;
import com.example.agentloop.tool.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.example.agentloop.model.ChatMessage.contentCodePoints;

@Component
public final class ContextBuilder {
    private final MessageRepository messages;
    private final TraceRepository traces;
    private final ToolRegistry tools;
    private final ObjectMapper mapper;
    private final MemoryService memory;
    private final MemoryProperties properties;

    public ContextBuilder(MessageRepository messages, TraceRepository traces, ToolRegistry tools,
                          ObjectMapper mapper, MemoryService memory, MemoryProperties properties) {
        this.messages = messages;
        this.traces = traces;
        this.tools = tools;
        this.mapper = mapper;
        this.memory = memory;
        this.properties = properties;
    }

    public Request start(ExecutionContext context, Session session, String input) {
        List<Turn> turns = messages.uncoveredTurns(session);
        Map<String, List<Step>> steps = traces.toolStepsByRun(session, turns.stream().map(Turn::runId).toList());
        List<CompletedTurn> history = new ArrayList<>();
        for (Turn turn : turns) {
            List<ChatMessage> contents = new ArrayList<>();
            contents.add(new ChatMessage("user", turn.input()));
            for (Step step : steps.getOrDefault(turn.runId(), List.of())) {
                contents.addAll(toolEvents(turn.runId(), step));
            }
            contents.add(new ChatMessage("assistant", turn.answer()));
            history.add(new CompletedTurn(turn.answerMessageId(), contents));
        }
        return new Request(context, session, history, new ChatMessage("user", input));
    }

    /** 每次 run 独占历史快照和一次摘要机会。 */
    public final class Request {
        private final ExecutionContext context;
        private final List<CompletedTurn> history;
        private final ChatMessage input;
        private Session session;
        private boolean summaryAttempted;

        private Request(ExecutionContext context, Session session, List<CompletedTurn> history, ChatMessage input) {
            this.context = context;
            this.session = session;
            this.history = history;
            this.input = input;
        }

        public Optional<List<ChatMessage>> build(List<ChatMessage> events) {
            List<ChatMessage> decision = assemble(events);
            if (contentCodePoints(decision) <= properties.contextBudgetCodePoints()) {
                return Optional.of(decision);
            }
            if (summaryAttempted || history.size() <= properties.retainedTurns()) {
                return Optional.empty();
            }
            summaryAttempted = true;
            session = memory.compress(context, session, history);
            List<ChatMessage> rebuilt = assemble(events);
            return contentCodePoints(rebuilt) <= properties.contextBudgetCodePoints()
                    ? Optional.of(rebuilt) : Optional.empty();
        }

        private List<ChatMessage> assemble(List<ChatMessage> events) {
            List<ChatMessage> decision = new ArrayList<>();
            decision.add(new ChatMessage("system", SystemPrompt.TEXT));
            decision.add(new ChatMessage("system", "可用工具：" + tools.modelDefinitionsJson()));
            if (!session.summary().isBlank()) {
                decision.add(new ChatMessage("system", "会话摘要：" + session.summary()));
            }
            for (CompletedTurn turn : history) {
                if (turn.answerMessageId() > session.summaryThroughMessageId()) {
                    decision.addAll(turn.messages());
                }
            }
            decision.add(input);
            decision.addAll(events);
            return decision;
        }
    }

    public List<ChatMessage> toolEvents(String runId, Step step) {
        ObjectNode request = mapper.createObjectNode().put("type", "tool_call").put("tool_name", step.toolName());
        request.set("arguments", step.arguments());
        request.put("reasoning_summary", step.reasoningSummary());
        ObjectNode response = mapper.createObjectNode().put("type", "tool_result").put("tool_name", step.toolName());
        response.set("result", mapper.valueToTree(step.execution().result()));
        ObjectNode source = mapper.createObjectNode().put("run_id", runId).put("step_number", step.number());
        return List.of(new ChatMessage("assistant", request.toString(), source),
                new ChatMessage("tool", response.toString(), source.deepCopy()));
    }
}
