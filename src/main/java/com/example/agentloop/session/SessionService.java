package com.example.agentloop.session;

import com.example.agentloop.agent.ExecutionContext;
import com.example.agentloop.repository.MessageRepository;
import com.example.agentloop.repository.SessionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.Assert;

import java.util.List;
import java.util.UUID;

@Service
public class SessionService {
    private final SessionRepository sessions;
    private final MessageRepository messages;
    private final TransactionTemplate transactions;

    public SessionService(SessionRepository sessions, MessageRepository messages, TransactionTemplate transactions) {
        this.sessions = sessions;
        this.messages = messages;
        this.transactions = transactions;
    }

    public String createSession(String userId) {
        Assert.hasText(userId, "userId 不能为空");
        String sessionId = UUID.randomUUID().toString();
        sessions.insert(userId, sessionId);
        return sessionId;
    }

    public Session requireOwned(String userId, String sessionId) {
        return sessions.find(userId, sessionId).orElseThrow(() -> {
            if (sessions.exists(sessionId)) {
                return new SessionAccessException();
            }
            return new SessionNotFoundException();
        });
    }

    public List<StoredMessage> history(String userId, String sessionId) {
        requireOwned(userId, sessionId);
        return messages.history(userId, sessionId);
    }

    public void saveTurn(String userId, String sessionId, String runId, String input, String answer) {
        requireOwned(userId, sessionId);
        saveTurn(new ExecutionContext(userId, sessionId, runId), input, answer);
    }

    /** Runtime 保存本轮时复用归属校验后的上下文。 */
    public void saveTurn(ExecutionContext context, String input, String answer) {
        Assert.hasText(context.runId(), "runId 不能为空");
        transactions.executeWithoutResult(status -> {
            messages.insert(context.userId(), context.sessionId(), context.runId(), "user", input);
            messages.insert(context.userId(), context.sessionId(), context.runId(), "assistant", answer);
        });
    }

    public void updateSummary(String userId, String sessionId, String summary, long throughMessageId) {
        if (!advanceSummary(requireOwned(userId, sessionId), summary, throughMessageId)) {
            throw new IllegalArgumentException("摘要覆盖位置必须推进到当前会话中更晚的答复");
        }
    }

    /** 生成摘要期间可能有另一个请求推进了同一窗口的覆盖位置。 */
    public boolean advanceSummary(Session previous, String summary, long throughMessageId) {
        return sessions.advanceSummary(previous, summary, throughMessageId) == 1;
    }
}
