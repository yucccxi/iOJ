# 判题设计

本文说明评测状态机、判题引擎与沙箱分层、分布式任务协议、语言配置、资源限制和 Special Judge 行为，读者为后端开发、判题机运维和出题者。接口字段以 [内部判题 API](../api/judge/README.md) 为准，本文重点解释实现与取舍。

> 返回目录：[后端文档索引](README.md)

## 1. 状态机

```mermaid
stateDiagram-v2
    [*] --> PENDING: 用户提交
    PENDING --> JUDGING: WS 下发任务（claim_token + 内存租约）
    JUDGING --> PENDING: task_release / WS 断线 / 租约过期 / 启动恢复
    PENDING --> SYSTEM_ERROR: 启动恢复时达到最大尝试次数
    JUDGING --> ACCEPTED: 全部测试点通过
    JUDGING --> WRONG_ANSWER: 输出不一致
    JUDGING --> TIME_LIMIT_EXCEEDED: 超过 CPU/墙钟限制
    JUDGING --> MEMORY_LIMIT_EXCEEDED: cgroup OOM kill
    JUDGING --> OUTPUT_LIMIT_EXCEEDED: 输出超过上限
    JUDGING --> RUNTIME_ERROR: 非零退出码/信号
    JUDGING --> COMPILATION_ERROR: 编译失败/超时
    JUDGING --> CHECKER_ERROR: 判题器编译失败/判题器超时崩溃
    JUDGING --> SYSTEM_ERROR: 题目/测试点/语言/沙箱异常或重试耗尽
    ACCEPTED --> [*]
    WRONG_ANSWER --> [*]
    TIME_LIMIT_EXCEEDED --> [*]
    MEMORY_LIMIT_EXCEEDED --> [*]
    OUTPUT_LIMIT_EXCEEDED --> [*]
    RUNTIME_ERROR --> [*]
    COMPILATION_ERROR --> [*]
    CHECKER_ERROR --> [*]
    SYSTEM_ERROR --> [*]
```

- Agent 固定使用 Isolate 执行，内存超限由 cgroup OOM 事件判定；普通题每次运行占用一个 box，交互题每个测试点原子占用两个 box（选手 + 交互器）。
- 所有终态都会写入 `judged_at`。正常终态（AC/WA/TLE/MLE/OLE/RE，以及 checker/交互器运行阶段返回的 AC/WA/PE）会把最后一条 `cases[].message` 同步到顶层 `judge_message`，可能为 `null`；任务级 `SYSTEM_ERROR`（引擎级 `JudgeOutcome.systemError(...)`、判题器/交互器编译或准备失败）写自己的顶层错误说明；判题器/交互器运行阶段错误同时写 `cases[].message` 和顶层 `judge_message`。单测试点 `status=XX` / 沙箱内部错误导致的 `SYSTEM_ERROR` 会写入该测试点 case，`cases[].message` 和顶层 `judge_message` 都可能为 `null`。编译错误时 `judge_message` 为 `null`，编译器输出在 `compile_message`。
- `CHECKER_ERROR` 表示**题目自带的判题器或交互器**出错（编译/准备失败、超时、OOM、崩溃/信号、非法退出码、交互器输出超限），不是选手的问题；选手代码本身可能完全正确，运维必须把它当作需要重跑的系统故障。
- 交互题判定优先级：沙箱基础设施/准备失败为 `SYSTEM_ERROR`；交互器自然异常为 `CHECKER_ERROR`；交互器退出 `1/2` 为 `WRONG_ANSWER`，即使选手随后崩溃/TLE/MLE/OLE 也不被覆盖；交互器退出 `0` 后还要求选手正常退出 `0` 且无异常才 `ACCEPTED`，否则按选手异常状态报告（AC 后宽限期满被终止按 TLE）；交互器尚未判定前选手先异常，则按选手的 TLE/MLE/OLE/RE 报告并终止交互器。交互题选手 RE 使用固定文案（`Killed by signal` / `Non-zero exit code`），**不把选手 stderr 写入公开消息**；选手 stdout→交互器超限为 `OUTPUT_LIMIT_EXCEEDED`，交互器→选手超限为 `CHECKER_ERROR`；耗时/内存只统计选手进程 meta。
- 判题采用 fail-fast：某个测试点失败后不再执行后续测试点；交互题同样在首个非 AC 测试点停止。

## 2. 判题执行位置与引擎

主服务器**只负责任务调度和结果落库**，不创建本地判题引擎，也不依赖 `judge-core`。`JudgeEngine`、`IsolateSandbox`、`AnswerChecker` 等执行代码位于 `judge-core`，由 `judge-agent` 在判题机上运行。

| 位置 | 是否执行用户代码 | 说明 |
| --- | --- | --- |
| `server` | 否 | 只做 WS 任务下发、内存租约、结果落库、节点和 key 管理；`server/pom.xml` 只依赖 `judge-protocol` |
| `judge-agent` | 是 | 固定使用 `judge-core` 的 `IsolateJudgeEngine` 和 `IsolateSandbox` |
| `judge-core` | 由 Agent 调用 | Isolate 引擎、沙箱、输出比对和 Special Judge 的实现；不直接连接数据库 |

`judge-core` 只有一个引擎实现 `IsolateJudgeEngine`，它固定使用 `IsolateSandbox`，Agent 没有其他执行引擎可选，也没有本机进程或无沙箱回退。Isolate 不可用时，Agent 在启动自检或判题阶段失败，而不是改用其他方式执行用户代码。

- 主服务器没有本地判题 worker 或执行引擎；服务端调度配置见 `ServerJudgeProperties`。
- server 端流程测试不启动 Agent：提交后只验证 `PENDING` 和接口行为；内部协议、Agent 启动、WS 任务下发/setup 心跳/租约/队列由 [后端测试](10-testing.md) 的 `judge/` 用例覆盖；真实 Isolate 的编译、运行、判题器与缓存链路由带 `e2e` 标记的用例覆盖。
- **自定义判题器（Special Judge）与交互器（Interactor）都在 Isolate 沙箱中执行**。Agent 始终支持 checker 与 interactor，不存在 `ioj.judge.checker.enabled` / `interactor.enabled` 开关；主服务器只在 bootstrap 下发两组探针命令，探针缺失或失败时 Agent 以退出码 `78` 拒绝启动。`STANDARD` 题只能配置 checker，`INTERACTIVE` 题只能配置 interactor（严格互斥，见 §9 与 [交互题](11-interactive.md)）。

### 2.1 代码分层

判题代码分成三层，改动一层时不需要碰另外两层：

| 层 | 包 | 职责 | 不知道什么 |
| --- | --- | --- | --- |
| 引擎 | `judge-core/engine` | 算限额、串流程（编译 → 逐点运行 → 判定 → 聚合）；交互题走双进程交互分支 | 不知道 isolate 命令行，也不知道判题器 |
| 沙箱 | `judge-core/sandbox` | `Sandbox.exec` / `Sandbox.execInteractive` 原语：起进程、加限额、回收 box、FIFO 桥接、取消清理、把输出读回来 | 不知道"提交""答案""判定" |
| 判定 | `judge-core/answer` | `AnswerChecker`（内置比对、作者判题器）与共享消息格式化 `ProgramMessages`；无 disabled checker | 不知道沙箱命令行和引擎流程 |

```text
judge-protocol/
├── ProblemType / SubmissionStatus / Language
├── JudgeTask / JudgeTestcaseRef / JudgeResult 等任务与结果 DTO
└── JudgeHello / JudgeCaseProgress / JudgeTaskResultAck / JudgeTaskHeartbeat 等 WS 消息 DTO

judge-core/
├── JudgeContext / JudgeOutcome / JudgeSubmission / JudgeProblem / JudgeTestcase
├── config/    JudgeProperties、LanguageConfig、Isolate、Checker、Interactor
├── sandbox/   Sandbox（接口）、IsolateSandbox、SandboxCommand/Result、InteractiveCommand/Result、SandboxFiles
├── answer/    AnswerChecker（接口）、TextAnswerChecker、ProgramAnswerChecker、ProgramMessages、AnswerCheckerFactory
└── engine/    JudgeEngine（接口）、IsolateJudgeEngine（含交互题分支）

judge-agent/
├── AgentRunner / AgentBootstrap / DefaultAgentBootstrap / AgentTaskMapper
├── JudgeAgentWebSocketClient / JudgeAgentEvent
├── TestcaseCache / TestcaseZipReader
├── HttpJudgeAgentClient（只保留 config/testcase）
├── TaskCancelledException（下载取消）
└── AgentProperties

server/judge/
├── controller/  AdminJudgeKeyController / AdminJudgeNodeController / InternalJudgeController
├── service/     JudgeTaskService / JudgeResultService / JudgeKeyService / JudgeNodeService /
│                JudgeTaskClaimer / JudgeTaskRequeuer / JudgeBootstrapService /
│                PendingSubmissionQueue / PendingSubmissionRecovery / PendingSubmissionReconciliation /
│                AcceptedCountUpdater / PendingSubmissionListener / SubmissionAcceptedListener
└── ws/          JudgeWebSocketHandler / JudgeSessionRegistry / JudgeTaskDispatcher /
                 JudgeActiveTaskRegistry / JudgeCompletedProgressCache / JudgeProgressCleanup /
                 JudgeLeaseReaper / JudgeConnectionHeartbeat
```

- `judge-core` 的 `JudgeProperties` 是 Agent/Core 的执行配置（含 `Checker`、`Interactor` 两套配置，均无 `enabled` 开关）；server 的调度配置在 `me.iynotuo.judge.config.ServerJudgeProperties`（仅包含 checker/interactor 探针命令，不包含执行限制）。
- 标准题选哪种判定由 `AnswerCheckerFactory` 一处决定：题目没有 `checker_code` → `TextAnswerChecker`；否则 → `ProgramAnswerChecker`（始终可用，不再有 `DisabledAnswerChecker`；checker/interactor 互斥由题目类型保证）。选择过程不检查沙箱能力。
- 交互题不走 `AnswerChecker`：`IsolateJudgeEngine` 在 `context.isInteractive()` 分支中编译交互器，通过 `Sandbox.execInteractive` 运行选手+交互器双进程并按固定优先级判定；`AnswerChecker.verify` 仅接收选手完整运行结束后的输出，只用于标准题。
- 沙箱自己管理的文件是 `stdout.txt` / `stderr.txt` / `empty.txt`；调用方的 `input.txt`、`output.txt`、`answer.txt` 不会被覆盖。交互题中交互器目录额外有 `input.txt`/`answer.txt`/`from_contestant`/`to_contestant` FIFO 与交互器二进制；选手目录只放编译产物与 `stderr.txt`，没有测试数据/答案/FIFO。

### 2.2 分布式任务协议

主服务器通过 HTTP + WebSocket 与 Agent 通信。完整的请求/响应字段、错误码和调用示例见 [内部判题 API](../api/judge/README.md)，本节只列出职责。

| 平面 | 接口 | 作用 |
| --- | --- | --- |
| 配置 | `GET /internal/judge/config` | Agent 启动时拉取语言、探测命令、checkerProbeCommands、interactorProbeCommands 和协议版本（当前 v8）；不下发 checker/interactor 运行时限或内存 |
| 测试数据 | `GET /internal/judge/tasks/{id}/testcases/{testcaseId}?claimToken=...&sha256=...` | 下载单个测试用例 ZIP（`<random>.in` / `<random>.out`） |
| 控制面 | WS `/internal/judge/ws` | hello/hello_ack、task、task_heartbeat、case_progress、task_result/ack、task_release、task_cancelled、ping/pong、error |

任务归属靠 `submissions` 上的字段：

```text
judge_key_id / judge_node_id / claim_token / claimed_at / attempt_count
```

- `claim_token` 是 fencing token；`case_progress` 只校验内存 active task 的 key/node/claimToken、租约过期和字段合法性，不读写数据库；`task_result` 落库时校验数据库 `JUDGING` 状态和 `claim_token`，并做幂等判断。
- 主服务器没有本地判题回退：Agent 不在线或没有可用 Agent 时，提交保持 `PENDING`，不会在 server 上执行。
- claim 候选来自内存 `PendingSubmissionQueue`；`markClaimed ... WHERE id=? AND status='PENDING'` 的条件更新决定归属，影响 0 行的陈旧 id 会被丢弃。
- WS `hello.languages` 必须覆盖主服务器当前 `ioj.judge.languages` 的全部 key；首次 `hello` 缺少任意语言时服务端以 `1008` 关闭连接并在 close reason 中说明原因，不发送 `error` 文本消息。Agent 启动探测正常时不会触发该错误。
- Agent 启动最前面先校验 `ioj.judge.isolate.box-id-count >= 2`，不足直接以退出码 `78` 拒绝启动（不请求 `/config`、不建立 WS、不注册节点）；随后拉取 `/internal/judge/config`，校验 `protocolVersion` 与 `ProtocolVersion.CURRENT`（当前 `8`）一致，再按 `requiredLanguages` 的 `probeCommands` 校验本机工具链，并始终校验 `checkerProbeCommands` 与 `interactorProbeCommands` 两组探针（均非空且全部成功）、执行 Isolate `--version` 与 `--check-config`；任一项失败都以退出码 `78` 拒绝启动，不会建立 WS。
- 当前内部协议版本为 `8`。v7 增加 setup 阶段 `task_heartbeat` 和 `hello_ack.taskHeartbeatIntervalMs`；v8 增加 `JudgeTask.problemType`、`JudgeTask.interactorCode`，bootstrap 移除 `checkerEnabled` 并新增 `interactorProbeCommands`；v8 与 v7 不兼容，server 和所有 Agent 必须同时升级，不能滚动混跑。`JudgeTask` 还包含 `problemId` 和 `testcaseRefs`，每个引用是 `JudgeTestcaseRef`：`id`、`ordinal`、`sha256`、`size`；不再有整题 `bundleSha256`、`testcaseBundleUrl` 或 `leaseSeconds`。
- 每个 testcase 单独打包成一个 ZIP，文件名由服务端文件仓库随机生成，ZIP 内只有 `<random>.in` 和 `<random>.out` 两个条目；每个 ZIP 单独计算 SHA-256。
- Agent 按 `problemId + testcaseId` 缓存并逐个下载缺失或哈希变化的测试用例；下载 URL 是 `/internal/judge/tasks/{taskId}/testcases/{testcaseId}?claimToken=...&sha256=...`。
- 下载时服务端先校验内存 active 租约，再校验 DB `JUDGING + claimToken`，最后校验 manifest 中的 SHA-256；任一不一致返回 `409`。Agent 应发送 `task_release` 并等待新任务，避免把替换后的新内容交给旧任务。
- WS `task` 携带 `problemType`（`STANDARD` / `INTERACTIVE`）和对应源码（标准题 `checkerCode`、交互题 `interactorCode`）；交互题不额外走新接口。
- 任务租约只在主服务器内存：初始 `ioj.judge.dispatch.initial-lease-ms`（默认 20s），setup deadline 为注册时刻 + `max(initial-lease-ms, setup-max-ms)`（默认 600s）。首个 `case_progress` 前，合法 `task_heartbeat` 将 deadline 延长到 `now + max(task-heartbeat-lease-ms, 3 × task-heartbeat-interval-ms)`，封顶到 setup deadline，且不缩短已有 deadline；首个 case 后（任务未过期时）心跳被忽略，`case_progress` 按 `now + progress-lease-multiplier × 有效时限 + progress-lease-extra-ms` 续租。心跳和进度只改内存，`lease_expires_at` 不再读写。
- 节点离线阈值由 `ioj.judge.dispatch.node-offline-seconds`（默认 90s）决定；服务端每 `ping-interval-ms` 发送 `ping`，Agent 回 `pong`；超过阈值没有任何入站消息则关闭连接并重排任务。
- 主服务器启动时，`PendingSubmissionRecovery` 会把所有节点标记 `OFFLINE`，把**所有** `JUDGING` 重排/失败（内存租约和 WS 连接已丢失），并扫描 `PENDING` 重建内存队列；`ioj.judge.dispatch.startup-recovery-enabled=false` 时跳过启动恢复，仅用于无数据库的文档生成或元数据进程。
- WS session、内存租约、待判队列和两类限流状态都保存在主服务器内存中。运行期 `PendingSubmissionReconciliation` 每 `reconcile-interval-ms`（默认 30 秒）扫描直接 SQL 插入的 `PENDING` 并补入队列，队列 ready 前 dispatcher 不下发任务。
- 租约过期后 `JudgeLeaseReaper` 把任务改回 `PENDING` 并入队；达到 `max-attempts` 后改判 `SYSTEM_ERROR`。WS 断开/连接层心跳超时会立即重排，不等租约到期；setup 心跳到达 setup deadline 后会被拒绝并发送 `task_cancelled`，不会无限保活。
- 同一 token 的重复结果在 `task_result_ack` 中幂等成功；旧 token 的迟到结果返回 `success=false, code=1005`，不会覆盖新结果。
- `ACCEPTED` 结果提交事务后发布 `SubmissionAcceptedEvent`，由 `SubmissionAcceptedListener` 在独立事务中通过 `AcceptedCountUpdater` 条件更新 `problems.accepted_count + 1`（`WHERE id = ? AND status = 'PUBLISHED'`）；仅当题目当前存在且状态为 `PUBLISHED` 时生效，否则影响 0 行并跳过（记录 debug 日志）；监听器失败只记录日志，不回滚或改变已提交的结果；同一 token 重复回报幂等不重复增加。

## 3. 一次判题做了什么（Isolate）

```text
AgentRunner.execute(RunningTask)（RunningTask 以 claimToken 区分）
├── setup 阶段 `task_heartbeat`（首个 `case_progress` 成功发送后停止）
├── TestcaseCache.loadOrFetch(task, runningTask::isCancelled)（按 testcaseRefs 逐个命中缓存或下载并校验 sha256）
├── AgentTaskMapper.toContext(task, testcases)
├── IsolateJudgeEngine.judge(context)
│   ├── 创建临时工作目录（交互题工作目录按 run-<ordinal>/contestant 与 interactor 分目录）
│   ├── 判题器/交互器准备
│   │   ├── 标准题且带 checker_code：把 checker.cpp 写进独立目录，isolate --run -- g++ ... -o checker；失败/超时/未产出 → CHECKER_ERROR（写 judge_message，无 cases）
│   │   └── 交互题：编译 interactor.cpp 一次，产出 interactor；源码为空/失败/超时/未产出 → CHECKER_ERROR（写 judge_message，无 cases）
│   ├── 编译阶段
│   │   ├── isolate --init（新 box）
│   │   ├── 把工作目录挂到 /box，写入源码
│   │   ├── isolate --run -- javac/g++ ...（受限 CPU/墙钟/内存/进程数）
│   │   ├── 读取 meta 与编译输出；失败 → COMPILATION_ERROR
│   │   └── isolate --cleanup
│   ├── 每个测试点（标准题）
│   │   ├── 选手阶段：新 box → 复制编译产物与 input.txt → isolate --run → 解析 meta
│   │   ├── 执行异常（TLE/MLE/OLE/RE）直接定状态，不再跑判题器
│   │   ├── 正常结束且无 checker → OutputComparator 逐行 token 比较，首个差异写入 case message → WA / AC
│   │   ├── 正常结束且有 checker → 判题器阶段：新目录放 checker + input.txt + output.txt 副本 + answer.txt
│   │   │   └── isolate --run -- /box/checker；退出码 0=AC、1=WA、2=PE、其他=CHECKER_ERROR；0/1/2 的 stdout 写入 case message
│   │   ├── 失败即停止
│   │   └── isolate --cleanup
│   ├── 每个测试点（交互题）
│   │   ├── 原子获取 2 个 box → 准备 contestantDir（编译产物+stderr.txt）与 interactorDir（interactor+input.txt+answer.txt+两个 FIFO+stdout/stderr/empty）
│   │   ├── 启动选手 isolate（stdin/stdout 继承 ProcessBuilder 管道，stderr 写选手目录）与交互器 isolate（stdout/stderr 重定向文件）
│   │   ├── 两条 NIO 转发 lane：选手 stdout → from_contestant；to_contestant → 选手 stdin；按 max-output-bytes 双向计数
│   │   ├── 协调器循环（≤20ms 检查取消）：等待双进程、退出宽限（AC 后 1000ms）、异常终止另一方、超限/OOM/超时/取消统一清理
│   │   ├── 按固定优先级判定：基础设施失败 SYSTEM_ERROR；交互器自然异常 CHECKER_ERROR；交互器退出 1/2 WRONG_ANSWER；退出 0 后检查选手正常退出 0（否则选手异常/TLE）；交互器未判定前选手异常则报告选手状态
│   │   ├── 耗时/内存只取选手 meta；失败即停止
│   │   └── finally 回收 2 个 box、清理 FIFO/临时目录、join 转发线程
│   └── 汇总取最大耗时/内存，返回 JudgeOutcome
└── AgentTaskMapper.toResult → WS task_result
    └── JudgeResultService：条件更新 submissions + 重写 submission_cases
        ├── 结果事务提交后发布 SubmissionAcceptedEvent（AFTER_COMMIT 监听器在独立事务中条件更新 accepted_count，仅题目当前为 PUBLISHED 时生效，否则跳过；失败仅记日志）
        └── 成功/幂等后 task_result_ack(success=true)，进度移入 completed cache
```

要点：

- **编译也在沙箱内**，不把宿主机当作可信环境。
- 标准题每个测试点使用**独立 box 与独立工作目录**；交互题每个测试点原子使用**两个独立 box 与两个目录**，前一个测试点无法留下文件或修改程序。
- 工作目录通过 `--dir=/box=<host_dir>:rw` 绑定，worker 不需要写 Isolate 的 box 根目录。
- 外层还有 `Process.waitFor` 看门狗，Isolate 自身挂起时会被强制结束。该路径在 `classifyExecution` 中先按 `!finished` 判为 `TIME_LIMIT_EXCEEDED`；只有 Isolate `status=XX` 才判 `SYSTEM_ERROR`。交互题协调器有额外的 outer deadline（取双方墙钟最大值 + 10s）兜底强制结束双方。
- **判题器/交互器与选手程序跑在不同的目录和 box 里**：`answer.txt`/`input.txt` 只出现在判题器或交互器目录，选手程序目录里永远没有测试数据、答案文件、FIFO 或交互器二进制，因此选手无法读取标准答案，也无法覆写判题器/交互器。
- 沙箱把普通程序输出写进自己管理的 `stdout.txt` / `stderr.txt`，因此判题器目录里可以放心地放一份名为 `output.txt` 的选手输出副本而不会被覆盖。交互题选手 stdout 通过 ProcessBuilder 管道/FIFO 传输，不写 `stdout.txt`；选手 stderr 写入 `stderr.txt` 但只作内部诊断，不进入公开消息。
- **交互器通信与限制**：交互器目录有 `from_contestant`/`to_contestant`（FIFO，权限 `0666`，host 预创建）、`input.txt`、`answer.txt`、`stdout.txt`、`stderr.txt`、`empty.txt`；交互器用相对路径打开 FIFO，支持任意打开顺序，写后需 flush。交互器 CPU 限制 `max(100 ms, ioj.judge.interactor.time-limit-ms)`，独立墙钟 `ceil(CPU 秒) + 3s`，实际操作墙钟 `max(独立墙钟, 选手墙钟 + 3s)`，内存/编译限制来自 `ioj.judge.interactor.*`，进程数 1。交互器向选手输出超 `max-output-bytes` 属交互器故障 `CHECKER_ERROR`；选手 stdout→交互器超限判 `OUTPUT_LIMIT_EXCEEDED`。
- **取消按 claimToken 作用域**：`task_cancelled` 只取消匹配 token 的 `RunningTask`；旧 claim 的状态不会阻塞同一 submission 的新 claim。`TestcaseCache`/`HttpJudgeAgentClient` 在下载中检查取消并抛 `TaskCancelledException`，`execute` 捕获后不发送 `task_release`、不回报结果，由 `finally` 释放 per-problem 锁和并发 slot；HTTP `409`/testcase 哈希变化仍走 `TestcaseChangedException` → `task_release`。交互题执行期间通过 `context::isCancelled` 与线程中断轮询取消，取消时终止双方进程、唤醒阻塞 FIFO open、关闭 NIO 通道/管道、join 转发线程并在 `finally` 清理两个 box 与临时目录。

### 3.1 测试数据文件仓库

testcase 不再存数据库，而是存放在 server 本地目录 `${IOJ_TESTCASE_ROOT}/{problemId}/`：

- `manifest.json` 是当前 testcase 集合的唯一事实来源，记录每个 testcase 的 `id`、`ordinal`、`bundle`、`sha256`、`bundleSize`、`inputBytes`、`outputBytes`、`createdAt`。
- 每个 testcase 对应一个随机命名的 ZIP bundle，文件名不使用 ordinal；bundle 内只有 `<random>.in` 和 `<random>.out`。
- 每个 ZIP 单独计算 SHA-256，通过 WS `task` 消息的 `testcaseRefs` 下发给 Agent；没有整题 bundle，也没有整题哈希。
- 服务端按 `problemId` 使用读写锁；写操作先写临时 bundle、原子替换，再原子写 manifest。并发 reader 不会看到指向不存在 bundle 的 manifest。
- `add` 使用 `max(ordinal) + 1`；删除中间 testcase 不重排，ordinal 允许出现空位；`PUT /testcases` 全量替换会重置为 `1..N` 并生成新 bundle。
- 题目删除时，数据库事务提交后由 `TestcaseRepository.deleteProblem` 清理 testcase 目录；清理失败会留下 orphan 目录供后续处理。

## 4. 语言配置

语言命令的唯一来源是**主服务器**的 `application.yaml` 中的 `ioj.judge.languages`，key 是提交时的 `language` 枚举名。Agent 在启动 `/config` 和每次 WS `task` 的 `languageConfig` 中拿到同一份命令，本地只配置 Isolate 路径、box id、挂载目录等机器参数。
占位符在运行时替换：

| 占位符 | 含义 |
| --- | --- |
| `{memoryMb}` / `{memoryKb}` | 题目的内存限制（MB / KB） |
| `{timeMs}` | 本题实际时间限制（已乘语言系数） |
| `{command}` | 仅用于 `runWrapper`；`runWrapper` 是保留字段，当前 Isolate 引擎不读取 |

默认四种语言（isolate 引擎）：

| Language | 源码文件 | 编译命令 | 运行命令 | 时间系数 | 进程数 | 额外内存 |
| --- | --- | --- | --- | --- | --- | --- |
| JAVA | Main.java | `javac -encoding UTF-8 -d . Main.java` | `java -Xmx{memoryMb}m -Xss64m -XX:+UseSerialGC Main` | 2.0 | 64 | +256 MB |
| CPP | main.cpp | `g++ -O2 -std=c++17 -pipe -o main main.cpp` | `./main` | 1.0 | 1 | +16 MB |
| C | main.c | `gcc -O2 -std=c11 -pipe -o main main.c` | `./main` | 1.0 | 1 | +16 MB |
| PYTHON3 | main.py | `python3 -m py_compile main.py` | `python3 main.py` | 3.0 | 1 | +64 MB |

- **时间系数**：抵消 JVM/Python 启动的固定开销，只作用于运行阶段。
- **进程数**：Isolate 的 `--processes` 统计的是任务/线程数。JVM 需要大量线程，因此 Java 设为 64；C/C++/Python 用 1。
- **额外内存**：JVM 需要 metaspace、code cache、线程栈等，`--cg-mem` 在题目限制上另加 256 MB；C++/Python 留少量余量。
- 命令的第一个词会解析成**宿主机真实路径**（例如 `javac` → `/usr/lib/jvm/.../bin/javac`），避免沙箱内跟随 `/etc/alternatives` 符号链接失败。
- Python 这类解释型语言没有编译产物，运行阶段会把源文件复制到运行目录。
- Python 的 `py_compile` 只是语法检查，必须同时设置 `copy-source-to-run: true`，否则 isolate 引擎会跳过源文件复制，运行时找不到 `main.py`。这样语法错误会判 `COMPILATION_ERROR`，合法代码仍然执行源文件。
- Agents 启动时按 `probe-commands` 校验工具链；每个命令退出码必须为 0。缺少任意一个服务端支持的语言，Agent 拒绝启动。默认探测命令见 `application.yaml`。

新增语言：`judge-protocol/src/main/java/me/iynotuo/judge/protocol/Language.java` 是共享枚举，先在 `judge-protocol` 增加枚举值并重新构建、部署 server 与所有 judge-agent jar，再在主服务器 `application.yaml` 补 `ioj.judge.languages` 配置（含 `probe-commands`），在每台判题机安装对应工具链并重启 Agent。

## 5. Isolate 沙箱

### 5.1 前置条件

| 项 | 要求 |
| --- | --- |
| 服务 | `systemctl status isolate.service` 为 active（cgroup 委派） |
| cgroup | cgroup v2（`stat -fc %T /sys/fs/cgroup` 输出 `cgroup2fs`），内存统计需要 Linux 5.19+ |
| 权限 | 运行 Agent 的用户能执行 `/usr/bin/isolate`（通常在 `isolate` 组，`sudo usermod -aG isolate <user>` 后重新登录） |
| box id | 同一台机器上唯一；不得与 root 手工测试留下的 box 冲突（本项目默认从 1 开始） |
| 额外目录 | Debian JDK 需要只读绑定 `/etc/java-21-openjdk`（`java.security`） |

命令与安装步骤见 [06-isolate.md](06-isolate.md)。

### 5.2 配置项

Agent 执行参数（`ioj.judge.max-output-bytes`、`ioj.judge.max-compile-output-bytes`、`ioj.judge.isolate.*` 等）的完整环境变量与默认值见 [部署与运维 §3.2](04-deployment.md#32-判题-agent-环境变量) 和受跟踪的 `judge-agent/src/main/resources/application.yaml`，本文不重复维护默认值表。

每次运行传给 Isolate 的限制：

| Isolate 参数 | 来源 |
| --- | --- |
| `--time` | `题限 × 语言系数`（秒，CPU） |
| `--wall-time` | 上式向上取整 + `max(1, wall-time-extra-seconds)` |
| `--cg-mem` | `(题目内存 + 语言额外内存) × 1024` KB |
| `--fsize` | `max(1024, max-output-bytes / 1024 + 64)` KB |
| `--processes` | 语言的 `isolate-processes` |
| `--dir` | 工作目录挂到 `/box`（rw），`extra-dirs` 原路径只读 |
| `--chdir` | `/box` |
| `--stdin` / `--stdout` / `--stderr` | 标准题：`/box/input.txt`、`/box/stdout.txt`、`/box/stderr.txt`；交互题选手：不传 `--stdin`/`--stdout`（继承 ProcessBuilder 管道），仅 `--stderr=/box/stderr.txt`；交互题交互器：`--stdin=/box/empty.txt`、`--stdout=/box/stdout.txt`、`--stderr=/box/stderr.txt` |
| `--meta` | 沙箱外的临时文件 |
| `--env` | `PATH=/usr/bin:/bin`、`TMPDIR=/box`、`LANG=C.UTF-8` |

交互题额外参数/限制：交互器目录通过 `--dir=/box=<interactorDir>:rw` 绑定，`--processes=1`，`--time=max(100ms, ioj.judge.interactor.time-limit-ms)`，`--wall-time=max(ceil(interactorCpu/1000)+3, contestantWall+3)`，`--cg-mem=max(16, ioj.judge.interactor.memory-limit-mb)*1024 KB`，`--fsize=16384 KB`；交互器 FIFO 由 host 在 `--run` 前创建在交互器目录并设为 `0666`；选手 box 与交互器 box 分别独立 `--init`/`--run`/`--cleanup`。

### 5.3 meta → 判题状态

| meta / 进程信息 | 判题结果 |
| --- | --- |
| `status=TO` | `TIME_LIMIT_EXCEEDED` |
| `cg-oom-killed` 存在 | `MEMORY_LIMIT_EXCEEDED` |
| 输出文件达到 `max-output-bytes` | `OUTPUT_LIMIT_EXCEEDED` |
| `status=SG` / `status=RE` / `exitcode≠0` | `RUNTIME_ERROR` |
| `status=XX` | `SYSTEM_ERROR` |
| 外层看门狗超时（`!finished`） | `TIME_LIMIT_EXCEEDED` |
| 输出一致 | `ACCEPTED` |

`time`（CPU 秒）换算为毫秒后写入 `submissions.time_used_ms` 与 `submission_cases.time_used_ms`；`cg-mem`（KB）写入 `memory_used_kb`，meta 缺少 `cg-mem` 时 `memoryUsedKb` 为 `null`。交互题只读取选手进程的 meta 计算耗时/内存，不把交互器资源计入选手；交互器按 `interactor` 故障规则映射 `CHECKER_ERROR`（输出超限、超时、OOM、崩溃/信号、非法退出码），交互器 stdout 按退出码 0/1/2 生成判定消息，选手 stderr 仅内部诊断。

## 6. 并发与调参

- 并发数、box 编号区间、编译进程数等配置项及默认值见 [部署与运维 §3.2](04-deployment.md#32-判题-agent-环境变量)；`box-id-start` / `box-id-count` 由同一台机器多个 Agent 分段使用，`box-id-count` 默认 `2`、必须 `>= 2`（不足 Agent 启动退出 `78`）。普通题每次运行使用 1 个 box，交互题每个测试点原子使用 2 个 box；并发部署建议 `box-id-count >= 2 * concurrency`，避免交互题长期等待第二个 box。box 池采用原子借还，避免 hold-and-wait 死锁；等待可被取消。
- 同一台机器上 box id 不得冲突；两个 Agent 进程共用一段 id 会互相冲突。
- 逐任务的 Isolate 限制不得替代整机容量管理：给系统、数据库和 Agent 留出余量，并按 [Isolate 沙箱运维](06-isolate.md) 调整并发。
- 编译器与运行库版本建议固定，避免不同节点产生差异；Agent 在 `hello` 时必须声明覆盖主服务器的全部语言，dispatcher 不按单任务语言筛选节点。
- 调整参数后重新提交已知 AC/TLE/MLE/RE 用例，确认实际运行限额和调度行为符合预期。

## 7. 常见问题

| 现象 | 原因 | 处理 |
| --- | --- | --- |
| 启动报 `isolate binary is not executable` | 运行用户没有执行权限 | `sudo usermod -aG isolate <user>` 后重新登录；确认 `isolate --version` 可用 |
| `isolate --init` 报 `This box belongs to a different user` | 该 box 编号被其他用户（常见是 root）创建过 | 换 `box-id-start`（默认已从 1 开始），或让原用户执行 `isolate --box-id=N --cleanup` |
| 编译报 `execve("javac"): No such file or directory` | `/usr/bin/javac` 指向 `/etc/alternatives`，沙箱未挂载该目录 | 保持 `resolve-executables: true`（默认），或改用绝对路径 |
| JVM 启动报 `Error loading java.security file` | 沙箱内缺少 `/etc/java-21-openjdk` | 在 `extra-dirs` 中保留该目录（Debian），或按发行版调整 |
| `pthread_create failed (EAGAIN)` | `--processes` 太小，JVM 无法创建线程 | 提高 Java 的 `isolate-processes`（默认 64）或 `compile-processes` |
| 内存超限没有判成 MLE | Isolate 服务/cgroup 未启用，或 meta 缺少 `cg-oom-killed`（手工命令遗漏 `--cg` 也会如此） | 确认 `isolate.service` 与 cgroup v2 正常；查看该测试点的 meta |
| 提交一直 `PENDING` | 没有在线 Agent、Agent 未配置 key 或队列积压；server 不会本地回退 | 检查 `GET /api/v1/admin/judge-nodes`、Agent 日志、`GET /api/v1/submissions?status=PENDING` |
| 提交一直 `JUDGING` | Agent 崩溃/失联，或正在下载/编译/运行；setup 心跳被拒绝时会等待租约到期重排 | 正常断线会立即重排；半开连接最多等 `node-offline-seconds`。首个 case 前检查 `task-heartbeat-interval-ms`、`setup-max-ms` 和 Agent 日志；查看 Agent WS 日志和节点状态 |
| 编译超时（`COMPILATION_ERROR: Compile Time Exceeded`） | `compile-time-seconds` / `compile-wall-time-seconds` 太小 | 提高配置，注意编译与运行限制分开设置 |
| Agent 启动退出 `78`，日志提示 `box-id-count` 不足 | `ioj.judge.isolate.box-id-count < 2` | 设为 `>=2`（并发建议 `>=2*concurrency`）后重启；确认节点重新注册 |
| 交互题判 `CHECKER_ERROR` | 交互器编译/准备失败、超时、OOM、崩溃、非法退出码、输出超限，或题目缺少交互器 | 查看 `judgeMessage`/Agent 日志；用 `GET /api/v1/problems/{id}/interactor` 复核源码与 `ioj.judge.interactor.*` 配置；确认两个 box 正常清理 |
| `/var/lib/isolate` 残留目录 | 进程被强杀，未执行 cleanup | 确认服务日志；用对应用户执行 `isolate --cg --box-id=N --cleanup` |

验证与日志关键字：处理后在 Agent 日志确认不再出现 `isolate --init failed for box`、`isolate --cleanup failed`；用已知 AC/TLE/MLE 提交验证状态；日志关键字见 §8（`远程判题完成`、`拒绝任务心跳`、`Isolate judging failed` 等）。

## 8. 可观测性

- 远程判题完成日志：`远程判题完成 submissionId=... status=... keyId=... nodeId=...`。
- 心跳日志：服务端拒绝 setup 心跳时打印 `拒绝任务心跳 submissionId=... nodeId=...`（info），`IGNORED` 为 debug，不逐条打印成功心跳；Agent 收到取消时打印 `主服务器取消任务 ... reason=...`。排查 setup 上限优先看这两个关键字。
- 缓存日志：`测试数据已缓存 problemId=... testcaseId=... sha256=...`、`测试数据缓存命中`（debug）、`淘汰测试数据缓存 file=... bytes=...`；目录不可用时打印 `测试数据缓存不可用，将直接下载`。
- 沙箱清理失败会打印 `isolate --cleanup failed for box ...`，需要关注是否有残留 box。
- 建议采集：待判队列长度、各状态占比、判题耗时 P95、`cg-mem` 分布、Isolate 内部错误（`status=XX`）次数。
- 首次上线前用已知程序验证：正常 AC、死循环（TLE）、越界（RE）、超量输出（OLE）、内存压力（MLE），确认分类符合预期。

## 9. 自定义判题器（Special Judge）

多解题、浮点误差题、构造题需要“只要满足条件就算对”，单靠逐行 token 比较做不到。iOJ 的做法是：**题目可选地携带一段 C++ 判题器源码**，判题时在沙箱里编译并逐测试点运行；判题器仅适用于 `STANDARD` 题，`INTERACTIVE` 题使用交互器并与之严格互斥（见 [交互题](11-interactive.md)）。出题者视角的完整编写指南、示例和本地测试方法见 [自定义判题器](08-special-judge.md)；本节只说明实现与运行限制。

> 判题器在 Agent 的 Isolate 沙箱中执行，始终支持，不存在 `ioj.judge.checker.enabled` / `checkerEnabled` / `IOJ_JUDGE_CHECKER_ENABLED` 开关；checker 探针缺失或失败时 Agent 启动退出 `78`。

### 9.1 数据在哪

| 项 | 位置 | 说明 |
| --- | --- | --- |
| 判题器源码 | `problems.checker_code`（`MEDIUMTEXT NULL`） | `NULL` 或空白 = 用内置 `OutputComparator` 逐行 token 比较；非空源码会随 WS `task` 消息下发给 Agent；仅 `STANDARD` 题可非空 |
| 主服务器 checker 探针 | `server/src/main/resources/application.yaml` 的 `ioj.judge.checker.probe-commands`（默认 `g++ --version`） | 只随 bootstrap 下发探针，**不包含执行开关，不控制远程 Agent 是否执行** |
| Agent checker 限制 | `judge-agent/src/main/resources/application.yaml` 的 `ioj.judge.checker.*` | 远程 Agent 的时限/内存/编译限制；必须逐台配置；无 enabled 字段 |
| 源码读写接口 | `GET/PUT /api/v1/problems/{id}/checker` | 仅作者与管理员；`GET` 任意状态可读，`PUT` 仅 `DRAFT` 可写（非草稿 `409 + 3006`）；交互题上传非空 checker 返回 `409 + 1005`，清空允许 |
| 交互器源码/接口 | `problems.interactor_code`、`GET/PUT /api/v1/problems/{id}/interactor` | 与 checker 对称，仅 `INTERACTIVE` 题可配置非空值；详见 §9.7 与 [交互题](11-interactive.md) |

`checker_code` 与 `interactor_code` 是**故意不放进** `ProblemMapper.findById` 的：公开的题目详情接口走那条查询，把源码带出去等于泄漏判题规则。详情接口只返回 `hasChecker` 与 `hasInteractor`。

### 9.2 判题器的输入与输出约定

文件协议（`input.txt`/`output.txt`/`answer.txt`）、退出码 `0`/`1`/`2`/其他的判定与消息映射、空输出回退规则统一见 [自定义判题器](08-special-judge.md) §2、§3。

实现补充：判题器 stdout 会去掉首尾空白并截断到 1024 字符；正常终态最后一条 case 的 message 会同步到顶层 `judge_message`；自定义 checker 不得输出隐藏测试数据、完整标准答案或仅管理员可见的内部信息。判题器也可以完全忽略 `answer.txt`（例如“输出任意合法方案”的构造题），但文件总是在那里。

### 9.3 一个最小示例

```cpp
#include <cstdio>

int main() {
    FILE *in = fopen("input.txt", "r");
    FILE *out = fopen("output.txt", "r");
    FILE *ans = fopen("answer.txt", "r");

    int a = 0, b = 0;
    if (fscanf(in, "%d %d", &a, &b) != 2) {
        return 3;                       // 输入格式不对：判题器自身的错
    }
    long long expected = (long long) a + b;

    long long got = 0;
    if (fscanf(out, "%lld", &got) != 1) {
        printf("cannot read an integer from the output");
        return 1;                       // 选手没有输出整数 → WA
    }
    if (got != expected) {
        printf("expected a different sum");
        return 1;
    }
    return 0;                           // AC
}
```

写成 C 风格（`printf` / `scanf` / `fopen`）或 C++ 风格（`std::cin` / `std::ifstream`）都可以，两者都用 `g++ -std=c++17` 编译。注意 `printf` 的格式化、`<stdatomic.h>`、C99 指定初始化器等纯 C 构造在 C++17 下可能不合法。

### 9.4 配置项

> 以下只列 **Agent** 的判题器参数。主服务器只下发 checker 源码与 `probe-commands` 探针，不下发运行时限/内存；执行限制必须修改 `judge-agent/src/main/resources/application.yaml`。完整 Agent 环境变量表见 [部署与运维 §3.2](04-deployment.md#32-判题-agent-环境变量)。

Agent checker 的配置项及默认值见 [部署与运维 §3.3](04-deployment.md#33-判题器与交互器配置归属) 和受跟踪的 `judge-agent/src/main/resources/application.yaml`；主服务器只下发 checker 源码与探针命令，不下发 checker 运行时限/内存。checker 与 interactor 没有 `enabled` 开关。

- 配置名 `message-limit-bytes` 使用 bytes，但当前实现按 `String.length()`（UTF-16 code unit）截断，不是字节数。
- 判题器的限制**独立于题目的 `time_limit_ms` / `memory_limit_mb`**：判题器通常要读整个输出，比选手程序更吃资源；反过来，判题器超时必须判成 `CHECKER_ERROR` 而不是选手 TLE。
- `compile-command` 必须产出名为 `checker` 的可执行文件，否则判题时会报“the checker compile command did not produce a file named checker”。
- 判题器**每次提交编译一次**，每个测试点运行一次；编译产物不跨提交缓存（俱乐部规模下每次约 0.2 秒，可以接受）。
- 主服务器的探针配置不会修改已启动 Agent 的执行策略；checker/interactor 限制必须逐台修改 Agent 配置并重启 Agent。

### 9.5 隔离边界

- 判题器与选手程序**跑在两个不同的目录和 box** 里，选手目录里没有 `answer.txt`/`input.txt`，所以选手无法读取标准答案或测试数据，也无法覆写判题器二进制。
- 判题器只在标准题判题阶段使用，此时选手进程已经退出，不存在并发篡改；交互器与选手并发但分别在两个独立 box/目录中，交互器目录含 `answer.txt`/`input.txt`/FIFO，选手目录不含这些文件。
- 判题器/交互器与选手同样受 `--cg` / `--time` / `--wall-time` / `--fsize` 约束，没有网络。

### 9.6 交互器（Interactor）

交互题 `problemType=INTERACTIVE` 使用 `problems.interactor_code`（`MEDIUMTEXT NULL`）中的 C++17 交互器源码，每个提交编译一次并在每个测试点与选手双 box 并行运行；交互器目录提供 `interactor`、`input.txt`、`answer.txt`、`from_contestant`/`to_contestant` FIFO、`stdout.txt`、`stderr.txt`、`empty.txt`，选手目录只有编译产物与 `stderr.txt`。交互器退出码 `0/1/2` 与自定义 checker 含义相同（stdout 为判定说明，stderr 为故障诊断），其他退出码/信号/超时/OOM/输出超限统一 `CHECKER_ERROR`。交互器与 checker 严格互斥，API、文件协议、FIFO 通信、限制、安全与示例见 [交互题](11-interactive.md)。

### 9.7 排错

处理后在 Agent 日志确认不再出现对应错误，并用包含 checker 的题目重新提交正确/错误解法验证；日志关键字参考 `CHECKER_ERROR`、`judgeMessage` 和 [后端测试](10-testing.md)。

| 现象 | 原因 | 处理 |
| --- | --- | --- |
| 所有提交都是 `CHECKER_ERROR`，`judgeMessage` 里是 `g++: ...` | 判题器编译失败 | 用 `GET /api/v1/problems/{id}/checker` 取回源码，本地 `g++ -std=c++17 -o checker checker.cpp` 复现 |
| `judgeMessage` 是 "the checker compile command did not produce a file named checker" | 编译命令改了输出名 | 保持 `-o checker` |
| `submission_cases.message` 出现 "the checker exceeded the time limit" | 判题器太慢 | 提高对应 Agent 本地 `ioj.judge.checker.time-limit-ms` 后重启 Agent（这是系统侧失败，不是选手 TLE） |
| 明明答案正确却 WA，且 `message` 是判题器打印的内容 | 判题器逻辑/退出码写错 | 判题器退出码必须是 0/1/2，其余按系统错误处理 |
| 带 checker 的题全是 `CHECKER_ERROR`，本地编译/运行正常 | Agent 启动 checker 探针失败/缺少编译器，或历史配置不生效 | 检查主服务器 `ioj.judge.checker.probe-commands`、Agent 启动日志（退出 78）和 Agent 本地 `ioj.judge.checker.*`；无 enabled 开关，修复后重启 |
| 交互器相关 `CHECKER_ERROR` | 交互器编译失败/未产出 `interactor`、运行超时/崩溃/非法退出码/FIFO 或输出上限，或题目缺少交互器 | 用 `GET /api/v1/problems/{id}/interactor` 复核源码，检查 `ioj.judge.interactor.*`、`judgeMessage` 和 Agent 日志；FIFO/box 清理异常时检查残留目录与转发线程告警 |


