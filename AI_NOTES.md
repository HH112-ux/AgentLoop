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

## 第 03 步 · 窗口隔离与整轮消息回滚

**实际提示词**

同一个人可以同时打开两个窗口，所以我把一次窗口会话定义为一个 Session。以后如果待办要跨窗口共享，我希望能单独调整它的归属范围。引入 spring-boot-starter-jdbc 和 org.xerial:sqlite-jdbc。用 application.yml 配置数据源，显式启用 schema.sql 初始化，建表脚本要支持重复启动。用 JdbcTemplate 实现 SessionRepository 和 MessageRepository，由 SessionService 负责创建 Session、校验归属、读写历史、摘要及摘要覆盖位置。服务端生成 sessionId。所有读写都按 user_id + session_id 限定范围，使用参数化 SQL。每轮消息用 run_id 关联，并提供稳定的排序依据。把保存用户输入和最终答复放进同一个短事务，用 TransactionTemplate 或由 Spring 代理调用的 @Transactional 方法实现。在 SessionServiceTest 中用 JUnit 5 的 @TempDir 创建临时 SQLite 文件。给 Alice 的 A、B 和 Bob 的 C 写入不同历史与摘要。验证同用户窗口隔离、异用户读写被拒以及重开数据库后的顺序和摘要。再让第二条消息插入失败，用新的查询确认第一条也已回滚。给我看实际执行的查询和更新语句。

**AI 协助实现**　按窗口隔离的要求配置 SQLite 和可重复执行的建表脚本，编写两个 `JdbcTemplate` 仓库、`SessionService` 和集成测试。服务端生成 UUID 作为 `sessionId`。历史和摘要都以 `(user_id, session_id)` 为归属，待办的共享范围可在待办存储层独立定义。[数据源配置](src/main/resources/application.yml) · [表结构](src/main/resources/schema.sql) · [SessionService](src/main/java/com/example/agentloop/session/SessionService.java)

**怎样发现查询漏掉了归属条件**　`keepsWindowsAndSummariesSeparateAcrossRestart` 给 Alice 的 A、B 和 Bob 的 C 都写入 `run-9`，再给 A 写入 `run-1`。关闭 Spring 容器，用同一临时文件重新启动后，A 仍按 `run-9 → run-1` 返回四条消息，B、C 各读到自己的两条。`run_id` 关联同一轮问答，`message_id` 决定持久化顺序。Bob 访问 A 时服务层拒绝读写。直接通过仓库向 A 写入 Bob 的消息时，SQLite 也会触发复合外键约束。[MessageRepository](src/main/java/com/example/agentloop/repository/MessageRepository.java) · [SessionServiceTest](src/test/java/com/example/agentloop/session/SessionServiceTest.java)

**摘要覆盖到哪一条**　初始位置为 `0`。测试中三个窗口的第一轮答复 ID 分别为 `2`、`4`、`6`。A 的摘要只覆盖到 `2`，完整历史仍可读取。一次条件更新同时保存正文和位置，位置只能推进到该窗口中更晚的答复。`onlyAdvancesSummaryToAnAnswerInTheSameWindow` 验证用户消息、其他窗口的答复和更早的答复都会被拒绝。[SessionRepository](src/main/java/com/example/agentloop/repository/SessionRepository.java)

**怎样证明第一条确实回滚了**　`rollsBackUserMessageWhenAssistantInsertFails` 先提交 `saved` 轮，再插入 `failed` 轮。测试触发器在写入 `assistant` 时检查同一轮 `user` 消息已经存在，随后执行 `RAISE(ABORT, ...)`。它只中止第二条语句。异常传出 `TransactionTemplate` 后，Spring 回滚整轮。独立连接直接查表，`failed` 为 **0 条**，`saved` 为 **2 条**。若两次插入各自提交，第一条会残留，计数断言将得到 `1`。

<details>
<summary>展开测试期间 JDBC 日志中的参数化 SQL（去重并整理缩进）</summary>

```sql
INSERT INTO sessions (user_id, session_id) VALUES (?, ?);

SELECT user_id, session_id, summary, summary_through_message_id
FROM sessions
WHERE user_id = ? AND session_id = ?;

INSERT INTO messages (user_id, session_id, run_id, role, content)
VALUES (?, ?, ?, ?, ?);

SELECT message_id, run_id, role, content
FROM messages
WHERE user_id = ? AND session_id = ?
ORDER BY message_id ASC;

UPDATE sessions
SET summary = ?, summary_through_message_id = ?
WHERE user_id = ? AND session_id = ?
  AND summary_through_message_id < ?
  AND EXISTS (
      SELECT 1 FROM messages m
      WHERE m.user_id = sessions.user_id AND m.session_id = sessions.session_id
        AND m.message_id = ? AND m.role = 'assistant'
  );

SELECT COUNT(*) FROM messages
WHERE user_id = ? AND session_id = ? AND run_id = ?;
```

A 的摘要更新按顺序绑定 `['A 只摘要第一轮', 2, 'Alice', A, 2, 2]`，其中 `A` 代指服务端生成的会话 UUID。

</details>

**第 03 步验证结果**　JDK 21.0.10、Maven 3.9.16。`mvn -o -Dtest=SessionServiceTest test` 通过 5 项，`mvn -o test` 通过全部 39 项，失败、错误、跳过各 0 项。

## 第 04 步 · 怎样证明追问读到了上一轮对话

**实际提示词**

我想先证明一轮普通聊天能正确保存和召回，这样后面加工具时，追问失败就更容易定位。
在 agent 包实现 AgentRuntime.run 和 ContextBuilder，复用现有的 SystemPrompt.TEXT、ChatMessage、LlmClient.chat 和 OutputParser.parse。用构造器注入依赖，让 AgentRuntimeTest 能直接传入 FakeLlmClient。一次 run 处理用户发来的一条消息。校验 Session 归属后，用 ExecutionContext 这个 record 携带 userId、sessionId 和本次生成的 runId。按系统提示、可用工具定义、当前 Session 摘要、近期完整对话、当前输入的顺序创建本次请求的消息列表。工具列表暂时允许为空。
先实现最短的循环。每次迭代调用一次 chat，随后调用一次 parse。收到 FinalAnswer 时，通过 SessionService 在短事务里保存用户消息和答复，返回 answer 和 runId。工具接入前收到 ToolCall 时，记录 tools_unavailable 并结束，后面再接入执行分支。
捕获 OutputParseException，用 path() 和简短的格式提示向模型请求一次修正。保留当前消息列表和 runId，只追加纠错信息。再次解析失败时返回明确错误。用 TraceRepository 记录解析状态和结束原因。失败记录进入 trace，成功轮次进入对话历史。在 AgentRuntimeTest 覆盖直接回答、修正成功、连续两次失败、归属错误时模型调用次数为零。再测「我周五面试」接「我哪天面试」，检查 FakeLlmClient 的第二次输入快照里有上一轮消息，当前问题只出现一次。
再通过 Spring 容器调用 AgentRuntime，在测试配置里用 LlmClient 包装 FakeLlmClient。让测试方法运行在事务外，在包装器调用 Fake 之前检查 TransactionSynchronizationManager.isActualTransactionActive() 为 false。讲解时用「缺少 answer → 修正成功」说明为什么出现两次 chat、一次历史写入。

**AI 协助实现**　按上述约束编写纯对话循环、上下文组装、近期轮次查询、SQLite 轨迹表和测试。`AgentRuntime.run` 校验归属后生成 `runId`，在方法内维护 `ExecutionContext`、消息列表和步骤序号。`rejectsAnotherUserBeforeCallingTheModel` 用 Bob 访问 Alice 的窗口，断言抛出 `SessionAccessException`，Fake 快照和会话历史都为空。[AgentRuntime](src/main/java/com/example/agentloop/agent/AgentRuntime.java) · [ExecutionContext](src/main/java/com/example/agentloop/agent/ExecutionContext.java)

**Fake 预设了“周五”，怎样发现历史漏传**　`recallsThePreviousTurnAndIncludesTheFollowUpExactlyOnce` 先检查 SQLite 中的“我周五面试”和“记住了。”共用第一轮 `runId`。再用同一个 Fake 构造新的 Runtime 追问。`fake.snapshots().get(1)` 必须依次包含系统提示、空工具列表、上一问、上一答和“我哪天面试”。`containsExactly` 能发现缺少上一轮、角色错位或当前问题重复。两轮保存后的四条消息按顺序分属两个 `runId`。[AgentRuntimeTest](src/test/java/com/example/agentloop/agent/AgentRuntimeTest.java)

**近期对话怎样保留完整轮次**　`recentTurns` 按用户、窗口和 `run_id` 配对问答，从摘要覆盖位置之后取最近 10 轮，再按时间正序返回。`placesTheSummaryBeforeOnlyCompleteUncoveredTurns` 验证摘要位于工具列表和近期问答之间，已覆盖原文、另一窗口和半轮消息均被排除。`limitsHistoryByWholeTurnsInChronologicalOrder` 写入 11 轮，模型收到第 2 至 11 轮。固定上限意味着更早的信息需要由摘要提供，本步只读取已有摘要。[ContextBuilder](src/main/java/com/example/agentloop/agent/ContextBuilder.java) · [MessageRepository](src/main/java/com/example/agentloop/repository/MessageRepository.java)

**一次修正会留下几条记录**　`repairsMissingAnswerOnceAndSavesOneTurn` 先返回缺少 `answer` 的 `final`。第二份快照保留原消息，只多一条带 `$.answer` 的格式提示。同一 `runId` 下有两条轨迹，第一步记录解析失败和路径，第二步记录解析成功及结束原因 `final`。历史只有一问一答。若第二次返回 `{`，结束原因为 `output_parse_failed`。若收到合法 `ToolCall`，解析状态为 `ok`，结束原因为 `tools_unavailable`。这两种失败都写入 0 条历史消息。[TraceRepository](src/main/java/com/example/agentloop/repository/TraceRepository.java) · [表结构](src/main/resources/schema.sql)

**事务从哪里开始**　`springCallsTheModelOutsideTransactionsOnBothAttempts` 从 Spring 容器取得 Runtime，测试入口和两次调用 Fake 前都断言实际事务状态为 `false`。解析出 `FinalAnswer` 后，`SessionService.saveTurn` 和最终轨迹在同一短事务里提交。`rollsBackTheTurnIfTheFinalTraceCannotBeSaved` 用 SQLite 触发器中止最终轨迹插入，查询确认问答一起回滚，先前写入的 `$.answer` 轨迹仍在。[SessionService](src/main/java/com/example/agentloop/session/SessionService.java) · [事务测试](src/test/java/com/example/agentloop/agent/AgentRuntimeTest.java)

**第 04 步验证结果**　JDK 21.0.10、Maven 3.9.16。先写测试时，`AgentRuntime`、`ContextBuilder` 等类型尚缺，测试编译失败。补齐实现后，`mvn -o -Dtest=AgentRuntimeTest test` 通过 10 项，`mvn -o test` 通过全部 49 项，失败、错误、跳过各 0 项。

## 第 05 步 · 怎样证明工具声明和实参校验共用一份 Schema

**实际提示词**

我担心给模型看的工具说明和本地执行规则慢慢变得不一致。我希望每个工具只维护一份 Schema，新增工具时也能复用现有循环。

定义 Tool 接口，提供 name()、description()、parametersSchema() 和 execute(JsonNode arguments, ExecutionContext context)。Spring 通过构造器注入 `List<Tool>`。ToolRegistry 按名称建立只读索引，启动时报告重名，并生成模型可见的工具列表。ToolExecutor 用 NetworkNT JSON Schema Validator 校验同一份 Schema，通过后再执行工具。用 ToolResult 统一表示状态、数据、简短错误和截断标记。未知工具、校验失败、执行异常各有明确的错误码。限制返回模型的结果长度，截断后仍能解析为合法 JSON。在 tool.impl 下实现 CalculatorTool 和 SearchTool。calculator 接受 expression，用白名单语法解析数字、括号、正负号和四则运算，限制表达式长度、嵌套深度及数值范围，说明除法的精度规则。search 接受 query，查询固定本地数据，命中和空结果都返回 items 列表。准备一条标明为模拟数据的天气记录，供双窗口用例调用。用 JUnit 5 覆盖重名、18 * 7、运算优先级、除零、不支持的表达式、搜索命中与空结果、未知工具、参数错误、工具抛异常和超长结果。在 ToolRegistryTest 或 ToolExecutorTest 中用 Mockito 的 never() 验证参数错误时 execute 调用次数为零。

**AI 协助实现**　按每个工具只维护一份 Schema 的要求，编写工具接口、注册表、执行器、结果类型、计算器、本地搜索和测试。Spring 将所有 `Tool` Bean 注入注册表。注册表按名称排序，遇到重名就报告冲突名称，启动时为每个工具生成 NetworkNT Draft 7 校验器和模型可见的定义。`ContextBuilder` 把工具列表放在系统提示之后。本步通过 `ToolExecutor.execute` 验证分发，`AgentRuntime` 收到 `ToolCall` 时仍以 `tools_unavailable` 结束，执行与结果回传安排在第 07 步。[Tool](src/main/java/com/example/agentloop/tool/Tool.java) · [ToolRegistry](src/main/java/com/example/agentloop/tool/ToolRegistry.java) · [ContextBuilder](src/main/java/com/example/agentloop/agent/ContextBuilder.java)

**注册后修改原始 Schema，哪一端会受影响**　`usesOneSchemaSnapshotForTheModelAndTheExecutor` 给测试工具 `weigh` 声明 `unit` 只能是 `kg`，注册后把原始节点改成 `lb`。模型定义中仍是 `kg`，提交 `lb` 得到 `schema_validation_failed`，提交 `kg` 执行一次并收到原来的 `ExecutionContext`。`verify(tool).parametersSchema()` 确认注册和两次分发合计只读取一次。`includesRegisteredToolDefinitionsImmediatelyAfterTheSystemPrompt` 解析 Fake 收到的第二条消息，逐个核对工具名、说明和完整参数 Schema，每个工具恰好出现一次。[ToolRegistryTest](src/test/java/com/example/agentloop/tool/ToolRegistryTest.java) · [AgentRuntimeTest](src/test/java/com/example/agentloop/agent/AgentRuntimeTest.java)

**错误发生在哪一步**　`schemaErrorsDoNotEnterTheToolImplementation` 用 Mockito 观察实际计算器。缺少 `expression`、传入数字 `18`、传入空字符串或多传字段时，`verify(tool, never()).execute(any(), any())` 均通过。未知名称返回 `unknown_tool`。工具抛异常时，初版会把内部异常原文发给模型，改为返回 `tool_execution_failed` 和固定短提示后，`reportsExceptionsThrownByTools` 通过。[ToolExecutor](src/main/java/com/example/agentloop/tool/ToolExecutor.java) · [ToolExecutorTest](src/test/java/com/example/agentloop/tool/ToolExecutorTest.java)

**计算器在哪一步拒绝越界值**　`18 * 7` 得到数值 `126`，`2 + 3 * 4` 得到 `14`。表达式上限为 256 个字符，括号最多 32 层。字面量和每一步计算结果的绝对值都限于 `10^12`，所以 `1000000000000 + 1 - 1` 在加法后就返回 `invalid_expression`。除零、函数调用和指数写法也返回该错误码。除法使用 `BigDecimal` 的 `DECIMAL128`，最多 34 位有效数字，恰好居中时向偶数舍入。工具说明从相同的计算常量生成。[CalculatorTool](src/main/java/com/example/agentloop/tool/impl/CalculatorTool.java)

**天气记录为什么没命中**　初版把“上海 周五 天气”当成连续子串，得到 0 条。改为按空白拆词，要求每个词都出现在同一条资料的标题或正文中。`returnsSearchMatchesAndAnItemsArrayForNoMatches` 复测命中一条带 `simulated=true` 和雨伞建议的模拟天气记录，“上海 月球基地”返回空的 `items` 数组。[SearchTool](src/main/java/com/example/agentloop/tool/impl/SearchTool.java)

**截断后还保留哪些字段**　初版截短错误提示时漏标 `truncated`，还可能切开 `𠮷` 的代理对，或在转义后超限时把错误结果的 `data` 改成字符串。修正后按完整 JSON 的序列化长度选取安全前缀，默认上限 2048 个 UTF-16 代码单元，错误正文另限 120 个。超长成功数据改为文本预览，错误保留错误码和 `data=null`。测试把上限降到 256，加入引号、换行、反斜杠和 `𠮷`，用 Jackson 重新解析并检查长度、代理对与截断标记。[ToolResult](src/main/java/com/example/agentloop/tool/ToolResult.java) · [截断测试](src/test/java/com/example/agentloop/tool/ToolExecutorTest.java)

**第 05 步验证结果**　JDK 21.0.10、Maven 3.9.16。修正 Java 泛型推断和测试文本块的编译错误后，Spring 启动时因 `ToolExecutor` 的两个构造器缺少注入标记而失败。为默认构造路径标注 `@Autowired` 后容器启动通过。`mvn -o -Dtest=ToolRegistryTest,ToolExecutorTest,AgentRuntimeTest test` 通过 28 项，其中注册表 3 项、执行器 14 项、运行时 11 项。`mvn -o test` 通过全部 67 项，失败、错误、跳过各 0 项。

## 第 06 步 · 怎样确认只有当前窗口能完成待办

**实际提示词**

待办会写数据库。我希望模型只决定做什么，当前请求属于哪个用户、哪个窗口，由 Runtime 在校验 Session 后传给工具。

实现 TodoTool、TodoRepository 和对应的 schema.sql 表定义。todo 的 action 支持 add、list、complete。add 需要 title，complete 需要 todo_id，list 只查当前 Session。用 JSON Schema 约束各动作的必需字段和额外字段。userId、sessionId 从 ExecutionContext 读取，模型在参数中提供归属字段时返回校验错误。用 JdbcTemplate 实现参数化读写。完成待办时在同一条 UPDATE 中限定 user_id、session_id 和待办 ID，检查受影响的行数。给重复完成定义一个明确、可重复验证的返回结果。在 TodoToolTest 中使用临时 SQLite。Alice 在 A 添加「复核 130」后能查到，B 和 Bob 的 C 都应返回空列表，按该条待办 ID 更新时影响行数为零。回到 A 完成后，重新打开数据库确认状态。覆盖缺字段、额外归属字段和重复完成。请展示模型可见的 todo Schema，再展示实际执行函数的入参，让我看清业务参数和会话信息各自来自哪里。

**AI 协助实现**　按窗口隔离要求编写 `TodoTool`、`TodoRepository`、SQLite 表和测试。`AgentRuntime.executeTool` 接收单次已解析的 `ToolCall`，通过 `SessionService.requireOwned` 校验会话后构造 `ExecutionContext`，交给已有的 `ToolExecutor` 校验实参并分发。`TodoTool.execute` 用 Spring 短事务处理一次动作。聊天中的工具执行和结果回传安排在第 07 步。[AgentRuntime](src/main/java/com/example/agentloop/agent/AgentRuntime.java) · [TodoTool](src/main/java/com/example/agentloop/tool/impl/TodoTool.java) · [表结构](src/main/resources/schema.sql)

**谁能指定待办的归属**　`passesTheVerifiedSessionSeparatelyFromTodoArguments` 对同一条新增请求先传 Bob 和 Alice 的窗口 ID，校验失败，工具调用次数为 0。改用 Alice 后，Mockito 捕获的第一个参数只有 `action=add` 和 `title=复核 130`，第二个参数携带 Alice、当前窗口 ID 和本次生成的 `runId`。模型看到的 Schema 用 `oneOf` 分别限定三个动作，每个分支都关闭额外字段。`rejectsOwnershipArgumentsOnEveryActionWithoutChangingData` 给三个动作分别加入驼峰或下划线形式的用户、会话、运行 ID，18 种组合均返回 `schema_validation_failed`，库中仍只有最初的一条未完成待办。[运行时实参测试](src/test/java/com/example/agentloop/agent/AgentRuntimeTest.java) · [TodoToolTest](src/test/java/com/example/agentloop/tool/impl/TodoToolTest.java)

**更新 0 行时怎样识别重复完成**　`complete` 在同一条 `UPDATE` 中限定 `user_id`、`session_id`、`todo_id` 和 `completed = 0`。`scopesReadsAndUpdatesToOneWindowAcrossRestart` 验证 Alice 的 B 和 Bob 的 C 列表均为空，用 A 的 ID 更新都影响 0 行。此时只在请求所属窗口查询完成状态，跨窗口和不存在的 ID 统一返回 `todo_not_found`。A 首次完成返回 `already_completed=false`。关闭 Spring 容器并用同一临时文件重启后，A 读到 `completed=true`，再次更新影响 0 行，连续两次请求都成功返回 `already_completed=true`。[TodoRepository](src/main/java/com/example/agentloop/repository/TodoRepository.java)

**怎样分别检查三个归属条件**　A、B、C 的会话 ID 各不相同，只测这三个窗口可能漏掉 SQL 缺失 `user_id` 的问题。`checksTheUserEvenWhenTheSessionIdIsIdentical` 固定 A 的会话 ID，改用 Bob 直接访问仓库，查到空列表、更新 0 行，插入时触发复合外键约束。`completesOnlyTheRequestedIdWhenTwoTitlesMatch` 在 A 添加两条同名待办，完成第二条后，第一条仍为待完成。[TodoToolTest](src/test/java/com/example/agentloop/tool/impl/TodoToolTest.java)

**第 06 步验证结果**　JDK 21.0.10、Maven 3.9.16。先写测试时缺少 `TodoRepository` 和 `AgentRuntime.executeTool`，测试编译失败。补齐实现后，`mvn -o -Dtest=TodoToolTest,AgentRuntimeTest test` 通过 17 项，其中待办 5 项、运行时 12 项。`mvn -o test` 通过全部 73 项，失败、错误、跳过各 0 项。

## 第 07 步 · 用完最后一次工具额度后，模型怎样读到计算结果

**实际提示词**

我想验证一个边界。工具上限为 1 时，模型第一次就请求了计算器。计算完成后，模型还有一次机会读到结果并给出 final。请在第 04 步已有的 AgentRuntime.run 里完成整个循环，并把下面的例子写成可重复执行的 JUnit 5 测试。
1. 进入 run 时只校验一次归属并创建一次执行上下文。把工具请求次数、格式修正次数和本轮事件保存在请求内。通过 @ConfigurationProperties 读取工具上限 N。每次循环组装输入时，只加入一份系统提示、当前工具定义、会话记忆、用户输入和按发生顺序排列的本轮事件。
2. 用一次 LlmClient.chat 获取原始文本，由 OutputParser.parse 转成 AgentOutput。用 Java 21 的模式匹配 switch 处理两种类型。收到 FinalAnswer 就保存这一轮并返回。工具额度只在 ToolCall 分支检查。
3. 收到 ToolCall 后，若已用完 N 次，记录拒绝原因，返回 tool_limit_exceeded。否则先计数，再交给 ToolExecutor 查找工具、校验实参、执行。未知工具、参数错误和执行异常也占一次额度，并产生带错误码的 ToolResult。分开统计收到并受理的工具请求和真正进入工具函数的次数。
4. 成功和失败都将调用与结果按顺序成对追加到本轮事件。让模型实际收到工具名、业务参数、状态和限长后的数据或错误，再回到循环开头。每个工具只执行当前新解析到的请求。格式修正沿用第 04 步的规则，整个 run 最多修正一次。模型服务超时等传输错误单独结束并记录。
5. 用 TraceRepository 按 user_id、session_id、run_id 和步骤序号记录轨迹。将本轮消息与工具事件通过 run_id 关联。保留工具名、必要参数、耗时、状态、限长结果、错误、简短决策说明和结束原因。写入待办后若模型调用失败，保留已提交的待办与对应轨迹，便于核实实际发生的操作。
在 AgentRuntimeTest 里使用真实的 OutputParser、ToolRegistry、ToolExecutor 和三个工具，FakeLlmClient 只提供模型文本。逐项验证以下脚本。
- 相同用户输入分别配两份脚本。一份直接 final，工具执行零次。另一份请求 calculator 计算 `18 * 7`，再 final「算好了」。断言两次模型调用、一次真实计算、一次保存。对比 snapshots() 中两份输入，第二份有且仅有一组对应的调用与结果，值为 126。按事件来源检查，避开 SystemPrompt.TEXT 中的示例数字。
- N=1，计算后再次请求计算。第二次工具请求在执行前被拒绝，trace 有超限原因。再测 N=0 的直接回答。
- N=2，search 查模拟天气，todo 新增带伞提醒，最后 final。确认第二次模型输入有天气结果，第三次有待办结果，数据库只新增一条记录。
- 分别测试未知工具、参数错误、工具异常后恢复，以及连续错误耗尽额度。检查下一次模型输入里的结构化错误。已受理但校验失败的工具请求计数加一，实际工具执行次数为零。
- todo 新增成功后模型给出坏 JSON，再修正为 final。验证三次模型调用、一次待办写入。再测「坏 JSON → 合法工具请求 → 坏 JSON」，确认修正次数在本次 run 内累计。

运行 mvn -Dtest=AgentRuntimeTest test。用第一组计算测试给出三个实际断点，分别落在解析完成、工具返回、第二次 chat 之前。按执行顺序列出当前分支、新增消息、工具额度和下一步，指出代码在哪一行回到循环、在哪一行返回用户。

**AI 协助实现**　复用 `AgentRuntime.run`、三个业务工具和现有解析协议，接通工具分发、结果回传、轨迹存取及本机 Ollama。`agent.runtime.max-tool-calls` 默认取 1，允许设置为 0。每轮校验一次归属，生成一个 `ExecutionContext`。每次请求模型时，复制本轮开始时读取的提示、工具定义、记忆和用户输入，再依次追加本轮工具事件与纠错提示。`passesWeatherThenOneTodoToTheModelInTheSameContext` 用 `same` 确认搜索和待办拿到同一上下文，三次快照分别有 3、5、7 条消息，数据库只有一条“带伞”。[AgentRuntime](src/main/java/com/example/agentloop/agent/AgentRuntime.java) · [ContextBuilder](src/main/java/com/example/agentloop/agent/ContextBuilder.java) · [配置](src/main/resources/application.yml)

**怎样排除系统示例中的 126**　`letsTheModelReadTheLastCalculationAndFinish` 先在两个空窗口发送相同输入。直接返回 `final` 的脚本执行工具 0 次。初次运行计算脚本时，旧循环在 `tools_unavailable` 处结束，预期 2 份快照只得到 1 份。将额度判断放进 `ToolCall` 分支后，第二份输入保留原来的 3 条消息，新增的 `assistant` 请求含 `expression="18 * 7"`，紧随其后的 `tool` 消息中 `result.data.value` 为 126。Mockito 验证计算器执行 1 次，消息表中同一 `run_id` 下只有原问题和“算好了”。`refusesTheSecondCalculationBeforeDispatch` 将下一次输出换成请求计算 `1 + 1`，第二步保留被拒参数和 `tool_limit_exceeded`，执行次数仍为 1。[运行时测试](src/test/java/com/example/agentloop/agent/AgentRuntimeTest.java)

**为什么受理两次，工具函数可以执行零次**　`consecutiveUnknownAndSchemaErrorsUseTwoCallsThenRejectTheNextTool` 设 N 为 2。前两次请求分别得到 `unknown_tool` 和 `schema_validation_failed`，下一次模型输入均能读到对应错误。第三次请求参数合法，额度已用完。统计结果为收到 3 次、受理 2 次、实际进入工具函数 0 次。`toolExceptionIsReturnedToTheModelAndCanRecover` 用 SQLite 触发器中断一次插入，工具返回 `tool_execution_failed`，模型重新请求后成功，执行 2 次只写入 1 条。`sendsAndStoresTheSameBoundedTodoResult` 验证超长列表在模型输入和轨迹中保留同一份带截断标记的结果，结果 JSON 长度至多 2048 个 UTF-16 代码单元。[ToolExecutor](src/main/java/com/example/agentloop/tool/ToolExecutor.java) · [ToolExecution](src/main/java/com/example/agentloop/tool/ToolExecution.java)

**待办写入后，格式错误与传输失败怎样处理**　待办成功后收到坏 JSON，下一次输入只多一条格式提示，3 次模型调用只新增 1 条待办。把两次坏 JSON 分放在计算请求前后，第二次解析失败以 `output_parse_failed` 结束。`keepsCommittedTodoAndTraceWhenModelTransportFailsAfterTheTool` 在第二次模型调用入口通过独立 SQLite 连接读到待办和成功轨迹，再模拟超时。第二步记录 `not_parsed` 和 `model_transport_failed`，对话历史为空。`trace_details` 通过用户、窗口、运行 ID 和步骤序号关联原有 `traces`。待办与工具轨迹分别提交，若进程在两次提交之间中断，可能留下缺少轨迹的待办。[TraceRepository](src/main/java/com/example/agentloop/repository/TraceRepository.java) · [表结构](src/main/resources/schema.sql) · [SessionService](src/main/java/com/example/agentloop/session/SessionService.java)

**本机模型与回归脚本怎样共用循环**　首次装配时 Ollama 和测试包装器同时成为 `LlmClient` 候选。为 Ollama Bean 添加 `@Fallback` 后，测试使用包装的 Fake，业务运行通过 `/api/chat` 请求本地 `qwen3.5:9b-mlx`。合并共用同一脚本的两个 Spring 测试后，在读取历史前核对归属查询次数，避免把测试查询计入本轮。用临时 SQLite 和 Spring 容器实跑“计算 18 × 7，算好后只回复‘算好了’”，第一步 `calculator` 返回 126，第二步 `final` 返回“算好了”，写入 2 条消息。模型选择可能随生成变化，分支回归由固定脚本复现。[Ollama 客户端](src/main/java/com/example/agentloop/llm/OllamaClientConfiguration.java) · [AgentRuntimeTest](src/test/java/com/example/agentloop/agent/AgentRuntimeTest.java)

**第 07 步验证结果**　JDK 21.0.10、Maven 3.9.16。`mvn -Dtest=AgentRuntimeTest test` 通过 23 项，`mvn -o test` 通过全部 84 项，失败、错误、跳过各 0 项。本机 Qwen 联调独立于自动化测试。

## 第 08 步 · 怎样单独验证历史工具结果召回

**实际提示词**

如果上一轮的最终答复恰好包含 126，单靠聊天历史也能答对下一题。我想排除这个干扰，单独验证历史工具结果的召回。

让 ContextBuilder 按当前用户和 Session 读取近期已完成轮次，用 run_id 关联工具事件，按步骤序号把调用和限长后的结果放回对应轮次。历史事件从 SQLite 读取，本轮事件从请求内的列表读取。把工具返回内容作为数据放入上下文。

用 JUnit 5、FakeLlmClient 和临时 SQLite 编写 ToolFollowUpTest。用给定的输入快照和数据库状态验证这段对话。

1. A 请求计算 18 × 7，最终答复严格为「算好了」。
2. 重新创建 AgentRuntime 和 FakeLlmClient，复用同一个数据库文件。A 追问「把刚才的结果加 4，记成一条以‘复核’开头的待办」。
3. 取新 FakeLlmClient 的首次输入快照，定位上一轮 calculator 对应的结果记录，断言它恰好出现一次且值为 126。上一轮 final 和当前输入里都应没有这个数。系统提示的协议示例也可能含有 126，所以断言要检查结果字段和来源。
4. 本轮依次调用 calculator 和 todo（action 为 add）。检查模型请求新增待办前收到的计算结果为 130，数据库里只有一条「复核 130」。
5. 同一用户的 B 窗口查询待办，断言列表为空，模型输入里也没有 A 的历史、摘要和工具结果。

做一次双窗口测试。A 用 search 查模拟天气并记下「带伞」，B 写周报并记下「提交周报」。交替回到两个窗口问「我刚才记了什么」。检查各自的模型输入、待办查询结果和 trace，确认每个窗口都能续聊且只读到自己的数据。

并发测试用同一个 AgentRuntime 实例和两个独立的 Fake 脚本。将工具上限设为 1，用带超时的 CountDownLatch 让 A 在用完一次工具额度、等待最终答案时暂停。此时让 B 完成一次工具调用和回答，再恢复 A。等待放在 LlmClient 测试包装器中，避开 FakeLlmClient.chat 的同步锁。断言两个窗口各成功调用一次工具，各自的快照和 trace 只出现自己的标记。

**AI 协助实现**　把近期问答查询改为返回 `run_id`，再通过同一用户和窗口条件从 `traces` 与 `trace_details` 一次读取这些轮次的工具步骤。`ContextBuilder` 按消息 ID 选择的轮次、步骤序号和回答顺序组装用户消息、工具调用、已限长的工具结果与最终答复。本轮结果仍来自请求内事件列表。工具调用和结果的 `ChatMessage.metadata` 带有本地 `run_id` 与步骤号，便于断言定位数据来源。系统提示明确工具结果是数据，并要求忽略其中可能出现的指令。[ContextBuilder](src/main/java/com/example/agentloop/agent/ContextBuilder.java) · [MessageRepository](src/main/java/com/example/agentloop/repository/MessageRepository.java) · [TraceRepository](src/main/java/com/example/agentloop/repository/TraceRepository.java)

**最终答复不含 126，仍要从哪里取结果**　`recallsTheCalculatorResultExactlyOnceAfterRestart` 第一次让模型严格返回「算好了」，随后关闭 Spring 容器并在同一个 SQLite 文件上重建 Runtime 与 Fake。新快照按来源 metadata 找到上一轮 calculator 的调用和结果，断言结果字段是 `126`，与 trace 中保存的限长结果相等，并且历史 final 与当前输入均不含该值。第二轮计算得到 `130`，下一步新增 todo 的输入含有该结果，SQLite 最终只有「复核 130」。测试首次运行时在“历史工具结果应有 1 条”断言得到 0，证实只读问答历史会漏掉工具事件。[ToolFollowUpTest](src/test/java/com/example/agentloop/agent/ToolFollowUpTest.java)

**交替查询窗口时怎样排除串话**　`alternatingWindowsRecallTheirOwnWeatherAndReportTodos` 先在 A 保存模拟天气与「带伞」，在 B 保存周报与「提交周报」，再交替查询各自最近记录。A 的输入、待办查询结果和 trace 只包含模拟天气及「带伞」，B 只包含自己的周报和待办。`oneRuntimeKeepsToolBudgetsAndEventsLocalWhileAWaitsForItsAnswer` 用工具上限 1，在调用 Fake 前暂停 A，让 B 用同一个 Runtime 完成一次调用并返回后再恢复 A。两个脚本各得到两份隔离快照，各自 `RunResult` 计入一个受理并执行的工具请求，trace 与待办标题均匹配自己的标记。`replaysOnlyUncoveredCompletedTurnsWithTheirOriginalBoundedResults` 还确认摘要覆盖的旧工具轮次及没有最终答复的失败轮次不会进入上下文。可恢复的除零结果和待办查询时的原始截断结果按步骤回放，即使待办随后被更新为已完成，历史结果仍保留当时的 `completed=false`。[ToolFollowUpTest](src/test/java/com/example/agentloop/agent/ToolFollowUpTest.java)

**第 08 步验证结果**　JDK 21.0.10、Maven 3.9.16。先运行 `mvn -o -Dtest=ToolFollowUpTest test`，旧实现因模型首次输入中缺少历史工具结果而失败。实现召回和窗口隔离后，`mvn -o -Dtest=ToolFollowUpTest,AgentRuntimeTest test` 通过 27 项，`mvn -o test` 通过 88 项，失败、错误、跳过各 0 项。`git diff --check` 通过。

## 第 09 步 · 超预算时压缩哪些轮次并保留哪些原文

**实际提示词**

我想把上下文预算调小，直接演示哪些旧消息进入了摘要，哪些近期消息还保留原文。第一版通过 Spring 配置预算和保留轮数，按 Unicode 码点数近似估算输入长度，说明与真实 token 数的差异。

在 ContextBuilder 每次组装决策请求时检查总长度。优先保留系统提示、工具定义、当前输入、本轮必要的工具结果和最近两轮完整对话。超预算时，由 MemoryService 把更早且尚未覆盖的完整轮次和旧摘要合并，生成有长度上限的新摘要。摘要描述用户目标、已确认信息、未完成事项和有用工具结果，放在工具定义之后、近期对话之前。
MemoryService 在数据库事务外调用 LlmClient，使用只允许返回 final 的摘要提示词。每个用户请求最多尝试一次摘要生成，单独记录调用。限制摘要请求本身的输入大小，覆盖位置只推进到实际参与压缩的最后一轮。摘要成功后在短事务中同步更新正文和覆盖位置，保留 SQLite 中的原始消息。摘要失败时沿用上一版和原位置。重新组装后仍超预算时，返回明确的上下文错误。
在 MemoryServiceTest 中用 FakeLlmClient 控制摘要内容，覆盖预算内无需摘要、首次超限、连续两个请求分别触发压缩、摘要生成失败和两个 Session 分别压缩。检查送去压缩的旧消息范围、摘要注入顺序、近期原文、原始记录数量和覆盖位置。给出一份脱敏的压缩前后对照，标出每段的码点数。

**AI 协助实现**　用 `agent.memory.context-budget-code-points`、`retained-turns`、`max-summary-request-code-points` 和 `max-summary-code-points` 配置估算预算与保留策略。每次 `AgentRuntime.run` 创建一个含历史快照及摘要尝试标记的 `ContextBuilder.Request`。`ChatMessage.contentCodePoints` 按 Java Unicode 码点统计各消息正文，实际 tokenizer 与角色编码开销不在近似值内。超预算且旧轮可压缩时，`MemoryService` 从最早尚未覆盖的完整轮次开始挑选一个连续前缀，连同之前摘要、工具调用和保存的结果发给摘要模型。摘要只接受符合协议的 `FinalAnswer`，并限长。`memory_calls` 以本次 `run_id` 单独记录输入长度、摘要长度、覆盖消息 ID 和错误码。摘要模型调用标为 `NOT_SUPPORTED`，保存摘要正文、覆盖位置和成功调用记录在同一个短事务提交。[ContextBuilder](src/main/java/com/example/agentloop/agent/ContextBuilder.java) · [MemoryService](src/main/java/com/example/agentloop/memory/MemoryService.java) · [记忆配置](src/main/java/com/example/agentloop/memory/MemoryProperties.java) · [调用记录表](src/main/resources/schema.sql)

**如何排除旧轮次重复进入第二次摘要**　`consecutiveRequestsMergeThePreviousSummaryAndOnlyTheNextWholePrefix` 在同一 Session 连续触发两次压缩。第一次只发送首轮原文并覆盖到首轮答复 ID。下一次压缩输入从“此前摘要”开始，再接尚未覆盖的完整轮次。断言明确要求后续轮次的消息出现、已归档第一轮原文不出现，覆盖位置从第二轮后推进到第四轮。每个循环工具结果的增加也重新检查同一个请求预算，`newToolPairTriggersCompressionBeforeTheSecondDecision` 使第二次决策在 126 进入结果后触发压缩，并确认该 `tool` 消息仍被模型收到。[MemoryServiceTest](src/test/java/com/example/agentloop/memory/MemoryServiceTest.java)

**摘要失败后下一轮从哪里恢复**　`failedSummaryKeepsBothFieldsAndRetriesFromTheSamePointNextRun` 覆盖非法 JSON、`tool_call`、超长摘要和传输超时。每种失败都保留先前摘要与覆盖 ID，分别记录 `summary_parse_failed`、`summary_not_final`、`summary_too_long` 或 `summary_transport_failed`，不写成功对话消息。下一个独立请求再次获得相同的未覆盖轮次并成功推进。`rollsBackSummaryAndCoverageTogetherWhenTheMemoryRecordCannotCommit` 用 SQLite 触发器模拟记录插入失败，正文和覆盖 ID 一起回滚，失败轨迹独立保存。`staleSummaryCannotOverwriteAnotherRequestsProgressDuringModelCall` 在模型调用期间先提交另一个摘要，旧请求通过条件更新得到 `summary_conflict`，不能覆盖新的位置。[SessionRepository](src/main/java/com/example/agentloop/repository/SessionRepository.java) · [MemoryCallRepository](src/main/java/com/example/agentloop/repository/MemoryCallRepository.java)

**预算内边界、多窗口和摘要后的超限**　`includesSupplementaryCharactersAtTheExactBudgetWithoutCompression` 用 `𠮷` 填满精确码点预算，说明 Java 的 UTF-16 `String.length()` 不适合该预算；等于上限时不摘要。`windowsWithMatchingRunIdsCompressIndependentlyAndRespectConfiguredRetention` 给两个窗口使用相同的示例运行 ID，分别检查它们得到自己的摘要与覆盖位置。若最近轮、当前输入或本轮结果仍超限，Runtime 返回 `context_too_long`，不再生成第二份摘要或发起下一次决策；`aSecondOverflowAfterAToolStopsBeforeAnotherSummaryOrDecision`、`successfulSummaryThatStillExceedsTheBudgetStopsBeforeTheDecision` 和 `formatCorrectionCountsTowardsTheBudgetAndStaysInTheDecision` 分别覆盖后续工具事件、压缩后仍超限及格式纠错消息的长度。[AgentRuntime](src/main/java/com/example/agentloop/agent/AgentRuntime.java) · [MemoryServiceTest](src/test/java/com/example/agentloop/memory/MemoryServiceTest.java)

**脱敏的码点对照**　`compressesOldToolResultsAndKeepsTwoRecentTurns` 将决策预算设为 1,950。压缩前总长 1,971。系统提示 570，工具定义 1,073，首轮完整消息（包括工具请求和 `126` 结果）275，第二轮 29，第三轮 9，第四轮 10，当前输入 5。摘要压缩前两轮并生成 26 码点摘要后，系统和工具 1,643、摘要 26、近期两轮 19、当前输入 5，总长 1,693。摘要模型请求长 518 码点。测试核对模型快照和数据库里的长度、消息范围与摘要覆盖 ID。[压缩对照测试](src/test/java/com/example/agentloop/memory/MemoryServiceTest.java)

**第 09 步验证结果**　JDK 21.0.10、Maven 3.9.16。`JAVA_HOME='/Applications/IntelliJ IDEA.app/Contents/jbr/Contents/Home' mvn -o -Dtest=MemoryServiceTest test` 通过 15 项，失败、错误、跳过各 0 项。`JAVA_HOME='/Applications/IntelliJ IDEA.app/Contents/jbr/Contents/Home' mvn -o -Dtest=MemoryServiceTest,AgentRuntimeTest,ToolFollowUpTest,SessionServiceTest test` 通过 47 项，`JAVA_HOME='/Applications/IntelliJ IDEA.app/Contents/jbr/Contents/Home' mvn -o test` 通过全部 103 项，失败、错误、跳过各 0 项。`git diff --check` 通过。

## 第 10 步 · 从 HTTP 入口验证窗口归属与工具追问

**实际提示词**

我希望从 HTTP 入口也能复现双窗口场景。Controller 负责请求校验、获取用户身份和响应映射，AgentRuntime 负责决定下一次模型调用或工具执行。

用 @RestController 实现 SessionController，提供 POST /sessions、POST /sessions/{sessionId}/messages、GET /sessions/{sessionId}/messages。请求和响应 DTO 用 record 表示。创建时返回 session_id，发送成功时返回 answer 和可用于定位 trace 的 run_id。明确 Jackson 的字段映射。引入 spring-boot-starter-validation，用 @Valid 和 @NotBlank 校验消息。通过 @RestControllerAdvice 为无效输入、无权访问、会话不存在、协议失败和工具超限映射 HTTP 状态和错误码。通过可替换的 CurrentUserProvider 获取 userId。若尚未接入登录系统，演示环境由服务端配置固定用户，测试中用替代实现切换 Alice 和 Bob。写明身份来源假设。消息正文只接收业务输入。创建 Session 时绑定当前用户。访问已有 Session 时先校验归属，再读取上下文或调用模型。在 SessionControllerTest 中用 @SpringBootTest、@AutoConfigureMockMvc、FakeLlmClient 和临时 SQLite 跑通创建、聊天、追问和读取历史。保留真实的 AgentRuntime 和存储层。验证双窗口隔离、异用户读写、无效输入和超限。输入或归属校验失败时，模型调用次数和新增消息数都应为零。工具超限时，用响应里的 run_id 查到对应失败轨迹。

**AI 协助实现**　`SessionController` 创建窗口时返回 201 和 `session_id`。发送消息时把服务端用户 ID、路径中的窗口 ID 和正文中的 `message` 交给 `AgentRuntime.run`，成功返回 200、`answer` 和 `run_id`。读取历史时调用 `SessionService.history`，按保存顺序返回每条消息的 `role`、`content` 和 `run_id`。MockMvc 测试在 Spring 容器中使用真实工具与临时 SQLite，模型包装器在每次调用入口检查事务状态为 `false`。[SessionController](src/main/java/com/example/agentloop/controller/SessionController.java) · [SessionControllerTest](src/test/java/com/example/agentloop/controller/SessionControllerTest.java)

**谁确认当前用户**　演示环境所有请求共用 `agent.demo-user-id`，默认 `demo-user`，服务端可用 `AGENT_DEMO_USER_ID` 覆盖。接入登录后，认证层确认身份，`CurrentUserProvider` 从当前请求的认证结果取用户 ID。初次装配时演示和测试两个实现同时匹配，改用 `@Fallback` 后测试实现优先。`bindsEachSessionToTheProviderAndRejectsBothForeignReadsAndWrites` 切换到 Bob 后，即使请求头携带 Alice，读写 Alice 的窗口均返回 403 `session_forbidden`。`requireOwned` 先按用户和窗口查找，未命中时只查询窗口是否存在，缺失返回 404 `session_not_found`。区分这两种状态会让调用者知道该窗口 ID 是否存在。[演示身份配置](src/main/java/com/example/agentloop/controller/DemoIdentityConfiguration.java) · [应用配置](src/main/resources/application.yml) · [SessionService](src/main/java/com/example/agentloop/session/SessionService.java) · [SessionRepository](src/main/java/com/example/agentloop/repository/SessionRepository.java)

**哪些无效输入会进入模型**　最初的参数化测试中，Jackson 把数字和布尔值转成了字符串，另有三条含 `user_id`、`session_id` 或 `role` 的请求因额外字段被忽略而进入 Fake。`SendMessageRequest.fromJson` 改为先检查唯一字段 `message` 的原始类型，再由 `@Valid` 和 `@NotBlank` 校验空白。错误 DTO 显式映射 `error_code`。`rejectsInvalidBodiesBeforeCallingTheModelOrWritingMessages` 的 10 种输入均返回 400 `invalid_input`。输入和归属校验失败的测试都检查 Fake 快照为空，SQLite 消息数增量为 0。[请求 DTO](src/main/java/com/example/agentloop/controller/SessionController.java) · [异常映射](src/main/java/com/example/agentloop/controller/ApiExceptionHandler.java)

**如何从 HTTP 响应追到 126**　`followsUpOnTheToolResultInAAndReadsAnEmptyTodoListInB` 将测试上限设为 2。A 第一轮只回复「算好了」。最初批量转换快照时泛型推断导致编译失败，改为直接检查 `ChatMessage`，只解析匹配的工具结果。第 3 份快照按 `tool` 角色、首轮响应的 `run_id` 和步骤号 1 定位到唯一一条计算器结果，值为 126。第 4 份含本轮计算结果 130，第 5 份含新增待办「复核 130」。B 首次输入只有两条系统消息和当前问题，查询结果为 `items=[]`。GET 返回 A 的 4 条消息和 B 的 2 条消息，逐条核对角色、原文与运行 ID。[双窗口测试](src/test/java/com/example/agentloop/controller/SessionControllerTest.java)

**第三个工具请求执行了吗**　`findsTheRejectedThirdToolByTheRunIdInTheHttpError` 从 429 响应取 `run_id`，在 Alice 的窗口查到前两步计算结果 126、130。第三步记录 `todo` 和 `tool_limit_exceeded`，`execution` 为空，待办与消息均为 0 条。`returnsAProtocolFailureOnlyAfterTheRepairFails` 先收到缺少 `answer` 的输出，再收到坏 JSON，轨迹依次记录 `$.answer` 和 `$`，返回 502 `output_parse_failed`。模拟传输超时则只记录一步 `not_parsed`，返回 502 `model_transport_failed`。[异常映射](src/main/java/com/example/agentloop/controller/ApiExceptionHandler.java) · [轨迹查询](src/main/java/com/example/agentloop/repository/TraceRepository.java) · [HTTP 测试](src/test/java/com/example/agentloop/controller/SessionControllerTest.java)

**第 10 步验证结果**　JDK 21.0.10、Maven 3.9.16。`mvn -o -Dtest=SessionControllerTest test` 通过 16 项，`mvn -o test` 通过全部 119 项，失败、错误、跳过各 0 项。`git diff --check` 通过。

## 第 11 步 · 从 Chat Completions 请求体核对工具结果与历史来源

**实际提示词**

我把真实模型联调放在这里，是想先让循环、工具、记忆都有稳定的回归用例。这样接入时可以集中核对请求格式、响应转换和超时处理。

用 Spring RestClient 实现兼容 Chat Completions 的 OpenAiCompatibleClient，通过 LlmClient 接口注入。用 @ConfigurationProperties 绑定环境变量 LLM_BASE_URL、LLM_MODEL 和 LLM_API_KEY，API 密钥只从环境变量读取。.env.example 只放变量名和占位值。启用真实客户端时检查必填配置，测试配置使用 FakeLlmClient。

沿用第 02 步的 JSON 文本协议。ContextBuilder 负责把工具定义加入系统提示一次。客户端把整份 List<ChatMessage> 转成服务支持的消息，历史工具调用和结果编码成带明确来源的消息文本。验证第二次 HTTP 请求体里确实有计算器结果，特别检查只存在于本地 metadata 的字段能否传达给模型。客户端提取 choices[0].message.content，OutputParser 负责解析其中的 AgentOutput。配置连接与读取超时，处理非成功状态、空响应和缺字段。错误和日志只保留排错所需的信息。

在 OpenAiCompatibleClientTest 中把 MockRestServiceServer 绑定到构造客户端所用的 RestClient.Builder，离线验证请求体、响应提取及错误映射。再运行已有测试。另给出一次可选的真实模型冒烟验证步骤，单独标明它的实际执行状态。

**AI 协助实现**　新增 `OpenAiCompatibleClient` 及条件装配、环境变量绑定和离线测试。`LLM_ENABLED=true` 时，Spring 通过 `LlmClient` 注入兼容客户端。`chat` 在含版本路径的基础地址后追加 `/chat/completions`，每次发送一次 `stream=false` 的 POST。默认使用本地 Ollama，业务回归测试注入 `FakeLlmClient`。`ContextBuilder` 已按顺序生成系统提示和一份工具定义，兼容客户端按原顺序发送全部消息。[兼容客户端](src/main/java/com/example/agentloop/llm/OpenAiCompatibleClient.java) · [Spring 装配](src/main/java/com/example/agentloop/llm/OpenAiCompatibleClientConfiguration.java) · [本地 Ollama](src/main/java/com/example/agentloop/llm/OllamaClientConfiguration.java) · [ContextBuilder](src/main/java/com/example/agentloop/agent/ContextBuilder.java)

**仅在普通属性中填写密钥能否启动**　启用时校验基础地址、模型名、密钥和正的超时时间。构建 Bearer 头前核对绑定值与系统环境变量 `LLM_API_KEY`。`ordinarySpringPropertiesCannotSupplyTheApiKey` 只给 `llm.api-key` 时启动失败，异常栈中没有占位密钥。连接与读取超时默认分别为 5 秒和 120 秒，配置测试将它们改为 750 毫秒和 8 秒并核对绑定值。关闭兼容客户端时，测试可在无密钥环境下直接注入 Fake。[配置属性](src/main/java/com/example/agentloop/llm/OpenAiCompatibleProperties.java) · [应用配置](src/main/resources/application.yml) · [环境变量示例](.env.example) · [配置测试](src/test/java/com/example/agentloop/llm/OpenAiCompatibleConfigurationTest.java)

**第二次请求里的 126 来自哪里**　`OpenAiCompatibleClientTest` 在 Spring 容器中启用生产客户端，在同一个 `RestClient.Builder` 构建前绑定 `MockRestServiceServer`。`sendsTheCalculationInTheSecondRequestAndReplaysItFromSQLite` 用临时 SQLite 和真实计算器执行 `18 * 7`。A 的前两份请求分别有 3、5 条消息。第二份新增一对调用与结果，测试解析第 5 条消息的 `content`，逐项核对 `tool_name=calculator`、`result.status=success`、`result.data.value=126` 和来源。第一轮只答「算好了」。A 追问时第 3 份请求的 7 条消息中，SQLite 回放的调用与结果逐条等于前一份。B 同问时第 4 份只有两条系统消息与当前问题。这样即使系统示例中也有 126，丢失工具结果仍会导致测试失败。[请求体与双窗口测试](src/test/java/com/example/agentloop/llm/OpenAiCompatibleClientTest.java)

**哪些本地字段能传达给模型**　初次测试暴露了直接发送本地 `tool` 角色和透传整份 `metadata` 的问题。JSON 文本协议没有原生 `tool_call_id`，调用由 `assistant` 携带，结果由 `user` 携带，正文的 `type` 和 `source.role` 标明原始事件类型和角色。客户端从 `metadata` 取 `run_id` 与 `step_number` 放入 `source`，同一步的调用和结果共用这两个值。`exposesOnlyTheTwoSourceFieldsFromLocalMetadata` 验证 `private_note` 留在本地，重新编码后仍保留 34 位小数。当前码点预算按本地消息正文估算，客户端追加的来源字段会增加实际发送长度。[消息转换](src/main/java/com/example/agentloop/llm/OpenAiCompatibleClient.java) · [码点估算](src/main/java/com/example/agentloop/model/ChatMessage.java)

**缺少 answer 与缺少 content 分别由谁处理**　`leavesMissingAnswerForTheRuntimeToRepair` 收到合法 HTTP 响应，`content` 中的 `final` 缺少 `answer`。`OutputParser` 抛出路径为 `$.answer` 的异常，`AgentRuntime` 追加纠错消息。第二次请求返回完整 `final`，两步轨迹对应一次 `saveTurn`，历史共两条。`stopsBeforeParsingWhenContentIsNull` 将 `content` 设为 `null`，一次请求后留下 `not_parsed` 和 `model_transport_failed`，格式修正与历史写入均为零。[OutputParser](src/main/java/com/example/agentloop/agent/OutputParser.java) · [AgentRuntime](src/main/java/com/example/agentloop/agent/AgentRuntime.java) · [响应测试](src/test/java/com/example/agentloop/llm/OpenAiCompatibleClientTest.java)

**网关异常如何复现**　首轮用例发现 302 被当作成功，超时也落入通用错误。改为拒绝所有非 2xx 状态并识别连接与读取超时。后续测试用一个合法响应后跟 `{}` 复现多余 JSON 被忽略，用缺失 `Content-Type` 的 UTF-8 响应复现「算好了」乱码。改为读取响应字节，由 Jackson 校验单一 JSON 值。复测覆盖 302、401、429、503、超时、I/O 异常、空响应、缺字段和两种解析边界。异常仅保留状态码或简短类别，测试检查异常消息和底层异常均未暴露密钥、请求或响应正文。[兼容客户端测试](src/test/java/com/example/agentloop/llm/OpenAiCompatibleClientTest.java)

**可选真实模型冒烟**　本次未执行。自动化验证使用模拟 HTTP。可将 `LLM_BASE_URL` 指向本地 Ollama 的 `/v1`，配置模型和环境变量密钥后启用兼容客户端。通过 `POST /sessions` 创建窗口，发送「请调用 calculator 计算 18 × 7，算好后只回复‘算好了’」，用响应 `run_id` 联查 `traces` 和 `trace_details`，核对计算结果 126 和结束原因 `final`。[HTTP 入口](src/main/java/com/example/agentloop/controller/SessionController.java) · [轨迹表](src/main/resources/schema.sql)

**第 11 步验证结果**　JDK 21.0.10、Maven 3.9.16。`mvn -o -Dtest=OpenAiCompatibleClientTest,OpenAiCompatibleConfigurationTest test` 通过 33 项，`mvn -o test` 通过全部 152 项，失败、错误、跳过各 0 项。`git diff --check` 通过。

## 第 12 步 · 默认配置能否查天气、记待办并在重启后续聊

**实际提示词**

README（运行方式、系统设计、memory 的召回时机与放置方式说明）补全

题目节选：用户 A 开了窗口 1：让 Agent 查天气记待办。用户 A 开了窗口 2：让 Agent 写周报记待办。这两个窗口应该是独立的session，用户A可以随时接着窗口1/2和继续聊，彼此不会影响。最大轮次限制。

核对是否完成完整

你直接告诉我怎么完成我自己去完成

你来完成吧

**为什么原来的测试全过，默认启动却会失败**　原双窗口用例把工具上限设为 2。用同一组模拟模型响应通过 HTTP 发起「查上海周五的模拟天气，并记下带伞」，原默认上限 1 只允许执行 `search`。第二步 `todo` 被拒绝，返回 429 `tool_limit_exceeded`，数据库有 0 条待办。上限调到 2 后返回 200，写入 1 条「带伞」和 2 条问答消息。现在 `alternatingWindowsRecallTheirOwnWeatherAndReportTodos` 使用应用默认配置，检查窗口 A 的 `search → todo → final`、窗口 B 的 `todo → final` 和两个窗口各自的追问结果。[双窗口测试](src/test/java/com/example/agentloop/agent/ToolFollowUpTest.java)

**AI 协助实现**　沿用本地设置的 3 次工具额度，修正 `max-stepts` 的拼写，给 `AgentRuntimeProperties` 增加正整数 `maxSteps` 并在主循环组装上下文前检查。每条用户消息默认允许 5 次模型决策，包含格式修正后的重试。`stopsBeforeTheThirdDecisionEvenWithToolBudgetLeft` 设置工具额度 3、决策上限 2，断言两次实际工具执行、两次模型调用，第 3 步只记录 `step_limit_exceeded`。`acceptsAnAnswerOnTheLastStepAfterATool` 验证第 2 步返回 `final` 可以保存完整问答。HTTP 测试用计算、格式错误、再次计算耗尽 3 步，通过 429 响应的 `run_id` 查到第 4 步为 `not_parsed`。[配置](src/main/resources/application.yml) · [主循环](src/main/java/com/example/agentloop/agent/AgentRuntime.java) · [边界测试](src/test/java/com/example/agentloop/agent/AgentRuntimeTest.java) · [HTTP 测试](src/test/java/com/example/agentloop/controller/SessionControllerTest.java)

**真实模型会怎样续聊**　使用本机 Ollama 的 `qwen3.5:9b-mlx`、临时 SQLite 文件和默认运行额度，通过 HTTP 交替向两个窗口发送 6 条消息。A 依次调用 `search` 和 `todo`，B 写周报并调用 `todo`，两个窗口分别查到「带伞」和「提交周报」。B 有一次将「本周」复述成「上周」。重启应用后复用原来的两个 `session_id` 各追问一次，A 答出上海和带伞，B 答出本周完成接口联调和提交周报。8 次发消息均返回 200，每个窗口有 8 条历史消息和 1 条待办。天气来自本地模拟资料。[运行与记忆说明](README.md)

**第 12 步验证结果**　JDK 21.0.10、Maven 3.9.16。先写边界用例时 `maxSteps()` 和双参数构造器尚缺，测试编译失败。实现后 `mvn -o -Dtest=AgentRuntimeTest,ToolFollowUpTest,SessionControllerTest test` 通过 48 项。`mvn -Dtest=AgentRuntimeTest,ToolFollowUpTest test` 通过 31 项，`mvn test` 与 `mvn -o test` 各通过 157 项，失败、错误、跳过各 0 项。
