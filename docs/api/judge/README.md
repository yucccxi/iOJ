# 内部判题 API 索引

本文面向判题 Agent 与后端开发人员，说明主服务器与判题 Agent 之间的内部协议（v7）：启动配置、WebSocket 连接与节点注册、任务下发、setup 心跳、逐点进度、结果回报、释放/取消和测试数据下载。它**不是**面向前端或公网用户的接口。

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
| 配置 | HTTP `GET /internal/judge/config` | Agent 启动时拉取协议版本、语言、探针命令 |
| 测试数据 | HTTP `GET /internal/judge/tasks/{id}/testcases/{testcaseId}` | 下载单个 testcase ZIP |
| 调度/进度/结果 | WebSocket `/internal/judge/ws` | 节点注册、任务下发、逐点进度、终态结果、释放、取消、连接层心跳、setup 任务心跳 |

WS 使用 `{ "type": "...", "payload": {...} }` 信封，不使用 HTTP 的 `{ code, message, data }`。只有 HTTP 接口和 testcase 下载失败仍返回统一 JSON 错误信封；WS 的失败通过 `error` 消息、`task_result_ack` 或 `task_cancelled` 表达。首次 `hello` 的校验失败发生在连接注册前，服务端直接用 `1008` 关闭并在 close reason 中给出原因，不发送 `error` 文本消息。

## 3. 与前端 API 的区别

| 项 | 前端 API | 内部判题 API |
| --- | --- | --- |
| 前缀 | `/api/v1` | `/internal/judge`（HTTP） / `/internal/judge/ws`（WS） |
| 凭据 | 用户 JWT | 管理员创建的 judge key |
| 角色 | `USER` / `ADMIN` | `JUDGE` |
| 响应 | `{ code, message, data }` | HTTP 同上；WS 为 `{ type, payload }` |
| 暴露范围 | 可公网 | 仅判题网络 |
| 版本 | `/api/v1` | `ProtocolVersion.CURRENT`，当前 `7` |

两类凭据不得混用：用户 JWT 不得访问 `/internal/judge/**`，judge key 也不得访问 `/api/v1/**`。

## 4. 一次连接的生命周期

```mermaid
sequenceDiagram
    participant A as Judge Agent
    participant S as 主服务器
    participant DB as MySQL

    A->>S: GET /internal/judge/config
    S-->>A: protocolVersion=7 / requiredLanguages / probeCommands
    A->>A: 校验协议版本与全部工具链
    A->>S: WS 握手 Authorization: Bearer <key>
    S-->>A: 101 Switching Protocols
    A->>S: hello(nodeId, languages, maxConcurrency)
    S->>DB: upsert judge_nodes ONLINE
    S-->>A: hello_ack(initialLeaseMs, taskHeartbeatIntervalMs, pingIntervalMs, ...)
    loop 有任务且有空闲并发
        S-->>A: task(JudgeTask)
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

- **认证**：`Authorization: Bearer <judge-key>`。key 只在创建时返回一次，数据库只存 SHA-256 哈希；禁用/删除 key 会主动关闭已有 WS 连接。
- **协议版本**：当前 `7`；v2-v5 逐步把测试数据改为单测试点 ZIP/`testcaseRefs`，v6 删除 HTTP claim/heartbeat/result/release，新增 WS 控制面并把租约/逐点进度迁到内存；v7 增加 setup 阶段 `task_heartbeat` 和 `hello_ack.taskHeartbeatIntervalMs`，server 与所有 Agent 必须同时升级。
- **语言覆盖**：`hello.languages` 必须覆盖主服务器当前配置的全部语言；缺少时 `error` 并关闭连接。
- **任务租约**：只在主服务器内存；初始 20 秒。首个 `case_progress` 之前，Agent 通过 `task_heartbeat` 续租，单次延长到 `now + max(taskHeartbeatLeaseMs, 3 × taskHeartbeatIntervalMs)`，并受从注册时刻起的 setup 总上限 `max(initialLeaseMs, setupMaxMs)`（默认 10 分钟）约束；首个 `case_progress` 之后（任务未过期时）心跳被忽略，改由进度续租到 `now + 2×有效时限 + 10s`，不缩短已有 deadline。心跳只改内存，不写数据库。Agent 不需要 `leaseSeconds`。
- **setup 心跳**：成功静默，没有 ack；畸形心跳被忽略；任务已有进度且未过期时静默忽略；token/key/node 不匹配、租约过期或到达 setup 上限时服务端回 `task_cancelled`，`reason` 为 `heartbeat rejected`。
- **逐点进度**：`case_progress` 只改内存，不写数据库；进度可能因断线丢失，最终结果以 `task_result` 为准。
- **幂等/fencing**：同一 `claimToken` 重复 `task_result` 幂等成功；旧 token 返回 `task_result_ack(success=false, code=1005)`；testcase 下载仍用 HTTP 409 表示任务失效。
- **失败即停**：引擎在第一个失败测试点停止，`cases` 可能少于测试点总数。
- **内部错误**：HTTP 与前端 API 使用同一套错误码；WS ack 使用相同业务码，但不带 HTTP 状态。

## 6. 相关文档

- [内部判题 API](01-internal-api.md)
- [判题设计](../../server/03-judge.md)
- [判题 Agent 部署与运维](../../server/07-judge-agent.md)
- [API 通用约定](../README.md)
