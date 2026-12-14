package com.example.agentloop.llm;

import com.example.agentloop.model.ChatMessage;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FakeLlmClientTest {
    @Test
    void replaysRawResponsesInOrderAndReportsTheMissingCall() {
        String malformed = "{bad json";
        String valid = """
                {"type":"final","answer":"算好了","reasoning_summary":"已计算"}
                """;
        FakeLlmClient fake = new FakeLlmClient(malformed, valid);
        List<ChatMessage> request = List.of(new ChatMessage("user", "计算 18 × 7"));

        assertEquals(malformed, fake.chat(request));
        assertEquals(valid, fake.chat(request));
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> fake.chat(request));
        assertTrue(error.getMessage().contains("脚本已耗尽"));
        assertTrue(error.getMessage().contains("第 3 次调用"));
        assertEquals(3, fake.snapshots().size());
    }

    @Test
    void capturesTheListAndNestedJsonAtEachCall() {
        FakeLlmClient fake = new FakeLlmClient("first", "second");
        ObjectNode metadata = JsonNodeFactory.instance.objectNode();
        ObjectNode result = metadata.putObject("result").put("value", 126);
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(new ChatMessage("tool", "calculator", metadata));

        fake.chat(messages);
        result.put("value", 130);
        messages.add(new ChatMessage("user", "保存结果"));
        fake.chat(messages);
        result.removeAll();
        messages.clear();

        List<List<ChatMessage>> snapshots = fake.snapshots();
        assertEquals(1, snapshots.get(0).size());
        assertEquals(126, snapshots.get(0).getFirst().metadata().at("/result/value").intValue());
        assertEquals(2, snapshots.get(1).size());
        assertEquals(130, snapshots.get(1).getFirst().metadata().at("/result/value").intValue());
        assertEquals(new ChatMessage("user", "保存结果"), snapshots.get(1).getLast());
    }

    @Test
    void readingSnapshotsKeepsRecordedJsonIsolated() {
        FakeLlmClient fake = new FakeLlmClient("ok");
        ObjectNode metadata = JsonNodeFactory.instance.objectNode().put("value", 126);
        fake.chat(List.of(new ChatMessage("tool", "calculator", metadata)));

        ObjectNode copy = (ObjectNode) fake.snapshots().getFirst().getFirst().metadata();
        copy.put("value", 0);
        assertEquals(126, fake.snapshots().getFirst().getFirst().metadata().get("value").intValue());
    }
}
