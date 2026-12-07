<div align="center">

# LearnFlow · AI 智能学堂 & 理小助 AI Agent

**基于 Spring Cloud Alibaba + Spring AI + MCP 的高并发在线教育微服务平台与课程智能助手**

[![Java](https://img.shields.io/badge/Java-17-ED8B00?logo=openjdk&logoColor=white)](https://openjdk.org/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.3.5-6DB33F?logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot)
[![Spring Cloud](https://img.shields.io/badge/Spring%20Cloud-2023.0.3-6DB33F?logo=spring&logoColor=white)](https://spring.io/projects/spring-cloud)
[![Spring AI](https://img.shields.io/badge/Spring%20AI-1.0.0-6DB33F?logo=spring&logoColor=white)](https://spring.io/projects/spring-ai)
[![MCP](https://img.shields.io/badge/Protocol-MCP-111827)](https://modelcontextprotocol.io/)
[![Redis](https://img.shields.io/badge/Redis-Stream%20%7C%20BitMap%20%7C%20ZSet-DC382D?logo=redis&logoColor=white)](https://redis.io/)
[![RabbitMQ](https://img.shields.io/badge/RabbitMQ-Async%20%26%20Confirm-FF6600?logo=rabbitmq&logoColor=white)](https://www.rabbitmq.com/)
[![Elasticsearch](https://img.shields.io/badge/Elasticsearch-Search%20%26%20RAG-005571?logo=elasticsearch&logoColor=white)](https://www.elastic.co/)

[系统架构总览](#系统架构总览) · [核心技术亮点](#核心技术亮点) · [微服务模块总览](#微服务模块总览) · [技术文档索引](#技术文档索引) · [快速启动](#快速启动)

</div>

---

## 项目简介

**LearnFlow** 是一个面向高并发在线教育场景的微服务系统，涵盖**学习中心、社区互动、积分天梯榜、营销优惠券、支付交易**以及**基于 Spring AI 的课程智能助手（理小助）**。

项目重点围绕**高并发写削峰**、**分布式并发安全与事务一致性**、**异步可靠事件投递（Outbox / Relay / Inbox）**以及**多智能体路由 + RAG + MCP 工具编排**进行工程化设计与深度优化。

---

## 系统架构总览

```mermaid
flowchart TB
    Client["Web / PC 客户端 (SSE / HTTP)"] --> GW["tj-gateway API 网关"]

    GW --> AUTH["tj-auth 认证中心"]
    GW --> CORE["核心业务微服务<br/>tj-user / tj-course / tj-media / tj-search"]
    GW --> TRADE["交易与促销域<br/>tj-trade / tj-pay / tj-promotion"]
    GW --> LEARN["学习与社区域<br/>tj-learning / tj-remark / tj-exam"]
    GW --> AI["AI 智能助手域<br/>tj-aigc (Spring AI)"]

    AI -- "MCP Protocol (SSE)" --> MCP["tj-mcp-server<br/>标准化外部工具服务"]
    AI -- "VectorStore RAG" --> ES["Elasticsearch"]
    AI -- "DashScope LLM / Embedding" --> LLM["通义千问 / 百炼模型"]

    TRADE & LEARN --> REDIS["Redis / Redisson<br/>Lua · Stream · BitMap · ZSet · Lock"]
    TRADE & LEARN --> MQ["RabbitMQ<br/>削峰解耦 · Confirm · 死信"]
    TRADE & LEARN --> MYSQL["MySQL 8.0<br/>动态分表 · CAS · mq_inbox"]
    CORE & LEARN & TRADE --> NACOS["Nacos 注册与配置中心"]
    LEARN & TRADE --> XXL["XXL-Job 分布式分片调度"]
```

---

## 核心技术亮点

### 1. 优惠券全生命周期：高并发可靠事件链路 + 并行最优组合计算

> 关键源码：[UserCouponServiceImpl.java](tj-promotion/src/main/java/com/tianji/promotion/service/impl/UserCouponServiceImpl.java) · [CouponStreamRelay.java](tj-promotion/src/main/java/com/tianji/promotion/relay/CouponStreamRelay.java) · [receive_coupon.lua](tj-promotion/src/main/resources/lua/receive_coupon.lua) · [CodeUtil.java](tj-promotion/src/main/java/com/tianji/promotion/utils/CodeUtil.java) · [DiscountServiceImpl.java](tj-promotion/src/main/java/com/tianji/promotion/service/impl/DiscountServiceImpl.java)

```mermaid
flowchart LR
    Req["用户领券 / 兑换请求<br/>(IdWorker 生成 eventId)"] --> Lua["Redis Lua 原子执行<br/>校验 + 预扣/SETBIT + XADD"]
    Lua --> Stream["Redis Stream<br/>(内存级 Outbox)"]
    Stream -- "XREADGROUP" --> Relay["CouponStreamRelay<br/>SmartLifecycle · XAUTOCLAIM · DLQ"]
    Relay -- "Publisher Confirm + Return -> XACK" --> MQ["RabbitMQ"]
    MQ --> Consumer["checkAndCreateUserCoupon<br/>@Transactional"]
    Consumer --> Inbox["1. mq_inbox INSERT IGNORE<br/>消费强幂等"]
    Inbox --> CAS["2. MySQL CAS 原子更新<br/>issue_num < total_num"]
    CAS --> Save["3. 落库 user_coupon<br/>& 核销 exchange_code"]
```

- **高并发安全生码与定位**：异步线程池配合 Redis `INCRBY` 申请连续号段，采用 **50 位二进制（14 位按位加权求余校验码 + 4 位新鲜值 + 32 位序列号）+ 大质数异或混淆 + Base32** 生成 10 位兑换码；应用层无状态验签防爆刷，Redis **BitMap** 防重兑 + **ZSet** 按批次存号段上限实现热路径零查库定位。
- **领券/兑换架构演进（V1 → V2 → V3）**：

  | 阶段 | 核心方案 | 解决的痛点 |
  | :--- | :--- | :--- |
  | **V1 同步锁版** | Redisson 锁 `userId` + DB 乐观锁 | 解决单人超领、库存超发及**事务穿透**问题 |
  | **V2 异步削峰版** | Redis Lua 预扣 + Java 发 RabbitMQ | 释放数据库连接池与行锁压力，提升秒杀吞吐 |
  | **V3 可靠事件版（当前）** | **Lua 原子 `XADD` Stream → `CouponStreamRelay` → RabbitMQ → 同事务 `mq_inbox` + DB CAS** | 消除“预扣与发 MQ 非原子窗口”，实现**消息零丢失、消费强幂等、库存零超发** |

- **最优核销组合并行求解**：初筛（整单总价）→ 细筛（分类范围匹配）→ 回溯全排列 + 单券补充 → `CompletableFuture` + `CountDownLatch` 并行计算各方案明细（按比例分摊并尾差兜底）→ 双 Map 求交集快速输出“优惠最大且用券最少”的最优解。

---

### 2. 通用分布式锁组件：AOP 注解 + 工厂策略模式 + Fencing Token

> 关键源码：[MyLock.java](tj-promotion/src/main/java/com/tianji/promotion/utils/MyLock.java) · [MyLockAspect.java](tj-promotion/src/main/java/com/tianji/promotion/utils/MyLockAspect.java) · [MyLockFactory.java](tj-promotion/src/main/java/com/tianji/promotion/utils/MyLockFactory.java) · [MyLockStrategy.java](tj-promotion/src/main/java/com/tianji/promotion/utils/MyLockStrategy.java) · [LockContext.java](tj-promotion/src/main/java/com/tianji/promotion/utils/LockContext.java) · [LockAspect.java](tj-common/src/main/java/com/tianji/common/autoconfigure/redisson/aspect/LockAspect.java)

- **零侵入声明式加锁**：基于 Spring AOP 环绕通知与自定义注解（`@Lock` / `@MyLock`），支持 **SpEL 动态 Key 解析**（方法参数与 `T(UserContext)` 静态上下文）及 `autoUnlock = false` 限频防重提交（已落地支付下单 3s 防重、退款申请 10s 防重、支付回调幂等、定时查单防并发）。
- **工厂 + 策略解耦**：`MyLockFactory` 基于 `EnumMap<MyLockType, Function<String, RLock>>` 零分支延迟创建可重入锁、公平锁、读写锁；`MyLockStrategy` 枚举抽象 5 种抢锁/失败策略（快速跳过、快速失败、持续等待、超时跳过、超时失败）。
- **三大并发安全加固**：
  1. **防事务穿透**：切面实现 `Ordered(0)` 严格包裹 `@Transactional`（`Integer.MAX_VALUE`），保证“先加锁 → 开事务 → 提交事务 → 再解锁”；
  2. **防过期解锁异常**：`finally` 中校验 `lock.isHeldByCurrentThread()`，避免锁超时失效后调用 `unlock()` 抛出 `IllegalMonitorStateException` 覆盖业务结果；
  3. **Fencing Token + 嵌套锁保护**：加锁后由 Redis `AtomicLong` 生成单调递增令牌写入 `LockContext`（`ThreadLocal`），并采用 **`previousToken` 栈式保存/恢复**支持嵌套加锁与最外层自动 `remove()`，防范极端 GC 停顿锁过期后的旧持有者脏写。

---

### 3. 断点续播：Redis 写请求合并 + `DelayQueue` 延迟双检

> 关键源码：[LearningRecordServiceImpl.java](tj-learning/src/main/java/com/tianji/learning/service/impl/LearningRecordServiceImpl.java) · [LearningRecordDelayTaskHandler.java](tj-learning/src/main/java/com/tianji/learning/utils/LearningRecordDelayTaskHandler.java) · [DelayTask.java](tj-learning/src/main/java/com/tianji/learning/utils/DelayTask.java)

- **写请求削峰合并**：针对播放器每 15 秒心跳上报的高并发写库场景，仅对**首次播放**与**首次学完（进度 $\ge 50\%$）**直写 MySQL；其余高频中间心跳全部覆盖写入 Redis Hash（`learning:record:{lessonId}`，TTL 1 分钟），并提交 20 秒（15s 周期 + 5s 抖动缓冲）延迟任务至基于 `System.nanoTime()` 单调时钟的 `DelayQueue`。
- **延迟双检落库**：任务到期比对任务 `moment` 与共享 Redis 最新值——不一致则说明仍在播放直接丢弃，一致则持久化至学习记录与课表，大幅降低 DB 写压并将业务数据误差控制在 15 秒内。
- **读写分层**：单小节查询走 Cache-Aside，整门课查询支持 DB 全量 + Redis 写缓冲增量 Merge 覆盖。

---

### 4. 社区互动 & 实时积分榜：Redis 多维结构 + 定时任务 + MQ 解耦

> 关键源码：[LikedRecordServiceRedisImpl.java](tj-remark/src/main/java/com/tianji/remark/service/impl/LikedRecordServiceRedisImpl.java) · [SignRecordServiceImpl.java](tj-learning/src/main/java/com/tianji/learning/service/impl/SignRecordServiceImpl.java) · [PointsBoardServiceImpl.java](tj-learning/src/main/java/com/tianji/learning/service/impl/PointsBoardServiceImpl.java) · [PointsBoardPersistentHandler.java](tj-learning/src/main/java/com/tianji/learning/handler/PointsBoardPersistentHandler.java)

- **点赞预聚合与 Pipeline 批量查**：`Set` 幂等记录点赞用户、`ZSet` 合并存储最新点赞数，列表页通过 **Redis Pipeline** 批量 `SISMEMBER`；定时任务每 20 秒 `popMin` 打包发 RabbitMQ 异步同步 DB。
- **BitMap 低内存签到**：按 `用户 + 年月` 存 `BitMap`（单用户单月 ~4 字节），`SETBIT` 防重签 + `BITFIELD` 配合位运算 $O(31)$ 计算连续签到天数并异步发放奖励积分。
- **问答与楼中楼评论**：单表两级自关联，列表裁剪大字段并批量聚合跨服务数据防 N+1；对匿名提问、匿名回答及二级评论 `@某人` 目标做好隐私隔离。
- **实时学霸榜 & 跨月归档**：当前赛季基于 Redis `ZSet` 实时排序与个人排名查询；跨月由 XXL-Job 子任务链依次编排 **动态建历史分表 → 分片广播并行落库（排名即主键）→ `UNLINK` 非阻塞清理大 Key**。

---

### 5. 理小助课程智能助手：Spring AI 路由多智能体 + RAG + MCP

> 关键源码：[AgentServiceImpl.java](tj-aigc/src/main/java/com/tianji/aigc/service/impl/AgentServiceImpl.java) · [AbstractAgent.java](tj-aigc/src/main/java/com/tianji/aigc/agent/AbstractAgent.java) · [McpToolRegistry.java](tj-aigc/src/main/java/com/tianji/aigc/mcp/tool/McpToolRegistry.java) · [ToolResultHolder.java](tj-aigc/src/main/java/com/tianji/aigc/config/ToolResultHolder.java) · [CourseQueryTools.java](tj-mcp-server/src/main/java/com/tianji/mcp/server/tool/CourseQueryTools.java)

```mermaid
flowchart LR
    User["用户提问<br/>POST /chat (SSE)"] --> Route["RouteAgent 意图路由<br/>(只读最近4条历史, 不写记忆)"]
    Route --> R1["RecommendAgent<br/>ES RAG + 查课"]
    Route --> R2["ConsultAgent<br/>ES RAG + 查课"]
    Route --> R3["BuyAgent<br/>查课 + 预下单"]
    Route --> R4["KnowledgeAgent<br/>知识讲解"]
    Route --> R5["RefundAgent<br/>退款工作流"]
    R1 & R2 & R3 -. "按白名单挂载" .-> MCP["本地 @Tool + tj-mcp-server (MCP)"]
    R1 & R2 & R3 -. "旁路写入" .-> Holder["ToolResultHolder (requestId)"]
    Holder -- "concatWith PARAM + STOP" --> Card["前端 SSE 流式吐字 + 课程卡片渲染"]
```

- **路由工作流与记忆隔离**：`RouteAgent` 关闭记忆写入（`memoryEnabled = false`），仅以只读方式注入最近 4 条历史做指代消解，防止分类标签污染业务对话；业务智能体支持 **Redis / MySQL 双引擎滑动窗口记忆**。
- **ES 向量 RAG 与 MCP 工具解耦**：推荐/咨询智能体通过 `QuestionAnswerAdvisor` 对接 Elasticsearch `VectorStore`（`similarityThreshold = 0.6`, `topK = 6`）；独立 `tj-mcp-server` 通过 MCP 协议暴露课程查询工具，`McpToolRegistry` 按 Agent 角色白名单隔离挂载并校验重名。
- **SSE 流式停止与卡片渲染**：基于 Reactor `Flux<ChatEventVO>` 实现 SSE 输出，通过 `takeWhile` + `doOnCancel` 支持中途停止生成并自动补存半截上下文；工具执行时将 `CourseInfo` 旁路存入 `ToolResultHolder`，流结束经 `concatWith` 追加 `PARAM` 事件驱动前端渲染结构化课程卡片。

---

## 技术栈详情

| 维度 | 选型与版本 |
| :--- | :--- |
| **语言与核心框架** | Java 17 · Spring Boot `3.3.5` · Spring Cloud `2023.0.3` · Spring Cloud Alibaba `2023.0.3.2` |
| **AI 生态** | Spring AI `1.0.0` · Spring AI Alibaba DashScope `1.0.0.2` · Spring AI MCP Client WebFlux |
| **数据存储** | MySQL `8.0` · MyBatis-Plus `3.5.9` · Redis · Redisson `3.13.6` · Elasticsearch |
| **中间件与调度** | RabbitMQ · Nacos · XXL-Job `2.3.1` · OpenFeign · Knife4j OpenAPI 3 |

---

## 微服务模块总览

<details>
<summary>点击展开全部 18 个微服务模块说明</summary>

```text
tjxt
├── tj-gateway          # API 网关（统一路由、鉴权转发）
├── tj-auth             # 统一认证与鉴权中心
├── tj-common           # 公共基础组件（异常、工具、Redisson @Lock Starter、MQ 封装）
├── tj-api              # 内部 Feign 客户端与共享 DTO
├── tj-user             # 用户中心
├── tj-course           # 课程与分类管理
├── tj-search           # Elasticsearch 课程检索服务
├── tj-media            # 媒资与视频点播
├── tj-learning         # 学习中心（断点续播、问答评论、签到、积分与学霸榜）
├── tj-remark           # 点赞服务（Redis Set/ZSet 预聚合 + 定时同步）
├── tj-promotion        # 促销中心（优惠券发放/生码、Lua+Stream+Relay+Inbox、最优核销、@MyLock）
├── tj-trade            # 交易与订单中心
├── tj-pay              # 支付与退款服务（@Lock 防重提交与回调幂等）
├── tj-exam             # 考试与测评服务
├── tj-message          # 站内信与消息通知
├── tj-data             # 数据统计服务
├── tj-aigc             # 理小助课程智能助手（Spring AI 多智能体 + RAG + SSE + TTS）
└── tj-mcp-server       # 独立 MCP Server（标准化课程工具服务）
```

</details>

---

## 技术文档索引

- [MCP 工具接入与联调说明](docs/mcp.md)
- [智能体退款 Loop 工作流设计](docs/agent-loop.md)
- [语音合成（DashScope TTS）接入文档](docs/audio-tts.md)
- [AIGC 应用模式说明](docs/aigc-app.md)

---

## 快速启动

### 1. 环境准备
- **基础依赖**：JDK 17+、Maven 3.8+、MySQL 8.0、Redis、RabbitMQ、Elasticsearch、Nacos、XXL-Job。
- **环境变量**：配置阿里云百炼 API Key（供 `tj-aigc` 对话模型、Embedding 与 TTS 复用）：
  ```bash
  export ALIYUN_API_KEY=your_dashscope_api_key
  ```

### 2. 初始化扩展 SQL
除基础业务库外，新增可靠性与 AI 扩展能力需执行以下建表脚本：
- 优惠券消费幂等表：[tj-promotion/src/main/resources/sql/mq_inbox.sql](tj-promotion/src/main/resources/sql/mq_inbox.sql)
- AI 会话记忆与运行状态表：[tj-aigc/src/main/resources/sql/chat_message.sql](tj-aigc/src/main/resources/sql/chat_message.sql)、[agent_loop.sql](tj-aigc/src/main/resources/sql/agent_loop.sql)

### 3. 编译与运行
```bash
# 全量编译
mvn clean package -DskipTests
```
在 Nacos 导入对应环境配置（如 `aigc-service.yaml`、`shared-redis.yaml` 等），依次启动基础服务（`tj-gateway`、`tj-auth`、`tj-user`、`tj-course`）及核心业务模块（`tj-learning`、`tj-remark`、`tj-promotion`、`tj-pay`、`tj-aigc`、`tj-mcp-server`）。
