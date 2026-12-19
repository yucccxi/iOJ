# Isolate 沙箱运维

本文只讲**机器侧**的事：Isolate 怎么装、权限怎么给、判题 Agent 传了哪些参数、怎么手工复现一次评测、出问题怎么查，读者为判题机运维与后端开发人员。操作前需具备目标主机的 `sudo`/root 权限、Linux amd64 + cgroup v2 环境，并已完成 [部署与运维](04-deployment.md) 中的主服务器准备。

> 返回目录：[后端文档索引](README.md)

- 判题状态机、执行位置、meta → 状态的映射：见 [判题设计](03-judge.md)
- 整机部署、systemd、Nginx：见 [部署与运维](04-deployment.md)
- 接口契约（前端视角）：见 [前端 API 文档](../api/frontend/README.md)

> 文中命令与输出均已在 **Debian 13 (trixie) + Isolate 2.7 + OpenJDK 21.0.11 + 内核 6.12.94** 上逐条执行（2026-10-30）。
> 换发行版请先核对 cgroup v2、内核版本与包来源。

## 1. 本项目如何调用 Isolate

判题 Agent **不链接任何 Isolate 库**，只通过命令行调用 `/usr/bin/isolate`。一次评测的生命周期：

```text
普通题：每次 sandbox.exec 独立借还一个 box id（池区间由 `box-id-start` / `box-id-count` 决定）：
取 box → 建临时工作目录 → isolate --init → isolate --run -- <命令> → isolate --cleanup → 归还 box

交互题：sandbox.execInteractive 原子获取 2 个 box（选手 + 交互器）：
取 2 个 box → 建 contestant/interactor 目录 → 分别 isolate --init → 并行 isolate --run → FIFO 桥接/双向计数 → 取消/退出协调 → 分别 isolate --cleanup → 归还 2 个 box

一次提交包含多次独立的 sandbox.exec / execInteractive：
├── 编译（仅编译型语言）
├── 判题器编译（仅标准题带 checker_code；始终支持，无 enabled 开关）
├── 交互器编译（仅交互题，每次提交一次）
├── 每个测试点（标准题）：选手运行 + 有判题器时 checker 运行
└── 每个测试点（交互题）：2 个 box 中选手与交互器并发运行
```

一次命令执行抛异常时也会在 `finally` 中执行 `--cleanup` 并归还 box；命令之间不复用同一个 box。交互题等待双 box 时可被取消（`acquireBoxes(2, cancelled)` 每 50ms 检查），获取失败/取消/准备失败会完整归还已获取的 box 并清理两 box 与临时目录；池采用 `synchronized` 原子借还，避免 hold-and-wait 死锁。

| 组件 | 职责 |
| --- | --- |
| `AgentRunner` | 通过 WS 接收任务和取消消息，用信号量限制并发，交给判题线程池；逐点进度和终态结果通过 WS 回报 |
| `AgentTaskMapper` | 把协议任务转成 `JudgeContext`，把结果转成 `JudgeResult`，把单点结果转成 `JudgeCaseProgress` |
| `IsolateJudgeEngine` | 取 box、建工作目录、拼 `isolate` 命令行、解析 meta、判定状态 |
| `isolate` | 建命名空间、cgroup 限额、降权执行、输出 meta |

- 代码：`judge-core/src/main/java/me/iynotuo/judge/core/engine/IsolateJudgeEngine.java`
- Agent 固定使用 `IsolateJudgeEngine` 执行，没有其他引擎或无沙箱回退；主服务器不执行判题。
- 创建引擎 Bean 时会做一次可执行性自检（见 §4.3）

## 2. 环境要求

| 项 | 要求 | 本机实测 |
| --- | --- | --- |
| 操作系统 | Linux amd64（已验证 Debian 13 与 Ubuntu 24.04，使用 cgroup v2；使用官方 Isolate 包） | Debian 13 |
| cgroup | v2：`stat -fc %T /sys/fs/cgroup` 输出 `cgroup2fs` | `cgroup2fs` |
| 内核 | ≥ 5.19（`--cg-mem` 的内存统计依赖它） | `6.12.94+deb13-amd64` |
| Isolate | 2.7 | 2.7 |
| JDK | 21（判 Java 题，同时用于运行 Agent） | OpenJDK 21.0.11 |
| 工具链 | `g++`（C++17）、`gcc`（C11）、`python3` | 已安装 |
| 资源 | 至少能给编译器留出 1 核 + 512 MB | 20 核 / 16 GB |

Isolate 与宿主机**共享内核**，不是虚拟机级隔离：面向公网时必须使用独立判题机、及时更新系统与 Isolate，
并且不得在该机器上存放数据库凭据或证书。详见 §11。

## 3. 安装

```bash
sudo apt update
sudo apt install -y curl ca-certificates openjdk-21-jdk g++ gcc python3
sudo install -d -m 0755 /etc/apt/keyrings
curl -fsSL https://www.ucw.cz/isolate/debian/signing-key.asc \
    | sudo tee /etc/apt/keyrings/isolate.asc >/dev/null

sudo tee /etc/apt/sources.list.d/isolate.sources >/dev/null <<'EOF'
Types: deb
URIs: http://www.ucw.cz/isolate/debian/
Suites: trixie-isolate
Components: main
Architectures: amd64
Signed-By: /etc/apt/keyrings/isolate.asc
EOF

sudo apt update
sudo apt install -y isolate
sudo systemctl enable --now isolate.service
```

安装后三条自检，输出必须与下面一致：

```console
isolate --version
The process isolator 2.7
(c) 2012--2026 Martin Mares and Bernard Blackham

isolate --check-config          # 无输出即通过
echo $?
0

systemctl is-active isolate.service
active
```

`isolate.service` 是一个常驻的 `isolate-cg-keep` 进程，唯一职责是**维持 cgroup 层级被委派**给 Isolate：
它把根 cgroup 路径写进 `/run/isolate/cgroup`，而 `/etc/isolate` 里是 `cg_root = auto:/run/isolate/cgroup`：

```console
cat /run/isolate/cgroup
/sys/fs/cgroup/isolate.slice/isolate.service
```

因此它**必须一直运行**。服务停掉后 `isolate --init` 会失败，症状是**所有提交都变成 `SYSTEM_ERROR`**，
但 `isolate --version` 依然正常——这类“看起来装好了却判不了题”的情况优先查这里。

## 4. 权限与目录

### 4.1 二进制权限

```console
ls -l /usr/bin/isolate
-rwsr-xr-x 1 root isolate 59824 Aug 24 06:43 /usr/bin/isolate
```

`-rwsr-xr-x` 即 **4755 + setuid root**：无论哪个用户执行，进程都以 root 建沙箱、再降权到隔离 UID。
所以 Debian 官方包**不要求**把运行用户加进 `isolate` 组——实测运行用户不在 `isolate` 组时，
`isolate --cg --box-id=N --init` 依然成功。

| 打包方式 | 是否需要 `isolate` 组 |
| --- | --- |
| Debian 官方包 `4755 root:isolate`（setuid） | 通常不需要 |
| Ubuntu 官方包 `4754 root:isolate`（setuid + 组授权） | 需要：`sudo usermod -aG isolate <user>`，**重新登录**后生效 |
| `4750` / `0750`（去掉 setuid，靠组授权） | 需要加入 `isolate` 组 |
| `/etc/isolate` 中 `restricted_init = 1` | 只有 root 能建 box，普通用户无法运行 Agent |

统一把用户加进组是安全的兼容做法；Ubuntu 包及 CI 安装步骤需要该组成员才能执行 `/usr/bin/isolate`。

### 4.2 沙箱目录与 UID 区间

```console
isolate --cg --box-id=12 --init
/var/lib/isolate/12

ls -ld /var/lib/isolate/12 /var/lib/isolate/12/box
drwxr-xr-x 3 root     root     4096 /var/lib/isolate/12
drwx------ 2 <user> <user> 4096 /var/lib/isolate/12/box

grep '^isolate:' /etc/subuid /etc/subgid
/etc/subuid:isolate:165536:65536
/etc/subgid:isolate:165536:65536
```

| 位置 | 说明 |
| --- | --- |
| `/var/lib/isolate/<id>` | box 根目录，`--init` 打印的就是它（不是 `/box`）；属 root，由 Isolate 管理 |
| `/var/lib/isolate/<id>/box` | 沙箱内 `/box` 的宿主目录，归**调用者**，权限 `0700` |
| `/etc/subuid`、`/etc/subgid` | 隔离 UID 区间；沙箱内进程 UID 从这里分配（实测 `165543`） |
| `/tmp/ioj-isolate-*` | 本项目的工作目录（见 §4.3），通过绑定挂载给沙箱使用 |

沙箱内 UID 与宿主机用户不同，因此本项目把工作目录**放开为 `777`**，否则沙箱写不进去。
这只适用于“只放源码 / 输入 / 输出”的临时目录，不得往里面放敏感文件。

### 4.3 启动自检与工作目录

`IsolateJudgeEngine` 构造时检查 `ioj.judge.isolate.binary` 是否可执行，失败直接终止启动：

```text
isolate binary is not executable: /usr/bin/isolate.
Add the service user to the 'isolate' group and log in again: sudo usermod -aG isolate <user>
```

这是**有意的 fail-fast**：配置错了在启动时暴露，而不是等第一个提交失败。
`check-on-startup: false` 只跳过 `IsolateSandbox`/`IsolateJudgeEngine` 构造时的可执行性检查；Agent 的 `DefaultAgentBootstrap` 启动校验仍会执行 `isolate --version` 和 `--check-config` 探针，失败仍以退出码 `78` 拒绝启动。因此容器等场景应先完成挂载再启动 Agent，不能靠关闭该开关实现延迟就绪。

工作目录策略：

- 每次判题在 `/tmp` 下建 `ioj-isolate-XXXX`，编译产物放 `compile/`，交互题交互器编译产物放 `interactor-build/`；
- 标准题每个测试点放 `run-<ordinal>/`；交互题每个测试点分 `run-<ordinal>/contestant/` 与 `run-<ordinal>/interactor/`：选手目录只有编译产物与 `stderr.txt`（没有 `input.txt`/`answer.txt`/FIFO/交互器二进制），交互器目录包含 `interactor`、`input.txt`、`answer.txt`、`from_contestant`、`to_contestant`（FIFO，权限 `0666`）、`stdout.txt`、`stderr.txt`、`empty.txt`；
- 测试点之间**复制**编译产物，前一个测试点无法污染后一个；
- 交互题协调器在取消/超时/异常时终止双方进程，使用临时 `O_RDWR` 打开对端 FIFO 唤醒阻塞 `open`，中断/关闭 NIO `FileChannel` 唤醒阻塞读写，join 转发线程（超时记录告警）并删除 FIFO/工作目录；
- `finally` 中删除整个目录并归还 box id，异常路径也不会泄漏；交互题在 finally 回收两个 box。

## 5. Agent 配置位置

以下只说明与沙箱行为直接相关的配置来源；完整 Agent 环境变量、类型、默认值和说明见 [部署与运维 §3.2](04-deployment.md#32-判题-agent-环境变量)，受跟踪的默认配置是 `judge-agent/src/main/resources/application.yaml`，不要在其他文档重复维护默认值。

- Isolate 二进制、box id 区间、额外挂载目录、编译限制、并发、checker/interactor 运行与编译限制由 Agent 本地配置（`ioj.agent.*`、`ioj.judge.isolate.*`、`ioj.judge.checker.*`、`ioj.judge.interactor.*`）控制；checker/interactor 两套均无 `enabled` 开关。
- 语言命令（`source-file` / `compile-command` / `run-command` / `time-multiplier` 等）由主服务器随启动 `/config` 和 WS `task` 消息下发，不在 Agent 本地配置。
- `box-id-start` / `box-id-count`：同一台机器多个 Agent 必须分段；`box-id-count` 默认 `2`、必须 `>= 2`（小于 2 时 Agent 启动退出 `78`，不请求 `/config`、不建立 WS）。普通题每次占 1 个 box，交互题每个测试点原子占 2 个 box；并发场景建议 `box-id-count >= 2 * concurrency`。普通任务池空时阻塞等待，交互任务等待两个同时可用，池采用原子借还且等待可取消，不会报告资源不足或丢任务。
- `check-on-startup`：只控制构造时的可执行性检查；Agent 启动 bootstrap 的 `isolate --version` / `--check-config` 探测独立执行，失败仍以 `78` 退出。
- 主服务器只通过 bootstrap 下发 `checkerProbeCommands` / `interactorProbeCommands` 探针；Agent 启动时始终探测两组探针，缺失或失败退出 `78`；不存在 `checker.enabled`/`checkerEnabled` 开关。

## 6. 实际下发的命令

### 6.1 编译阶段

以 Java、题目 256 MB 内存为例（`resolve-executables` 已把 `javac` 换成真实路径）：

```bash
/usr/bin/isolate --cg --box-id=1 \
  --processes=64 --time=10.00 --wall-time=30.00 \
  --cg-mem=524288 --fsize=16384 \
  --env=PATH=/usr/bin:/bin --env=TMPDIR=/box --env=LANG=C.UTF-8 \
  --dir=/box=/tmp/ioj-isolate-XXXX/compile:rw \
  --dir=/etc/java-21-openjdk=/etc/java-21-openjdk \
  --chdir=/box --stdin=/box/empty.txt \
  --stdout=/box/stdout.txt --stderr=/box/stderr.txt \
  --meta=/tmp/ioj-isolate-XXXX/compile.meta \
  --run -- /usr/lib/jvm/java-21-openjdk-amd64/bin/javac -encoding UTF-8 -d . Main.java
```

编译前，引擎会在 `compile/` 里写好 `Main.java`、`empty.txt`、`stdout.txt`、`stderr.txt` 四个文件。`stdout.txt` / `stderr.txt` 是沙箱统一管理的结果文件，编译与运行阶段复用同一套文件名。

### 6.2 运行阶段

题目 1000 ms、Java 系数 2.0、内存 256 MB：

```bash
/usr/bin/isolate --cg --box-id=1 \
  --processes=64 --time=2.00 --wall-time=5.00 \
  --cg-mem=524288 --fsize=16448 \
  --env=PATH=/usr/bin:/bin --env=TMPDIR=/box --env=LANG=C.UTF-8 \
  --dir=/box=/tmp/ioj-isolate-XXXX/run-1:rw \
  --dir=/etc/java-21-openjdk=/etc/java-21-openjdk \
  --chdir=/box --stdin=/box/input.txt \
  --stdout=/box/stdout.txt --stderr=/box/stderr.txt \
  --meta=/tmp/ioj-isolate-XXXX/run-1.meta \
  --run -- /usr/lib/jvm/java-21-openjdk-amd64/bin/java -Xmx256m -Xss64m -XX:+UseSerialGC Main
```

参数来源：

| 参数 | 计算方式 |
| --- | --- |
| `--time` | `max(100, ceil(题限 × 语言系数))` 毫秒 → 秒（两位小数） |
| `--wall-time` | `ceil(CPU 限制) + max(1, wall-time-extra-seconds)` |
| `--cg-mem` | `max(16, 题限内存 + 语言额外内存) × 1024` KB |
| `--fsize` | `max(1024, max-output-bytes / 1024 + 64)` KB |
| `--processes` | 语言的 `isolate-processes`（下限 1） |
| `--dir=/box=<工作目录>:rw` | 工作目录绑定为可写 `/box` |
| `--dir=<extra-dirs>` | 同路径只读挂载（不带 `rw` 即只读） |
| `--meta` | 写在**沙箱外**的工作目录根下 |

### 6.3 五个容易踩的细节

1. **`--cg-mem` 必须配 `--cg`**。少了 `--cg` 时 isolate 直接拒绝：
   ```console
   isolate --box-id=8 --cg-mem=102400 ... --run -- /usr/bin/python3 main.py
   Options related to control groups require --cg to be set.
   echo $?
   2
   ```
2. **stdio 文件必须事先存在**。`--stdout` 指向不存在的文件时 isolate 不报错，而是**静默丢弃输出**
   （实测 rc=0、meta 正常），结果是“程序跑完了但输出为空”，容易被误判为 WA。引擎每次都先建空文件。
3. **`extra-dirs` 默认只读**。往里写会得到：
   ```text
   OSError: [Errno 30] Read-only file system: '/etc/java-21-openjdk/probe'
   ```
   需要写就加 `:rw`，本项目不需要。
4. **Debian 上 `/etc/java-21-openjdk` 是必需的**。JDK 里的 `conf/security/java.security` 只是一个软链：
   ```console
   readlink -f /usr/lib/jvm/java-21-openjdk-amd64/conf/security/java.security
   /etc/java-21-openjdk/security/java.security
   ```
   而沙箱默认**不挂载 `/etc`**（下节有挂载可见性实测），软链因此悬空，`javac` / `java` 一启动就失败：
   ```text
   Exception in thread "main" java.lang.InternalError: Error loading java.security file
       at java.base/java.security.Security.initialize(Security.java:105)
   ```
   `--dir=/etc/java-21-openjdk=/etc/java-21-openjdk`（只读、同路径）即可修复。
   换成 `java.security` 就在 JDK 目录内的发行版时，可以把这个配置留空。
5. **默认没有网络**。不加 `--share-net` 时沙箱内连外网直接失败：
   ```text
   BLOCKED: [Errno 101] Network is unreachable
   ```

### 6.4 沙箱内能看到的目录

沙箱只挂载固定的一组宿主目录，`/etc` 不在其中（在 box 内用 Python 探测 `os.path.exists` 的实测结果）：

| 路径 | 沙箱内可见 | 说明 |
| --- | --- | --- |
| `/usr`、`/lib`、`/bin` | ✅ | 默认只读挂载，编译器和解释器来自这里 |
| `/dev`、`/proc` | ✅ | 精简版设备与进程视图 |
| `/box` | ✅ | 本项目绑定为可写工作目录 |
| `/etc`、`/etc/alternatives` | ❌ | **默认不挂载**，所以 JDK 的 `java.security` 软链会悬空 |
| `/etc/java-21-openjdk` | ❌ | 由 `extra-dirs` 显式加回，见 §6.3 第 4 条 |

`extra-dirs` 的每一项都会被翻译成 `--dir=<路径>=<同一路径>`：

- **同路径**：JDK 内部用的是绝对路径软链，必须挂到相同位置才能解析；
- **只读**：不加 `:rw`，用户程序改不了宿主机文件；
- **按需**：不整目录挂 `/etc`，是为了只暴露运行时真正需要的那一小块。

### 6.5 判题器阶段（Special Judge）

题目为 `STANDARD` 且带 `problems.checker_code` 时（交互题与 checker 严格互斥；checker 始终支持，无 `enabled` 开关），每个测试点会多跑一次 isolate：先跑选手程序（6.2），再在**另一个目录和 box**里跑判题器。

判题器目录（`/tmp/ioj-isolate-XXXX/check-1`，绑定为 `/box`）内容：

| 文件 | 来源 |
| --- | --- |
| `checker` | 判题器编译产物，权限 `rwxr-xr-x` |
| `input.txt` | 该测试点的标准输入 |
| `output.txt` | 选手输出文件的副本 |
| `answer.txt` | 该测试点的标准答案 |
| `stdout.txt` / `stderr.txt` / `empty.txt` | 预先建好的空文件（见 §6.3 第 2 条） |

```bash
/usr/bin/isolate --cg --box-id=1 \
  --processes=1 --time=2.00 --wall-time=5.00 \
  --cg-mem=524288 --fsize=16384 \
  --env=PATH=/usr/bin:/bin --env=TMPDIR=/box --env=LANG=C.UTF-8 \
  --dir=/box=/tmp/ioj-isolate-XXXX/check-1:rw \
  --dir=/etc/java-21-openjdk=/etc/java-21-openjdk \
  --chdir=/box --stdin=/box/empty.txt \
  --stdout=/box/stdout.txt --stderr=/box/stderr.txt \
  --meta=/tmp/ioj-isolate-XXXX/check-1.meta \
  --run -- /box/checker
```

与运行阶段的差别：

| 项 | 运行阶段 | 判题器阶段 |
| --- | --- | --- |
| 时间 | 题限 × 语言系数 | 固定的 `ioj.judge.checker.time-limit-ms` |
| 内存 | 题限 + 语言额外内存 | 固定的 `ioj.judge.checker.memory-limit-mb` |
| 进程数 | 语言的 `isolate-processes` | `1` |
| `--fsize` | `max(1024, max-output-bytes / 1024 + 64)` | 固定 `16384` KB（`ProgramAnswerChecker.FSIZE_KB`） |
| 被执行的程序 | `java` / `./main` / `python3` | `/box/checker`（已是沙箱内绝对路径，不做 PATH 解析） |
| 结论来源 | meta + 输出内容 | **退出码**（0/1/2/其他） |

> 为什么不用同一个目录：`answer.txt` 一旦出现在选手的工作目录里，选手程序可以直接读走标准答案；把 `checker` 放进去则可以被选手覆写。分两个目录是最省事且没有额外挂载参数的解法。

### 6.6 交互题阶段（Interactor）

题目为 `INTERACTIVE` 且带 `interactor_code` 时，每个测试点原子占用两个 box：选手 box 与交互器 box，同时运行并通过 FIFO 桥接。交互器编译一次放到 `interactor-build/`，每个测试点复制到 `interactor/` 目录；交互器目录包含：

| 文件 | 来源/说明 |
| --- | --- |
| `interactor` | 交互器编译产物，权限可执行 |
| `input.txt` | 当前测试点的输入 |
| `answer.txt` | 当前测试点的标准输出/答案（可为空字符串） |
| `from_contestant` / `to_contestant` | host 用 `mkfifo` 预创建的 FIFO，权限 `0666`；交互器读 `from_contestant`（选手 stdout）、写 `to_contestant`（作为选手 stdin），支持任意打开顺序 |
| `stdout.txt` / `stderr.txt` / `empty.txt` | Isolate 管理的捕获/空输入文件 |

选手 box 目录 `contestant/` 只有编译产物和 `stderr.txt`，没有 `input.txt`/`answer.txt`/FIFO/交互器二进制。

**命令差异**：选手的 isolate 命令**不传 `--stdin`/`--stdout`**，由 `ProcessBuilder` 管道继承 stdin/stdout（仅 `--stderr=/box/stderr.txt`）；交互器 isolate 命令沿用文件重定向：

```bash
/usr/bin/isolate --cg --box-id=<interactorBoxId> \
  --processes=1 --time=<interactorCpuSec> --wall-time=<interactorWallSec> \
  --cg-mem=<interactorMemKb> --fsize=16384 \
  --env=PATH=/usr/bin:/bin --env=TMPDIR=/box --env=LANG=C.UTF-8 \
  --dir=/box=<interactorDir>:rw \
  --dir=/etc/java-21-openjdk=/etc/java-21-openjdk \
  --chdir=/box --stdin=/box/empty.txt \
  --stdout=/box/stdout.txt --stderr=/box/stderr.txt \
  --meta=<interactor.meta> \
  --run -- /box/interactor
```

- **资源限制**：交互器 CPU 为 `max(100 ms, ioj.judge.interactor.time-limit-ms)`；独立墙钟为 `ceil(CPU 秒) + 3s`，实际操作墙钟为 `max(独立墙钟, 选手墙钟 + 3s)`；内存为 `max(16, ioj.judge.interactor.memory-limit-mb) MB`；`--fsize=16384 KB`；进程数 1；编译限制由 `ioj.judge.interactor.compile-*` 控制。选手限制沿用题限 × 语言系数与语言内存额外 MB。
- **通信与计数**：JVM 两条转发线程（NIO `FileChannel` 可中断）在选手进程管道与 FIFO 之间搬运字节；选手 stdout → `from_contestant`，交互器 `to_contestant` → 选手 stdin；双侧都以 `ioj.judge.max-output-bytes` 计数，选手超限判 `OUTPUT_LIMIT_EXCEEDED`，交互器输出超限按 `CHECKER_ERROR`；EOF 按关闭对应端点传递。
- **取消与清理**：协调器每轮 ≤20ms 检查取消谓词/线程中断；中止时终止双方协议（先 `destroy` 短暂等待再 `destroyForcibly`）、用临时 `O_RDWR` 对端唤醒阻塞在 FIFO `open` 的 lane（状态机 `OPENING`→`OPENED`→`CLOSED` + 锁保护）、中断/关闭 `FileChannel` 与进程管道、join lane 线程（2s 超时记录告警），`finally` 回收两个 box、删除 FIFO/目录/临时目录；外层还有 `max(双墙钟)+10s` 兜底。
- **判定**：交互器 stdout 为判定说明（退出码 0/1/2 同 checker，exit 2 空输出 `Presentation Error`），stderr 仅故障诊断；交互器其他异常/超时/OOM/输出超限统一 `CHECKER_ERROR`；交互器退出 1/2 的 WA/PE 不被选手后续异常覆盖；退出 0 后给选手 1000ms 退出宽限，仅选手正常退出 0 且无异常才 AC；选手 stderr 写入自己的 `stderr.txt` 但只作内部诊断、不进入任何公开消息。详见 [交互题](11-interactive.md)。

## 7. 手工验证（不经过后端）

用 box 5 复现一次完整评测。所有路径都要让沙箱用户能访问（读或写），否则会静默失败。

> 手工复现的坑：Isolate 的目录规则在**同一个 box 内跨 `--run` 保留**（同路径规则会被后一次覆盖）。
> 所以“这次没传 `--dir=/etc/java-21-openjdk` 居然也跑通了”，通常是上一次的规则还活着。
> 要复现后端的真实行为，先 `--cleanup` 再 `--init`。

```bash
# 1. 建 box，输出的是 box 根目录
isolate --cg --box-id=5 --init
# /var/lib/isolate/5

# 2. 准备“工作目录”，它以 /box 的身份出现在沙箱内
W=$(mktemp -d /tmp/isolate-demo.XXXX)
mkdir -p "$W/box"
: > "$W/box/stdout.txt"; : > "$W/box/stderr.txt"; : > "$W/box/empty.txt"
printf 'a, b = map(int, input().split())\nprint(a + b)\n' > "$W/box/main.py"
echo '1 2' > "$W/box/input.txt"
chmod -R 777 "$W"

# 3. 运行
isolate --cg --box-id=5 --processes=1 --time=2.00 --wall-time=5.00 \
  --cg-mem=102400 --fsize=1024 \
  --env=PATH=/usr/bin:/bin --env=TMPDIR=/box --env=LANG=C.UTF-8 \
  --dir=/box="$W/box":rw \
  --chdir=/box --stdin=/box/input.txt --stdout=/box/stdout.txt \
  --stderr=/box/stderr.txt --meta="$W/run.meta" \
  --run -- /usr/bin/python3 main.py

# 4. 看结果
cat "$W/box/stdout.txt"     # 3
cat "$W/run.meta"

# 5. 收尾
isolate --cg --box-id=5 --cleanup
rm -rf "$W"
```

一次正常运行的 meta（实测）：

```text
time:0.013
time-wall:0.014
max-rss:8428
csw-voluntary:11
csw-forced:2
cg-mem:3180
exitcode:0
```

| 字段 | 含义 | 本项目用法 |
| --- | --- | --- |
| `time` | CPU 时间（秒） | 写入 `timeUsedMs`（×1000 向上取整） |
| `time-wall` | 墙钟时间（秒） | 仅排障参考 |
| `max-rss` | 最大常驻内存（KB） | 仅排障参考 |
| `cg-mem` | cgroup 内存峰值（KB） | 写入 `memoryUsedKb`（为 0 时存 `null`） |
| `exitcode` | 退出码 | 非 0 → `RUNTIME_ERROR` |
| `exitsig` | 终止信号 | 用于生成失败原因 |
| `status` | `TO` / `RE` / `SG` / `XX` | 见 [03-judge.md](03-judge.md) §5.3 |
| `killed` / `cg-oom-killed` | 被墙钟 / 内存杀掉 | `cg-oom-killed` → `MEMORY_LIMIT_EXCEEDED` |

### 7.1 失败场景对照

| 场景 | 命令关键参数 | 实测输出 |
| --- | --- | --- |
| 死循环（TLE） | `--time=1 --wall-time=3` | `status:TO`、`message:Time limit exceeded`、`killed:1`、`time:1.097`，rc=1 |
| 申请 300 MB、限额 64 MB（MLE） | `--cg-mem=65536` | `cg-mem:65536`、`cg-oom-killed:1`、`exitsig:9`、`status:SG`，rc=1 |
| Java 用 `--processes=1` | `--processes=1` | JVM 起不来线程：`status:RE`、`exitcode:1`，stderr 可能为空 |
| 往只读挂载目录写 | `--dir=/etc/java-21-openjdk=...`（无 `rw`） | `OSError: [Errno 30] Read-only file system`，rc=1 |

Java 手工验证有两点要注意：编译必须 `--processes=64`；`javac` / `java` 建议写真实路径
（`/usr/lib/jvm/java-21-openjdk-amd64/bin/...`），否则沙箱内跟随 `/etc/alternatives` 软链会失败。

## 8. 通过 Agent 验证

机器侧验证通过后，再确认 Agent 真的能把提交送进沙箱（需要主服务器和 MySQL 已就绪，见 [部署与运维](04-deployment.md)）。本节的提交与轮询示例需要以下前置条件（按 [题目与测试数据 API](../api/frontend/03-problems.md) 和 [管理后台](../api/frontend/05-admin.md) 准备）：

1. 已创建管理员账号并取得登录 token；
2. 已通过 `POST /api/v1/admin/judge-keys` 创建 judge key，并配置到判题机的 `IOJ_JUDGE_KEY`；
3. 已创建包含至少一个测试点的题目，记下实际 `problemId`（下面示例用占位符 `<problemId>`，请替换为真实数字）。

以下命令在**仓库根目录**执行。示例在本地启动 server 时临时设置 `IOJ_CAPTCHA_ENABLED=false` 以便直接登录；生产环境必须启用图形验证码并使用 [账号与用户](../api/frontend/01-auth.md#32-登录) 的验证码流程：

```bash
# 终端 A：主服务器
./mvnw -Dmaven.test.skip=true package
IOJ_DB_USER=ioj IOJ_DB_PASSWORD='<db-password>' IOJ_JWT_SECRET="$(openssl rand -base64 48)" \
IOJ_CAPTCHA_ENABLED=false \
  java -jar server/target/server-0.0.1-SNAPSHOT.jar

# 终端 B：判题机（先在判题机完成判题 Agent 构建/复制，并确保缓存目录可写）
./mvnw -Dmaven.test.skip=true -pl judge-agent -am package
sudo install -d -m 0700 -o judge -g judge /var/lib/ioj-agent/cache
IOJ_JUDGE_SERVER_URL=http://<server-internal-ip>:8080 \
IOJ_JUDGE_KEY='<judge-key>' \
IOJ_JUDGE_NODE_ID=judge-1 \
IOJ_TESTCASE_CACHE_DIR=/var/lib/ioj-agent/cache \
  java -jar judge-agent/target/judge-agent-0.0.1-SNAPSHOT.jar
```

> 以下验证示例使用默认管理员 `admin / admin123456`；首次登录后立即修改密码。示例通过 `IOJ_CAPTCHA_ENABLED=false` 关闭图形验证码，仅用于本地验证。

```bash
BASE=http://127.0.0.1:8080/api/v1
TOKEN=$(curl -s -X POST "$BASE/auth/login" -H 'Content-Type: application/json' \
  -d '{"account":"admin","password":"admin123456"}' | jq -r '.data.token')

# 提交一次 A+B（Java）；把 <problemId> 替换成实际已包含测试点的题目 id
ID=$(curl -s -X POST "$BASE/submissions" -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"problemId":<problemId>,"language":"JAVA","code":"import java.util.*; public class Main { public static void main(String[] args) { Scanner sc = new Scanner(System.in); int a = sc.nextInt(); int b = sc.nextInt(); System.out.println(a + b); } }"}' \
  | jq -r '.data.id')

# 轮询实时进度；终态后再查详情
curl -s "$BASE/submissions/progress?ids=$ID"
curl -s "$BASE/submissions/$ID" -H "Authorization: Bearer $TOKEN"
```

判定成功的标志：

| 检查点 | 期望 |
| --- | --- |
| `status` | 从 `PENDING` → `JUDGING` → `ACCEPTED`（或预期的错误状态） |
| `timeUsedMs` | 非空，来自 meta 的 `time` |
| `memoryUsedKb` | **非空**，来自 meta 的 `cg-mem`（这是"真的跑在 Isolate 里"的直接证据） |
| 日志 | 无 `Isolate judging failed for submission`、无 `isolate --cleanup failed` |
| 宿主机 | `ls /var/lib/isolate` 在判题结束后必须为空 |

如果 `memoryUsedKb` 一直是 `null`，检查 Isolate meta 是否包含 `cg-mem`。缺少该字段时提交仍可正常判题，但不会有内存统计。

## 9. 容量与调优

| 项 | 建议 | 原因 |
| --- | --- | --- |
| `ioj.agent.concurrency` | 4–8（20 核机器） | 每个评测会占满 1 核跑用户程序，同时还要跑编译 |
| `box-id-count` | ≥ 2，并发场景建议 `>= 2 * ioj.agent.concurrency` | 普通题占 1 个 box、交互题占 2 个；小于 2 Agent 启动退出 `78`，不足并发会让判题排队等待但不会报错或丢任务 |
| `compile-processes` | 64 不动 | `javac` 线程多 |
| `compile-cg-mem-kb` | 512 MB 起 | 实测一个 `Main.java` 编译峰值约 64 MB，大工程更高 |
| Java 的 `isolate-memory-extra-mb` | 256 | 实测空跑的 JVM `cg-mem` 就有 61–66 MB，还要留 metaspace/线程栈 |
| 磁盘 | `/tmp` 与 `/var/lib/isolate` 同盘时留足空间 | 每次评测会复制产物到每个测试点目录 |

多实例（同一台机器跑两个 Agent）时 `box-id-start` 必须分段，例如 A 实例 `1..8`、B 实例 `9..16`（每个实例至少 2 个 box，交互题按并发翻倍）；
重叠会互相抢同一个 box，表现为 `isolate --init` 失败或结果串台。跨机器则无需分段。

`--cg-mem` 是按**单次运行**限制的，不是整机配额：并发 8 且每题 512 MB 时，峰值可能吃掉 4 GB，
要给数据库和系统留出余量。

## 10. 排障

| 现象 | 原因 | 处理 |
| --- | --- | --- |
| 启动即退出，`isolate binary is not executable` | 路径不对，或运行用户没有执行权限（非 setuid 打包时） | 确认 `isolate --version` 可执行；必要时 `sudo usermod -aG isolate <user>` 后重新登录 |
| Agent 启动退出 `78`，日志提示 `box-id-count` 当前值不足 | `ioj.judge.isolate.box-id-count < 2` | 将 `IOJ_ISOLATE_BOX_ID_COUNT` 设为 `>=2`（并发建议 `>=2*concurrency`）后重启；检查节点重新注册 |
| 所有提交都 `SYSTEM_ERROR`，日志有 `isolate --init failed for box N` | `isolate.service` 停了（cgroup 没委派），或 box 被别的用户占用 | `systemctl status isolate.service`；`isolate --cg --box-id=N --cleanup` 后再试 |
| 交互题判 `CHECKER_ERROR` 且日志指向交互器 | 交互器编译失败/未产出 `interactor`、FIFO 打开失败/超时/OOM/非法退出码/输出超限 | 检查交互器源码与 `ioj.judge.interactor.*` 编译/运行配置、`judgeMessage`；确认交互器目录 FIFO 与双 box 清理正常 |
| 交互题结束后残留 box/FIFO/转发线程告警 | 取消/异常路径清理未完成或进程被强杀 | 查看 `isolate --cleanup failed`、`FIFO forwarding thread did not stop` 等日志；用 `--cleanup` 清理残留 box 并重启 Agent |
| `This box belongs to a different user` | 该编号被其他用户（常见是 root 手工测试）创建过 | 换 `box-id-start`，或让原用户执行 `--cleanup` |
| 手工调用报 `Options related to control groups require --cg to be set` | 参数里缺 `--cg` | 后端已默认带 `--cg`，只影响手工调试 |
| `status:XX` | Isolate 自身失败（box 状态异常、cgroup 写入失败） | 看日志里 isolate 的 stderr，清理 box 后重试 |
| `pthread_create failed` / Java 直接 `exitcode:1` | `--processes` 太小 | Java 的 `isolate-processes` 与 `compile-processes` 都用 64 |
| 编译报 `execve(...): No such file or directory` | 命令首词是 `/etc/alternatives` 软链，沙箱没挂载 | 保持 `resolve-executables: true` |
| JVM 报 `Error loading java.security file` | 沙箱默认不挂载 `/etc`，而 Debian 的 `conf/security/java.security` 是指向 `/etc/java-21-openjdk` 的软链 | `extra-dirs` 保留 `/etc/java-21-openjdk`；手工验证时先 `--cleanup` + `--init`，别让上一次的 `--dir` 残留 |
| 程序正常退出但输出为空 / 莫名 WA | `--stdout` 目标文件不存在，isolate 静默丢弃输出 | 复现时先 `: > stdout.txt`；后端已自动建空文件 |
| 写入目录报 `Read-only file system` | `--dir` 没加 `:rw` | 只有 `/box` 需要写；`extra-dirs` 保持只读 |
| 编译超时（`COMPILATION_ERROR: Compile Time Exceeded`） | `compile-time-seconds` / `compile-wall-time-seconds` 太小 | 分别上调 CPU 与墙钟限制 |
| 判题结束后 `/var/lib/isolate` 有残留目录 | 进程被强杀，没执行 `--cleanup` | 确认日志告警；用同一用户 `isolate --cg --box-id=N --cleanup` |
| 提交一直 `PENDING` | 没有在线 Agent（`IOJ_JUDGE_KEY` 未配置/错误）或任务积压 | 查 `GET /api/v1/admin/judge-nodes`、Agent 日志、`GET /api/v1/submissions?status=PENDING` |
| 判题正常但 `memoryUsedKb` 为 `null` | Isolate meta 里没有 `cg-mem` | 确认 `isolate.service` 与 cgroup v2 正常，并手工跑一次看 meta |

### 10.1 通用验证与日志关键字

- 组件状态验证：`isolate --version`；`systemctl is-active isolate.service`；`cat /run/isolate/cgroup`；手工复现见 §7。
- 常见日志关键字：`isolate binary is not executable`、`isolate --init failed for box`、`isolate --cleanup failed`、`Isolate judging failed for submission`、`This box belongs to a different user`、`Error loading java.security file`、`Read-only file system`。
- 每个排障条目处理后，按对应关键字确认日志不再出现，并重新跑一条提交验证 `status`/`timeUsedMs`/`memoryUsedKb`。

排查顺序建议：`isolate --version` → `systemctl is-active isolate.service` → `cat /run/isolate/cgroup`
→ 手工 §7 流程 → 再看后端日志。前两步就能覆盖大部分“装好了但判不了”的情况。

## 11. 安全边界

| 事实 | 含义 |
| --- | --- |
| 与宿主机共享内核 | 沙箱依赖命名空间 + cgroup + seccomp，内核漏洞可以逃逸；公网场景请用独立判题机并保持系统更新 |
| 二进制是 setuid root | 任何本机用户都能建沙箱；不得把判题机当作多租户共享机器 |
| 默认无网络（实测 `Errno 101`） | 用户程序无法外联，也拿不到数据库；除排障外不得加 `--share-net` |
| 沙箱 UID 来自 `/etc/subuid` | 与宿主机用户不同，因此工作目录被放开为 `777`；该目录只放源码/输入/输出 |
| 判题器/交互器是出题者上传的代码 | 同样是不可信代码，因此只在沙箱里编译与运行，独立时限；`answer.txt`/`input.txt` 只出现在判题器或交互器目录，选手目录里没有（见 §6.5、§6.6）；交互题选手 stderr 不进入公开消息 |
| 交互题双 box 隔离 | 选手 box 与交互器 box 独立 UID、cgroup、目录和资源限制；只有交互器目录含 `input.txt`/`answer.txt`/FIFO；选手无法读取测试数据或答案，也无法访问/覆写交互器 |
| 资源限制是逐次的 | `--cg-mem`、`--time`、`--processes` 只约束单次运行，整机容量靠 `concurrency` 控制；`box-id-count >= 2` 且并发场景建议 `>=2*concurrency` |

其它约定：

- Agent **不得用 root 运行**；需要 root 的部分由 setuid 的 `isolate` 自己完成。
- 不得把数据库密码、JWT 密钥、证书放进判题机的工作目录或 `/tmp`。
- 提交的代码只允许在沙箱内编译与执行，宿主机上的 `javac`/`g++` 只作为沙箱内可执行文件存在。
- 上线前用 §7 的失败场景（TLE / MLE / RE / 只读挂载）各跑一遍，确认分类符合预期。
