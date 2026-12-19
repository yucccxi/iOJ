# 内部判题 API

本文是主服务器与判题 Agent 之间的内部协议契约（v8），读者为 Agent 开发、后端开发和判题机运维人员。协议分为 HTTP 与 WebSocket 两部分：HTTP 只负责启动配置和测试数据下载，任务调度、setup 任务心跳、逐点进度、终态结果、释放/取消和连接层心跳走 WebSocket。v8 支持交互题任务字段和 checker/interactor 探针配置。Isolate 参数和状态机解释见 [判题设计](../../server/03-judge.md)，交互题协议见 [交互题](../../server/11-interactive.md)。

> 返回目录：[内部判题 API 索引](README.md)

> **内部接口**：仅供内部调用方使用，不得暴露到公网或写进公开调用示例。生产部署必须使用内网地址、VPN 或限制来源 IP。

## 1. 认证与传输

### 1.1 Base URL、端点与认证

| 项 | 说明 |
| --- | --- |
| HTTP Base URL | `http://<server-host>:8080/internal/judge` |
| WebSocket 端点 | `ws://<server-host>:8080/internal/judge/ws`；TLS 时为 `wss://` |
| 认证 | `Authorization: Bearer <judge-key>`；HTTP 与 WS 握手使用同一请求头 |
| key 来源 | 管理员通过 `POST /api/v1/admin/judge-keys` 创建，明文只返回一次 |
| key 存储 | 服务端只存 SHA-256 哈希与 12 位前缀；Agent 把明文放在权限 0640、属主为运行用户的环境文件中 |
| 适用角色 | `ROLE_JUDGE`；用户 JWT 不适用 |

key 失效条件：

- key 不存在、被禁用、已过期，或请求头缺失/格式错误：HTTP 返回 `401 + 1002`，WS 握手返回 HTTP `401`，不升级连接。
- 使用用户 JWT 访问内部接口：`403 + 1003`（身份有效但不是 JUDGE）。
- 已建立的 WS 连接：禁用、删除 key 会立即关闭；过期由连接层 WS 心跳（`ping`/`pong`）检查周期关闭（默认每 15 秒检查一次）。
- 一个 key 只能绑定一个 `nodeId`；同一 `nodeId` 换 key 注册会在 WS `hello` 阶段以 `1008` 关闭并在 close reason 说明原因（不发送 `error` 文本，也没有 HTTP 状态码）。处理方式是换一个 `nodeId`，或删除旧 key（会级联删除旧节点）后重建。

> Agent 不需要入站端口，只需要出站访问主服务器的 HTTP 与 WS。不要把 key 放在查询参数中，避免进入 access log。

### 1.2 响应与消息信封

HTTP JSON 接口使用统一信封：

```json
{
  "code": 0,
  "message": "ok",
  "data": {}
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `code` | integer | `0` 成功，非 `0` 为错误码 |
| `message` | string | 可读错误信息 |
| `data` | object / array / null | 业务数据 |

WS 不使用该信封，所有消息都是 UTF-8 JSON 文本帧：

```json
{
  "type": "hello",
  "payload": {}
}
```

- `type` 决定 `payload` 的具体结构；消息类型见 §4。
- 单条消息上限 1 MiB（默认 `ioj.judge.ws.max-message-bytes=1048576`）。
- `GET /internal/judge/tasks/{id}/testcases/{testcaseId}` 成功时是 `application/zip`，失败时仍返回 HTTP JSON 错误信封。

### 1.3 协议版本

当前 `ProtocolVersion.CURRENT = 8`。

| 版本 | 变更 |
| --- | --- |
| v2 | 测试数据 bundle 必须是 ZIP，归档内唯一入口为旧版 `testcases.json`；旧 JSON bundle 已移除 |
| v3 | `JudgeTask` 增加 `problemId` 与整题 `bundleSha256`，用于缓存与失效判断 |
| v4 | 删除恒为空的 `testcases` 和冗余的 `testcaseBundleUrl`，所有任务从 HTTP 下载 bundle |
| v5 | 删除整题 bundle 和 `bundleSha256`，改为 `testcaseRefs`；每个 testcase 单独下载并校验 SHA-256 |
| v6 | 删除 HTTP claim/task heartbeat/result/release，新增 `/internal/judge/ws`；任务租约和逐点进度迁到主服务器内存 |
| v7 | 增加 setup 阶段 `task_heartbeat` 和 `hello_ack.taskHeartbeatIntervalMs`；首个 `case_progress` 前心跳续租，setup 受总上限约束 |
| v8 | `JudgeTask` 增加 `problemType`、`interactorCode`；bootstrap 移除 `checkerEnabled`、新增 `interactorProbeCommands`；v8 与 v7 不兼容 |

- Agent 启动时拉取 `/config`，校验 `protocolVersion == 8`；不一致时拒绝启动，退出码 `78`。在请求 `/config` 之前，Agent 先校验 `ioj.judge.isolate.box-id-count >= 2`，不足直接退出 `78`，不建立 WS 或注册节点。
- v8 与 v7 不兼容：主服务器与所有 Agent 必须同时升级，不能让旧 Agent 连接到 v8 主服务器；v8 不支持与 v7/v6 滚动混跑。
- 已运行的旧 Agent 不会在重连时重新拉取 `/config`。它向 v8 主服务器发送 `hello` 时会在注册前被 `1008` 关闭，原因写入 close reason（`协议版本不匹配，请升级判题 Agent`）；Agent 按普通断线退避重连，不能领取任务。重启后重新拉取 `/config` 才会以退出码 `78` 退出。
- 请求中不再有 `protocolVersion` 诊断字段；兼容性由启动校验和 WS `hello` 校验共同保证。

## 2. 启动配置

### 2.1 获取 Agent 配置

`GET /internal/judge/config` ｜ Bearer judge key

Agent 启动时调用一次，获取协议版本、必须支持的语言、语言命令快照、checker/interactor 两组工具链探测命令。checker 与 interactor 没有执行开关，其运行限制由 Agent 本地配置决定，不在此响应中。

**请求**：无参数、无请求体。

**成功响应**

```json
{
  "code": 0,
  "message": "ok",
  "data": {
    "protocolVersion": 8,
    "configVersion": "<sha256-hex>",
    "requiredLanguages": ["JAVA", "CPP", "C", "PYTHON3"],
    "languages": {
      "JAVA": {
        "sourceFile": "Main.java",
        "compileCommand": "javac -encoding UTF-8 -d . Main.java",
        "runCommand": "java -Xmx{memoryMb}m -Xss64m -XX:+UseSerialGC Main",
        "runWrapper": "exec {command}",
        "timeMultiplier": 2.0,
        "isolateProcesses": 64,
        "isolateMemoryExtraMb": 256,
        "copySourceToRun": false,
        "probeCommands": ["javac -version", "java -version"]
      },
      "CPP": {
        "sourceFile": "main.cpp",
        "compileCommand": "g++ -O2 -std=c++17 -pipe -o main main.cpp",
        "runCommand": "./main",
        "runWrapper": "ulimit -v {memoryKb}; ulimit -s 65536; exec {command}",
        "timeMultiplier": 1.0,
        "isolateProcesses": 1,
        "isolateMemoryExtraMb": 16,
        "copySourceToRun": false,
        "probeCommands": ["g++ --version"]
      },
      "C": {
        "sourceFile": "main.c",
        "compileCommand": "gcc -O2 -std=c11 -pipe -o main main.c",
        "runCommand": "./main",
        "runWrapper": "ulimit -v {memoryKb}; ulimit -s 65536; exec {command}",
        "timeMultiplier": 1.0,
        "isolateProcesses": 1,
        "isolateMemoryExtraMb": 16,
        "copySourceToRun": false,
        "probeCommands": ["gcc --version"]
      },
      "PYTHON3": {
        "sourceFile": "main.py",
        "compileCommand": "python3 -m py_compile main.py",
        "runCommand": "python3 main.py",
        "runWrapper": "ulimit -v {memoryKb}; exec {command}",
        "timeMultiplier": 3.0,
        "isolateProcesses": 1,
        "isolateMemoryExtraMb": 64,
        "copySourceToRun": true,
        "probeCommands": ["python3 --version"]
      }
    },
    "checkerProbeCommands": ["g++ --version"],
    "interactorProbeCommands": ["g++ --version"]
  }
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `data.protocolVersion` | integer | 内部协议版本，当前 `8` |
| `data.configVersion` | string | 协议版本、语言配置以及 checker/interactor 探针配置的 SHA-256（十六进制），用于诊断 |
| `data.requiredLanguages` | string[] | Agent 必须支持的全部语言；等于主服务器 `ioj.judge.languages` 的 key 集合 |
| `data.languages` | object | 按语言名索引的命令快照，见 §9.2 |
| `data.checkerProbeCommands` | string[] | 校验 checker 编译器的命令；默认 `["g++ --version"]`；不再有 `checkerEnabled` 开关 |
| `data.interactorProbeCommands` | string[] | 校验 interactor 编译器的命令；默认 `["g++ --version"]` |

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 401 | `1002` | key 缺失、错误、禁用或过期 |
| 403 | `1003` | 使用了用户 JWT 而不是 judge key |
| 500 | `1500` | 服务端内部错误 |

**行为说明**

- `requiredLanguages` 是所有 Agent 的“同构”要求：主服务器支持的语言，每台 Agent 都必须具备对应工具链，不得只领部分语言。
- Agent 必须在启动时逐条执行 `probeCommands`，全部退出码为 0 才算通过；缺任意语言必须拒绝启动，不会建立 WS 或接收任务。
- 启动校验还包括：启动最前面检查 `ioj.judge.isolate.box-id-count >= 2`（不足直接退出 `78`，不请求 `/config`、不建立 WS/注册节点）；`requiredLanguages` 非空；每种语言的 `sourceFile`/`runCommand` 非空、`probeCommands` 非空；`checkerProbeCommands` 与 `interactorProbeCommands` 都非空且全部命令成功；`isolate.binary` 非空并执行 `isolate --version` 与 `--check-config`。任一失败都以退出码 `78` 拒绝启动。
- `configVersion` 只用于日志/诊断，不参与权限判断。
- 语言命令的权威来源是主服务器；Agent 本地只配置 Isolate 路径、box id、额外挂载目录、checker/interactor 运行限制等机器参数。
- checker/interactor 没有远程执行开关；`checkerProbeCommands` 与 `interactorProbeCommands` 均为主服务器下发的必选探针，缺一不可；checker 的时限、内存或编译限制由 Agent 本地 `ioj.judge.checker.*` 决定，交互器由 `ioj.judge.interactor.*` 决定。

## 3. WebSocket 连接与节点注册

### 3.1 握手与 hello

`GET /internal/judge/ws`（WebSocket Upgrade）｜ Bearer judge key

- 握手由 judge key 认证过滤器完成认证，服务端把 `keyId` 写入 WS session attributes。
- 允许无 `Origin` 的客户端（Agent 不是浏览器）；服务端配置 `setAllowedOriginPatterns("*")`，安全边界由 judge key 与内网限制保证。
- 连接建立后 5 秒内必须发送 `hello`；服务端在连接层 WS 心跳检查时关闭超时的未注册连接。
- 同一 `nodeId` 重复连接：新连接替换旧连接，旧连接被关闭，旧连接上的任务会被重排。
- 同一 key 只能绑定一个 `nodeId`；`hello` 中的 nodeId 与数据库绑定不一致时以 `1008` 关闭（不发送 `error` 文本，close reason 给出原因）。

`hello` 字段：

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `protocolVersion` | integer | 是 | 必须等于 `8` |
| `nodeId` | string | 是 | Agent 实例唯一 id，一台 Agent 一个 |
| `hostname` | string / null | 否 | 主机名，供运维查看 |
| `version` | string / null | 否 | Agent 版本 |
| `languages` | string[] | 是 | 必须覆盖主服务器当前 `ioj.judge.languages` 的全部 key |
| `maxConcurrency` | integer | 否 | 最大并发；小于 1 时按 1 处理 |
| `isolateVersion` | string / null | 否 | Isolate 版本；当前 Agent 默认上报 `null` |

```json
{
  "type": "hello",
  "payload": {
    "protocolVersion": 8,
    "nodeId": "judge-1",
    "hostname": "judge-1.campus",
    "version": "0.0.1",
    "languages": ["JAVA", "CPP", "C", "PYTHON3"],
    "maxConcurrency": 2,
    "isolateVersion": "2.7"
  }
}
```

`hello_ack` 字段：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `protocolVersion` | integer | 服务端协议版本，当前 `8` |
| `nodeId` | string | 注册成功的节点 id |
| `serverTimeEpochMs` | integer | 服务端墙钟时间，Unix epoch 毫秒 |
| `initialLeaseMs` | integer | 任务下发后的初始内存租约，默认 `20000` |
| `progressLeaseMultiplier` | number | 每个测试点完成后的租约倍数，默认 `2` |
| `progressLeaseExtraMs` | integer | 每个测试点完成后的额外租约，默认 `10000` |
| `pingIntervalMs` | integer | 服务端连接层 ping 间隔，默认 `15000` |
| `taskHeartbeatIntervalMs` | integer | setup 阶段任务心跳间隔，默认 `5000`；`0` 时 Agent 不启动任务心跳；由 `ioj.judge.dispatch.task-heartbeat-interval-ms` 下发 |

```json
{
  "type": "hello_ack",
  "payload": {
    "protocolVersion": 8,
    "nodeId": "judge-1",
    "serverTimeEpochMs": 1765458000000,
    "initialLeaseMs": 20000,
    "progressLeaseMultiplier": 2,
    "progressLeaseExtraMs": 10000,
    "pingIntervalMs": 15000,
    "taskHeartbeatIntervalMs": 5000
  }
}
```

`hello` 成功后：

- 服务端登记节点为 `ONLINE`，记录语言、并发、hostname、version 和最近心跳时间；
- 注册 session，发送 `hello_ack`，唤醒 dispatcher；
- 在 `hello_ack` 之前，Agent 不得把收到的 task 当作可执行任务。

### 3.2 关闭、离线与重连

| 场景 | 服务端行为 | Agent 行为 |
| --- | --- | --- |
| 正常关闭 / 网络断开 | `JudgeSessionRegistry` 移除 session，标记节点 `OFFLINE`，立即重排该连接的任务 | 取消所有本地任务，丢弃未确认结果，退避重连 |
| 同一 nodeId 新连接 | 旧连接以 `1008` 关闭，reason `replaced`；旧连接任务重排 | 旧连接停止；新连接重新 hello |
| 5 秒内未 hello | 未注册连接被关闭（`1008`，reason `hello timeout`） | 检查启动逻辑，重连后先发 hello |
| 首次 hello 校验失败（协议版本、语言、nodeId/key） | 连接尚未注册，不发送 `error` 文本；以 `1008` 关闭并在 close reason 给出原因。协议版本不符的 reason 为 `协议版本不匹配，请升级判题 Agent` | 修正认证/语言配置或升级到同一协议版本后重连 |
| key 禁用/删除 | 事件触发，立即关闭该 key 的连接（`1008`，reason `key expired`） | 认证失败，退出 `78`，不要无限重连 |
| key 过期 | 连接层心跳检查时关闭连接（`1008`，reason `key expired`） | 重新创建/启用 key 后重启 |
| 超过 `node-offline-seconds` 无任何入站消息 | 关闭连接（`4500`，reason `stale`）并重排任务 | 检查网络和 ping/pong 处理，重连 |

- 连接关闭后，Agent 不得再补发旧任务的 `case_progress` 或 `task_result`；重连后只接收新任务。
- 服务端不依赖数据库租约判断任务归属；WS 关闭会立即触发重排。
- 关闭码 `1008` 通常表示策略/认证问题，不要原样无限重试；`4500`（Spring `SESSION_NOT_RELIABLE`）通常表示半开连接，可以重连。
- 节点列表的在线状态、运行中任务数和最近心跳时间以管理接口为准，见 [管理后台](../frontend/05-admin.md#6-判题节点列表)。

### 3.3 连接层心跳（ping/pong）

服务端每 `pingIntervalMs`（默认 15 秒）发送：

```json
{
  "type": "ping",
  "payload": { "nonce": 123456789 }
}
```

Agent 必须原样返回 `nonce`：

```json
{
  "type": "pong",
  "payload": { "nonce": 123456789 }
}
```

注册后的任意入站 WS 消息（包括 `pong`、`task_heartbeat`、`case_progress`、`task_result`、`task_release`）都会刷新服务端的 `lastSeenAt`。超过 `ioj.judge.dispatch.node-offline-seconds`（默认 90 秒）没有任何入站消息，连接按半开处理。`task_heartbeat` 是 setup 租约续租，不是连接层 `ping` 的替代；服务端仍按 `pingIntervalMs` 发送 `ping`。

### 3.4 任务心跳（setup）

`task_heartbeat` 是客户端 → 服务端的独立消息，只在首个 `case_progress` 之前用于延长 setup 租约；它不是连接层 ping/pong。

```json
{
  "type": "task_heartbeat",
  "payload": {
    "submissionId": 500,
    "claimToken": "9f1c2d3e4a5b6c7d8e9f0a1b2c3d4e5f"
  }
}
```

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `submissionId` | integer | 是 | 当前 setup 中的提交 id |
| `claimToken` | string | 是 | 当前 claim 的 fencing token |

行为：

- Agent 接受 `task` 后立即发送一次，之后每 `hello_ack.taskHeartbeatIntervalMs`（默认 `5000`，`0` 不启动）发送；首个 `case_progress` 成功发送后、任务结束、收到 `task_cancelled`、断线或 Agent 停机时停止。
- 同一连接上的消息按现有单线程 executor 串行处理；成功静默，没有 ack。
- 任务已有首个 `case_progress` 且未过期：静默忽略（`IGNORED`），不延长租约，也不回错误。
- 任务不存在、key/node/claimToken 不匹配、租约已过期或到达 setup 总上限：返回 `task_cancelled`，`reason` 为 `heartbeat rejected`。Agent 应停止该任务；任务是否重新入队仍由 reaper/断线逻辑决定。
- 缺少 `submissionId`、`claimToken` 缺失或空白的畸形心跳：只记录日志并忽略，不产生业务响应，不延长租约。
- 心跳只修改内存 deadline，不写数据库，也不更新逐点进度；首个 `case_progress` 后由进度租约接管。租约计算和 setup 上限见 §10.1。

## 4. 消息一览

### 4.1 客户端 → 服务端

| type | 作用 | payload 关键字段 |
| --- | --- | --- |
| `hello` | 注册节点；连接后的第一条消息 | `protocolVersion`、`nodeId`、`hostname`、`version`、`languages`、`maxConcurrency`、`isolateVersion` |
| `case_progress` | 回报一个已完成的测试点 | `submissionId`、`claimToken`、`ordinal`、`status`、`timeUsedMs`、`memoryUsedKb`、`message` |
| `task_heartbeat` | setup 阶段续租；首个 `case_progress` 前有效 | `submissionId`、`claimToken` |
| `task_result` | 回报完整终态结果 | `submissionId`、`claimToken`、`status`、`timeUsedMs`、`memoryUsedKb`、`compileMessage`、`judgeMessage`、`cases` |
| `task_release` | 释放尚未执行的任务 | `submissionId`、`claimToken`、`reason` |
| `pong` | 回应服务端心跳 | `nonce`（原样返回） |

### 4.2 服务端 → 客户端

| type | 作用 | payload 关键字段 |
| --- | --- | --- |
| `hello_ack` | 节点注册成功，可以接收任务 | `protocolVersion`、`nodeId`、`serverTimeEpochMs`、`initialLeaseMs`、`progressLeaseMultiplier`、`progressLeaseExtraMs`、`pingIntervalMs`、`taskHeartbeatIntervalMs` |
| `task` | 下发一个任务 | 与 `JudgeTask` 相同；没有 `leaseSeconds` |
| `task_cancelled` | 任务已被重排/失效，Agent 必须停止并丢弃结果 | `submissionId`、`claimToken`、`reason` |
| `task_result_ack` | 终态结果已落库或幂等成功/失败 | `submissionId`、`claimToken`、`success`、`code`、`message`、`retryable` |
| `ping` | 连接层心跳 | `nonce` |
| `error` | 协议/鉴权/业务错误 | `code`、`message` |

- 未知 `type`：已注册连接收到服务端 `error`，当前连接保持。
- 首次 `hello` 校验失败（协议版本不符、语言缺失、nodeId 为空/冲突、key 失效）：连接尚未注册，服务端不发送 `error` 文本，直接以 `1008` 关闭并在 close reason 给出原因；协议版本不符的 reason 为 `协议版本不匹配，请升级判题 Agent`。
- 非法 JSON、缺少 `type`：已注册连接收到 `error` 后以 `1008` 关闭；未注册连接（包括在 `hello` 前发送其他消息）仅按关闭处理，不发送 `error` 文本。
- 已注册连接重复 `hello`：服务端发送 `error` 后以 `1008` 关闭。

## 5. 任务下发与领取

### 5.1 任务消息

`task` 的 `payload` 是 `JudgeTask`：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `taskId` | integer | 当前实现等于 `submissionId` |
| `submissionId` | integer | 被评测的提交 id |
| `problemId` | integer | 题目数据库 id；Agent 用作测试数据缓存目录的 key |
| `claimToken` | string | fencing token，32 位十六进制；进度/结果/释放必须原样带回 |
| `language` | string | 提交语言 |
| `code` | string | 源代码 |
| `timeLimitMs` | integer | 题目基准时限；运行时限 = 基准 × `languageConfig.timeMultiplier` |
| `memoryLimitMb` | integer | 题目内存限制 |
| `languageConfig` | object | 主服务器的语言命令快照，见 §9.2 |
| `problemType` | string | 题目类型：`STANDARD` / `INTERACTIVE`（缺省/`null` 时协议对象回退 `STANDARD`） |
| `checkerCode` | string / null | 自定义判题器源码；标准题无 checker 时为 `null`（使用内置逐行 token 比较）；交互题应为 `null` |
| `interactorCode` | string / null | 交互题交互器源码；非交互题或未配置时为 `null`；与 `checkerCode` 在题目接口层严格互斥 |
| `testcaseRefs` | array | 测试用例引用列表，至少一项；元素字段见 §9.4 |

```json
{
  "type": "task",
  "payload": {
    "taskId": 500,
    "submissionId": 500,
    "problemId": 42,
    "claimToken": "9f1c2d3e4a5b6c7d8e9f0a1b2c3d4e5f",
    "language": "JAVA",
    "code": "public class Main { ... }",
    "timeLimitMs": 1000,
    "memoryLimitMb": 256,
    "languageConfig": {
      "sourceFile": "Main.java",
      "compileCommand": "javac -encoding UTF-8 -d . Main.java",
      "runCommand": "java -Xmx{memoryMb}m -Xss64m -XX:+UseSerialGC Main",
      "runWrapper": "exec {command}",
      "timeMultiplier": 2.0,
      "isolateProcesses": 64,
      "isolateMemoryExtraMb": 256,
      "copySourceToRun": false,
      "probeCommands": ["javac -version", "java -version"]
    },
    "problemType": "STANDARD",
    "checkerCode": null,
    "interactorCode": null,
    "testcaseRefs": [
      { "id": 482910375621, "ordinal": 1, "sha256": "<sha256-hex>", "size": 12345 }
    ]
  }
}
```

### 5.2 下发规则

- 候选 id 来自主服务器内存待判队列；dispatcher 从队列取候选，按在线节点空闲槽位推送。
- 领取通过条件更新 CAS 完成：只把仍为 `PENDING` 的任务改为 `JUDGING`，影响 0 行的陈旧候选直接丢弃。
- claim 成功后，`buildTask` 在事务外读取题目、testcase manifest、checker 源码、interactor 源码和 `problemType`；构建失败会把提交标记为 `SYSTEM_ERROR`。
- 交互题任务（`problemType=INTERACTIVE`）携带 `interactorCode`，标准题任务携带 `checkerCode`（可为 `null`）；两类源码在题目服务层严格互斥。
- dispatcher 在发送 `task` 前登记内存租约；发送失败时移除租约、释放数据库 claim 并把 id 放回队列。
- 单节点在途任务数不超过 `hello.maxConcurrency`；服务端以自身 active 计数为准，不信任 Agent 上报。
- Agent 收到 task 但没有空闲执行槽时，必须立即发送 `task_release`，服务端释放并重新排队。
- 新提交的 pending 事件在事务提交后入队（`AFTER_COMMIT`）；dispatcher 的兜底定时 tick、运行期 `PendingSubmissionReconciliation`（默认 30 秒）和启动恢复共同保证不漏任务。
- 节点断线、租约过期、达到最大尝试次数分别按 §10 处理；setup 阶段心跳见 §3.4，只在首个 `case_progress` 前有效。

## 6. 逐点进度与终态结果

### 6.1 逐点进度

`case_progress` 字段：

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `submissionId` | integer | 是 | 提交 id |
| `claimToken` | string | 是 | 当前 claim 的 fencing token |
| `ordinal` | integer | 是 | 测试点编号，必须 > 0 |
| `status` | string | 是 | 该测试点终态，不含 `PENDING/JUDGING` |
| `timeUsedMs` | integer / null | 否 | 该点耗时，不得为负 |
| `memoryUsedKb` | integer / null | 否 | 该点内存，不得为负 |
| `message` | string / null | 否 | 该点结果说明；Agent 侧建议最多 1024 字符，服务端进度链路不截断，最终落库时再按 1024 字符截断 |

```json
{
  "type": "case_progress",
  "payload": {
    "submissionId": 500,
    "claimToken": "9f1c2d3e4a5b6c7d8e9f0a1b2c3d4e5f",
    "ordinal": 1,
    "status": "ACCEPTED",
    "timeUsedMs": 3,
    "memoryUsedKb": 2048,
    "message": "congratulations!"
  }
}
```

行为：

- 服务端校验 active task 存在、key/node/claimToken 匹配、租约未过期、ordinal/状态/耗时合法。
- 同一 ordinal 重复到达按覆盖处理；逐点结果按 ordinal 排序保存在内存。
- 合法进度会刷新内存租约；进度不写数据库，也不是最终结果。
- 缺少 `submissionId` 的进度被忽略；其他不合法进度（错误 token、过期、非法字段等）会让服务端发送 `task_cancelled`，reason 为 `progress rejected`，Agent 应停止该任务。
- 进度是 best-effort：断线可能丢失部分进度；最终结果以 `task_result` 为准。

### 6.2 终态结果

`task_result` 字段：

| 字段 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `submissionId` | integer | 是 | — | 提交 id |
| `claimToken` | string | 是 | — | 当前 claim 的 fencing token |
| `status` | string | 是 | — | 终态：`ACCEPTED` / `WRONG_ANSWER` / `TIME_LIMIT_EXCEEDED` / `MEMORY_LIMIT_EXCEEDED` / `OUTPUT_LIMIT_EXCEEDED` / `RUNTIME_ERROR` / `COMPILATION_ERROR` / `CHECKER_ERROR` / `SYSTEM_ERROR` |
| `timeUsedMs` | integer / null | 否 | `null` | 整体最大耗时（毫秒） |
| `memoryUsedKb` | integer / null | 否 | `null` | 整体内存峰值（KB） |
| `compileMessage` | string / null | 否 | `null` | 编译器输出；仅编译错误时有意义 |
| `judgeMessage` | string / null | 否 | `null` | 整体结果说明；正常终态为最后一条 `cases[].message`，`SYSTEM_ERROR` 和判题器/交互器准备失败为系统或 `CHECKER_ERROR` 说明，编译错误为 `null` |
| `cases` | array | 否 | `[]` | 逐测试点结果；允许为空 |

`cases` 每一项：

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `ordinal` | integer | 是 | 测试点编号，必须 > 0 且不重复 |
| `status` | string | 是 | 终态，不含 `PENDING/JUDGING` |
| `timeUsedMs` | integer / null | 否 | 该点耗时，不得为负 |
| `memoryUsedKb` | integer / null | 否 | 该点内存，不得为负 |
| `message` | string / null | 否 | 该点结果说明，最多 1024 字符 |

内置比较器：AC 为 `congratulations!`；WA 为 `Wrong answer at token N: contestant output: <实际>, expected: <期望>`，空 token 显示 `<empty>`，缺失 token 显示 `<missing>`，始终包含 `expected:`（单个 token 超过 200 字符会截断并加 `...`）。运行阶段异常：TLE/MLE/OLE 为固定英文文案；RE 为 stderr 或信号说明，无 stderr 且无信号时为 `Non-zero exit code`。自定义 checker：exit 0/1/2 的 stdout 会去除首尾空白并截断到 `messageLimitBytes`（默认 1024 字符）；exit 2 无输出为 `Presentation Error`，exit 0/1 无输出为 `null`；其他退出码或执行异常使用 stderr 或固定说明。

交互题：交互器退出码 `0/1/2` 的 stdout 规则与自定义 checker 完全一致（含 `Presentation Error`/`null` 回退与截断）；交互器故障（编译/准备失败、超时、OOM、崩溃/信号、非法退出码、交互器向选手输出超限）统一为 `CHECKER_ERROR`，诊断取交互器 stderr 或固定说明，编译/准备失败时 `cases=[]`；交互器退出 `1/2` 为 `WRONG_ANSWER` 且优先于选手后续崩溃/TLE/MLE/OLE；交互器退出 `0` 后要求选手正常退出 `0` 且无异常才 `ACCEPTED`，否则按选手异常状态（宽限超时终止按 TLE）；交互器未判定前选手异常则直接报告选手状态；交互题选手 TLE/MLE/OLE 使用固定英文文案，RE 固定为 `Killed by signal`（有信号）或 `Non-zero exit code`（非零退出），**不得返回选手 stderr**；交互题耗时/内存只统计选手进程 meta。

```json
{
  "type": "task_result",
  "payload": {
    "submissionId": 500,
    "claimToken": "9f1c2d3e4a5b6c7d8e9f0a1b2c3d4e5f",
    "status": "WRONG_ANSWER",
    "timeUsedMs": 3,
    "memoryUsedKb": 2048,
    "compileMessage": null,
    "judgeMessage": "output mismatch",
    "cases": [
      {
        "ordinal": 1,
        "status": "WRONG_ANSWER",
        "timeUsedMs": 3,
        "memoryUsedKb": 2048,
        "message": "output mismatch"
      }
    ]
  }
}
```

### 6.3 结果确认

服务端处理终态结果后发送 `task_result_ack`：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `submissionId` | integer | 提交 id |
| `claimToken` | string | 上报的 claim token |
| `success` | boolean | 结果已持久化或幂等成功时为 `true` |
| `code` | integer | 失败时的业务错误码；成功为 `0` |
| `message` | string | 可读说明 |
| `retryable` | boolean | Agent 是否可用同一 token 重试 |

处理规则：

- 校验 claimToken 非空、status 必须是终态、cases 合法（ordinal > 0 且不重复、耗时/内存非负）。
- 缺少 `submissionId` 或 payload 无法转换：返回 `task_result_ack(success=false, code=1000, retryable=false)`；提交不存在返回 `code=4001`（经业务错误映射）；active task 属于其他 key 返回 `code=1005`；`claimToken` 为空、status 非终态或 cases 非法返回 `code=1000`。
- 只有数据库仍为 `JUDGING` 且 `claim_token` 匹配时才写入；旧 token 或已重领的任务返回 `success=false, code=1005, retryable=false`。
- 同一 token 且提交已有 `judgedAt` 时，重复回报视为幂等成功，不重复写、不重复增加通过数。
- `ACCEPTED` 只在结果事务提交后通过事件更新 `problems.accepted_count`：仅当题目此时存在且当前状态为 `PUBLISHED` 时条件 UPDATE 才 `+1`，否则影响 0 行并跳过（记录 debug 日志）；监听器失败只记日志，不回滚或改变已提交结果；同一 token 重复回报幂等、不重复增加。
- `compileMessage` / `judgeMessage` 最多保留 65536 字符，`cases[].message` 最多 1024 字符；这些限制只在最终结果落库时截断，进度和 completed cache 使用原始结果，不在该链路截断。
- 成功或幂等成功后，active 条目移入 completed cache（默认保留 60 秒，周期清理最长约 70 秒），轮询接口在这段时间内仍可读到终态和完整 cases。
- 数据库瞬时错误返回 `success=false, code=1500, retryable=true`；Agent 可在租约有效期内用同一 token 重试。其他业务错误（`1000`/`1005`/`4001` 等）`retryable=false`，不可重试。
- 落库成功但 ack 丢失时，Agent 重发同一结果；服务端即使 active 已删除也执行幂等判断。重复结果不会重新写 completed cache。

### 6.4 任务释放

`task_release` 字段：

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `submissionId` | integer | 是 | 提交 id |
| `claimToken` | string | 是 | 要释放的 claim |
| `reason` | string / null | 否 | 保留的释放原因字段；当前服务端不记录该值 |

- 服务端不返回 ack；释放成功时提交回到 `PENDING`，清空 `judge_key_id/judge_node_id/claim_token/claimed_at`，`attempt_count` 不重置。
- 只释放 token 匹配且仍为 `JUDGING` 的任务；不匹配时不修改 active/数据库状态，但 handler 仍会释放该提交在当前连接上的在途槽位并唤醒调度器。
- 已开始执行的任务应通过 `task_cancelled` 或正常结果结束，不得先 release 再回报结果；旧 token 的结果会被 1005 拒绝。
- Agent 正常停机时关闭 WS（服务端按断线重排），取消本地任务并最多等待执行线程 30 秒后强制中断；停机时不发送 `task_release`。

## 7. 测试用例下载（HTTP）

### 7.1 下载 testcase ZIP

`GET /internal/judge/tasks/{submissionId}/testcases/{testcaseId}?claimToken=...&sha256=...` ｜ Bearer judge key

`task` 消息中的每个 `testcaseRefs` 元素都通过该接口下载。每个测试用例单独打包成一个 ZIP；Agent 本地缓存命中时可跳过下载。

**路径 / 查询参数**

| 参数 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `submissionId` | integer | 是 | 提交 id，也就是 `task.taskId` |
| `testcaseId` | integer | 是 | 测试用例 id，来自 `testcaseRefs[].id` |
| `claimToken` | string | 是 | 当前租约 token |
| `sha256` | string | 是 | 该测试用例的 SHA-256；用于防止把替换后的内容交给旧任务 |

**成功响应**

| 项 | 值 |
| --- | --- |
| HTTP | `200` |
| `Content-Type` | `application/zip` |
| `Content-Length` | 该 ZIP 的字节数 |
| `Content-Disposition` | `attachment; filename="testcase-<testcaseId>.zip"` |
| `Cache-Control` | `no-store` |
| 归档内容 | 两个 UTF-8 条目：`<random>.in` 和 `<random>.out`，条目名是随机 key，不是 ordinal |
| 大小限制 | 下载接口本身不额外限制 ZIP 大小；单条输入/输出的上传上限由 `ioj.problem.max-testcase-bytes`（`IOJ_PROBLEM_MAX_TESTCASE_BYTES`）配置，默认值见部署文档 §3.1 |

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 400 | `1000` | `claimToken` 或 `sha256` 缺失、为空 |
| 404 | `4001` | 提交不存在 |
| 409 | `1005` | 内存 active 任务不存在/已过期/key 不匹配；提交不再是 `JUDGING`；`claimToken` 不匹配；`testcaseId` 不存在；bundle SHA-256 与查询参数不一致 |
| 500 | `1500` | manifest/bundle 读取异常等服务端内部错误 |
| 401 | `1002` | key 无效 |
| 403 | `1003` | 非 JUDGE 身份 |

**校验顺序**：

1. 参数非空校验（`claimToken` / `sha256` 缺失或为空返回 `400/1000`）；
2. 内存 active task 存在，且 `submissionId + claimToken + keyId` 匹配、租约未过期；
3. 数据库提交仍为 `JUDGING` 且 `claim_token` 匹配；
4. 当前 testcase bundle 的 SHA-256 与查询参数一致。

第 2-4 步任一不匹配返回 `409`。由于内存校验在前，任务已不在 active 时即使提交不存在也可能先得到 409，而不是 404；Agent 不应依赖 404 判断任务状态。

**行为说明**

- 下载必须使用 `task` 消息中的同一个 `claimToken`；租约过期或被重领后返回 `409`。
- 服务端从该题的 `manifest.json` 读取当前 testcase bundle，比较当前 bundle 的 SHA-256 与查询参数 `sha256`；不一致时返回 `409`，防止任务下发后测试用例被替换。
- Agent 必须校验 HTTP 状态和 `Content-Type`，不得把 HTML 错误页当 ZIP 解压。
- ZIP 只有 `<random>.in` 和 `<random>.out` 两个条目，没有整题 bundle。
- Agent 下载后再计算一次 SHA-256，与 `testcaseRefs[].sha256` 比较；不一致或收到 `409` 时不得使用该内容，应发送 `task_release` 并等待新任务。
- 响应 `Cache-Control: no-store`；重复下载是安全的，但会增加带宽。
- 下载请求本身不延长内存租约；首个 `case_progress` 前，Agent 的 setup `task_heartbeat` 会为包含下载/编译在内的 setup 阶段续租，但受 setup 总上限约束（见 §10.1）。

## 8. 典型时序

```mermaid
sequenceDiagram
    participant A as Judge Agent
    participant S as 主服务器
    participant DB as MySQL
    participant FE as 前端

    A->>S: GET /internal/judge/config（HTTP）
    S-->>A: protocolVersion=8 / languages / checker probes / interactor probes
    A->>A: 工具链 + Isolate 自检
    A->>S: WS 握手 Authorization: Bearer <key>
    S-->>A: 101 Switching Protocols
    A->>S: hello(nodeId, languages, maxConcurrency)
    S->>DB: upsert judge_nodes ONLINE
    S-->>A: hello_ack
    S->>S: 从 pendingQueue 取候选，CAS claim
    S->>DB: UPDATE submissions SET JUDGING, claim_token ...
    S-->>A: task(JudgeTask)
    A->>A: 下载/校验 testcase，编译，逐点运行
    loop 首个 case_progress 之前
        A->>S: task_heartbeat(submissionId, claimToken)
        S->>S: 延长内存 setup lease（受 setup-max 上限）
    end
    loop 每个测试点
        A->>S: case_progress(ordinal, status, time, memory)
        S->>S: 更新内存进度，延长租约
        FE->>S: GET /api/v1/submissions/progress?ids=500
        S-->>FE: JUDGING + 已完成的 cases
    end
    A->>S: task_result(JudgeResult)
    S->>DB: 事务：submissions 终态 + submission_cases
    S-->>A: task_result_ack(success=true)
    S->>S: 进度移入 completed cache（保留 60 秒，周期清理最长约 70 秒）
    FE->>S: GET /api/v1/submissions/progress?ids=500
    S-->>FE: ACCEPTED + 完整 cases（从内存读）
```

异常分支：

- WS 断开：Agent 停止 setup 心跳并按 `claimToken` 取消本地任务；服务端立即重排该连接任务。
- 租约过期/心跳到达 setup 上限：reaper/心跳拒绝发送 `task_cancelled`，DB 条件更新回 `PENDING` 或 `SYSTEM_ERROR`。
- 结果落库失败：ack `retryable=true`，Agent 用同一 token 重试；不可重试时停止。
- 服务器重启：所有 `JUDGING` 重排/失败，内存进度丢失；旧 Agent 的结果因 claim token 变化被拒绝。

## 9. 数据模型

### 9.1 语言枚举

| 值 | 含义 |
| --- | --- |
| `JAVA` | Java 21 |
| `CPP` | C++17 |
| `C` | C11 |
| `PYTHON3` | Python 3 |

语言命令来自主服务器配置，不在 Agent 本地维护。新增语言时，先在 `judge-protocol` 的 `Language` 枚举增加值，重新构建并部署 server 与所有 judge-agent jar，再在主服务器增加 `ioj.judge.languages` 配置并在各判题机安装工具链后重启 Agent。

### 9.2 `JudgeLanguageConfig`

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `sourceFile` | string | 源代码写入的文件名 |
| `compileCommand` | string / null | 编译命令；解释型语言可为 `null` |
| `runCommand` | string | 运行命令，支持 `{memoryMb}` / `{memoryKb}` / `{timeMs}` 占位符 |
| `runWrapper` | string / null | 保留字段；当前 Isolate 引擎不使用 |
| `timeMultiplier` | number | 题目时限的倍数；Java 2.0、Python 3.0 |
| `isolateProcesses` | integer / null | 运行阶段允许的进程/线程数；Java 64，其余通常 1 |
| `isolateMemoryExtraMb` | integer / null | 运行阶段在题目内存上额外预留的 MB；Java 256 |
| `copySourceToRun` | boolean | 是否把源码复制到每个运行目录（Python 需要） |
| `probeCommands` | string[] | 启动时校验工具链的命令，每条退出码必须为 0 |

### 9.3 `JudgeTask`

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `taskId` | integer | 当前实现等于 `submissionId` |
| `submissionId` | integer | 提交 id |
| `problemId` | integer | 题目数据库 id；用于缓存目录 `{problemId}` |
| `claimToken` | string | fencing token，32 位十六进制 |
| `language` | string | 语言枚举 |
| `code` | string | 源代码 |
| `timeLimitMs` | integer | 题目基准时限 |
| `memoryLimitMb` | integer | 题目内存限制 |
| `languageConfig` | object | 语言命令快照 |
| `problemType` | string | 题目类型：`STANDARD` / `INTERACTIVE`；缺省/`null` 时按 `STANDARD` 处理 |
| `checkerCode` | string / null | 判题器源码；无 checker 时为 `null` |
| `interactorCode` | string / null | 交互器源码；非交互题或未配置时为 `null` |
| `testcaseRefs` | array | 测试用例引用列表，元素为 `JudgeTestcaseRef` |

`JudgeTask` 不再包含 `leaseSeconds`；Agent 不需要知道服务端租约剩余时间。

### 9.4 `JudgeTestcaseRef`

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | integer | 测试用例 id，题目内唯一 |
| `ordinal` | integer | 编号，从 1 开始；允许因删除出现空位 |
| `sha256` | string | 该测试用例 ZIP 的 SHA-256（64 位小写十六进制） |
| `size` | integer | ZIP 字节数 |

### 9.5 WS 消息模型

- `JudgeCaseProgress` 字段见 §6.1。
- `JudgeTaskResult` 字段见 §6.2；`JudgeResult` 是服务端内部转换后的结果模型，字段相同但不含 `submissionId`。
- `JudgeTaskResultAck` 字段见 §6.3。
- `JudgeTaskCancelled`：`submissionId`、`claimToken`、`reason`。
- `JudgeTaskHeartbeat`：`submissionId`、`claimToken`，见 §3.4。
- `JudgeTaskRelease`：`submissionId`、`claimToken`、`reason`。
- `JudgePing` / `JudgePong`：`nonce`。
- `JudgeWsError`：`code`、`message`。

### 9.6 提交状态与结果状态

终态：`ACCEPTED`、`WRONG_ANSWER`、`TIME_LIMIT_EXCEEDED`、`MEMORY_LIMIT_EXCEEDED`、`OUTPUT_LIMIT_EXCEEDED`、`RUNTIME_ERROR`、`COMPILATION_ERROR`、`CHECKER_ERROR`、`SYSTEM_ERROR`。

`PENDING` / `JUDGING` 不是合法结果状态；通过 WS 回报它们会返回 ack `code=1000`（结果只通过 WS 回报，当前没有 HTTP 结果接口）。

`CHECKER_ERROR` 表示题目自带判题器或交互器失败（含交互器编译/准备失败、超时、OOM、崩溃、非法退出码、输出超限），不是选手代码错误；`SYSTEM_ERROR` 表示题目/测试数据/语言/沙箱/租约等系统问题。

## 10. 内存租约、清理与恢复

### 10.1 租约

- 主服务器在发送 `task` 前登记 active task，发送失败时移除；初始 deadline = `now + initialLeaseMs`（默认值见部署文档 §3.2）。
- 注册时同时计算 setup deadline = `now + max(initialLeaseMs, setupMaxMs)`（默认 `max(20s, 600s) = 600s`）；它只限制首个 `case_progress` 前的心跳续租，不限制之后的进度租约。
- 首个 `case_progress` 前，合法 `task_heartbeat` 将 deadline 延长到 `now + max(taskHeartbeatLeaseMs, 3 × taskHeartbeatIntervalMs)`，并封顶到 setup deadline；配置的租约低于 `3 × interval` 时按后者放大。`taskHeartbeatIntervalMs = 0` 时 Agent 不启动任务心跳。心跳不会缩短已有 deadline，也不更新逐点进度的 `updatedAt`。
- 首个 `case_progress` 后（任务未过期时），服务端忽略 `task_heartbeat`（已有进度且未过期的任务即使到达 setup deadline 也优先返回 `IGNORED`，不会返回 `heartbeat rejected`）；每个合法 `case_progress` 将 deadline 延长到 `now + progressLeaseMultiplier × effectiveTimeLimitMs + progressLeaseExtraMs`，且不会缩短已有 deadline。
- `effectiveTimeLimitMs` 由服务端按 `ceil(problem.timeLimitMs × max(0.1, languageConfig.timeMultiplier))` 计算并至少为 `1 ms`；Agent 运行限制也有自己的下限钳制。
- 默认 `progressLeaseMultiplier=2`、`progressLeaseExtraMs=10000`。
- 进度、心跳和租约只改内存，不写数据库、不写 `lease_expires_at`。没有产生任何 `case_progress` 的任务（例如编译错误）在结果 ack 重试窗口内仍会继续发送 setup 心跳，续租受 setup deadline 上限约束；已产生首个 `case_progress` 的任务则已停止 setup 心跳，改由进度租约约束重试。
- 租约过期后，内存租约回收任务每 `lease-scan-interval-ms`（默认 1 秒）扫描内存：
  - 从 active registry 原子移除；
  - 如果节点仍在线，发送 `task_cancelled`（reason 为 `lease expired`）；
  - `attempt_count < max-attempts`：DB 条件更新回 `PENDING` 并发布 pending 事件；
  - 达到上限：改 `SYSTEM_ERROR`，`judge_message` 为“判题机多次领取任务后未回报结果，任务已终止”，并写入 completed cache。
- DB 条件更新必须带 `claim_token` 和 `status='JUDGING'`，防止覆盖正在提交的终态结果。

### 10.2 断线与重启

- Agent 检测到 WS 关闭后立即取消所有本地任务：停止 setup 心跳、设置取消标志、停止接收新任务、丢弃未确认结果；下载中的任务在取消检查点中止，当前测试点由引擎在安全点停止/清理。
- 收到 `task_cancelled` 时按 payload 的 `claimToken` 取消对应任务；同一 submission 的新 claim 使用新 token，不受旧 claim 取消状态影响。
- 服务端检测到连接关闭/连接层心跳超时后立即移除该连接（或该节点）的 active tasks 并重排，不等租约到期。
- 重连后 Agent 只接收新任务，不会恢复断线前的任务。
- 如果 Agent 在服务端尚未检测到断线时发送结果，DB 的 `claim_token + status='JUDGING'` 条件仍负责 fencing；结果可能成功，也可能在重排后被拒绝。
- 服务器启动时：
  1. 将所有仍为 `ONLINE` 的 `judge_nodes` 标记 `OFFLINE`；
  2. 扫描所有 `JUDGING`：`attempt_count < max-attempts` 回 `PENDING`，否则 `SYSTEM_ERROR`；
  3. 扫描 `PENDING` 重建内存待判队列；其中 `attempt_count >= max-attempts` 的改 `SYSTEM_ERROR`；
  4. 队列 ready 前 dispatcher 不下发任务。
- `ioj.judge.dispatch.startup-recovery-enabled=false` 可跳过启动恢复，仅用于无数据库的文档生成或元数据进程；生产环境保持默认。
- 内存进度在重启后丢失是可接受的；重启导致同一提交重新判一次也是可接受的代价。

### 10.3 completed cache

- 只有两条路径写入 completed cache：WS `task_result` 成功且 active task 仍存在；requeue 达到最大尝试次数失败。任务构建失败和启动恢复时 `PENDING` 超过最大尝试次数失败只写数据库 `SYSTEM_ERROR`，不写 completed cache。
- 默认保留 `ioj.judge.dispatch.completed-progress-retention-ms=60000`；`JudgeProgressCleanup` 每 `ioj.judge.dispatch.progress-cleanup-interval-ms=10000` 删除过期条目，因此条目最长约 70 秒后消失。
- completed cache 只被 `GET /api/v1/submissions/progress` 读取，不参与调度，也不写数据库。
- 保留期后该提交不再出现在 progress 接口中，前端应改用提交详情接口。

### 10.4 内部实现说明

任务租约的内存结构、数据库保留列（`submissions.lease_expires_at` / `idx_submissions_lease`）和迁移事项属于后端实现，不在 API 契约中维护；见 [判题设计](../../server/03-judge.md) 与 [数据库设计](../../server/02-database.md)。

## 11. 重试与异常处理

| 场景 | 建议 |
| --- | --- |
| 启动 `box-id-count < 2` | 在请求 `/config` 前直接退出 `78`；将 `ioj.judge.isolate.box-id-count` / `IOJ_ISOLATE_BOX_ID_COUNT` 设为 `>=2`（并发建议 `>=2*concurrency`）后重启；节点不会注册 |
| `/config` 网络失败 | 按 `config-fetch-retries` / `config-fetch-retry-delay-ms` 重试；耗尽后退出 `75` |
| `/config` 401/403 | key 错误/禁用/过期；退出 `78`，不要无限重试 |
| 启动 `/config` 协议版本不匹配 | 升级 Agent 或回滚主服务器；退出 `78` |
| checker/interactor 探针缺失或失败 | 安装对应编译器或修正主服务器 `ioj.judge.checker.probe-commands` / `ioj.judge.interactor.probe-commands` 后重启；退出 `78` |
| WS `hello` 协议版本不匹配 | 服务端以 `1008` 关闭并在 close reason 提示；Agent 按退避重连，不能领取任务。重启后 `/config` 仍不匹配会退出 `78` |
| 工具链/Isolate 探测失败 | 安装缺失工具链后重启；退出 `78` |
| WS 握手 401/403 | key 无效或角色不对；退出 `78` |
| WS 普通连接失败 | 线性退避重连：基础间隔为 `min(ws-reconnect-max-ms, ws-reconnect-min-ms × min(8, attempt))`，另加 0–299 ms jitter；默认 1 秒起、实际封顶 8 秒（`ws-reconnect-max-ms` 仅在 min 较大时生效），不要退出 |
| 收到 `task_cancelled` | 立即停止执行，丢弃本地结果，不重试 |
| 收到 `error` 后连接关闭 | 按关闭原因处理；协议/认证错误不要原样重试 |
| testcase 下载 409 | 测试用例替换或任务失效；发送 `task_release`，等待新任务 |
| testcase 下载其他错误 | 当前任务内不重试，按 `SYSTEM_ERROR` 结束或释放任务 |
| 收到 `task_cancelled(reason=heartbeat rejected)` | 停止任务，检查 setup 上限/心跳间隔/claimToken；等待租约到期后重排，不要继续发送旧 token 的结果 |
| `task_result` 等待 ack 超时 | 用同一 token 重试；默认 ack 超时 10 秒，Agent 最多重试约 2 分钟。首个 progress 后 setup 心跳已停止，能否接受仍受当前进度租约和是否已重排限制 |
| ack `success=false, retryable=true` | 用同一 token 重试 |
| ack `success=false, retryable=false` | 停止该任务，不要重试 |
| 空任务/无任务 | 不需要轮询；等待服务端 `task` 或重连 |

## 12. 安全要求

- 只通过内网、VPN 或来源 IP 白名单暴露 `/internal/judge/**` 和 `/internal/judge/ws`；公网 Nginx 不得转发这些路径。
- WS 与 HTTP 使用同一个 judge key；不要把 key 放在查询参数、URL 或日志中。
- key 放在权限 `0640`（属主 `root`、属组为运行 Agent 的组，如 `judge`）的环境文件或密钥管理系统中，不写进 unit 文件、不提交 Git、不打印到日志。
- 一个 Agent 一个 key、一个唯一 `nodeId`；怀疑泄露时按顺序：创建新 key → 为 Agent 配置新的 `nodeId`（或先删除旧 key 以级联删除旧节点）→ 切换并验证新连接 → 禁用/删除旧 key。仅禁用旧 key 不会释放已占用的 `nodeId`。
- 删除 key 会级联删除节点记录，并把历史提交的 `judge_key_id` 置为 `NULL`；不会删除历史提交。
- Agent 以非 root 用户运行；Isolate 的 setuid 位由官方包/系统配置管理。
- 判题机不保存数据库密码、JWT 密钥、SMTP 凭据或证书；它只需要出站访问主服务器。
- 主服务器与判题机之间建议使用 TLS 或受控内网；不得用明文 HTTP/WS 穿越不可信网络。
- 交互器源码属于作者隐藏数据，仅随内部任务下发给判题 Agent，不得出现在公开 API、日志或公开错误消息中；交互题运行时 `input.txt`/`answer.txt`/FIFO 只存在于交互器沙箱目录，选手沙箱不可见；交互题选手 stderr 不进入公开消息。

## 相关文档

- [内部判题 API 索引](README.md)
- [判题设计](../../server/03-judge.md)
- [判题 Agent 部署与运维](../../server/07-judge-agent.md)
- [Isolate 沙箱运维](../../server/06-isolate.md)
- [API 通用约定](../README.md)
