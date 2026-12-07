# 退款 Agent Loop 实现方案

> 状态：方案已获批准，首版代码已实现；启动与联调方式见第 16 节。
>
> 日期：2026-10-27。
>
> 第 1—15 节保留审查方案，第 16 节记录首版实际落地和联调方式。后续增强项仍按文中范围逐步推进。

## 1. 目标与范围

新增退款 Agent，以两个工具验证完整的显式 Agent Loop：模型决策、工具策略检查、自动执行、人工审核、状态持久化、checkpoint 和恢复。

已确认的业务范围：

- Tool 1：查询课程具体信息，普通查询工具，满足校验条件后自动执行。
- Tool 2：生成预退款草稿或确认信息，执行前必须由管理员或客服审核。
- 审核通过后只生成草稿，不提交真实退款申请，不调用支付退款接口。
- 审核拒绝后明确告知用户，不在同一次运行中反复申请执行相同预退款动作。
- 审核等待期间可以结束 HTTP 请求、释放线程；服务重启后仍能读取待审核任务并恢复。

第一版沿用现有 Java、Spring AI 和 MySQL 技术栈，自行实现小型运行器，不新增图执行框架，不将所有现有 Agent 同时迁移。

## 2. 当前项目基础与接入位置

当前依赖声明为 Spring AI `1.0.0`、Spring AI Alibaba `1.0.0.2`。

| 现有位置 | 当前能力 | 本方案的处理 |
| --- | --- | --- |
| `AgentServiceImpl` | 路由后选择一个业务 Agent | 后续增加 `REFUND` 分类；恢复不重新路由 |
| `AbstractAgent` | 组装提示词、记忆、本地工具和 MCP 工具，返回流响应 | 旧 Agent 保持现有执行路径，退款路径交给显式运行器 |
| `CourseTools` | 本地 `queryCourseById` 工具 | 复用课程查询能力 |
| `McpToolRegistry` | 按 Agent 筛选 MCP 回调 | 保留现有职责；通用注册器负责合并本地与远程工具，退款首版只需两个本地工具 |
| `MessageUtil` | 序列化工具调用和工具响应消息 | 可参考或复用无副作用的消息转换部分，运行快照独立保存 |
| `ChatEventVO` | 文本、参数、错误、结束事件 | 增加运行状态和审核事件，保留旧事件含义 |
| `SystemPromptConfig` | 从 Nacos 加载并动态刷新提示词 | 新增退款提示词配置；运行开始时冻结本次使用的提示词快照 |

当前 `AbstractAgent` 的静态生成状态 Map 无法承担跨请求、跨实例和重启恢复。退款运行状态必须持久化。

现有 `AgentServiceImpl.stop()` 转发到路由 Agent，退款路径需要根据当前用户和活动 `runId` 找到真实运行，不能继续依靠路由 Agent 的停止标记。

## 3. 总体执行结构

```text
RefundAgent
    定义角色、提示词和允许使用的工具
        |
        v
AgentLoopRunner
    管理一次运行的推进、暂停、恢复和结束
        |
        +-- ToolRegistry：提供工具定义和执行元数据
        +-- 模型调用适配：关闭内部自动工具执行
        +-- ToolExecutePolicy：判断当前调用是否允许执行
        +-- ToolExecutor：执行一次已获准的工具调用
        +-- CheckpointStore：保存和加载运行快照
        +-- ApprovalService：创建审核单、接受审核决定
        +-- RunRecoveryService：领取可运行任务、恢复过期执行租约
```

`AgentLoopRunner` 是本项目拟新增的类，不是 Spring AI 内置组件。它可以是 Spring 单例，但每次任务的数据保存在独立 `AgentRun` 中，不放入运行器或 `RefundAgent` 的可变实例字段。

运行器建议提供 `start(...)`、`resume(runId)`、`continueWithInput(...)`、`cancel(runId)` 等应用级入口。接口签名在实现时确定。

```mermaid
flowchart TD
    A[校验用户、会话与订单上下文] --> B[创建运行并保存初始快照]
    B --> C[调用模型：关闭自动工具执行]
    C --> D[保存完整模型响应]
    D --> E{是否包含工具调用}
    E -->|否| F[校验最终回答、追问或异常]
    F --> G[保存状态与结果]
    E -->|是| H[按游标检查当前工具调用]
    H --> I{执行策略}
    I -->|允许| J[记录执行意图并执行工具]
    J --> K[保存结果并推进游标]
    K --> L{本批调用是否处理完}
    L -->|否| H
    L -->|是| M[补齐工具响应消息]
    M --> C
    I -->|需要审核| N[原子保存审核单、等待状态与快照]
    N --> O[结束本次执行，等待外部决定]
    O --> P{管理员或客服决定}
    P -->|通过| Q[持久化批准并恢复原调用]
    Q --> H
    P -->|拒绝| R[记录拒绝并生成对应工具响应]
    R --> K
    I -->|拒绝| R
```

## 4. 两个工具的业务契约

### 4.1 查询课程信息

建议沿用 `queryCourseById(courseId)`，通过 `ToolCallback` 适配执行。

- 执行策略为 `AUTO`。
- 查询参数必须与本次退款订单关联的课程一致。
- 返回真实课程信息；无课程和查询故障分别处理。
- 当前 `CourseInfo.price` 是课程价格，不能作为用户的退款金额。
- 如果要求先查询课程再生成草稿，该前置条件由后端执行策略校验，提示词同时说明。
- 首版不依赖当前 `ToolResultHolder` 静态 Map 恢复运行；关键结果进入运行快照和工具执行记录。

### 4.2 生成预退款草稿

建议工具名为 `prepareRefund`，输入至少包含订单明细标识、退款原因和问题说明。发起用户身份由可信运行上下文提供，不由模型填写。

- 执行策略为 `REQUIRE_APPROVAL`。
- 审核通过前不创建业务草稿。
- 成功返回草稿 ID、订单明细 ID、课程信息、草稿状态和服务端计算的金额等确认信息。
- 金额使用整数分，依据订单实付金额及明确的预退款规则计算，不依据课程标价或模型生成的金额。
- 以服务端生成并提前持久化的 `operationId` 保证同一次调用重复执行时返回同一草稿。
- 不调用现有真实 `applyRefund()`。

当前 `RefundApplyServiceImpl.applyRefund()` 会创建退款申请、更新订单状态，管理员调用时还可能触发异步退款，不能直接用作草稿工具。

### 4.3 订单上下文如何进入运行

建议第一版从订单明细发起，入口携带 `orderDetailId`。服务端验证当前用户与订单的关系，解析 `courseId`，并准备审核所需的只读业务信息。

普通聊天缺少订单信息时进入 `WAITING_INPUT`，补充后继续同一个运行。不要让模型凭课程名称猜测订单，也不要自行选择用户的一笔购买记录。

订单查询、归属校验和审核展示准备属于后端业务服务调用，不增加第三个模型工具。若现有 Feign 契约缺少必要的只读能力，应在实现阶段补充最小接口，复用交易服务的业务数据与校验规则。

## 5. ToolRegistry 与工具执行策略

### 5.1 注册器职责

注册器按 Agent 类型提供允许使用的工具，并检查重复名称和缺失工具。内部建议保存：

```text
RegisteredTool
    callback
    executionMode       AUTO / REQUIRE_APPROVAL
    toolVersion
    sideEffectType      READ_ONLY / CREATE_DRAFT
```

面向模型请求提取 `ToolCallback[]`；模型实际收到名称、描述和参数 Schema，执行策略保留在后端。

退款首版只注册课程查询与预退款草稿两个工具。执行时仍然严格根据当前运行允许列表解析名称，不使用任意全局工具回退来绕过允许列表。

### 5.2 运行时策略

`ToolExecutePolicy.evaluate(run, toolCall, registeredTool)` 返回判定结果与原因：

| 判定 | 处理 |
| --- | --- |
| `ALLOW` | 可以执行当前调用 |
| `REQUIRE_APPROVAL` | 创建审核单并暂停 |
| `DENY` | 记录明确的拒绝原因，不执行工具 |

判断内容包括参数有效性、运行归属、订单与课程关系、前置查询是否完成、批准是否有效、工具和策略版本是否兼容。

`AUTO` 不表示跳过校验。`approved=true` 等模型参数不能代表人工批准。

策略组件返回判定，不直接写运行状态或 checkpoint。运行器通过统一状态转换入口协调持久化，避免多个组件各自修改状态。

## 6. 模型调用、工具批次与消息协议

### 6.1 关闭自动执行

退款路径每次模型调用都显式设置 `internalToolExecutionEnabled=false`，恢复后的模型调用同样设置。不通过全局修改改变旧 Agent 的执行行为。

使用完整 `ChatResponse`，不要先用 `.content()` 丢失工具信息。Spring AI 1.0.0 中的读取方式为：

```java
Generation generation = response.getResult();
AssistantMessage output = generation.getOutput();
List<AssistantMessage.ToolCall> toolCalls = output.getToolCalls();
```

实际实现需校验空响应和空生成结果。第一版只使用一个模型候选结果，并对异常候选数量制定明确处理规则。每个结果中的工具调用仍然是列表。

### 6.2 一次响应中的多个调用

第一版顺序执行工具，支持同一响应包含多项调用。保存完整调用列表、每项执行记录以及 `nextToolIndex`。

例如模型同时返回课程查询和预退款调用：执行并保存查询结果，推进游标，在预退款调用之前进入审核等待。恢复后不得重复执行已完成查询。

`ToolCallingManager.executeToolCalls(prompt, response)` 会处理助手消息中的整批工具调用。不能只检查第一项后就将原始批次整体交给它。

本方案建议由 `ToolExecutor` 逐项调用已通过检查的 `ToolCallback`，复用 Spring AI 的方法调用和参数绑定能力，逐项记录异常和结果。工具参数与业务语义仍需应用校验。

### 6.3 工具消息必须配对

模型请求工具后，下一轮上下文应保留：

```text
UserMessage：退款请求
AssistantMessage：call_1 查询课程，call_2 生成预退款草稿
ToolResponseMessage：call_1 的结果，call_2 的结果或拒绝信息
```

工具响应必须对应原 `toolCallId` 和工具名。不能把工具结果简单转为新的用户消息。

checkpoint 可以保存未完成的工具批次，但所有调用得到响应前不再次调用模型。补齐消息时避免重复插入已保存的助手消息或工具响应。

### 6.4 最终回答判断

没有工具调用不必然表示成功，还可能是追问、空结果、输出截断或异常。运行器校验响应完整性、待执行调用和任务目标，再确定状态。

用户只询问退款规则可以正常回答结束；用户要求生成草稿时，没有成功的草稿执行记录，不接受模型声称“草稿已生成”作为成功依据。

缺少必要业务输入时由后端规则进入 `WAITING_INPUT`，可结合明确的结构化回答约定表达追问，不为此新增第三个模型工具。

## 7. AgentRun、状态与执行位置

### 7.1 标识

| 标识 | 含义 |
| --- | --- |
| `conversationId` | 用户会话，沿用用户与会话隔离规则 |
| `runId` | 一次退款任务，跨暂停和恢复保持不变 |
| `clientRequestId` | 创建请求去重，防止网络重试创建多个运行 |
| `toolCallId` | 原始模型工具调用 ID |
| `operationId` | 后端业务执行幂等 ID，执行前持久化 |
| `approvalId` | 一次具体调用的人工审核单 |
| `checkpointId` / `version` | 快照标识和并发版本 |

### 7.2 运行状态

| 状态 | 含义 |
| --- | --- |
| `CREATED` | 已创建，等待推进 |
| `RUNNING` | 当前可推进，由执行器领取后处理 |
| `WAITING_INPUT` | 等待发起人补充必要信息 |
| `WAITING_APPROVAL` | 等待管理员或客服决定 |
| `SUCCEEDED` | 本次任务已完成；草稿任务表示草稿生成成功，不表示退款成功 |
| `FAILED` | 确定失败，记录原因 |
| `CANCELLED` | 已取消，不再启动后续步骤 |
| `EXPIRED` | 超过业务等待期限或运行预算 |
| `RECOVERY_REQUIRED` | 执行结果不明确，需要核对后继续 |

工具执行状态另行记录：`PENDING`、`WAITING_APPROVAL`、`APPROVED`、`EXECUTING`、`SUCCEEDED`、`DENIED`、`FAILED`、`UNKNOWN`。

审核状态另行记录：`PENDING`、`APPROVED`、`REJECTED`、`EXPIRED`、`INVALIDATED`。取消运行时将待审核单失效。

审核拒绝是正常业务结果。记录工具拒绝、生成说明后，运行可以 `SUCCEEDED` 结束，并通过结果类型 `APPROVAL_REJECTED` 区分未生成草稿。

### 7.3 执行阶段

```text
CALL_MODEL
PROCESS_TOOL_CALLS
FINALIZE
```

`WAITING_APPROVAL + PROCESS_TOOL_CALLS + nextToolIndex` 表示暂停在某项工具调用之前。恢复不回到初始用户问题，也不重新请求模型选择工具。

所有状态转换经过统一入口校验原状态、版本和执行权。终态不能被旧模型响应、旧审核请求或失效工作者覆盖。

## 8. 人工审核与恢复

### 8.1 暂停前准备

在执行 `prepareRefund` 前：

1. 校验并规范化模型参数，读取必要订单信息。
2. 冻结工具名、工具版本、参数、关键业务条件及其摘要。
3. 创建审核单，记录发起人、运行和工具调用关联。
4. 在同一个本地事务中保存审核单、运行等待状态及 checkpoint。
5. 提交成功后发送等待审核事件，结束本次执行并释放运行租约。

审核前可以进行只读校验和展示准备，不执行受审核控制的工具、不创建草稿。

### 8.2 审核内容

审核页面或接口返回用户、课程、订单明细、实付金额、预计草稿金额或明确的计算规则、退款原因和即将执行的动作。数据来自服务端可信查询。

第一版只支持通过和拒绝，不支持直接编辑参数。后续若支持修改，应生成新的待审核调用版本。

批准绑定一次具体调用，不是给 Agent 或工具永久授权。参数变更、审核过期、关键业务条件变化、工具或策略版本不兼容时旧批准失效。

金额或资格无法可靠确定时，不展示模型猜测值，不允许在批准后静默改变关键业务内容。

### 8.3 接受决定

审核服务从当前请求读取审核人身份，检查管理员或客服权限及数据访问范围，以审核单 `PENDING` 状态和预期版本进行条件更新。

审核决定、调用状态、运行状态与最新 checkpoint 在同一事务中持久化。重复提交相同决定返回已有处理结果；冲突决定或过期版本返回冲突，不重复推进。

通过后将运行置为可继续执行，执行器通过任务扫描领取。即使审核接口返回后服务退出，持久化任务仍能被再次发现。

### 8.4 恢复执行

1. 领取该运行的执行权，加载最新 checkpoint。
2. 校验运行、审核单、调用参数摘要、有效期和最新业务条件。
3. 若重要条件变化，使批准失效，按新条件重新准备审核；不静默沿用旧批准。
4. 对已批准的原调用执行工具，仍使用原 `operationId`。
5. 保存结果并推进游标，补齐本批工具响应。
6. 再次调用模型组织回答，保存结果和最终状态。

拒绝时保存拒绝原因，生成对应工具响应。该运行禁止再次申请相同预退款动作，允许模型解释拒绝结果。

发起人与审核人始终分别保存。后台恢复执行依据持久化运行身份和业务授权重新建立可信上下文，不依赖原 HTTP 线程，也不将审核人替换成发起人。

## 9. Checkpoint 与持久化

### 9.1 快照内容

保存运行标识、用户和会话、Agent 类型、状态、阶段、消息上下文、工具批次和游标、已完成结果、待审核调用、审核 ID、预算计数、提示词快照及模型/工具/策略版本、快照结构版本。

只保存数据和版本引用，不序列化 `ChatClient`、`ToolCallback`、线程、Spring Bean 或登录 Token。恢复时由注册器重建执行能力；版本不兼容时明确停止恢复并记录原因。

### 9.2 保存边界

| 边界 | 持久化内容 | 恢复行为 |
| --- | --- | --- |
| 创建运行后 | 输入、身份、初始上下文 | 从初始阶段继续 |
| 模型完整响应后 | 助手消息、工具调用列表与游标 | 处理已保存响应，避免重新决策 |
| 工具执行前 | 执行意图、参数摘要、operationId | 核对记录后决定执行或找回结果 |
| 工具执行后 | 结果、调用状态、游标、快照 | 复用结果，不重复执行 |
| 等待审核时 | 审核单、等待状态、快照 | 保持等待 |
| 审核决定后 | 审核结果、调用状态、可恢复位置 | 执行原调用或处理拒绝 |
| 补齐工具消息后 | 完整消息、CALL_MODEL 阶段 | 继续模型调用 |
| 结束或取消时 | 最终结果、状态、快照 | 不再推进 |

结果保存与游标推进必须原子提交。事务保持短小，不跨模型请求、远程调用或人工等待持有事务。

模型响应返回前发生退出，可以重新发起该次模型请求，可能增加费用或得到不同响应；一旦响应持久化，就优先继续处理已保存响应。工具副作用的恢复依赖执行记录和业务幂等。

### 9.3 建议存储

| 表 | 主要内容与约束 |
| --- | --- |
| `agent_run` | 当前状态、阶段、最新快照指针、乐观锁版本、执行租约；创建请求按用户和 clientRequestId 去重 |
| `agent_checkpoint` | 不可变边界快照；runId + checkpointVersion 唯一 |
| `agent_tool_execution` | 工具调用、operationId、状态、参数摘要和结果；runId + toolCallId 唯一，operationId 唯一 |
| `agent_approval` | 审核对象、决定、审核人、有效期和版本；同一次调用版本不创建多个有效审核单 |
| `refund_draft` | 预退款草稿；operationId 唯一，相同操作返回原草稿 |

具体字段、索引和 SQL 在实现阶段细化。checkpoint 独立于窗口化聊天记忆，避免聊天裁剪删除恢复数据。

### 9.4 执行权、重启恢复与不确定结果

- 使用数据库条件更新领取运行，并持久化工作者、租约和递增执行令牌；旧工作者写入必须校验令牌。
- 长调用需要续租，或使用与调用上限匹配的租约；租约失效后不能继续启动新步骤。
- 扫描可运行任务和过期租约。`WAITING_APPROVAL` 不因重启自动执行；等待任务按期限处理过期。
- 草稿已创建但 checkpoint 未更新时，依据 operationId 找回原草稿，避免重复创建。
- 无法确认结果的操作记录为 `UNKNOWN`，运行进入 `RECOVERY_REQUIRED`，不当作确定失败盲目重试。
- 执行租约解决并发推进，业务幂等解决重复副作用，两者不能互相替代。

## 10. 聊天记忆、输入、取消与预算

### 10.1 消息记忆

运行开始时读取一次必要历史，本次用户问题加入一次。循环内使用独立运行消息，避免每轮使用读写记忆 Advisor 重复保存用户输入。

最终答案、等待审核提示或必要业务进度按确定的消息 ID 去重写入聊天展示记录；展示记录不是运行恢复依据。checkpoint 不通过有静态结果读取和清理副作用的序列化路径保存。

### 10.2 补充输入与会话并发

建议同一用户会话只保留一个未结束的退款运行。缺少信息时通过关联 runId 的补充输入入口继续，不再次创建任务或重新路由。

待审核期间补充会改变调用语义的信息，应使旧审核失效并形成新的调用版本；第一版也可直接要求取消原任务后重新发起，具体交互见审查项。

### 10.3 取消和断连

- 显式取消使运行停止后续步骤，并使待审核单失效；审核与取消通过状态和版本检查解决竞争。
- 断开 SSE、页面刷新不等同于取消持久化任务。
- 取消不能撤回已经完成的工具副作用。若草稿生成与取消交错，保留可核对的执行记录，不伪装为工具从未执行。
- 删除关联会话时应在同一业务操作中取消活动退款运行并失效审核；运行及审核审计记录不随聊天展示记录无条件删除。

### 10.4 预算

模型次数、工具次数、重试次数和累计活动执行时间持久化，恢复后不清零。审核和输入等待期限单独计算，不消耗模型请求超时。

建议初始试验值为最多 6 次模型调用、10 次工具调用、单次模型 30 秒、单次工具 15 秒、累计活动执行 120 秒、审核等待 24 小时。均需配置化并在联调后调整。

正常业务拒绝、无结果、服务故障、参数错误与执行结果不明确分别处理。对读取操作可有限重试；草稿操作仅在幂等前提下恢复。不得统一对整个运行无条件重试。

## 11. 接口与事件草案

以下为服务内部相对路径设计，不表示已经接入网关。身份取自认证上下文，不接受前端传入审核人身份或批准标记。

| 接口 | 作用 |
| --- | --- |
| `POST /agent-runs/refund` | 创建退款运行，携带 sessionId、clientRequestId、orderDetailId、question |
| `GET /agent-runs/{runId}` | 发起人或有权限人员查询状态及可展示结果 |
| `POST /agent-runs/{runId}/input` | 发起人补充必要业务信息 |
| `POST /agent-runs/{runId}/cancel` | 取消未结束运行 |
| `GET /agent-runs/{runId}/events` | 观察运行事件，首版可先用状态轮询替代 |
| `GET /agent-approvals` | 管理员或客服查询其权限范围内待审核任务 |
| `GET /agent-approvals/{approvalId}` | 查询审核对象及当前状态 |
| `POST /agent-approvals/{approvalId}/decision` | 提交决定、预期版本和意见 |

审核请求示例：

```json
{
  "decision": "APPROVE",
  "expectedVersion": 3,
  "comment": "同意生成预退款草稿"
}
```

审核接口提交决定并返回接受结果，不等待完整模型循环结束。恢复由持久化可运行状态驱动，普通客户端不能绕过审核直接调用内部 resume。

建议事件包括 `RUN_STARTED`、`TOOL_STARTED`、`TOOL_COMPLETED`、`APPROVAL_REQUIRED`、`RUN_RESUMED`、`INPUT_REQUIRED`、`RUN_COMPLETED`、`RUN_FAILED`。携带 runId、事件序号、状态和可展示数据。

兼容现有 `DATA(1001)`、`STOP(1002)`、`PARAM(1003)`、`ERROR(1004)`。新增事件编码实现时确定；`STOP` 表示当前输出连接结束，任务是否结束由持久化运行状态表达。

第一版用运行详情轮询保证刷新后能找回任务；如果提供事件重放，应按持久化事件序号去重和续读，不能承诺依靠进程内 Flux 跨重启重放。

## 12. 运行器核心伪代码

以下只说明控制流程，不是可直接运行的 Java 代码。

```text
advance(runId):
    领取执行租约，加载最新快照
    while 运行允许推进:
        检查取消、版本、租约及预算

        if phase == CALL_MODEL:
            使用冻结上下文调用模型，internalToolExecutionEnabled=false
            校验并保存完整响应
            if 有工具调用:
                保存调用列表和游标，phase = PROCESS_TOOL_CALLS
            else:
                处理最终回答、等待输入或异常
                保存状态后返回

        if phase == PROCESS_TOOL_CALLS:
            从游标继续处理每项调用:
                已成功 -> 复用已有结果
                否则检查参数、允许列表、前置条件和执行策略
                需要审核且未获有效批准:
                    原子保存审核单、等待状态和 checkpoint
                    返回，释放租约
                被拒绝:
                    保存拒绝结果并推进游标
                允许执行:
                    保存执行意图与稳定 operationId
                    执行单个工具
                    原子保存结果、推进游标和 checkpoint
            补齐本批工具响应消息
            phase = CALL_MODEL
            保存 checkpoint

    所有退出路径释放自己的执行租约，不覆盖其他工作者状态
```

## 13. 实施阶段与验收

### 阶段一：运行器和普通工具闭环

- 新增运行模型、状态与阶段、通用 ToolRegistry、策略和单项 ToolExecutor。
- 使用非流式完整模型响应验证课程查询循环，HTTP 可先返回状态与结果。
- 验证自动执行确实关闭、多个工具调用顺序处理、消息协议完整、轮数预算有效。

### 阶段二：审核、checkpoint 与幂等草稿

- 新增持久化表、草稿服务、审核接口和权限校验。
- 工具执行前暂停，批准后恢复原调用，拒绝后输出说明。
- checkpoint 与审核状态原子保存，草稿按 operationId 去重。

### 阶段三：重启恢复、并发和取消

- 加入任务扫描、执行租约、过期处理、结果核对和取消。
- 验证审核后尚未执行即重启、工具执行后尚未保存结果即退出等恢复场景。
- 验证重复审核、并发审核、重复创建、过期版本、取消竞争、跨用户访问均得到确定处理。

### 阶段四：项目路由与交互集成

- 增加 REFUND 类型、退款提示词配置和路由规则，按需扩展聊天入口业务参数。
- 接入现有会话记录、停止入口和状态事件；首版通过 API 或轮询完成实验，不假设仓库已包含管理端页面。
- 完整流式模型调用作为后续增强；必须等工具参数片段组装完整后再执行，不为流式展示重复调用同一决策请求。

测试使用可控模型、工具替身和数据库集成验证，不访问真实支付退款接口。关键验收包括：

1. 退款 Agent 只获得两个预期工具，未知工具不能执行。
2. 查询自动执行，预退款在人工批准前没有创建任何草稿。
3. 一个响应包含多个调用时，暂停和恢复不重复已完成调用。
4. 等待审核时重启，审核任务、调用参数和 checkpoint 仍可查询。
5. 审核通过后执行原调用；参数或关键条件变化使旧批准失效。
6. 重复审核或恢复只生成同一草稿；草稿成功后退出能找回结果。
7. 审核拒绝、过期、取消和缺少输入具有明确状态，无无限审核循环。
8. 不同用户和运行数据隔离，后台恢复不会把审核人变成退款发起人。
9. 最终回复与真实执行结果一致，不把草稿生成说成退款完成。
10. 旧咨询、推荐、购买和 APP 路径不因退款 Loop 的配置而改变自动工具执行方式。

## 14. 本次审查重点

已确认：两个模型工具、草稿范围、管理员或客服审核、显式执行循环、状态与策略检查、持久化 checkpoint 和恢复。

以下为本文提出的实施建议，审查后作为后续实现依据：

- 首版采用 MySQL 持久化和任务扫描，不新增消息队列或图框架。
- 从订单明细开始实验；没有订单信息时先补充输入。
- 草稿由独立业务逻辑生成，关联真实订单上下文但不提交真实退款。
- 首版审核只支持通过和拒绝，批准后直接执行原调用。
- 首版先用非流式模型调用和状态轮询验证闭环，再扩展流式交互。
- 首版待审核时如需修改退款内容，建议取消原任务后重新发起，避免引入审核中参数编辑。
- 具体审核权限沿用项目现有认证授权体系，落地时明确管理员和客服的角色或权限标识及数据范围，不仅检查“已登录”。
- 表、接口、预算默认值以及聊天路由接入按上述草案细化；本次文档不发布 Nacos 配置、不执行数据库变更。

本方案已获审查批准，进入实现阶段。实际落地边界见下节。

## 15. 版本参考

- [Spring AI 1.0.0 AssistantMessage：getToolCalls()](https://github.com/spring-projects/spring-ai/blob/v1.0.0/spring-ai-model/src/main/java/org/springframework/ai/chat/messages/AssistantMessage.java)
- [Spring AI 1.0.0 ChatResponse](https://github.com/spring-projects/spring-ai/blob/v1.0.0/spring-ai-model/src/main/java/org/springframework/ai/chat/model/ChatResponse.java)
- [Spring AI 1.0.0 DefaultToolCallingManager：批次执行行为](https://github.com/spring-projects/spring-ai/blob/v1.0.0/spring-ai-model/src/main/java/org/springframework/ai/model/tool/DefaultToolCallingManager.java)
- [Spring AI Alibaba 1.0.0.2 DashScopeChatModel：模型选项及内部执行](https://github.com/alibaba/spring-ai-alibaba/blob/v1.0.0.2/spring-ai-alibaba-core/src/main/java/com/alibaba/cloud/ai/dashscope/chat/DashScopeChatModel.java)

## 16. 首版实现与联调

### 16.1 已落地的组件

代码主要位于 `tj-aigc/src/main/java/com/tianji/aigc/loop`：

按功能组织为以下包，Controller 继续位于项目现有的 `com.tianji.aigc.controller`：

```text
loop/
├── config/       LoopConfiguration、LoopProperties
├── domain/       AgentRun：运行聚合与内部快照类型
├── dto/          HTTP 请求 DTO、StartRefundRunCommand
├── enums/        AgentStatus、ApprovalDecision
├── exception/    LoopException
├── gateway/      LoopModelGateway、RefundBusinessGateway
├── repository/   CheckpointStore
├── runtime/      AgentLoopRunner、RunRecoveryService、LoopWorkerPool
├── security/     LoopAccess
├── service/      LoopFacade、ApprovalService
├── support/      LoopJson、LoopMessages
├── tool/         ToolRegistry、ToolExecutePolicy、ToolExecutor、RefundTools
└── vo/           AgentRunVO、AgentApprovalVO
```

`dto` 中的 `StartRefundRunRequest`、`AgentRunInputRequest`、`ApprovalDecisionRequest`、`AgentRunRecoverRequest` 承载 HTTP 输入和校验注解；`StartRefundRunCommand` 承载默认值处理后的应用层入参。返回类型独立到 `vo`，Controller 与业务服务不再通过嵌套 record 共享请求或返回类型。

工具调用、审核和消息快照仍是 `domain.AgentRun` 的内部类型，表达运行聚合内部的数据关系。测试分别位于 `loop.config` 与 `loop.integration`。包结构调整保持接口路径、JSON 字段及持久化快照结构兼容。

- `AgentLoopRunner`：完整响应调用、顺序处理工具批次、审核暂停、恢复原调用、预算与终态。
- `ToolRegistry` / `ToolExecutePolicy` / `ToolExecutor`：严格的两个工具允许列表、逐次策略检查和执行。
- `CheckpointStore`：JDBC 短事务、快照、审核与工具记录、条件更新、执行租约及幂等草稿。
- `ApprovalService` / `LoopAccess`：审核决定、角色校验、批准参数绑定和重复决定处理。
- `RunRecoveryService`：两条执行线程、可运行任务扫描、重启恢复和等待过期处理。
- `LoopFacade`：任务创建、补充输入、状态查询、取消、结果待核对时的审核人员恢复入口。
- `RefundAgent`：接入原 ROUTE 模式；退款执行不经过原 AbstractAgent 的自动工具调用路径。

交易服务新增 `GET /order-details/{id}/refund-context` 只读接口，Feign 适配在 `TradeClient`。接口始终校验订单属于原发起人，返回实付金额、状态、资格和业务版本。

草稿规则是“按订单实付金额预估全额”，金额单位分；它仅用于本次实验，未接入真实退款申请或支付。

### 16.2 初始化与启用

1. 在 `tj_aigc` 数据库执行 `tj-aigc/src/main/resources/sql/agent_loop.sql`。应用不自动执行该脚本，脚本仅新增五张实验表。
2. 构建并部署更新后的交易服务与 AIGC 服务，使订单只读接口和 Feign 契约一致。
3. 在 AIGC 环境上叠加 `loop` profile，例如 `--spring.profiles.active=local,loop`。也可以在现有配置源显式设置 `tj.ai.loop.enabled=true`。
4. 设置 `AGENT_LOOP_REVIEWER_ROLE_IDS` 为实际管理员/客服角色 ID，逗号分隔，例如 `99,100`；也可配置 `tj.ai.loop.reviewer-role-ids`。

审核人必须同时满足用户服务返回的 `type=STAFF(1)` 和角色允许列表。未配置角色时默认拒绝审核。首版这些角色的授权范围是本站全部预退款草稿审核，发起人仍只能操作自己的运行和订单；不提供多租户或分部门范围。

保持现有 Nacos、数据库、Redis、模型及网关认证配置。Nacos 同名配置可能覆盖本地 profile，应核对最终生效值。现有其他 Agent 不会因开启此功能而关闭自动工具执行。

退款提示词可通过 `tj.ai.prompt.system.refund-agent` 指定 Nacos data-id；未配置时使用内置退款提示词及强制业务约束。每个运行冻结提示词和模型配置指纹，模型配置变化时旧运行明确失败，不静默使用新配置。

首版先使用独立运行接口实验，不依赖模型正确分类。ROUTE 模式已增加 REFUND 补充分类规则；`APP` 模式不自动接管到本地退款 Agent。

### 16.3 发起任务

以下路径是 AIGC 服务内部路径。通过网关调用时，加现有 AIGC 路由前缀，并使用对应用户的登录凭据。

先通过已有 `/session` 创建当前用户会话，再调用：

```http
POST /agent-runs/refund
Content-Type: application/json

{
  "sessionId": "当前用户会话ID",
  "clientRequestId": "本次请求的稳定唯一标识",
  "orderDetailId": 9001,
  "question": "课程不符合预期，希望取消后续学习，请生成预退款草稿。",
  "draftRequested": true
}
```

同一请求重试保留 clientRequestId；不同请求使用新值。同一会话同时只允许一个未结束退款任务。`draftRequested` 默认 true；只进行规则咨询且不要求草稿时可设为 false。

入口立即返回运行视图，后续轮询 `GET /agent-runs/{runId}`。响应沿用服务现有统一包装规则，runId 和状态位于业务数据中。

缺少 orderDetailId 时返回 `WAITING_INPUT`，通过下述接口补充，expectedVersion 使用最近运行查询返回的 version：

```http
POST /agent-runs/{runId}/input
Content-Type: application/json

{
  "expectedVersion": 1,
  "orderDetailId": 9001,
  "question": "课程不符合预期，希望取消后续学习。"
}
```

输入仅允许在 `WAITING_INPUT` 提交。待审核期间修改诉求，先取消原任务再新建。

### 16.4 审核与继续执行

使用审核人的登录凭据调用 `GET /agent-approvals`，或查询运行视图中的 approvalId：

```http
GET /agent-approvals/{approvalId}
```

检查工具参数、订单实付金额和业务依据后提交，expectedVersion 使用审核单自身的 version，不是运行 version：

```http
POST /agent-approvals/{approvalId}/decision
Content-Type: application/json

{
  "decision": "APPROVE",
  "expectedVersion": 1,
  "comment": "同意生成预退款草稿"
}
```

拒绝时将 decision 设为 `REJECT`。决定先落库，后台继续原调用；网络重试相同决定不会重新创建草稿或打断正在执行的工作者。冲突决定、过期版本和取消后的审核返回冲突。

订单依据变化时原批准失效，运行产生新审核单；新审核通过后才按新依据生成草稿。最终 `SUCCEEDED + DRAFT_CREATED` 的运行视图包含 draftId 和 draft 确认数据，不表示退款成功。

执行结果不明确时为 `RECOVERY_REQUIRED`。审核人员检查运行后可调用 `POST /agent-runs/{runId}/recover`，请求体为 `{"expectedVersion": 当前运行版本}`。恢复保留 operationId，优先找回已有草稿；普通发起人不能调用该恢复入口。

### 16.5 取消、历史与首版交互边界

- `POST /agent-runs/{runId}/cancel` 由原发起人取消运行。现有 `/chat/stop` 同时取消该会话的活动退款运行。
- 删除会话时取消活动任务并使待审核单失效，保留运行审计记录。
- 连接断开不会取消任务；重启后运行扫描继续领取任务。
- `/session/{sessionId}` 的历史查询追加持久化退款记录，运行上下文不依赖窗口记忆恢复；展示记录不会在每轮模型调用时重复写入记忆 Advisor。
- 首版通过轮询查询状态，没有新增跨重启事件重放或管理端页面。
- 经 `/chat` 路由到退款 Agent 时，返回 `RUN_STATUS(1005)`，eventData 为运行视图，随后返回 `STOP(1002)` 结束当前连接。前端根据 runId 轮询独立接口，不把 STOP 当成退款任务完成。
- 非流式模型请求仍在线程池执行；工具参数完整后才进入策略检查和执行。

### 16.6 本地验证命令

测试中的模型、课程、交易和用户服务为可控替身；持久化和事务使用 H2 的 MySQL 模式，未调用百炼或真实退款接口。

```powershell
mvn -pl tj-aigc,tj-trade -am '-Dtest=AgentLoopIntegrationTest,LoopConfigurationTest,RefundContextServiceTest' '-Dsurefire.failIfNoSpecifiedTests=false' '-DargLine=-Dnet.bytebuddy.experimental=true -Djdk.net.URLClassPath.disableClassPathURLCheck=true' test
```

上述 JVM 参数用于当前 Windows/JDK 25 测试环境，不改变生产配置。H2 验证不替代真实 MySQL、Nacos、网关、模型和角色数据的部署联调。

本次构建与回归通过 101 项测试，其中新增 26 项（运行集成 20、配置装配 2、订单只读校验 4）。验证覆盖同批工具暂停、重启恢复、重复/并发审核、订单依据变化、草稿写入后中断、事务回滚、取消与租约隔离、权限与接口返回等场景。

完整回归和打包命令：

```powershell
mvn -pl tj-aigc,tj-trade,tj-mcp-server -am '-Dtest=AgentLoopIntegrationTest,LoopConfigurationTest,RefundContextServiceTest,AudioControllerTest,AudioServiceTest,DashScopeTtsClientTest,AppAgentChatServiceTest,McpAgentRequestTest,McpToolRegistryTest,CourseQueryServiceTest,McpCourseToolIntegrationTest,UserInfoInterceptorTest' '-Dsurefire.failIfNoSpecifiedTests=false' '-DargLine=-Dnet.bytebuddy.experimental=true -Djdk.net.URLClassPath.disableClassPathURLCheck=true' package
```

现有音频总超时测试的定时源补充了 `onBackpressureLatest()`，防止它先因定时发送与调度抖动产生背压溢出；原来的总超时和取消断言保留，音频生产实现未改动。现有依赖真实业务数据库的 `OrderMapperTest` 不在上述离线回归范围。
