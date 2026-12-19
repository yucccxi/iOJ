# 判题 Agent 部署与运维

本文说明判题 Agent 的启动校验、构建、key、配置、systemd、多节点部署和排障，读者为判题机运维与后端开发人员；操作前需具备判题机的系统管理权限、Isolate/工具链安装环境和主服务器内部地址。内部接口的完整字段见 [内部判题 API](../api/judge/01-internal-api.md)，判题状态机见 [判题设计](03-judge.md)。

> 返回目录：[后端文档索引](README.md)

主服务器只负责任务调度和结果落库，不执行用户代码。每台判题机通常运行一个 `judge-agent` 进程，也支持同机运行多个实例（见 §7）；Agent 通过主服务器的 HTTP 配置/测试数据接口和 `/internal/judge/ws` 控制面接收任务、在 Isolate 中判题并回报逐点进度与结果。

## 1. 拓扑

```text
[ Nginx ] -> [ 主服务器：Web + 调度 + MySQL ]
                    ^
                    | 内网 HTTP + WS + API key
          +---------+---------+
          |                   |
   [ Judge Agent 1 ]   [ Judge Agent N ]
        Isolate             Isolate
```

- 主服务器：只负责任务调度和结果落库，不执行用户代码
- Agent：固定使用 Isolate 执行，没有其他引擎或无沙箱回退
- Agent 只需要出站访问主服务器，不需要公网入站端口，也不连接 MySQL
- 没有在线 Agent 时，提交保持 `PENDING`，server 不会本地回退执行

## 2. 启动流程

Agent 启动时先向主服务器拉取配置，再决定是否建立 WS：

```text
读取本地配置（server-url / key / node-id / Isolate / 测试数据缓存目录）
        ↓
校验 ioj.judge.isolate.box-id-count >= 2（不足退出 78，不请求 /config、不建立 WS）
        ↓
GET /internal/judge/config（key 认证）
        ↓
校验 protocolVersion（当前 8）/ 配置完整性
        ↓
按 probeCommands 探测所有 requiredLanguages
        ↓
探测 checkerProbeCommands、interactorProbeCommands 与 Isolate
        ↓
全部通过 → WS 握手（Authorization: Bearer key）
        ↓
发送 hello（nodeId/languages/maxConcurrency）
        ↓
收到 hello_ack → 进入 WS 事件循环，可接收 task
```

- 启动配置的 `protocolVersion` 必须等于 Agent 的 `ProtocolVersion.CURRENT`（当前 `8`）；v8 与 v7 不兼容（v8 增加 `JudgeTask.problemType`/`interactorCode`，bootstrap 移除 `checkerEnabled` 并新增 `interactorProbeCommands`），server 和所有 Agent 必须同时升级。新启动/重启的旧 Agent 会因版本不匹配以退出码 `78` 退出，不会接收任务；已运行旧 Agent 在 WS `hello` 阶段被 `1008` 关闭后按普通断线退避重连，也不会领取任务。
- `bootstrap()` 在请求 `/config` 前首先校验 `ioj.judge.isolate.box-id-count >= 2`，不足直接退出 `78`，不注册节点；checker 与 interactor 探针始终探测（非空且全部成功），没有 `enabled` 开关。
- 如果主服务器支持的语言在本机探测失败，Agent **拒绝启动**并打印缺失语言和失败的探测命令。
- 工具链校验完成前不会建立 WS，也不会收到任务。
- 判题机是同构的：`requiredLanguages` 默认等于主服务器 `ioj.judge.languages` 的全部 key。
- Spring 在创建 `IsolateJudgeEngine` Bean 时会构造 `IsolateSandbox` 并检查 `ioj.judge.isolate.binary` 是否可执行（`check-on-startup=true` 默认）；该失败发生在 `bootstrap()` 之前，通常表现为 Spring 启动失败（一般退出码 1，而不是 `78`），因此 systemd 的 `RestartPreventExitStatus=78` 不会阻止它被重启。缺少 Isolate 时应先修复安装/路径。

## 3. 构建

在仓库根目录：

```bash
./mvnw -Dmaven.test.skip=true clean package
ls judge-agent/target/judge-agent-0.0.1-SNAPSHOT.jar
```

判题 Agent 也支持通过 `.github/workflows/deploy-judge.yml` 自动部署，触发路径、健康检查和回滚流程见 [部署与运维 §9.1](04-deployment.md#91-ci-部署)。

## 4. 创建 key

管理员登录后调用：

```bash
curl -s -X POST '<server-url>/api/v1/admin/judge-keys' \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"name":"judge-1"}'
```

响应中的 `data.key` 只出现一次。把它保存到判题机的 `IOJ_JUDGE_KEY`，不得写进 Git。

一个 Agent 一个 key；更换节点或怀疑泄露时，创建新 key、更新 Agent、禁用旧 key。

## 5. 配置来源

Agent 的完整环境变量、默认值和配置说明见 [部署与运维 §3.2](04-deployment.md#32-判题-agent-环境变量)，受跟踪的默认配置是 `judge-agent/src/main/resources/application.yaml`。本节只说明 Agent 特有的校验、连接与缓存行为，不重复维护默认值表。

### 5.1 语言命令由谁配置

- **执行引擎**：固定为 `IsolateJudgeEngine`，Isolate 是 Agent 的必需依赖；没有本机进程或无沙箱回退。
- **源码文件名、编译命令、运行命令、时间系数、进程数、额外内存**：主服务器 `ioj.judge.languages`，随启动 `/config` 和 WS `task` 的 `languageConfig` 下发。
- **Isolate 路径、box id、`extra-dirs`、编译限制、checker/interactor 编译命令**：Agent 本地配置；`ioj.judge.isolate.box-id-count` 默认 `2`、必须 `>=2`（不足启动退出 `78`），普通题占 1 个 box、交互题每测试点原子占 2 个，并发场景建议 `>=2*concurrency`。
- **checker/interactor 运行与编译限制**：分别由 Agent 本地 `ioj.judge.checker.*` / `ioj.judge.interactor.*` 决定，两套均无 `enabled` 开关。主服务器只下发 `checkerProbeCommands`、`interactorProbeCommands` 两组探针命令，不下发时限/内存；只改主服务器配置不会限制远程 Agent。
- Agent 不再维护本地语言列表：启动时从主服务器拉取 `requiredLanguages` 和 `probeCommands`，全部探测通过才启动。
- 主服务器为每种语言配置探测命令，例如 Java `javac -version` / `java -version`、C++ `g++ --version`、Python `python3 --version`；checker 与 interactor 默认分别配置 `g++ --version`，Agent 启动时必须都探测通过（`checkerEnabled` 已移除）。

Agent 启动失败时不会建立 WS；缺少工具链会打印具体语言和失败命令，并以退出码 `78` 结束。

这样所有 Agent 使用同一份语言命令策略，减少配置漂移；工具链版本（JDK、编译器、Python 等）仍需各机器保持一致并纳入升级管理，不能保证不同机器结果绝对相同。

### 5.2 连接、租约与重连

- **任务租约**：只在主服务器内存，初始 `initialLeaseMs`（默认 20s）。首个 `case_progress` 之前，Agent 接受任务后立即发送一次 `task_heartbeat`，之后每 `hello_ack.taskHeartbeatIntervalMs`（默认 5s，`0` 关闭；Agent 本地没有独立心跳间隔配置）发送；每次把 deadline 延长到 `now + max(taskHeartbeatLeaseMs, 3 × interval)`，封顶到注册时刻 + `max(initialLeaseMs, setupMaxMs)`（默认 600s），且不缩短已有 deadline。首个 `case_progress` 成功发送后 Agent 停止心跳，之后由进度租约 `now + 2×有效时限 + 10s` 接管。心跳只改内存，不写数据库。
- **setup 心跳结果**：成功静默、无 ack；任务已有进度且未过期时服务端忽略；token/key/node 不匹配、租约过期或到达 setup 上限时服务端回 `task_cancelled`（`reason=heartbeat rejected`），Agent 应停止该任务。没有产生任何 `case_progress` 的任务（例如编译错误）在结果 ack 重试窗口内仍会继续发送 setup 心跳，续租受 setup 上限约束；已产生首个 `case_progress` 的任务则已停止 setup 心跳，由进度租约约束重试。
- **连接层心跳**：服务端每 `pingIntervalMs`（默认 15s）发 `ping`，Agent 原样回 `pong`。连接活跃度依据最近任意入站消息时间，`task_heartbeat`、`case_progress` 等也会刷新该时间；`pong` 当前不校验 nonce。仍需周期 `ping`/`pong` 来维持和检测空闲/半开连接。
- **断线**：Agent 检测到 WS 关闭后停止 setup 心跳、按 `claimToken` 取消所有本地任务、尽力中止测试数据下载并丢弃未确认结果；交互题运行中会被取消并清理双 box/FIFO/转发线程。服务端立即重排该连接的任务。重连后只接收新任务，不恢复旧任务。
- **重连退避**：普通连接失败按 `ws-reconnect-min-ms` 起、`ws-reconnect-max-ms` 封顶退避并带 jitter；握手 401/403 视为认证失败，直接退出 `78`，不要无限重试。
- **key 失效**：禁用/删除 key 会关闭已有连接；过期在服务端连接层 WS 心跳检查时关闭。Agent 应重新创建/启用 key 后重启。
- **结果确认**：发送 `task_result` 后等待 `task_result_ack`，超时默认 10s；`success=false, retryable=true` 时用同一 token 重试，最多约 2 分钟；`retryable=false` 或收到 `task_cancelled` 时停止并丢弃结果。首个 progress 后 setup 心跳已停止，是否接受重试仍受当前进度租约和是否已重排限制。
- **服务端状态**：WS session 和任务租约保存在主服务器内存中，主服务器重启后这些状态丢失，任务由启动恢复重排。

### 5.3 测试数据缓存

Agent 从 WS `task` 消息中拿到 `problemId` 和 `testcaseRefs`；每个引用包含 `id`、`ordinal`、`sha256`、`size`。缓存按测试用例保存：

```text
<cache-directory>/
└── {problemId}/
    ├── {testcaseId}.zip      # 单个测试用例 ZIP
    └── {testcaseId}.sha256   # task 消息下发的 SHA-256，小写十六进制
```

- 缓存开关、目录和容量上限由 `IOJ_TESTCASE_CACHE_ENABLED` / `IOJ_TESTCASE_CACHE_DIR` / `IOJ_TESTCASE_CACHE_MAX_BYTES` 配置（默认值见部署文档 §3.2）；目录布局为 `{cache-directory}/{problemId}/{testcaseId}.zip` 和 `{testcaseId}.sha256`。
- 对 `testcaseRefs` 逐个比较 `{testcaseId}.sha256`：只有缺失、不一致或 ZIP 无法解析时才下载该测试用例。同一 Agent 内按 `problemId` 串行，避免同一题并发下载。
- 下载先写同目录临时文件，校验 SHA-256 通过后原子替换 `{testcaseId}.zip`，再写 `{testcaseId}.sha256`；崩溃不会留下“看起来完整”的半截缓存。
- 下载接口返回 `409`（测试用例已被替换或任务已失效）或本地 SHA-256 不一致时，Agent 放弃当前任务并发送 `task_release`，等待新 task；不会把新内容当旧任务继续判题。
- 每次命中或写入都会刷新 `{testcaseId}.zip` 的 mtime；其他题目的缓存总量超过 `max-bytes` 时按 mtime 从旧到新淘汰，当前题不参与本次统计并保留。因此缓存总占用可能暂时超过 `max-bytes`（至少包含当前题目的 ZIP）；只缓存一道很大的题时甚至不会触发淘汰。`max-bytes` 为 `0` 或负数表示不限制。
- 缓存命中时直接读取本地 ZIP，未命中时才下载；`problemId` 为空、缓存关闭或目录不可用时逐个下载到临时文件，不落盘。
- 缓存目录和题目子目录按 POSIX 权限 `0700` 创建，ZIP、hash 文件及临时文件为 `0600`；不支持 POSIX 权限的文件系统沿用默认值。
- 仓库开发时不要把缓存目录放在工作区内；请通过 `IOJ_TESTCASE_CACHE_DIR` 指向仓库外的持久化目录，并确保缓存内容不进入版本控制。
- 生产建议把 `IOJ_TESTCASE_CACHE_DIR` 指向持久化磁盘，例如 `/var/lib/ioj-agent/cache`；不要放在 `/tmp` 或容器临时层，否则重装、重启或重建容器后缓存全部丢失。每台 Agent 使用独立缓存根目录，不要让多个进程共享。

## 6. systemd

```ini
# /etc/systemd/system/ioj-judge-agent.service
[Unit]
Description=iOJ judge agent
After=network.target isolate.service
Requires=isolate.service
StartLimitIntervalSec=300
StartLimitBurst=5

[Service]
Type=simple
User=judge
WorkingDirectory=/opt/ioj-agent
EnvironmentFile=/etc/ioj/judge-agent.env
ExecStart=/usr/bin/java -Xms128m -Xmx512m -jar /opt/ioj-agent/judge-agent.jar
Restart=on-failure
RestartPreventExitStatus=78
RestartSec=5
LimitNOFILE=65536

[Install]
WantedBy=multi-user.target
```

`/etc/ioj/judge-agent.env`（权限 `0640`，属主 `root`、属组 `judge`）：

```bash
sudo install -d -m 0755 /etc/ioj
sudo install -m 0640 -o root -g judge /dev/null /etc/ioj/judge-agent.env
sudo install -d -m 0700 -o judge -g judge /var/lib/ioj-agent/cache
sudo editor /etc/ioj/judge-agent.env
```

```bash
IOJ_JUDGE_SERVER_URL=http://<server-ip>:8080
IOJ_JUDGE_KEY=<judge-key>
IOJ_JUDGE_NODE_ID=judge-1
IOJ_JUDGE_CONCURRENCY=2
IOJ_TESTCASE_CACHE_DIR=/var/lib/ioj-agent/cache
IOJ_ISOLATE_BOX_ID_START=1
IOJ_ISOLATE_BOX_ID_COUNT=2
```

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now ioj-judge-agent
sudo journalctl -u ioj-judge-agent -f
```

Agent 启动失败时的退出码：

| 退出码 | 含义 |
| --- | --- |
| `78` | 配置/工具链/协议不兼容（含 `box-id-count < 2`、checker/interactor 探针缺失或失败），或 WS 握手 401/403；systemd 不自动重启（`RestartPreventExitStatus=78`） |
| `75` | 主服务器暂时不可达；可由 systemd 重试 |
| 非 0（通常 `1`） | Spring 上下文启动失败（例如构造 `IsolateSandbox` 时发现 Isolate 二进制不可执行，发生在 `bootstrap()` 之前）；需要先修复 Isolate/配置，不能只依赖 `RestartPreventExitStatus` |

如果缺少语言工具链，日志会列出缺失的语言和失败的探测命令，安装后重启 Agent 即可。普通 WS 连接失败不会退出，会按退避重连。

## 7. 多 Agent

同一台机器可以跑多个 Agent，但必须：

- 每个 Agent 一个唯一 `IOJ_JUDGE_NODE_ID`
- 每个 Agent 一个独立 key
- `box-id-start` / `box-id-count` 不重叠，例如 A `1..2`、B `3..4`（每个 Agent 至少 2 个 box；若并发运行交互题，建议 `box-id-count >= 2 * concurrency`）
- 每个 Agent 的 `box-id-count >= 2`（不足启动退出 78）；普通题占 1 个 box、交互题每测试点占 2 个；`concurrency` 与 box 数量按此关系规划，避免交互题长期等待（不能只按“concurrency 不超过 box 数量”评估）
- 每个 Agent 使用独立的 `IOJ_TESTCASE_CACHE_DIR`；多个进程共用一个缓存根目录会互相淘汰对方的数据

不同机器之间不需要分段。

## 8. 任务协议

完整请求/响应字段、错误码和时序图见 [内部判题 API](../api/judge/01-internal-api.md)。本节只列职责：

| 平面 | 接口/消息 | 说明 |
| --- | --- | --- |
| HTTP | `GET /internal/judge/config` | 启动时拉取语言、语言/checker/interactor 探测命令和协议版本（当前 v8） |
| HTTP | `GET /internal/judge/tasks/{id}/testcases/{testcaseId}?claimToken=...&sha256=...` | 下载单个测试用例 ZIP（`<random>.in` / `<random>.out`） |
| WS 客户端 → 服务端 | `hello`、`task_heartbeat`、`case_progress`、`task_result`、`task_release`、`pong` | 注册、setup 续租、逐点进度、终态结果、释放、连接心跳回应 |
| WS 服务端 → 客户端 | `hello_ack`、`task`、`task_cancelled`、`task_result_ack`、`ping`、`error` | 注册确认（含 `taskHeartbeatIntervalMs`）、任务下发、取消、结果确认、连接层心跳、错误 |

- 任务通过 WS `task` 消息下发，包含 `problemId`、`claimToken`、`testcaseRefs`、`languageConfig`、`problemType`，以及对应源码（`checkerCode` 或 `interactorCode`）；不存在 HTTP claim。
- 每个 testcase 通过 HTTP 下载；`Accept: application/zip`，ZIP 只有 `<random>.in` 和 `<random>.out` 两个条目。
- Agent 按 `problemId + testcaseId` 缓存，用每个引用的 `sha256` 判断是否需要重新下载。
- 下载接口返回 `409` 或下载后 SHA-256 不一致时，Agent 发送 `task_release`，等待新任务，而不是继续使用旧任务。
- 收到 `task_cancelled` 时按 `claimToken` 取消对应任务；下载中的取消检查会中止下载并抛 `TaskCancelledException`，此时不发送 `task_release`、不回报结果。
- 每完成一个测试点发送 `case_progress`；首个 `case_progress` 成功发送后停止 setup 心跳。结束后发送 `task_result` 并等待 `task_result_ack`。
- 结果写入会校验 `claimToken` 和 `JUDGING` 状态；同一 token 重复回报幂等，旧 token 返回 `success=false, code=1005`。
- 租约过期/断线后主服务器重新排队任务；setup 心跳到达 setup deadline 后被拒绝并发送 `task_cancelled`；达到 `max-attempts` 判 `SYSTEM_ERROR`。

## 9. 排障

处理前先确认 `IOJ_JUDGE_SERVER_URL` 可达、节点出现在 `GET /api/v1/admin/judge-nodes` 且 Agent 日志无启动失败；每条处理后用对应验证命令确认。

| 现象 | 可能原因 | 处理 | 验证与日志关键字 |
| --- | --- | --- | --- |
| `ioj.agent.key 未配置` | 未设置 `IOJ_JUDGE_KEY` | 设置管理员创建的 judge key 后重启 | 日志无该错误、节点上线；关键字 `ioj.agent.key 未配置` |
| WS 握手 / config 返回 `401` | key 错误/禁用/过期 | 重新创建或启用 key；Agent 以 `78` 退出 | `curl` 带 key 访问 `/internal/judge/config` 返回 200；日志 `HTTP 401` |
| WS `hello` 被 `1008` 关闭或注册后收到 `error` | `nodeId` 已绑定其他 key、一个 key 绑定另一个 `nodeId`、协议版本不符或语言缺失 | 查看 close reason，修正 key/nodeId/协议/语言；首次 `hello` 校验失败不会收到 `error` 文本消息 | 日志或 close reason 含 `1008` 与具体原因；修正后节点 `ONLINE` |
| 启动失败 `判题机能力校验失败` | 本机缺少主服务器要求的语言工具链，或 Isolate/checker/interactor 探针失败（默认 checker/interactor 均需 `g++ --version`） | 按日志探测命令安装工具链或修正主服务器 `ioj.judge.checker.probe-commands` / `ioj.judge.interactor.probe-commands` 后重启 | 启动日志出现 `配置校验通过`；关键字 `判题机能力校验失败` |
| 启动失败 `ioj.judge.isolate.box-id-count 必须至少为 2` | `box-id-count < 2`；在请求 `/config` 前即退出 `78`，节点不注册 | 将 `IOJ_ISOLATE_BOX_ID_COUNT` 设为 `>=2`（并发建议 `>=2*concurrency`）后重启 | 日志出现 `配置校验通过` 且节点 `ONLINE`；配置值 `>=2` |
| 启动失败 `主服务器协议版本` 与 `不匹配，请升级 Agent` | 主服务器与 Agent 的 `ProtocolVersion.CURRENT` 不一致（当前 `8`） | 升级 Agent 或回滚主服务器；已运行 Agent 在 WS `hello` 被 `1008` 关闭后按退避重连，重启后才会在 `/config` 退出 `78` | 日志出现 `主服务器协议版本` 与 `不匹配，请升级 Agent`；重启后版本一致 |
| 启动失败 `无法从主服务器获取判题配置` | `IOJ_JUDGE_SERVER_URL`、网络或主服务器状态异常 | 检查配置/网络；Agent 会按 `config-fetch-retries` 重试，耗尽后退出 `75` | 检查 `journalctl -u ioj-judge-agent` 的拉取失败重试日志；网络恢复后重启 |
| 一直收不到任务 | 节点 OFFLINE、主服务器无 PENDING 或 Agent 并发已满 | 检查 `GET /api/v1/admin/judge-nodes`、主服务器队列与 Agent 日志 | 节点 `ONLINE` 且 `runningTasks < maxConcurrency`；日志有 `远程判题完成` |
| 任务一直 JUDGING | Agent 断线/失联或正在下载/编译/运行；setup 心跳被拒绝 | 检查 WS 日志、节点状态和 progress；正常断线应立即回 `PENDING`，半开连接最多等 `node-offline-seconds`；检查 `task-heartbeat-interval-ms` / `setup-max-ms` | `GET /submissions/progress?ids=...` 或提交详情确认状态；日志关键字 `拒绝任务心跳`、`远程判题完成` |
| 收到 `task_cancelled(reason=heartbeat rejected)` | setup 上限到达、心跳参数/claimToken 不匹配 | 检查 setup 上限、心跳间隔和 `claimToken`；Agent 应停止该任务，不要继续发送旧 token 的结果 | 日志关键字 `拒绝任务心跳`、`主服务器取消任务`；修正后任务重新排队并完成 |
| 日志 `测试数据缓存不可用，将直接下载` | `IOJ_TESTCASE_CACHE_DIR` 权限/目录异常 | 检查缓存目录属主和 `0700` 权限；Agent 会继续直接下载 | 日志无该告警且缓存目录出现 ZIP/sha256 文件；关键字 `测试数据缓存不可用` |
| `测试数据 bundle 哈希不一致` | 协议版本不一致或缓存内容损坏 | 确认双方协议版本为 `8`，发送 `task_release` 后等待新任务；不要手工修改 `.sha256` | 重新下载后校验通过；日志关键字 `测试数据 bundle 哈希不一致` |
| 交互题提交 `CHECKER_ERROR` | 交互器编译/准备失败、超时、OOM、崩溃/信号、非法退出码、输出超限或题目缺少交互器 | 用 `GET /api/v1/problems/{id}/interactor` 复核源码，检查 `ioj.judge.interactor.*` 编译/运行配置及 `judgeMessage`；确认双 box/FIFO 清理无残留 | 交互题返回 `ACCEPTED`/`WRONG_ANSWER`；日志无 `interactor` 故障或残留 box/FIFO/线程告警 |
| Python 运行失败 | 主服务器 Python 配置缺少编译命令或复制源码配置 | 确认主服务器 Python 配置同时有 `compile-command: python3 -m py_compile main.py` 和 `copy-source-to-run: true`，见 [判题设计 §4](03-judge.md#4-语言配置) | 提交 Python 用例 `ACCEPTED`；日志无 `Isolate judging failed` |
| `isolate binary is not executable` | 判题机未安装 Isolate、路径错误或运行用户无执行权限 | 检查 Isolate 安装、`ioj.judge.isolate.binary` 与用户组权限 | `isolate --version` 成功且 Agent 配置校验通过；日志关键字 `isolate binary is not executable` |
| `This box belongs to a different user` | box 编号被其他用户占用 | 换 `box-id-start` 或清理旧 box | 重新提交成功；日志无该错误 |
| JVM `Error loading java.security file` | `extra-dirs` 缺少 `/etc/java-21-openjdk` | 在 Agent 配置 `extra-dirs` 加 `/etc/java-21-openjdk` | Java 提交通过；日志无该错误 |
| 节点显示 OFFLINE | WS 断开或超过 `node-offline-seconds` 没有入站消息 | 检查网络、进程、ping/pong 处理与主服务器 `node-offline-seconds` | `GET /api/v1/admin/judge-nodes` 显示 `ONLINE`；Agent 日志有 `判题机连接就绪` |

### 9.1 验证与日志关键字

- 启动验证：`journalctl -u ioj-judge-agent -f` 出现 `判题机连接就绪`、`配置校验通过`；`GET /api/v1/admin/judge-nodes` 看到节点 `ONLINE`。
- 任务验证：提交后轮询 `GET /api/v1/submissions/progress?ids=...` 与 `GET /api/v1/submissions/{id}`，确认状态进入终态、`timeUsedMs` / `memoryUsedKb` 符合预期。
- 常用日志关键字：`ioj.agent.key 未配置`、`判题机能力校验失败`、`主服务器协议版本`、`不匹配，请升级 Agent`、`无法从主服务器获取判题配置`、`拒绝任务心跳`、`主服务器取消任务`、`判题机连接就绪`、`远程判题完成`。

## 10. 安全

- Agent 不需要 root；Isolate 自身 setuid
- Agent 不连接 MySQL，不持有 JWT/SMTP 凭据
- key 放在 `EnvironmentFile`，权限 0640（属主 `root`、属组为运行 Agent 的组，如 `judge`）；不得写进 unit 文件或提交到 Git
- 测试数据缓存可能包含未公开题目的测试点，在 POSIX 文件系统上目录和文件必须只允许 Agent 用户访问（`0700` / `0600`）；不得把缓存目录放在其他用户可读的位置；交互器源码从内部任务通道接收，只应在沙箱内编译运行，不写入公开位置/日志，交互题选手 stderr 仅内部诊断
- 公网 Nginx 不得代理 `/internal/judge/**` 或 `/internal/judge/ws`；必须代理时限制来源 IP，并配置 WebSocket upgrade 与足够的 `proxy_read_timeout`
- 判题机与主服务器之间使用内网/VPN；跨不可信网络使用 HTTPS/WSS，有条件的上 mTLS
- 定期更新 Isolate 与系统，判题机不得存放数据库密码或证书
