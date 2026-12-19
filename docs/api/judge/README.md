# 内部判题 API 索引

本文面向判题 Agent 与后端开发人员，说明主服务器与判题 Agent 之间的内部协议（v8）：启动配置、WebSocket 连接与节点注册、任务下发、setup 心跳、逐点进度、结果回报、释放/取消和测试数据下载；v8 支持交互题（任务携带 `problemType`/`interactorCode`，启动配置携带 checker/interactor 两组探针）。它**不是**面向前端或公网用户的接口。

> 返回目录：[API 通用约定](../README.md) ｜ [文档总索引](../../README.md)

> **内部接口**：仅供内部调用方使用，不得暴露到公网或写进公开调用示例。生产部署必须使用内网地址、VPN 或限制来源 IP；不得给公网 Nginx 增加 `/internal/judge/` 或 `/internal/judge/ws` 的转发。

## 1. 文档

| 文档 | 内容 |
| --- | --- |
| [内部判题 API](01-internal-api.md) | 认证、协议版本、2 个 HTTP 接口、WebSocket 消息（含 setup 心跳）、数据模型、时序、错误与重试 |

判题状态机、Isolate 参数和语言配置的解释见 [判题设计](../../server/03-judge.md)；Agent 的部署与排障见 [判题 Agent 部署与运维](../../server/07-judge-agent.md)。

## 2. 协议组成

| 平面 | 传输 | 职责 |
| --- | --- | --- |
| 配置 | HTTP `GET /internal/judge/config` | Agent 启动时拉取协议版本、语言命令快照、checker/interactor 探针命令 |
| 测试数据 | HTTP `GET /internal/judge/tasks/{id}/testcases/{testcaseId}` | 下载单个 testcase ZIP |
| 调度/进度/结果 | WebSocket `/internal/judge/ws` | 节点注册、任务下发（含 `problemType`/`interactorCode`）、逐点进度、终态结果、释放、取消、连接层心跳、setup 任务心跳 |

WS 使用 `{ "type": "...", "payload": {...} }` 信封，不使用 HTTP 的 `{ code, message, data }`。只有 HTTP 接口和 testcase 下载失败仍返回统一 JSON 错误信封；WS 的失败通过 `error` 消息、`task_result_ack` 或 `task_cancelled` 表达。首次 `hello` 的校验失败发生在连接注册前，服务端直接用 `1008` 关闭并在 close reason 中给出原因，不发送 `error` 文本消息。

## 3. 与前端 API 的区别

| 项 | 前端 API | 内部判题 API |
| --- | --- | --- |
| 前缀 | `/api/v1` | `/internal/judge`（HTTP） / `/internal/judge/ws`（WS） |
| 凭据 | 用户 JWT | 管理员创建的 judge key |
| 角色 | `USER` / `ADMIN` | `JUDGE` |
| 响应 | `{ code, message, data }` | HTTP 同上；WS 为 `{ type, payload }` |
| 暴露范围 | 可公网 | 仅判题网络 |
| 版本 | `/api/v1` | `ProtocolVersion.CURRENT`，当前 `8` |

两类凭据不得混用：用户 JWT 不得访问 `/internal/judge/**`，judge key 也不得访问 `/api/v1/**`。

## 4. 一次连接的生命周期

```mermaid
sequenceDiagram
    participant A as Judge Agent
    participant S as 主服务器
    participant DB as MySQL

    A->>A: 校验 box-id-count >= 2
    A->>S: GET /internal/judge/config
    S-->>A: protocolVersion=8 / requiredLanguages / checkerProbeCommands / interactorProbeCommands
    A->>A: 校验协议版本与全部语言/checker/interactor 工具链
    A->>S: WS 握手 Authorization: Bearer <key>
    S-->>A: 101 Switching Protocols
    A->>S: hello(nodeId, languages, maxConcurrency)
    S->>DB: upsert judge_nodes ONLINE
    S-->>A: hello_ack(initialLeaseMs, taskHeartbeatIntervalMs, pingIntervalMs, ...)
    loop 有任务且有空闲并发
        S-->>A: task(JudgeTask，含 problemType/interactorCode)
        A->>A: 下载/校验 testcase，编译，逐点运行
        loop 首个 case_progress 之前
            A->>S: task_heartbeat(submissionId, claimToken)
        end
        A->>S: case_progress(ordinal, status, time, memory)
        A->>S: task_result(JudgeResult)
        S->>DB: 条件更新 + 逐点结果（幂等）
        S-->>A: task_result_ack(success=true)
    end
```

Agent 不连接 MySQL，也不持有用户 JWT；它只需要出站访问主服务器的 HTTP 与 WS。断线后 Agent 停止该任务的 setup 心跳、尽力中止测试数据下载并丢弃未确认结果；服务端立即重排该连接的任务；重连后只接收新任务。

## 5. 关键约定

详细字段、公式、错误码与异常分支以 [内部判题 API](01-internal-api.md) 为准，这里只列阅读入口：

- **认证与版本**：Bearer judge key、当前协议版本 `8`，v8 与 v7 不兼容；首次 `hello` 校验失败以 `1008` 关闭且不发送 `error` 文本，详见 [内部判题 API §1、§3.1](01-internal-api.md)。
- **启动校验**：Agent 先校验 `ioj.judge.isolate.box-id-count >= 2`（不足退出 `78`，不请求 `/config`、不建立 WS），再拉取 `/config` 校验协议版本、语言探针、`checkerProbeCommands`、`interactorProbeCommands` 和 Isolate 探针。
- **语言覆盖**：`hello.languages` 必须覆盖主服务器当前配置的全部语言；新增枚举语言需同步升级 `judge-protocol`、server 与所有 Agent，详见 [内部判题 API §2、§9](01-internal-api.md)。
- **任务租约与心跳**：租约只在主服务器内存，初始租约默认 20 秒（`ioj.judge.dispatch.initial-lease-ms` 可配置）；setup 心跳只在首个 `case_progress` 前续租并受 setup 总上限约束，之后由进度租约接管，公式见 [内部判题 API §10.1](01-internal-api.md)。
- **交互题**：`JudgeTask.problemType` 为 `STANDARD` / `INTERACTIVE`，交互题携带 `interactorCode`；交互器故障复用 `CHECKER_ERROR`，交互题选手 stderr 不进入公开消息；详见 [内部判题 API §5、§6](01-internal-api.md) 与 [交互题](../../server/11-interactive.md)。
- **幂等与 fencing**：同一 `claimToken` 重复 `task_result` 幂等成功，旧 token 返回 `task_result_ack(success=false, code=1005)`；testcase 下载冲突仍用 HTTP 409，详见 [内部判题 API §6](01-internal-api.md)。
- **进度与失败**：`case_progress` 只改内存，不写数据库；引擎失败即停，`cases` 可能少于测试点总数，详见 [内部判题 API §8](01-internal-api.md)。
- **错误码与安全**：HTTP 与 WS 复用同一套业务错误码，WS ack 不携带 HTTP 状态；内部接口不得暴露公网，详见 [内部判题 API §1、§12](01-internal-api.md) 与 [API 通用约定](../README.md)。

## 6. 相关文档

- [内部判题 API](01-internal-api.md)
- [判题设计](../../server/03-judge.md)
- [判题 Agent 部署与运维](../../server/07-judge-agent.md)
- [API 通用约定](../README.md)
