# Little Agent

[![CI](https://github.com/HH112-ux/little-agent/actions/workflows/ci.yml/badge.svg)](https://github.com/HH112-ux/little-agent/actions/workflows/ci.yml)
[![Java 21](https://img.shields.io/badge/Java-21-orange.svg)](https://openjdk.org/projects/jdk/21/)
[![Spring Boot 3.5](https://img.shields.io/badge/Spring%20Boot-3.5-6DB33F.svg)](https://spring.io/projects/spring-boot)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

一个用 Java 21、Spring Boot 和 SQLite 实现的最小可用 Agent。用户通过 HTTP 创建会话、发送消息，模型可以直接回答，也可以调用计算器、检索本地资料、管理待办。每个会话独立保存对话、工具结果和摘要。

假设用户让 Agent 算 `18 × 7`，要求只回复「算好了」。下一轮用户说「把刚才的结果加 4，记成一条待办」。Agent 如何拿到 `126`？下面的示例可以复现这两轮对话，并检查 `126` 在第二轮模型输入中的位置。

## 运行方式

在项目根目录执行命令。准备 JDK 21 和 Maven 3.9.x，将 `JAVA_HOME` 指向 JDK 21，用 `mvn -v` 确认 Maven 实际使用的 Java 版本。应用启动时会自动在工作目录创建 `agent-loop.db` 并初始化表结构。[启动配置](src/main/resources/application.yml) · [表结构](src/main/resources/schema.sql)

### 无密钥复现两轮对话

```sh
mvn -Dtest=ToolFollowUpTest test
```

测试用 `FakeLlmClient` 固定模型输出，使用真实工具和临时 SQLite 文件。`recallsTheCalculatorResultExactlyOnceAfterRestart` 在第一轮后重建 Spring 容器，复用数据库，检查第二轮首次模型输入中恰好有一条上轮计算结果 `126`。随后，窗口 A 写入一条「复核 130」，同一用户在窗口 B 查到空列表。[ToolFollowUpTest](src/test/java/com/example/agentloop/agent/ToolFollowUpTest.java)

运行全部测试用 `mvn test`。Maven 依赖和插件缓存齐全后，可以用 `mvn -o test` 离线运行。

### 选择模型并启动服务

**本地 Ollama（默认）**。启动 Ollama 应用或在单独的终端运行 `ollama serve`。默认地址为 `http://127.0.0.1:11434`，默认模型为 `qwen3.5:9b-mlx`。用 `ollama list` 查看已安装的模型，按需设置 `OLLAMA_BASE_URL` 和 `OLLAMA_MODEL`。例如，使用本地的 `qwen3:4b` 时可这样配置。

```sh
ollama pull qwen3:4b
export LLM_ENABLED=false
export OLLAMA_MODEL=qwen3:4b
```

**兼容 Chat Completions 的服务**。在启动应用的终端或 IDE 中设置环境变量 `LLM_API_KEY`，并把下面的地址和模型名替换为服务商提供的值。客户端会在基础地址后追加 `/chat/completions`。连接和读取超时分别由 `LLM_CONNECT_TIMEOUT`、`LLM_READ_TIMEOUT` 控制，默认值为 `5s` 和 `120s`。应用从环境变量读取密钥，`.env.example` 仅提供配置示例。[环境变量示例](.env.example)

```sh
export LLM_ENABLED=true
export LLM_BASE_URL=https://example.invalid/v1
export LLM_MODEL=example-model
```

选好一种模型后，在同一终端启动。默认配置允许每条用户消息触发最多 3 次工具调用和 5 次模型决策，足够完成下面的演示。

```sh
mvn spring-boot:run
```

### 通过 HTTP 验证会话隔离

在另一个终端运行以下命令，需要 `curl` 和 `jq`。两次 `POST /sessions` 分别创建窗口 A 和 B，返回 HTTP 201 和服务端生成的 `session_id`。

```sh
base=http://127.0.0.1:8080
a=$(curl -fsS -X POST "$base/sessions" | jq -er '.session_id')
b=$(curl -fsS -X POST "$base/sessions" | jq -er '.session_id')

ask() {
  curl -sS "$base/sessions/$1/messages" \
    -H 'Content-Type: application/json' -d "$2" | jq .
}

ask "$a" '{"message":"请调用 calculator 计算 18 × 7，算好后只回复“算好了”。"}'
ask "$a" '{"message":"用 calculator 把刚才的结果加 4，再用 todo 新增一条待办，标题为“复核 ”加上计算结果。"}'
ask "$b" '{"message":"请用 todo 列出当前窗口的待办。"}'
curl -fsS "$base/sessions/$a/messages" | jq .
```

`POST /sessions/{session_id}/messages` 只接受一个非空字符串字段 `message`，成功时返回 `answer` 和 `run_id`。按示例完成工具调用后，A 的待办为「复核 130」，B 的列表为空。真实模型选择的动作和措辞可能变化，固定步骤见上面的回归测试。

`GET /sessions/{session_id}/messages` 按时间顺序返回完整问答，每条含 `role`、`content` 和 `run_id`。两轮成功后，A 的 `messages` 有四条。要检查工具结果，用响应中的 `run_id` 查询执行轨迹。[SessionController](src/main/java/com/example/agentloop/controller/SessionController.java)

## 系统设计

一个 Session 对应一个对话窗口。用户每发送一条消息，`AgentRuntime.run` 就创建一个 `run_id`。同一轮中的多次模型调用和工具执行共用这个 ID，按 `step_number` 排序。

```mermaid
flowchart TD
    HTTP[SessionController] -->|当前用户、窗口、消息| Run[AgentRuntime.run]
    Run -->|校验归属，读取历史快照| Build[ContextBuilder]
    Build -->|超预算且有可压缩的旧轮次| Memory[MemoryService]
    Memory -->|更新摘要后重新组装| Build
    Build -->|预算内| Model[LlmClient.chat]
    Model --> Parse[OutputParser]
    Parse -->|tool_call| Tool[ToolExecutor 校验并执行]
    Tool -->|追加调用和结果| Build
    Parse -->|首次格式错误，追加纠错提示| Build
    Parse -->|final| Save[保存问答和最终轨迹，返回答复]
```

**身份与隔离**。`CurrentUserProvider` 提供 `user_id`。演示环境所有 HTTP 请求共用 `AGENT_DEMO_USER_ID`，默认是 `demo-user`。接入登录时由该接口读取认证身份。`SessionService` 先校验归属，历史、摘要、轨迹和待办都按 `(user_id, session_id)` 隔离。工具从 `ExecutionContext` 获取归属。[身份配置](src/main/java/com/example/agentloop/controller/DemoIdentityConfiguration.java) · [SessionService](src/main/java/com/example/agentloop/session/SessionService.java)

**并发与事务**。Spring 单例 `AgentRuntime` 共享依赖和配置，每次 `run` 单独保存历史快照、本轮事件和计数器。模型调用在事务外执行。收到 `final` 后，用户消息、答复和最终轨迹在一个短事务内提交。`todo` 写入有独立事务，后续模型调用失败时，已提交的待办仍然存在，可通过该轮轨迹核对。[AgentRuntime](src/main/java/com/example/agentloop/agent/AgentRuntime.java) · [TodoTool](src/main/java/com/example/agentloop/tool/impl/TodoTool.java)

### 模型协议与工具

模型每次返回一个 JSON 对象。`tool_call` 请求执行工具，`final` 结束本轮。`reasoning_summary` 是一句可公开的决策说明，最多 80 个 Unicode 码点。[系统提示](src/main/java/com/example/agentloop/agent/SystemPrompt.java) · [OutputParser](src/main/java/com/example/agentloop/agent/OutputParser.java)

```json
{"type":"tool_call","tool_name":"calculator","arguments":{"expression":"18 * 7"},"reasoning_summary":"需要计算乘积"}
```

```json
{"type":"final","answer":"算好了","reasoning_summary":"已取得计算结果"}
```

`ToolRegistry` 用每个工具的同一份 JSON Schema 生成模型可见的定义和本地校验器。所有工具都拒绝额外字段。[ToolRegistry](src/main/java/com/example/agentloop/tool/ToolRegistry.java) · [ToolExecutor](src/main/java/com/example/agentloop/tool/ToolExecutor.java)

| 工具 | `arguments` 示例 | 参数约束与行为 |
| --- | --- | --- |
| `calculator` | `{"expression":"126 + 4"}` | `expression` 为 1 至 256 个字符的字符串，支持十进制四则运算、正负号和括号。 |
| `search` | `{"query":"上海 天气"}` | `query` 为 1 至 200 个字符的字符串，检索固定本地资料，天气为模拟数据。 |
| `todo` | `{"action":"add","title":"复核 130"}` | `add` 需要非空白 `title`，`list` 只传 `action`，`complete` 还需正整数 `todo_id`。 |

### 每条用户消息的执行上限

每条用户消息开始一个新的 `run`，两项计数从零开始。查天气并记录待办时，模型依次返回 `search → todo.add → final`，共用 3 次决策、2 次工具额度。

| 配置项 | 默认值 | 计数规则 | 达到上限后 |
| --- | ---: | --- | --- |
| `agent.runtime.max-tool-calls` | 3 | 每受理一个工具请求计一次，包括未知工具、参数校验失败和执行异常 | 模型仍可返回 `final`。再次请求工具会收到 HTTP 429 `tool_limit_exceeded` |
| `agent.runtime.max-steps` | 5 | 主循环每请求模型决策一次计一步，包含格式修正后的重试。摘要调用单独计数 | 最后一步可以返回 `final`。若需继续，Runtime 在组装下一步上下文前返回 HTTP 429 `step_limit_exceeded` |

格式修正每轮最多一次。若 `max-steps=2`，模型连续两次调用工具，两个工具都可能已执行。第 3 步只记录 `not_parsed` 和 `step_limit_exceeded`。可用错误响应中的 `run_id` 核对已完成的操作。[按 run_id 排查请求](#按-run_id-排查请求)

## Memory 的召回与放置

**每轮开始读取一次历史，每次模型决策前重新组装消息。** 召回范围由当前用户、窗口和摘要覆盖位置决定。只要预算允许，模型就能看到摘要尚未覆盖的所有完整轮次。

### 什么时候读取

1. 归属校验通过后，`ContextBuilder.start` 取得会话摘要和 `summary_through_message_id`。`MessageRepository.uncoveredTurns` 按 `run_id` 配对用户消息与最终答复，按答复的 `message_id` 从早到晚排列。只有完整问答才能进入历史。
2. `TraceRepository.toolStepsByRun` 按这些轮次的 `run_id` 读取带结果的工具步骤。每个步骤按 `step_number` 还原为一对调用和结果，放回原轮次的提问和答复之间。历史工具只重放记录。
3. 同一轮继续调用工具或修正格式时，`Request.build` 复用历史快照，把新事件追加在当前用户输入之后，再检查预算。下一条用户消息到达时，服务重新从 SQLite 读取已提交的历史。

[ContextBuilder](src/main/java/com/example/agentloop/agent/ContextBuilder.java) · [MessageRepository](src/main/java/com/example/agentloop/repository/MessageRepository.java) · [TraceRepository](src/main/java/com/example/agentloop/repository/TraceRepository.java)

### 放在模型输入的哪里

| 顺序 | 内部消息角色 | 内容与来源 |
| --- | --- | --- |
| 1 | `system` | 系统提示和输出协议 |
| 2 | `system` | 当前可用工具及参数 Schema |
| 3 | `system` | `sessions.summary` 非空时加入一条「会话摘要」 |
| 4 | `user → (assistant → tool) × N → assistant` | 按轮重放历史提问、工具调用与限长结果、最终答复，纯对话时 N 为 0 |
| 5 | `user` | 当前用户输入，仅出现一次 |
| 6 | `assistant → tool` 或 `system` | 本轮已经发生的工具事件或格式纠错提示，按发生顺序追加 |

以窗口 A 的第二轮为例，回归测试记录了三次决策输入。第一轮的最终答复只有「算好了」，计算结果来自历史 `tool_result` 的 `result.data.value`。

| 第几次决策 | 输入条数 | 这次模型能读到什么 |
| --- | ---: | --- |
| 1 | 7 | 两条系统消息、上轮提问、`calculator(18 * 7)`、结果 `126`、答复「算好了」、当前追问 |
| 2 | 9 | 追加本轮 `calculator(126 + 4)` 和结果 `130` |
| 3 | 11 | 再追加 `todo.add` 和已写入「复核 130」的结果，模型可以返回 `final` |

系统提示的协议示例也含有 `126`。测试通过上一轮 `run_id`、步骤号和结果字段定位数据来源。Ollama 沿用表中的角色。兼容 Chat Completions 的客户端把 `tool` 结果编码为 `user` 角色的 JSON 文本，并在调用和结果的 `source` 中标注原角色、轮次和步骤号。[OpenAiCompatibleClient](src/main/java/com/example/agentloop/llm/OpenAiCompatibleClient.java)

### 什么时候压缩

每次决策前，`Request.build` 汇总所有消息正文的 Unicode 码点数，包括提示词、工具定义、工具结果和纠错提示。这个值用于估算长度，实际 token 数取决于模型的分词方式。工具返回后也可能首次超出预算。

| `agent.memory` 下的配置项 | 默认值 | 用途 |
| --- | ---: | --- |
| `context-budget-code-points` | 16000 | 决策输入上限，恰好达到上限时直接调用模型 |
| `retained-turns` | 2 | 压缩时保留最近两轮完整原文 |
| `max-summary-request-code-points` | 12000 | 单次摘要请求上限，包含摘要提示词、旧摘要和入选轮次 |
| `max-summary-code-points` | 1200 | 新摘要正文上限 |

超出预算时，每个 `run` 最多尝试一次压缩。`MemoryService` 留出最近的完整轮次，从最早未覆盖的一轮开始连续选取，遇到放不下的一轮就停止。它用独立的模型请求合并旧摘要和选中的完整问答及工具事件。当前输入和本轮事件留在决策请求里。

摘要成功后，服务在同一事务中写入 `sessions.summary`、最后一条被覆盖答复的 `message_id` 和 `memory_calls` 记录。重新组装时，摘要放在工具定义之后，已覆盖的原文从模型输入中移除，历史接口仍能查到全部问答。摘要失败时保留旧覆盖位置。若没有可压缩的轮次或重组后仍超预算，本轮返回 HTTP 422 `context_too_long`。

```sh
mvn -Dtest=MemoryServiceTest test
```

`compressesOldToolResultsAndKeepsTwoRecentTurns` 将预算设为 1950 个码点。四轮历史中，前两轮连同工具结果进入摘要，后两轮保留原文。测试会打印压缩前后的长度，并断言下一次决策输入的消息顺序和数据库中的覆盖位置。[MemoryService](src/main/java/com/example/agentloop/memory/MemoryService.java) · [MemoryServiceTest](src/test/java/com/example/agentloop/memory/MemoryServiceTest.java)

## 按 run_id 排查请求

在项目根目录运行 `sqlite3 agent-loop.db`，把查询中的两个占位值替换为 HTTP 返回的窗口 ID 和轮次 ID。第一轮预期能看到 `calculator` 的结果和下一步的 `final`。

```sql
SELECT t.step_number, t.parse_status, d.tool_name, d.result_json, t.end_reason
FROM traces AS t
LEFT JOIN trace_details AS d USING (user_id, session_id, run_id, step_number)
WHERE t.user_id = 'demo-user' AND t.session_id = '<session_id>' AND t.run_id = '<run_id>'
ORDER BY t.step_number;
```

HTTP 400 `invalid_input`、403 `session_forbidden`、404 `session_not_found` 发生在创建 `run_id` 之前。运行中的错误会返回 `run_id`。遇到 HTTP 502 时，`model_transport_failed` 表示模型服务请求或响应读取失败，`output_parse_failed` 表示模型修正一次后仍未满足输出协议。[ApiExceptionHandler](src/main/java/com/example/agentloop/controller/ApiExceptionHandler.java)
