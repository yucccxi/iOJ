# 交互题（Interactive）

本文说明 iOJ 交互题（`problemType=INTERACTIVE`）的题目配置、交互器源码协议、通信链路、判定规则、资源限制和本地测试方法，读者为出题者、后端开发与判题机运维人员。阅读前建议了解 [判题设计](03-judge.md) 与 [自定义判题器](08-special-judge.md)；接口字段与失败码以 [题目与测试数据 §7](../api/frontend/03-problems.md#7-交互器interactor) 和 [提交与评测](../api/frontend/04-submissions.md) 为准，环境变量默认值见 [部署与运维 §3](04-deployment.md#3-配置项)。

> 返回目录：[后端文档索引](README.md)

## 1. 适用范围与前置条件

- 交互题只适用于新的题型 `problemType=INTERACTIVE`；普通题（`STANDARD`）继续使用内置输出比较或自定义判题器（Checker）。
- 交互器是题目作者上传的 C++17 源码，由判题 Agent 在 Isolate 沙箱中编译，并在每个测试点与选手程序在两个独立 box 中并发运行。
- 判题协议当前为 `v8`（`ProtocolVersion.CURRENT = 8`）：`JudgeTask` 增加 `problemType` 与 `interactorCode`，bootstrap 配置移除 `checkerEnabled` 并新增 `interactorProbeCommands`；server 与所有 Agent 必须同时升级，不能与 v7 Agent 混跑。
- Agent 运行交互题需要至少两个 Isolate box：`ioj.judge.isolate.box-id-count` 默认 `2`、必须 `>= 2`（不足启动退出 `78`），并发部署建议 `>= 2 * concurrency`。

## 2. 题目配置与发布

### 2.1 题目类型与源码

- `POST /api/v1/problems` 与 `PUT /api/v1/problems/{id}` 必须显式提交 `problemType`（`STANDARD` / `INTERACTIVE`）；缺失或 `null` 返回 `400 + 1001`，非法枚举返回 `400 + 1000`。
- 交互器源码使用独立接口管理：
  - `GET /api/v1/problems/{id}/interactor`：作者/管理员任意题目状态可读；返回 `{ "code": "..." }`，未配置时为 `""`，不是 `null`。
  - `PUT /api/v1/problems/{id}/interactor`：作者/管理员且仅 `DRAFT` 可写（非草稿 `409 + 3006`，清空同样受限）；请求 `{ "code": "..." }`，最多 65536 字符（超限 `400 + 1001`）；`""`、纯空白、`null` 或省略表示清空。
- 交互器与自定义判题器严格互斥：`STANDARD` 只能配置非空 checker，`INTERACTIVE` 只能配置非空 interactor；错误类型上传非空另一类源码返回 `409 + 1005`；切换 `problemType` 时若被切走类型源码非空也返回 `409 + 1005`，不会自动删除源码，清空操作不受类型限制（但仍要求 `DRAFT`）。
- 题目详情只返回 `problemType`、`hasChecker`、`hasInteractor` 布尔值/枚举，不返回两类源码；列表接口不返回源码。

### 2.2 发布与提交审核校验

- 交互题提交审核（`PATCH /api/v1/problems/{id}/status`，目标 `PENDING_REVIEW`）或管理员设为 `PUBLISHED` 时，先校验至少 1 条测试点（否则 `400 + 3003`），再校验 `interactor_code` 去空白后非空（否则 `400 + 3007`，`PROBLEM_INTERACTOR_REQUIRED`）；测试点校验先于交互器校验。
- `ioj.problem.auto-publish=true` 时作者提交审核直接变为 `PUBLISHED`，否则进入 `PENDING_REVIEW`；交互题同样遵循该规则，管理员作为作者没有豁免。
- 提交代码 `POST /api/v1/submissions` 仍只校验测试点数量与题目可见性；交互器为空不会在提交接口直接拒绝，但判题时会因缺少交互器返回 `CHECKER_ERROR`。

## 3. 通信协议与文件

### 3.1 两个 box 与目录隔离

交互题每个测试点原子占用两个 Isolate box：一个运行选手程序，一个运行交互器。两个 box 有独立 UID、cgroup、工作目录与资源限制，选手无法读取交互器的文件或覆写交互器/判题数据。

选手工作目录只包含编译产物与 `stderr.txt`，**没有** `input.txt`、`answer.txt`、交互器二进制或 FIFO。交互器工作目录包含：

| 文件 | 说明 |
| --- | --- |
| `interactor` | 交互器编译产物 |
| `input.txt` | 当前测试点的输入（与测试数据 `input` 相同） |
| `answer.txt` | 当前测试点的输出/标准答案（交互题允许为空字符串） |
| `from_contestant` | FIFO（权限 `0666`，由 host 预创建）：交互器从该文件读取选手 stdout |
| `to_contestant` | FIFO（权限 `0666`，由 host 预创建）：交互器向该文件写入数据，作为选手 stdin |
| `stdout.txt` / `stderr.txt` / `empty.txt` | Isolate 管理的空输入、stdout 捕获、stderr 捕获文件 |

### 3.2 数据流

```text
选手进程 stdout → isolate(选手 box) stdout → JVM 转发线程 A → from_contestant FIFO → 交互器读取
交互器写入 to_contestant FIFO → JVM 转发线程 B → isolate(选手 box) stdin → 选手进程 stdin
交互器进程 stdout → /box/stdout.txt  # 判定说明
交互器进程 stderr → /box/stderr.txt  # 仅交互器故障诊断
选手进程 stderr   → /box/stderr.txt  # 仅内部诊断，不进入公开消息
```

- 选手侧是纯字节流，stdin/stdout 的题目协议由题目与交互器约定；平台不解析交互消息格式，不落盘完整交互转录。
- 交互器用相对路径打开 FIFO：例如 `fopen("from_contestant", "r")` 与 `fopen("to_contestant", "w")`。JVM 用独立转发线程并行打开两个 FIFO，**支持任意打开顺序**，不会因交互器先读后写或先写后读而死锁。
- 交互器写入 `to_contestant` 后必须 flush（例如 `setvbuf(to, nullptr, _IONBF, 0)` 或每次 `fflush`）；选手需要 flush stdout（如 `std::endl`、`System.out.flush()`、Python `flush=True`），否则数据可能滞留缓冲区。转发层收到多少立即转发多少，不等待换行。
- EOF 语义：选手退出或关闭 stdout → 转发线程 A 读到 EOF → 关闭 `from_contestant` 写端，交互器读到 EOF；交互器退出或关闭 `to_contestant` → 转发线程 B 读到 EOF → 关闭选手 stdin，选手读到 EOF。
- 输出上限：选手 stdout 向交互器转发超过 `ioj.judge.max-output-bytes` 判选手 `OUTPUT_LIMIT_EXCEEDED` 并终止双方；交互器向选手输出超过上限按交互器故障 `CHECKER_ERROR` 处理并终止双方。两个方向独立计数。

## 4. 判定规则与消息

### 4.1 交互器退出码与消息

交互器判定协议与自定义 Checker 完全一致：退出码 `0` 为 AC，`1` 为 WA，`2` 为 PE（提交结果均按 `WRONG_ANSWER` 展示，区别在消息），其他退出码/信号/超时/OOM/输出超限为交互器自身故障 `CHECKER_ERROR`。

| 交互器退出码 | 写入 stdout | 该测试点 `message` | 提交结果 |
| --- | --- | --- | --- |
| `0` | 非空文本 | 去首尾空白并截断后的文本 | 还需选手正常退出 0 才 `ACCEPTED`，否则按选手异常状态 |
| `0` | 无输出 | `null` | 同上 |
| `1` | 非空文本 | 去首尾空白并截断后的文本 | `WRONG_ANSWER` |
| `1` | 无输出 | `null` | `WRONG_ANSWER` |
| `2` | 非空文本 | 去首尾空白并截断后的文本 | `WRONG_ANSWER` |
| `2` | 无输出 | `Presentation Error` | `WRONG_ANSWER` |
| 其他/异常 | （不使用 stdout） | stderr 诊断或固定说明 | `CHECKER_ERROR` |

- 判定说明最多保留 `ioj.judge.interactor.message-limit-bytes` 个字符（当前实现按 `String.length()` 截断，默认 1024）；正常终态最后一条 case 的 message 会同步到顶层 `judgeMessage`。
- 交互器 stderr 只用于自身的故障诊断，不得用于正常 AC/WA/PE 说明；交互器不得在 stdout/stderr 输出隐藏测试数据、完整标准答案或仅管理员可见的内部信息（它们可能进入提交详情）。
- 交互器源码为空或编译/准备失败时返回 `CHECKER_ERROR` 且不生成 `cases`，只写顶层 `judgeMessage`（与 Checker 准备失败一致）。

### 4.2 选手状态与优先级

交互题按固定优先级判定，不依赖进程调度先后：

1. 沙箱基础设施/准备失败（无法原子获取双 box、Isolate 初始化/启动失败、`status=XX`、FIFO/IO 异常等）→ `SYSTEM_ERROR`。
2. 交互器自然异常（编译/准备失败、崩溃/信号、超时、OOM、输出超限、非法退出码）→ `CHECKER_ERROR`。
3. 交互器自然退出且退出码合法：
   - `1`/`2` → `WRONG_ANSWER`，即使选手随后崩溃/RE/TLE/MLE/OLE 也不被覆盖；交互器 stdout 为判定说明。
   - `0` → 关闭选手 stdin 传递 EOF，给选手 `POST_VERDICT_EXIT_GRACE_MS = 1000 ms` 退出宽限；只有选手正常退出 `0` 且无 TLE/MLE/OLE/RE 才 `ACCEPTED`；选手出现异常按对应状态报告；宽限期满仍未退出则终止选手并判 `TIME_LIMIT_EXCEEDED`。
4. 交互器尚未给出有效判定时选手先异常（`TIME_LIMIT_EXCEEDED`/`MEMORY_LIMIT_EXCEEDED`/`OUTPUT_LIMIT_EXCEEDED`/`RUNTIME_ERROR`，含选手向交互器输出超限）→ 报告选手状态，立即终止交互器并忽略其后续退出状态。
5. 其余情况继续等待：选手先正常退出 `0` 而交互器仍在运行时，关闭 `from_contestant` 写端向交互器传 EOF，继续等交互器自然退出；若交互器最终异常/超时按第 2 条判 `CHECKER_ERROR`。

### 4.3 公开消息与泄漏约束

- 交互题选手的 TLE/MLE/OLE 使用固定英文文案（`Time Limit Exceeded`、`Memory Limit Exceeded`、`Output Limit Exceeded`）。
- 交互题选手 RE 使用固定文案：`Killed by signal`（有终止信号）或 `Non-zero exit code`（非零退出），**不返回选手 stderr**。选手 stderr 只供 Agent 内部诊断，不写入 `cases[].message`、`judgeMessage`、progress 或公开日志字段；这样可防止选手通过 `cerr` 输出交互中收到的测试数据/答案来泄露隐藏数据。
- 交互器退出 `1/2` 时消息取交互器 stdout（不取 stderr）；交互器故障时诊断取交互器 stderr 或固定说明。
- 交互题同样 fail-fast：某个测试点失败后不再执行后续测试点，`cases` 可能少于测试点总数。
- `timeUsedMs`/`memoryUsedKb`（顶层与逐点）只统计选手进程 meta，不把交互器资源算入选手。

## 5. 限制、配置与并发

### 5.1 资源与时限

- 选手限制与普通题相同：CPU 限制 = `timeLimitMs × languageConfig.timeMultiplier`，墙钟 = `ceil(CPU 秒) + max(1, isolate.wallTimeExtraSeconds)`（交互等待计入），内存 = 题目内存 + 语言额外内存。
- 交互器 CPU 限制 = `max(100 ms, ioj.judge.interactor.time-limit-ms)`；交互器独立墙钟 = `ceil(CPU 秒) + 3s`；交互器实际操作墙钟 = `max(独立墙钟, 选手墙钟 + 3s)`。交互器实际执行的限制按上述墙钟公式解析为 `--wall-time`，`--processes=1`，`--fsize=16384 KB`。
- 交互器内存限制由 `ioj.judge.interactor.memory-limit-mb` 控制（有效下限 16 MB）；编译时限/内存由 `ioj.judge.interactor.compile-timeout-ms` / `compile-memory-mb` 控制。
- 交互器源码是 C++17，默认编译命令 `g++ -O2 -std=c++17 -pipe -o interactor interactor.cpp`，必须产出名为 `interactor` 的可执行文件；交互器每次提交只编译一次，在每个测试点运行一次。

### 5.2 配置与探针

- Agent 本地配置前缀为 `ioj.judge.interactor.*`：`time-limit-ms`、`memory-limit-mb`、`compile-timeout-ms`、`compile-memory-mb`、`source-file`（默认 `interactor.cpp`）、`compile-command`、`message-limit-bytes`；**没有 `enabled` 开关**，完整默认值见 [部署与运维 §3.3](04-deployment.md#33-判题器与交互器配置归属) 与受跟踪的 `judge-agent/src/main/resources/application.yaml`。
- 主服务器配置 `ioj.judge.interactor.probe-commands`（默认 `["g++ --version"]`），与 `ioj.judge.checker.probe-commands` 一同随启动 `/config` 下发；Agent 启动时始终探测两组探针（非空且全部成功），任一缺失/失败退出 `78`。原 `checkerEnabled`、`checker.enabled`、`IOJ_JUDGE_CHECKER_ENABLED` 已移除，旧配置不再生效。
- 交互器输出上限复用 `ioj.judge.max-output-bytes`（选手→交互器与交互器→选手分别计数）。
- 部署升级时需保证所有 Agent 的 `ioj.judge.isolate.box-id-count >= 2`（默认 `2`，并发建议 `>= 2 * concurrency`）；普通题每次使用 1 个 box，交互题每个测试点原子使用 2 个 box。详见 [部署与运维 §3](04-deployment.md#3-配置项) 与 [§9](04-deployment.md#9-升级与回滚)。

### 5.3 并发与取消清理

- box 池采用原子借还，交互任务一次性获取 2 个 box 或取消等待，不会出现 hold-and-wait 死锁；普通题与交互题可混合并发执行，结束后两个 box 都归还。
- 交互执行期间以 ≤20ms 间隔轮询取消谓词（`task_cancelled`、WS 断线、租约过期/线程中断等），覆盖等待双 box、阻塞 FIFO `open`、转发读写、进程退出及 AC 后退出宽限。
- 取消/中止流程：标记取消 → 终止两个 `isolate` 进程（先 `destroy`，短暂等待后 `destroyForcibly`）→ 用临时 `O_RDWR` 打开 FIFO 对端唤醒阻塞在 `open` 的转发线程（`OPENING`/`OPENED`/`CLOSED` 状态机由锁保护，临时 fd 只用于中止唤醒，不参与正常传输）→ 中断/关闭 NIO `FileChannel` 与进程管道 → join 转发线程（2s 超时告警）→ 在 `finally` 中清理两个 box、FIFO 与临时目录。具体沙箱命令见 [Isolate 沙箱运维 §6.6](06-isolate.md#66-交互题阶段interactor)。

## 6. 安全要求

- 选手 box 目录永远不能出现 `input.txt`、`answer.txt`、FIFO 或交互器二进制；交互器源码/测试数据/答案只在服务端和交互器目录，选手无法读取或篡改。
- 交互器是作者上传的不可信代码，必须只在 Isolate 沙箱中编译和运行，不能访问网络或宿主机敏感文件；交互器与选手使用独立 box、UID、cgroup 和资源限制。
- 交互器 stdout（正常判定说明）和交互器故障时的 stderr 诊断会进入提交详情（遵循 Checker 的公开规则）；不得输出隐藏测试数据、完整标准答案或仅管理员可见的内部信息。交互题选手 stderr 永不公开。
- 交互器源码属于作者隐藏数据，只对作者与管理员开放读取，不进入公开题目详情；请勿在公开渠道、日志或提交代码中泄露源码/测试数据。

## 7. 示例与本地测试

### 7.1 最小交互器示例（A+B）

以下交互器从 `input.txt` 读取 `a b`，通过 `to_contestant` 发给选手，再从 `from_contestant` 读取选手的一个整数；正确返回 `0`，错误返回 `1`，自身文件/格式故障返回 `3`。

```cpp
#include <cstdio>

int main() {
    FILE *input = fopen("input.txt", "r");
    FILE *to = fopen("to_contestant", "w");
    FILE *from = fopen("from_contestant", "r");
    if (!input || !to || !from) {
        fprintf(stderr, "failed to open required files\n");
        return 3;
    }
    setvbuf(to, nullptr, _IONBF, 0);

    long long a = 0, b = 0;
    if (fscanf(input, "%lld %lld", &a, &b) != 2) {
        fprintf(stderr, "input.txt does not contain two integers\n");
        return 3;
    }
    fprintf(to, "%lld %lld\n", a, b);
    fflush(to);

    long long got = 0;
    if (fscanf(from, "%lld", &got) != 1) {
        printf("output is missing the required integer\n");
        return 1;
    }
    if (got != a + b) {
        printf("the sum is incorrect\n");
        return 1;
    }
    return 0;
}
```

对应的选手程序只需从 stdin 读入两个整数并向 stdout 输出它们的和，输出后 flush；例如 `std::cout << a + b << std::endl;`。测试点 `input` 为 `a b`，`answer.txt` 可放期望答案或约定协议数据（交互器也可完全忽略它）。

### 7.2 本地编译与验证

在包含 `interactor.cpp` 的临时目录执行：

```bash
g++ -O2 -std=c++17 -pipe -o interactor interactor.cpp
```

上传前建议在本地用临时目录与 FIFO 模拟完整协议，验证以下场景：

- 正常 AC/WA/PE（退出码 0/1/2，stdout 空输出回退规则）；
- 交互器编译失败或缺少文件/必须 `return 3`；
- 交互器不打开 FIFO、只打开一个、逆序打开、不输出；
- 选手不输出/不读 stdin、崩溃或超时；
- 交互器写 `to_contestant` 后是否 flush，关闭后选手是否能读到 EOF；
- 交互器未输出任何隐藏数据、完整答案或敏感信息到 stdout/stderr。

在 iOJ 上可用草稿交互题做端到端验证：上传交互器后配置至少 1 条测试点，提交正确与错误解法，确认 `ACCEPTED`/`WRONG_ANSWER` 及失败消息符合预期；交互器故障应返回 `CHECKER_ERROR`。

## 相关文档

- [判题设计](03-judge.md)
- [自定义判题器](08-special-judge.md)
- [Isolate 沙箱运维](06-isolate.md)
- [部署与运维](04-deployment.md)
- [判题 Agent 部署与运维](07-judge-agent.md)
- [题目与测试数据](../api/frontend/03-problems.md)
- [提交与评测](../api/frontend/04-submissions.md)
- [内部判题 API](../api/judge/01-internal-api.md)
