# 判题 Agent 部署与运维

本文说明判题 Agent 的启动校验、构建、key、配置、systemd、多节点部署和排障，读者为判题机运维与后端开发人员。内部接口的完整字段见 [内部判题 API](../api/judge/README.md)，判题状态机见 [判题设计](03-judge.md)。

> 返回目录：[后端文档索引](README.md)

主服务器只负责任务调度和结果落库，不执行用户代码。每台判题机运行一个 `judge-agent` 进程，通过主服务器的内部 API 领取任务、在 Isolate 中判题并回报结果。

## 1. 拓扑

```text
[ Nginx ] -> [ 主服务器：Web + 调度 + MySQL ]
                    ^
                    | 内网 HTTP + API key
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

Agent 启动时先向主服务器拉取配置，再决定是否进入 claim 循环：

```text
读取本地配置（server-url / key / node-id / Isolate / 测试数据缓存目录）
        ↓
GET /internal/judge/config（key 认证）
        ↓
校验 protocolVersion / 配置完整性
        ↓
按 probeCommands 探测所有 requiredLanguages
        ↓
探测 Isolate 与 checker 编译器
        ↓
全部通过 → 节点心跳（上报已验证语言）
        ↓
开始 claim
```

- 启动配置的 `protocolVersion` 必须等于 Agent 的 `ProtocolVersion.CURRENT`（当前 `5`）；旧 Agent 会因版本不匹配以退出码 `78` 退出，不会领取任务。
- 如果主服务器支持的语言在本机探测失败，Agent **拒绝启动**并打印缺失语言和失败的探测命令。
- 不会先发心跳，避免主服务器在工具链校验完成前分配任务。
- 判题机是同构的：`requiredLanguages` 默认等于主服务器 `ioj.judge.languages` 的全部 key。

## 3. 构建

在仓库根目录：

```bash
./mvnw -Dmaven.test.skip=true clean package
ls judge-agent/target/judge-agent-0.0.1-SNAPSHOT.jar
```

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

## 5. 配置

> 以下只列 Agent 的关键配置，默认值以 `judge-agent/src/main/resources/application.yaml` 为准；完整 Agent 环境变量表见 [部署与运维 §3.2](04-deployment.md#32-判题-agent-环境变量)。

```yaml
spring:
  main:
    web-application-type: none

ioj:
  agent:
    server-url: ${IOJ_JUDGE_SERVER_URL:http://127.0.0.1:8080}
    key: ${IOJ_JUDGE_KEY:}
    node-id: ${IOJ_JUDGE_NODE_ID:judge-1}
    concurrency: ${IOJ_JUDGE_CONCURRENCY:1}
    poll-interval-ms: ${IOJ_JUDGE_POLL_INTERVAL_MS:1000}
    max-poll-interval-ms: ${IOJ_JUDGE_MAX_POLL_INTERVAL_MS:5000}
    max-claim-batch: ${IOJ_JUDGE_MAX_CLAIM_BATCH:1}
    # 首次节点心跳使用该默认值；之后按节点心跳响应中的 offlineSeconds / 3 调整
    node-heartbeat-interval-ms: ${IOJ_JUDGE_NODE_HEARTBEAT_INTERVAL_MS:30000}
    # 心跳调度器的检查间隔；实际节点/任务心跳由各自的到期时间决定
    heartbeat-tick-ms: ${IOJ_JUDGE_HEARTBEAT_TICK_MS:1000}
    request-timeout-seconds: ${IOJ_JUDGE_REQUEST_TIMEOUT_SECONDS:30}
    config-fetch-retries: ${IOJ_JUDGE_CONFIG_FETCH_RETRIES:5}
    config-fetch-retry-delay-ms: ${IOJ_JUDGE_CONFIG_FETCH_RETRY_DELAY_MS:2000}
    probe-timeout-ms: ${IOJ_JUDGE_PROBE_TIMEOUT_MS:5000}
    version: ${IOJ_JUDGE_AGENT_VERSION:0.0.1}
    testcase-cache:
      enabled: ${IOJ_TESTCASE_CACHE_ENABLED:true}
      directory: ${IOJ_TESTCASE_CACHE_DIR:./cache/testcases}
      max-bytes: ${IOJ_TESTCASE_CACHE_MAX_BYTES:2147483648}

  judge:
    max-output-bytes: 16777216
    max-compile-output-bytes: 65536
    isolate:
      binary: ${IOJ_ISOLATE_BINARY:/usr/bin/isolate}
      box-id-start: ${IOJ_ISOLATE_BOX_ID_START:1}
      box-id-count: ${IOJ_ISOLATE_BOX_ID_COUNT:1}
      check-on-startup: true
      compile-processes: 64
      compile-time-seconds: 10
      compile-wall-time-seconds: 30
      compile-cg-mem-kb: 524288
      compile-fsize-kb: 16384
      wall-time-extra-seconds: 3
      setup-timeout-ms: 10000
      extra-dirs:
        - /etc/java-21-openjdk
      resolve-executables: true
    checker:
      enabled: ${IOJ_JUDGE_CHECKER_ENABLED:true}
      time-limit-ms: 2000
      memory-limit-mb: 512
      compile-timeout-ms: 30000
      compile-memory-mb: 512
      source-file: checker.cpp
      compile-command: g++ -O2 -std=c++17 -pipe -o checker checker.cpp
      message-limit-bytes: 1024
```

### 语言命令由谁配置

- **执行引擎**：固定为 `IsolateJudgeEngine`，Isolate 是 Agent 的必需依赖；没有本机进程或无沙箱回退。
- **源码文件名、编译命令、运行命令、时间系数、进程数、额外内存**：主服务器 `ioj.judge.languages`，随 claim 响应的 `languageConfig` 下发。
- **Isolate 路径、box id、`extra-dirs`、编译限制、checker 编译命令**：Agent 本地配置。
- **checker 执行开关与运行/编译限制**：由 Agent 本地 `ioj.judge.checker.*` 决定。主服务器只下发 `checkerEnabled` 和 checker 探针命令，不下发时限/内存；只改主服务器配置不会限制远程 Agent。
- Agent 不再维护本地语言列表：启动时从主服务器拉取 `requiredLanguages` 和 `probeCommands`，全部探测通过才启动。
- 主服务器为每种语言配置探测命令，例如 Java `javac -version` / `java -version`、C++ `g++ --version`、Python `python3 --version`；checker 单独配置 `g++ --version`。

Agent 启动失败时不会先发心跳或 claim；缺少工具链会打印具体语言和失败命令，并以退出码 `78` 结束。

这样所有 Agent 使用同一份语言策略，不会出现“同代码不同机器结果不同”。

### 心跳与租约由谁配置

- **任务租约**：主服务器 `ioj.judge.dispatch.lease-seconds`，随 claim 响应写入 `JudgeTask.leaseSeconds`。
- **任务心跳**：Agent 按每个任务租约的 `1/3` 调度；任务心跳响应里的 `JudgeHeartbeatResponse.leaseSeconds` 会刷新下一次时间。
- **节点离线阈值**：主服务器 `ioj.judge.dispatch.node-offline-seconds`，由节点心跳响应返回。
- **节点心跳**：Agent 启动后立即发一次节点心跳；拿到响应前，后续间隔使用本地 `node-heartbeat-interval-ms`，之后改为 `offlineSeconds / 3`。
- Agent 不再配置 `lease-seconds`；租约的唯一来源是主服务器。
- 节点心跳和任务心跳共用一个心跳调度器，但按各自的到期时间执行，不要求相同频率。

### 测试数据缓存

Agent 从 claim 响应中拿到 `problemId` 和 `testcaseRefs`；每个引用包含 `id`、`ordinal`、`sha256`、`size`。缓存按测试用例保存：

```text
<cache-directory>/
└── {problemId}/
    ├── {testcaseId}.zip      # 单个测试用例 ZIP
    └── {testcaseId}.sha256   # claim 下发的 SHA-256，小写十六进制
```

- 默认 `enabled=true`、`directory=./cache/testcases`、`max-bytes=2147483648`（2 GiB）；对应路径为 `cache/testcases/{problemId}/{testcaseId}.zip` 和 `cache/testcases/{problemId}/{testcaseId}.sha256`。
- 对 `testcaseRefs` 逐个比较 `{testcaseId}.sha256`：只有缺失、不一致或 ZIP 无法解析时才下载该测试用例。同一 Agent 内按 `problemId` 串行，避免同一题并发下载。
- 下载先写同目录临时文件，校验 SHA-256 通过后原子替换 `{testcaseId}.zip`，再写 `{testcaseId}.sha256`；崩溃不会留下“看起来完整”的半截缓存。
- 下载接口返回 `409`（测试用例已被替换或任务已失效）或本地 SHA-256 不一致时，Agent 放弃当前任务并调用 release，等待重新 claim；不会把新内容当旧任务继续判题。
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

`/etc/ioj/judge-agent.env`（权限 `0640`，属主为运行 Agent 的用户/组）：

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
| `78` | 配置/工具链/协议不兼容；systemd 不自动重启（`RestartPreventExitStatus=78`） |
| `75` | 主服务器暂时不可达；可由 systemd 重试 |

如果缺少语言工具链，日志会列出缺失的语言和失败的探测命令，安装后重启 Agent 即可。

## 7. 多 Agent

同一台机器可以跑多个 Agent，但必须：

- 每个 Agent 一个唯一 `IOJ_JUDGE_NODE_ID`
- 每个 Agent 一个独立 key
- `box-id-start` / `box-id-count` 不重叠，例如 A `1..2`、B `3..4`
- 每个 Agent 的 `concurrency` 不超过自己的 box 数量
- 每个 Agent 使用独立的 `IOJ_TESTCASE_CACHE_DIR`；多个进程共用一个缓存根目录会互相淘汰对方的数据

不同机器之间不需要分段。

## 8. 任务协议

完整请求/响应字段、错误码和时序图见 [内部判题 API](../api/judge/README.md)。本节只列职责：

| 接口 | 说明 |
| --- | --- |
| `GET /internal/judge/config` | 启动时拉取语言、探测命令、checker 和协议版本 |
| `POST /internal/judge/nodes/heartbeat` | 节点注册/心跳，上报语言、并发、版本 |
| `POST /internal/judge/tasks/claim` | 领取任务；返回 `claimToken`、测试数据、语言配置 |
| `GET /internal/judge/tasks/{id}/testcases/{testcaseId}?claimToken=...&sha256=...` | 下载单个测试用例 ZIP（`<random>.in` / `<random>.out`） |
| `POST /internal/judge/tasks/{id}/heartbeat` | 续租；`cancel=true` 表示任务已被重领/重测 |
| `POST /internal/judge/tasks/{id}/result` | 回报终态结果 |
| `POST /internal/judge/tasks/{id}/release` | 优雅停机时释放未开始任务 |

- 所有任务通过 `Accept: application/zip` 下载；服务端始终返回单个测试用例 ZIP
- 每个 ZIP 只有 `<random>.in` 和 `<random>.out` 两个条目
- claim 响应包含 `problemId` 和 `testcaseRefs`；Agent 按 `problemId + testcaseId` 缓存，用每个引用的 `sha256` 判断是否需要重新下载
- 下载接口返回 `409` 或下载后 SHA-256 不一致时，Agent 释放当前任务并重新 claim，而不是继续使用旧任务
- 结果写入会校验 `claimToken` 和 `JUDGING` 状态
- 同一 token 重复回报幂等
- 旧 token 的迟到结果返回 `409`
- 租约过期后主服务器重新排队任务；达到 `max-attempts` 判 `SYSTEM_ERROR`

## 9. 排障

| 现象 | 处理 |
| --- | --- |
| `ioj.agent.key 未配置` | 设置 `IOJ_JUDGE_KEY` |
| claim 返回 `401` | key 错误/禁用/过期；重新创建或启用 |
| claim 返回 `409` | `nodeId` 已绑定其他 key；换一个 `IOJ_JUDGE_NODE_ID`，或删除旧 key（会级联删除旧节点）后重建 |
| 启动失败 `判题机能力校验失败` | 本机缺少主服务器要求的语言工具链；按日志中的探测命令安装后重启 |
| 启动失败 `主服务器协议版本不匹配` | 主服务器与 Agent 的 `ProtocolVersion.CURRENT` 不一致（当前 `5`）；先升级 Agent 或回滚主服务器 |
| 启动失败 `无法从主服务器获取判题配置` | 检查 `IOJ_JUDGE_SERVER_URL`、网络和主服务器状态；Agent 会按 `config-fetch-retries` 重试 |
| 一直领取不到任务 | 检查 `GET /api/v1/admin/judge-nodes`、节点是否 ONLINE、主服务器是否有 PENDING |
| 任务一直 JUDGING | Agent 崩溃/失联；等租约过期回收，检查 Agent 日志 |
| 日志 `测试数据缓存不可用，将直接下载` | 检查 `IOJ_TESTCASE_CACHE_DIR`、目录属主和 `0700` 权限；Agent 会继续直接下载 |
| `测试数据 bundle 哈希不一致` | 确认双方协议版本为 `5`，重新领取任务；不要手工修改缓存目录中的 `.sha256` |
| Python 运行失败 | 确认主服务器 Python 配置同时有 `compile-command: python3 -m py_compile main.py` 和 `copy-source-to-run: true`，见 03-judge.md §4 |
| `isolate binary is not executable` | 给运行用户执行权限，确认 `isolate --version` |
| `This box belongs to a different user` | 换 `box-id-start` 或清理旧 box |
| JVM `Error loading java.security file` | `extra-dirs` 加 `/etc/java-21-openjdk` |
| 节点显示 OFFLINE | 心跳超时；检查网络、进程、`IOJ_JUDGE_NODE_HEARTBEAT_INTERVAL_MS`，以及主服务器 `node-offline-seconds` 是否过小 |

## 10. 安全

- Agent 不需要 root；Isolate 自身 setuid
- Agent 不连接 MySQL，不持有 JWT/SMTP 凭据
- key 放在 `EnvironmentFile`，权限 0640（属主为运行用户）；不得写进 unit 文件或提交到 Git
- 测试数据缓存可能包含未公开题目的测试点，在 POSIX 文件系统上目录和文件必须只允许 Agent 用户访问（`0700` / `0600`）；不得把缓存目录放在其他用户可读的位置
- 公网 Nginx 不得代理 `/internal/judge/**`；必须代理时限制来源 IP
- 判题机与主服务器之间使用内网/VPN；有条件的上 mTLS
- 定期更新 Isolate 与系统，判题机不得存放数据库密码或证书
