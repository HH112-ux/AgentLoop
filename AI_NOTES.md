# AgentLoop 开发记录

## 第 01 步 · 怎样证明追问用到了上一轮工具结果（设计推演）

**实际提示词**

先进行架构设计和需求分析，重点考虑 Java 项目的模块划分、Spring 单例的线程安全、数据库事务边界以及 Agent 的执行流程。请结合具体的对话场景解释设计方案，如果我的设计存在问题，指出原因并给出可选方案。先只做设计推演。按时间顺序列出每次模型调用前有哪些输入、模型应该返回什么、AgentRuntime 执行什么、SQLite 保存什么。标出 126 第一次出现的位置，以及第二个请求怎样重新拿到它。给出 AgentRuntime、ContextBuilder、OutputParser、LlmClient、ToolRegistry、SessionService、MemoryService 和存储层的核心方法签名。画出 SQLite 表之间的关联，说明 userId、sessionId 和 runId 各由谁提供。标出哪些数据放在方法局部变量里，哪些要跨请求保留。假设两个窗口同时调用同一个 Spring 单例 AgentRuntime，模型响应需要 5 秒。请在时序图上标出每个事务的起止位置，再为丢失工具结果、窗口串数据和模型反复请求工具各设计一条 JUnit 断言。这一步只输出设计和测试思路。

**为什么第一轮只回复“算好了”**　窗口 A 先算 `18 × 7`，再要求把结果加 4，记成待办“复核 130”。限定第一轮的答复可以排除模型从聊天答复中直接读到 `126` 的可能。另一个容易漏掉的干扰来自系统提示，协议示例里也有 `126`。即使丢失了历史工具结果，在整段模型输入中搜索 `126` 仍会命中。[SystemPrompt.java](src/main/java/com/example/agentloop/agent/SystemPrompt.java)

**AI 协助推演的方案**　每个窗口对应一个 Session。第一轮的 `calculator` 工具事件通过 `runId` 与该轮消息关联。A 追问时，`ContextBuilder` 按 `userId + sessionId` 读取已完成轮次，再把调用和结果放回对应轮次。待办也按窗口归属，保证同一用户在 B 查到空列表。将来若需要共享待办，可以单独调整待办的归属范围。

**计划验证的边界**　以下用例属于设计推演，待实现 Runtime 和 SQLite 存储后运行。

| 测试条件 | 预期观察 |
| --- | --- |
| 第一轮结束后重建 Runtime 和 Fake，复用 SQLite 文件 | A 追问的首次模型输入中，属于上一轮 `runId` 的 `calculator` 结果恰好一条，值为 `126`。 |
| A 用完一次工具额度后暂停，让 B 调用同一 Spring 单例 | 消息、工具事件和计数器随请求创建。上限为 1 时，两个窗口应各执行一次工具，各自的输入与轨迹只含本窗口的标记。 |
| 模型响应需要 5 秒 | 写入使用短事务。在模型调用入口检查 Spring 事务状态，预期为 `false`。 |
| 工具上限为 1，模型连续两次请求计算 | 只执行第一次计算。第二次请求触发 `tool_limit_exceeded`，轨迹中记录拒绝原因。 |

## 第 02 步 · 重放模型响应，定位协议错误

**实际提示词**

我想把模型输出的随机性隔离在一个接口后面。这样遇到失败时，我能重放同一组响应，判断问题出在解析还是循环控制。建立最小 Spring Boot 项目，配置 pom.xml、Java 21、spring-boot-starter-web 和 spring-boot-starter-test。创建 LittleAgentApplication 和 application.yml。在 .gitignore 中忽略 target/、.env、本地 SQLite 数据库和日志文件。定义 ChatMessage 和 LlmClient，核心方法为 `String chat(List<ChatMessage> messages)`。在测试目录实现 FakeLlmClient，按顺序返回预设文本，保存每次输入的独立快照，脚本耗尽时明确报错。若消息含可变的 JsonNode，请验证后续修改也不会改变旧快照。

在 SystemPrompt 里声明以下两种输出。用 Java 21 的 sealed interface AgentOutput 限定两个实现类型，分别用 ToolCall 和 FinalAnswer 两个 record 表示。

```json
{"type":"tool_call","tool_name":"calculator","arguments":{"expression":"18 * 7"},"reasoning_summary":"需要计算乘积"}
{"type":"final","answer":"18 乘以 7 等于 126。","reasoning_summary":"已取得计算结果"}
```

在 OutputParser 中用 Jackson 先检查 JSON 结构、type 分支、必需字段及原始类型，再映射到 record。明确 tool_name 到 toolName、reasoning_summary 到 reasoningSummary 的映射。reasoning_summary 只容纳一句可公开的简短决策说明。解析错误要能定位字段，格式重试由 AgentRuntime 决定。在 OutputParserTest 中用 JUnit 5 参数化测试覆盖两种合法输出、非法 JSON、未知 type、缺字段和错误类型。验证数字类型的 answer 会报错，arguments 为数组时解析失败，arguments 对象里的 expression 为数字时留给工具 Schema 校验。在 FakeLlmClientTest 中检查脚本顺序和快照隔离。运行 mvn test。

**AI 协助实现**　按上述接口和验收条件搭建 Java 21、Spring Boot 3.5.13 项目，编写协议类型、解析器、测试用 `FakeLlmClient` 和 JUnit 5 测试。`LlmClient.chat` 返回原始文本，`OutputParser.parse` 将其解析为 `ToolCall` 或 `FinalAnswer`。测试给 Fake 依次提供坏 JSON 和合法答复，确认它原样返回两段文本，第三次调用时报告脚本耗尽。[FakeLlmClientTest.java](src/test/java/com/example/agentloop/llm/FakeLlmClientTest.java)

**协议校验到哪一层**　如果 Jackson 在映射时把数字转成字符串，模型输出的类型错误就会被掩盖。`OutputParser` 先检查 JSON 节点类型，再构造 record。三个输入可以看出校验边界。[OutputParser.java](src/main/java/com/example/agentloop/agent/OutputParser.java)

| 模型输出片段 | 实际结果 | 测试检查点 |
| --- | --- | --- |
| `"answer": 126` | 报错 `$.answer` | `reportsInvalidField` 检查异常路径。 |
| `"arguments": []` | 报错 `$.arguments` | 同一参数化测试检查所有工具共用的对象约束。 |
| `"arguments": {"expression": 18}` | 成功解析为 `ToolCall`，保留数字供工具 Schema 校验 | `leavesNumericExpressionForToolSchemaValidation` 同时断言 `expression.isNumber()` 和数值 `18`。 |

`reasoning_summary` 的长度上限取 80 个 Unicode 码点。测试用 `𠮷` 验证边界，80 个通过，再加一个句号就报错。单句检查依赖常见标点，英文缩写后的句点可能导致误判。[OutputParserTest.java](src/test/java/com/example/agentloop/agent/OutputParserTest.java)

**怎样保证旧快照可信**　`ChatMessage` 是 record，内部的 `JsonNode` 仍可修改。仅复制列表会让新旧快照共享同一节点。Fake 在记录和读取快照时都深拷贝 `metadata`。`capturesTheListAndNestedJsonAtEachCall` 将同一节点从 `126` 改成 `130`，第二次调用后清空原节点和列表。两份快照仍分别保留一条和两条消息，结果分别为 `126` 和 `130`。[FakeLlmClient.java](src/test/java/com/example/agentloop/llm/FakeLlmClient.java) · [快照测试](src/test/java/com/example/agentloop/llm/FakeLlmClientTest.java)

**第 02 步验证结果**　使用 JDK 21.0.10 和 Maven 3.9.16 执行 `mvn test`、`mvn -o test`。两次均通过 34 项，失败、错误、跳过各 0 项。其中 `OutputParserTest` 31 项，`FakeLlmClientTest` 3 项。
