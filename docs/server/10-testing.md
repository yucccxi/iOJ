# 后端测试

本文说明 iOJ 后端自动化测试的定位、运行方式、目录结构、测试基础设施和编写约定，读者为后端开发与运维人员。测试代码位于 `server-tests/`，使用 Python 3.12+ 与 pytest；完整套件按 Linux（CI 为 Ubuntu 24.04）设计，`e2e` 用例还需要真实 Isolate，安装与沙箱要求见 [Isolate 沙箱运维](06-isolate.md)。

> 返回目录：[后端文档索引](README.md)

## 1. 概览

后端测试是黑盒测试：pytest 进程启动打包后的 `server` 和 `judge-agent` jar，通过 HTTP、MySQL 和真实 Isolate 观察行为，不直接调用 Java 类，也不使用 JUnit、H2 或 mock HTTP。这样可以覆盖跨进程调用、真实 SQL、事务边界、JSON 序列化和沙箱命令等单元测试难以发现的链路。

后端测试已从 Maven 工程迁移到独立的 `server-tests/` Python 工程，不参与 Maven reactor；Maven 只负责构建 jar，`./mvnw test` 不包含后端测试。

| 类别 | 目录 | 启动的进程 | 外部依赖 | 覆盖内容 |
| --- | --- | --- | --- | --- |
| 公开 API | `api/` | server | MySQL | 注册登录、JWT、图形/邮箱验证码、统一题库、题目与测试点、ZIP 测试点批量导入、交互器与类型互斥、提交、管理员、公开用户资料、限额、权限矩阵、OpenAPI |
| 内部判题 | `judge/` | server；e2e 用例另启动 agent | MySQL；e2e 另需 Isolate | WS 握手/任务下发、setup 心跳、逐点进度、内存租约、队列、恢复、Agent 启动自检、真实 Isolate 判题、判题器/交互器、双 box/FIFO/取消清理、逐行 token 比较、AC/WA 消息、并发消息隔离、缓存 |
| 压力 | `stress/` | server；`test_interactor_concurrency.py` 另启动 agent | MySQL；交互题混合并发另需 Isolate | 热点读接口、公开用户资料查询、提交突发、验证码/提交限流并发、ZIP 测试点并发导入、草稿生命周期与计数并发、题目类型/源码互斥并发、交互题与标准题混合并发 |

压力组还包含 4 个位于 `judge/` 的脚本：`judge/test_token_comparison_concurrency.py` 标记 `stress` / `isolate` / `slow`，启动真实 Agent 和 Isolate；`judge/test_task_heartbeat_stress.py` 标记 `judge` / `stress`，只使用假 WS 客户端；`judge/test_claim_concurrency.py` 和 `judge/test_result_delete_race.py` 标记 `judge` / `slow` / `stress`，使用 `stress_server`，只启动 server。`stress/` 目录大多只启动 server；`stress/test_interactor_concurrency.py` 启动真实 Agent 和 Isolate（`stress` / `e2e` / `isolate`），`stress/test_problem_type_concurrency.py` 只启动 server。

设计原则：

- **真实依赖优先**：HTTP、MySQL 和 Isolate 都走真实实现；外部邮件服务由进程内假 SMTP 代替；数据库时间字段参与的过期/冷却逻辑可直接修改数据库时间字段，内存限流（如验证码/提交限流）不能用数据库时间控制。
- **按用例隔离**：每个 server 使用独立数据库和随机端口；测试数据使用唯一后缀；只有断言全量计数的测试才主动清库。
- **e2e 只在必要时使用**：大多数 API 和协议用例不需要 Isolate，只有带 `e2e` / `isolate` 标记的用例启动真实 Agent 和沙箱。
- **失败可诊断**：server/agent 日志、临时配置和 testcase 根目录保留在 `.artifacts/<run-id>/`，排障时先看对应 `server.log` / `agent.log`。

## 2. 目录与职责

```text
server-tests/
├── api/                  # 公开 HTTP API、数据库、OpenAPI、权限矩阵
├── judge/                # WS 协议、Agent、Isolate、缓存、内存租约、进度、恢复、并发
├── stress/               # 提交突发、热点接口、资料查询、限流压力
├── support/              # MySQL/进程/HTTP/SMTP/数据工厂等测试基础设施
├── conftest.py           # 会话级 fixture
├── docker-compose.yml    # 默认 MySQL 8 容器
├── pyproject.toml        # Python 依赖、pytest 配置和标记
└── uv.lock               # 锁定测试依赖
```

| 路径 | 职责 |
| --- | --- |
| `api/` | 通过公开 API 和数据库验证接口契约、权限和状态；不启动 Agent |
| `judge/` | 验证 WS 判题协议、Agent 启动、任务下发/setup 心跳/内存租约/队列、逐点进度、缓存和真实 Isolate 判题 |
| `stress/` | 用线程并发验证热点接口、公开用户资料查询、提交突发和限流；除 `test_interactor_concurrency.py` 启动 Agent/Isolate 外，其余脚本只启动 server |
| `support/` | 启动/停止进程、管理 MySQL、封装 HTTP、构造测试数据、捕获邮件和验证码 |
| `conftest.py` | 建立会话级 MySQL、假 SMTP、`ServerFactory` 和常用 fixture |
| `docker-compose.yml` | 没有外部 MySQL 时启动 MySQL 8 容器 |
| `pyproject.toml` / `uv.lock` | 测试依赖、pytest 标记和超时配置 |

`support/` 的常用模块：

| 模块 | 作用 |
| --- | --- |
| `support/server.py` | 生成 server 临时 YAML，启动/停止 server jar，等待就绪，提供管理员登录和 judge key 创建；`ServerOptions` 还控制测试点上限、ZIP 导入限制、租约和 setup 心跳参数 |
| `support/agent.py` | 生成 agent 临时 YAML，启动/停止 agent jar，等待节点上线；`AgentOptions` 支持 `server_url`（可指向 throttle proxy）、`box_id_start` / `box_id_count` 等覆盖，并默认配置 `checker: {}` / `interactor: {}` 探针 |
| `support/docker_mysql.py` / `support/database.py` | 启动 MySQL 容器或连接外部 MySQL；建库、执行 `schema.sql` / `seed.sql`、查询和清库 |
| `support/http.py` | `ApiClient` / `ApiResponse`，提供 `assert_ok` / `assert_error` 和统一错误描述 |
| `support/jwt.py` | 使用标准库构造与 `JwtTokenProvider` 兼容的 HS256 token（`make_hs256_token`），供 JWT 测试在不启动额外 server 的情况下构造有效、过期和跨密钥 token |
| `support/factories.py` | 唯一后缀、注册登录、题目（`create_problem` 默认传 `problemType: "STANDARD"` 并返回 `DRAFT`、`create_interactive_problem` 创建交互题并配置交互器/测试点、`create_problem_with_case` 建草稿→写测试点→提交审核）、状态操作（`set_problem_status` / `submit_problem` / `admin_set_problem_status`）、测试点、提交、等待判题和管理员操作 |
| `support/interactor.py` | 共享交互器 C++ 源码/场景（`MODE_INTERACTOR` 等）及 `interactive_problem(server, interactor_source, ...)` 工厂辅助 |
| `support/testcase_archive.py` | 构造测试数据 ZIP 包（`build_archive` / `make_testcases_archive`）并封装 `/testcases/archive` 的 `upload_archive` 上传请求 |
| `support/smtp.py` | 进程内 `aiosmtpd` 捕获邮件，支持按收件人等待邮件和读取验证码 |
| `support/captcha.py` / `support/email_flow.py` | 插入已知答案的图形验证码，驱动邮箱验证码和找回密码流程 |
| `support/settings.py` / `support/proc.py` | 路径、环境变量、测试数据库命名、`PROTOCOL_VERSION`、自由端口和带日志的子进程管理 |
| `support/ws.py` | `JudgeWs` 同步 WS 客户端：connect/hello/wait_task/progress/result/ack/release/close、`heartbeat`、`pump`，并自动回应服务端 `ping`；`hello(protocol_version=...)` 可覆盖版本，`hello_ack` 保存注册确认；依赖 `pyproject.toml` 中的 `websockets>=15.0` |
| `support/throttle_proxy.py` | 纯 TCP 限速代理：小于 `chunk_threshold`（默认 4 KiB）的块立即转发，大块按 `bytes_per_second` 延迟，用于慢下载 e2e 同时保持 WS 控制面响应 |

关键脚本：

| 脚本 | 覆盖 |
| --- | --- |
| `api/test_api_flow.py` | 注册登录 → 建题/测试点 → 提交 → `PENDING` 的完整链路 |
| `api/test_auth.py`、`test_jwt.py`、`test_email_verification.py`、`test_password_reset.py` | 认证、令牌、邮箱验证码、找回密码 |
| `api/test_captcha.py` | 图形验证码契约、登录/发码门禁、尝试次数/过期/消费；限流最小间隔拒绝及恢复、跨 purpose 共享、IP 隔离、拒绝请求不落库、关闭限流配置 |
| `api/test_problems.py`、`test_testcases.py`、`test_catalog_external.py`、`test_submissions.py`、`test_user_profile_lookup.py`、`test_admin_*.py`、`test_limits.py`、`test_security_matrix.py`、`test_server_startup.py` | 题目、测试点、题库、提交（含公开详情）、公开用户资料查询、管理员、限额、权限矩阵、启动 |
| `api/test_testcase_archive_upload.py` | ZIP 测试点导入：替换/追加/UTF-8 内容、权限与 HTTP 状态、JSON 接口兼容、ZIP 结构错误、JSON 语法/schema 错误、大小/数量/zip bomb 边界、失败原子性与 staging 清理、multipart 层限额错误信封 |
| `api/test_testcase_default_limits.py` | 真实上传 32 MiB 字段，验证默认单条测试点上限 |
| `api/test_testcase_id_string.py` | 测试点 id 字符串契约：列表/详情/创建/JSON 替换/ZIP 追加与替换返回字符串 id；超过 JS 安全整数 `2^53-1` 的 id 无损查询/追加/删除；非法/溢出的 `testcaseId` 返回 `400` + `1000`，合法但不存在（含负数）返回 `404` + `3004` |
| `api/test_problem_draft_lifecycle.py` | 创建恒为草稿、草稿/待审核/已发布可见性、`mine` 状态筛选、作者状态迁移与权限/校验、`auto-publish` 开/关、管理员任意状态切换与校验、所有写接口仅草稿可操作（题面/删除/测试点/ZIP/判题器，请求体显式传 `problemType`）、非草稿只读接口可用 |
| `api/test_problem_interactor.py` | `problemType` 必填/校验/详情字段、`GET/PUT /problems/{id}/interactor` 权限/大小/清空/DRAFT 锁、checker/interactor 互斥与类型切换 `409 + 1005`、发布/提交审核 `3007`（测试点校验优先）及标准题回归 |
| `api/test_problem_status_submission.py` | 各状态提交权限、0 测试点 `3003`、草稿/待审核提交不计 `submit_count`、发布后提交计入、转回草稿后继续提交不计数 |
| `api/test_submission_rate_limit.py` | 提交最小间隔拒绝及恢复、被拒绝不延长冷却、用户隔离、管理员豁免、校验失败不计数、关闭配置 |
| `api/test_submission_detail_public.py` | `DRAFT` / `PENDING_REVIEW` 等非 `PUBLISHED` 题目的提交详情对匿名/其他用户公开；所有身份的公开详情和列表省略代码/判题字段由 `api/test_submissions.py` 覆盖 |
| `api/test_openapi.py` | `/v3/api-docs` 与 `openapi/ioj-api-v1.json` 对比（含测试点 DTO `id` 与 `testcaseId` 路径参数为 `string` 的 schema 断言、交互器路径/`problemType` 必填/`hasInteractor` 断言），以及静态契约可访问性 |
| `judge/test_internal_protocol.py` | WS hello/task、测试用例下载与 SHA-256、逐点进度、结果/ack、旧 token 1005、release；`PROTOCOL_VERSION` 断言为 8。鉴权失败用例见 `api/test_admin_judge_access.py` |
| `judge/test_interactive_protocol.py` | 协议 v8：bootstrap 无 `checkerEnabled` 且有 `checkerProbeCommands`/`interactorProbeCommands`；标准/交互任务分别携带 `problemType`、`checkerCode`/`interactorCode`；v7 hello 被 `1008` 拒绝 |
| `judge/test_task_heartbeat.py` | 协议级用例：`hello_ack` 心跳间隔、心跳延长 setup 租约、错误 token 拒绝、首个 `case_progress` 后忽略、setup 上限、畸形心跳、跨任务 token、v6 `hello` 被拒绝 |
| `judge/test_task_heartbeat_e2e.py` | 真实 Agent：慢测试用例下载（`throttle_proxy` 限速）和慢编译在首个 `case_progress` 前不被误取消 |
| `judge/test_task_heartbeat_stress.py` | 20 个任务并发发送 setup 心跳，断言无重复下发/错误重排；标记 `judge` / `stress`，假 WS 客户端 |
| `judge/test_agent_bootstrap.py` | 工具链探测、缺少 Isolate 时拒绝启动（假 Isolate） |
| `judge/test_interactor_agent_startup.py` | `box-id-count=1` 退出 `78` 且不注册节点；checker/interactor 探针缺失/失败退出 `78`；移除 `checker.enabled`/`interactor.enabled` 后仍执行（e2e/isolate） |
| `judge/test_claim_concurrency.py` | 20 个并发 WS 连接，确认同一提交不会重复下发、无死锁；标记 `judge` / `slow` / `stress`，由 `stress-tests` 执行 |
| `judge/test_lease_reaper.py`、`test_pending_queue.py`、`test_queue_recovery.py` | 内存租约回收、队列顺序/去重、server 重启后重排所有 JUDGING 并恢复 PENDING |
| `judge/test_progress_polling.py` | progress 公开逐点结果、纯内存过滤、completed 按配置清理（测试 server 为 1 秒保留/100 毫秒清理，生产默认见部署文档）、去重、100 个 id 上限 |
| `judge/test_result_delete_race.py` | 结果上报与删除题目并发不死锁；标记 `judge` / `slow` / `stress`，由 `stress-tests` 执行 |
| `judge/test_problem_stats_result_status.py` | 结果回传时按当前题目状态更新 `accepted_count`：草稿 AC 不计、发布后提交 AC 计入、判题期间转回草稿不计 |
| `judge/test_judge_e2e.py`、`test_testcase_cache.py`、`test_isolate_command.py` | 真实 Isolate：四语言 AC、WA/CE/RE/TLE、实时进度、缓存刷新、命令行限额 |
| `judge/test_public_submission_detail_e2e.py` | 真实 Isolate：编译错误 `compileMessage` 公开；WA 的 `judgeMessage` / `cases[].message` 公开；非 `PUBLISHED`（草稿/待审核）题目判题信息公开 |
| `api/test_admin_judge_access.py` | key 生命周期、WS 握手 401、key 禁用关闭连接、节点注册/离线 |
| `judge/test_output_comparator.py` | 逐行 token 比较；AC/WA message；首个期望 token；所有调用方看到相同消息；多条 AC case 都有 message |
| `judge/test_program_checker.py` | checker 的 AC/WA/PE 消息取 stdout；AC 空输出为 `null`；PE 空输出为 `Presentation Error`；WA 只用 stdout；超长消息截断；编译/超时错误 |
| `judge/test_interactor_verdicts_e2e.py` | 交互题 AC/WA/PE 与消息规则、1024 字符截断、stderr 隔离、WA 优先于选手后续崩溃/TLE、交互器 AC 要求选手正常退出（RE 固定文案）、选手 stderr 泄漏回归、多测试点 fail-fast |
| `judge/test_interactor_errors_e2e.py` | 交互器编译失败无 cases、非法退出码 stderr 诊断（stdout 不用于故障）、崩溃、超时、OOM 均 `CHECKER_ERROR` |
| `judge/test_interactor_failure_modes_e2e.py` | 交互器不开/只开一个/逆序打开 FIFO、不输出超时、选手忽略 stdio、选手无法读取 `input.txt`/`answer.txt`、失败后清理且 Agent 保持健康 |
| `judge/test_interactor_player_limits_e2e.py` | 交互题选手 CE/RE（固定文案且无 stderr 泄漏）/TLE/MLE/OLE、多测试点输入/答案读取、C/PYTHON3/JAVA、实时进度 |
| `judge/test_interactor_output_limits_e2e.py` | 低 `max-output-bytes` 下交互器输出超限 `CHECKER_ERROR`、选手输出超限 `OUTPUT_LIMIT_EXCEEDED` |
| `judge/test_interactor_cancel_e2e.py` | 租约取消（`max-attempts=1` 判 `SYSTEM_ERROR`、无 cases）与 WS 断线期间清理两个 box、后续任务可用 |
| `judge/test_token_comparison_concurrency.py` | 并发提交下 token message 隔离；位于 `judge/`，标记 `stress` / `isolate` / `slow` |
| `stress/test_hot_endpoints.py`、`test_submission_burst.py`、`test_profile_lookup_concurrency.py` | 热点接口并发、提交突发、公开用户资料查询并发 |
| `stress/test_rate_limits.py` | 图形验证码限流并发：同 IP 10 并发仅 1 个成功且数据库仅 1 条记录，不同 IP 10 并发全部成功 |
| `stress/test_submission_rate_limit_stress.py` | 提交限流并发：同用户 50 并发仅 1 个成功且落库为 1，20 个不同用户并发独立成功，管理员 30 并发豁免，输出 p50/p95 |
| `stress/test_public_submission_detail_stress.py` | 60 KB 代码、40 并发 × 5 轮匿名读取提交详情；校验内容、无 5xx，输出 p50/p95 |
| `stress/test_testcase_archive_upload_stress.py` | ZIP 测试点并发压力：并发追加与并行读取、并发数量上限与混合替换/追加/删除、失败上传清理以及上传与删除题目竞争 |
| `stress/test_problem_draft_concurrency.py` | 并发草稿提交不计数、发布后并发提交计数准确、已发布题目并发写入全部 `409 + 3006`、并发状态切换与公开读取无 5xx |
| `stress/test_problem_type_concurrency.py` | 并发类型切换与 checker/interactor 上传保持互斥不变量、清空与类型切换串行化、发布与清空交互器并发永不发布缺交互器的交互题 |
| `stress/test_interactor_concurrency.py` | 有限 box（并发 4、box 8）下交互题与标准题混合并发提交全部 AC、无死锁、box 全部归还、Agent 保持健康；标记 `stress` / `e2e` / `isolate` |

## 3. 前置条件

| 依赖 | 用途 | 要求 |
| --- | --- | --- |
| JDK | 构建并运行 server/agent | JDK 21；仓库自带 `./mvnw` |
| Python / uv | 运行测试 | Python 3.12+；`uv` 会按 `uv.lock` 创建虚拟环境 |
| Docker | 默认启动测试 MySQL | Docker 可用，当前用户能执行 `docker` |
| MySQL | 数据库 | MySQL 8；外部实例需允许测试账号建库、删库和建表 |
| Isolate | `e2e` / `isolate` 用例 | 真实 Isolate，当前验证版本 2.7；交互题 e2e 验证双 box/FIFO，Agent 默认 `box-id-count=2`（至少 2），安装见 [Isolate 沙箱运维](06-isolate.md) |
| 编译工具 | `e2e` 用例 | `g++`（默认 checker/interactor 探针也需要）、`gcc`、`javac` / `java`、`python3` |
| 操作系统 | 完整套件 | Linux；CI 使用 Ubuntu 24.04 |

带 `e2e` / `isolate` 标记的用例在 Isolate 缺失或不可执行时会失败，不会自动跳过。`judge/test_agent_bootstrap.py` 使用假 Isolate 验证启动失败路径，属于 `judge` 用例，不需要真实沙箱。

当前用户没有 Docker 或 Isolate 组权限时，可以在 `server-tests` 目录用 `sg` 执行：

```bash
sg docker -c 'uv run pytest -m "not e2e and not stress"'
sg isolate -c 'uv run pytest -m e2e'
```

## 4. 本地运行

以下命令在**仓库根目录**执行：

```bash
cd server-tests
uv sync --frozen
```

`uv sync --frozen` 成功后会在 `server-tests/.venv` 创建或复用虚拟环境；pytest 通过时输出 `passed`，失败时通常输出断言和请求/响应摘要，启动或超时失败会带对应进程日志尾部。

| 命令 | 用途 |
| --- | --- |
| `uv run pytest` | 执行全部用例，包含 `e2e` 和 `stress`；没有 Isolate 时不要直接运行 |
| `uv run pytest -m 'not e2e and not stress'` | API、内部协议、租约、队列、缓存等，不依赖真实 Isolate |
| `uv run pytest api` | 只跑公开 API |
| `uv run pytest judge -m 'not e2e and not stress'` | 只跑 `judge/` 下不依赖真实 Isolate 的内部协议、setup 心跳、内存租约、队列、恢复、逐点进度和 Agent 启动自检 |
| `uv run pytest -m e2e` | 真实 judge-agent + Isolate 端到端 |
| `uv run pytest -m stress` | 并发与压力测试 |
| `uv run pytest api/test_openapi.py -q` | 只检查 OpenAPI 漂移 |
| `uv run pytest judge/test_judge_e2e.py -q` | 只跑单个脚本 |

`uv run pytest judge -m 'not e2e'` 仍会选中 `judge/` 下带 `stress` 标记的用例（包括需要 Isolate 的 `judge/test_token_comparison_concurrency.py`），无 Isolate 环境请使用 `-m 'not e2e and not stress'`。

pytest 配置在 `pyproject.toml`：默认 `-ra --strict-markers`，每个用例超时 300 秒；未声明的标记会直接报错。

### 4.1 jar、产物与时间

| 变量 | 是否必填 | 默认 | 作用 |
| --- | --- | --- | --- |
| `IOJ_TEST_REBUILD` | 否 | 未设置 | 设为 `1` 时强制重新构建 server/agent jar |
| `IOJ_TEST_SERVER_JAR` | 否 | 自动查找 `server/target/server-*.jar` | 指定 server jar 路径 |
| `IOJ_TEST_AGENT_JAR` | 否 | 自动查找 `judge-agent/target/judge-agent-*.jar` | 指定 agent jar 路径 |
| `IOJ_TEST_ISOLATE_BINARY` | 否 | `/usr/bin/isolate` | 指定 Isolate 可执行文件 |
| `IOJ_TEST_AGENT_PATH` | 否 | `JAVA_HOME/bin` 加系统路径 | 覆盖 Agent 进程的 `PATH`，冒号分隔 |

jar 缺失或设置 `IOJ_TEST_REBUILD=1` 时会执行 `./mvnw -q -Dmaven.test.skip=true package`；修改主代码后也可先手动打包。

- server/agent 的临时配置、日志和 testcase 根目录在 `server-tests/.artifacts/<run-id>/<name>/`；`server.log` / `agent.log` 是排障首选。
- 测试进程使用随机空闲端口；不要假设固定端口，也不要占用开发中的 server 端口。
- server 和 agent 以 `TZ=Asia/Shanghai` 启动；测试侧写入 `DATETIME` 时使用 `support.settings.now_local()`，不要直接使用本机时区的 `datetime.now()`。

### 4.2 MySQL

默认由 pytest 会话 fixture 执行 `docker compose` 启动临时 MySQL 8 容器，测试结束后自动删除。容器使用随机宿主端口，不会与本地 MySQL 冲突。

| 变量 | 是否必填 | 默认 | 说明 |
| --- | --- | --- | --- |
| `IOJ_TEST_DB_HOST` | 否 | 未设置 | 设置后跳过 Docker，连接该主机的外部 MySQL |
| `IOJ_TEST_DB_PORT` | 否 | `3306` | 外部 MySQL 端口 |
| `IOJ_TEST_DB_USER` | 否 | `root` | 外部 MySQL 用户 |
| `IOJ_TEST_DB_PASSWORD` | 否 | `IOJ_TEST_MYSQL_ROOT_PASSWORD` 或 `ioj_test_root` | 外部 MySQL 密码；未显式设置时回退到 `IOJ_TEST_MYSQL_ROOT_PASSWORD` |
| `IOJ_TEST_MYSQL_IMAGE` | 否 | `mysql:8.4.13` | Docker 容器镜像，仅容器模式生效 |
| `IOJ_TEST_MYSQL_ROOT_PASSWORD` | 否 | `ioj_test_root` | 容器 root 密码；外部模式未设置 `IOJ_TEST_DB_PASSWORD` 时也作为外部密码默认值 |

使用外部 MySQL：

```bash
export IOJ_TEST_DB_HOST=127.0.0.1
export IOJ_TEST_DB_PORT=3306
export IOJ_TEST_DB_USER=root
export IOJ_TEST_DB_PASSWORD='<password>'
uv run pytest -m 'not e2e and not stress'
```

测试只会创建和删除以 `ioj_test_` 为前缀的数据库，但测试账号需要建库、删库、建表和 `TRUNCATE` 权限。不要把 `IOJ_TEST_DB_*` 指向生产库或包含手工数据的库。

### 4.3 Isolate 与工具链

- 运行 `e2e` / `isolate` 用例前，按 [Isolate 沙箱运维](06-isolate.md) 安装 Isolate，并确认 `isolate --check-config` 通过。
- 需要固定 Isolate 路径时设置 `IOJ_TEST_ISOLATE_BINARY`（默认值见 §4.1）。
- 交互题 e2e 需要 Agent 至少有 2 个 box（受跟踪默认 `box-id-count=2`）；测试 Agent 夹具默认 `checker: {}`/`interactor: {}` 并使用主服务器下发的两组探针，输出上限/取消/并发用例会通过 `AgentOptions.box_id_start` / `box_id_count` 指定独立 box 区间（如 `301/2`、`401/2`、`501/8`）。
- 测试辅助 `support/agent.py` 在启动测试 Agent 子进程前会把 `PATH` 重写为 `JAVA_HOME/bin`、`/usr/local/bin`、`/usr/bin` 和 `/bin`，避免 uv 创建的 Python 路径进入 Isolate；需要额外目录时用 `IOJ_TEST_AGENT_PATH` 覆盖，格式为冒号分隔的路径列表。沙箱内部 `PATH` 由 `IsolateSandbox` 固定为 `/usr/bin:/bin`。
- Isolate 只挂载允许的宿主目录；`g++`、`gcc`、`python3`、`javac`、`java` 不在上述系统目录时，先修正路径或 `IOJ_TEST_AGENT_PATH`，否则 e2e 会在编译或探测阶段失败。

## 5. 测试基础设施

### 5.1 会话与进程

`conftest.py` 提供会话级 `mysql_server`、`smtp_server`、`server_factory` 和 `run_dir`。`ServerFactory.start(ServerOptions(...))` 为每个 server 分配随机端口、独立数据库和独立日志目录，启动后等待 `GET /api/v1/meta/languages` 返回 200。

`support/server.py` 的 `ServerOptions` 控制测试 server 的关键配置：

| 字段 | 默认 | 作用 |
| --- | --- | --- |
| `name` / `db_name` | 必填 | server 名称和测试数据库名 |
| `captcha` / `email` | `false` | 是否启用图形验证码、邮箱验证码 |
| `openapi` | `false` | 是否启用 `/v3/api-docs` |
| `auto_publish` | `true` | 作者提交草稿审核时是否直接发布为 `PUBLISHED`（`true`）或进入 `PENDING_REVIEW`（`false`）；`POST /problems` 始终创建 `DRAFT`，不受该开关影响 |
| `initial_lease_ms` / `lease_scan_interval_ms` / `progress_lease_extra_ms` | `20000` / `1000` / `10000` | 初始内存租约、租约扫描间隔、进度追加租约 |
| `progress_lease_multiplier` | `2.0` | `case_progress` 的进度租约倍数 |
| `task_heartbeat_interval_ms` / `task_heartbeat_lease_ms` | `5000` / `30000` | setup 心跳间隔与单次续租基准；测试中常降到 100～300 / 1.5～2 秒 |
| `setup_max_ms` | `600000` | setup 总上限；心跳用例中常设为 1.5 秒或 60 秒 |
| `completed_progress_retention_ms` / `progress_cleanup_interval_ms` | `60000` / `10000` | completed progress 保留与清理间隔 |
| `max_attempts` / `node_offline_seconds` | `3` / `90` | 最大下发次数、WS 无消息离线阈值 |
| `max_testcase_bytes` / `max_code_length` / `max_testcases` | 不覆盖 | 测试点字节数、代码长度和测试点数量上限；`limits_server` 会显式收紧 |
| `max_testcase_archive_bytes` / `max_testcase_json_bytes` / `max_testcase_import_concurrency` | 不覆盖 | ZIP 压缩包字节数、`testcases.json` 解压字节数和同时解析的导入请求数上限；为 `None` 时不写入测试配置 |
| `smtp_host` / `smtp_port` | `127.0.0.1` / `None` | 测试中 SMTP 主机与端口；`auth_server` 指向进程内假 SMTP |
| `jwt_expiration` / `jwt_secret` | `7d` / 测试固定密钥 | JWT 过期时间与签名密钥，供 JWT/弱密钥启动测试使用 |
| `extra_yaml` / `extra_env` | `{}` / `{}` | 追加的 Spring YAML 配置与环境变量 |

`ServerFactory.start(..., reuse_database=True)` 可复用已有测试数据库，用于 server 重启恢复用例（如 `judge/test_queue_recovery.py`）。

`support/server.py` 生成的测试 YAML 默认设置 `ioj.submission.rate-limit.enabled=false`，关闭提交限流，避免影响既有普通 API、e2e 和 `stress/test_submission_burst.py`（50 并发提交全部成功）；需要使用限流的场景通过 `ServerOptions.extra_yaml` 覆盖 `ioj.submission.rate-limit`。生产默认开关和间隔以部署文档 §3.1 为准。

`support/server.py` 生成的测试 YAML 默认设置 `ioj.captcha.rate-limit.enabled=false`，关闭图形验证码限流，避免 `auth_server` 等 session 级共享 server 跨测试累积内存限流状态；需要使用图形验证码限流的场景通过 `ServerOptions.extra_yaml` 覆盖 `ioj.captcha.rate-limit`（如 `captcha_limit_server`）。生产默认配置以部署文档 §3.1 为准。

`support/agent.py` 的 `Agent` 启动 `judge-agent` jar，写入 `agent.yaml`（server URL、judge key、node id、并发、WS 连接/重连/ack 超时和 Isolate 路径），然后等待节点出现在 `GET /api/v1/admin/judge-nodes` 中。`AgentOptions` 可以覆盖 `node_id`、并发、Isolate 路径、`box_id_start`、`box_id_count`、缓存目录、`server_url` 和额外 YAML / 环境变量；`server_url` 不传时使用 `server.base_url`，慢下载 e2e 会把它指向 `ThrottleProxy.base_url`。服务器测试 YAML 默认配置 `checker.probe-commands` 与 `interactor.probe-commands` 均为 `["g++ --version"]`。

心跳测试不依赖新的 session fixture；`test_task_heartbeat*.py` 在用例内通过 `server_factory` 创建专用 server，以便单独设置租约、心跳和 setup 上限参数。

### 5.2 数据库隔离

每个 server 使用独立数据库，命名格式为 `ioj_test_<run-id>_<name>`。创建数据库后依次执行 `server/src/main/resources/db/schema.sql` 和 `seed.sql`；测试结束时停止进程并删除数据库。

- 大多数测试使用 `default_server`，它关闭图形/邮箱验证码和提交限流，适合常规 API 流程。
- 测试数据用 `support.factories.unique()` 加唯一后缀，避免不同用例互相干扰。
- 只有断言全量计数、需要从空表开始时才使用 `clean_db`；它会 `TRUNCATE` 所有表并重新执行 `seed.sql`。
- 需要特殊配置时用 `server_factory.start(ServerOptions(...))` 启动独立 server 进程，不要修改全局 fixture 的数据库。
- 需要控制时间：数据库时间字段参与的过期/冷却逻辑（如邮箱验证码冷却、图形验证码 TTL）可直接修改数据库时间字段；图形验证码与提交限流状态在 JVM 内存中基于 `System.nanoTime()`，不能通过修改或清空数据库时间字段重置，限流测试需通过不同 `X-Forwarded-For` 区分 IP、配置较短的 `min-interval-seconds` 或真实等待最小间隔；等待异步状态用 `support.proc.wait_until` 或 `support.factories.wait_submission`。

### 5.3 邮件与验证码

`FakeSmtp` 使用进程内 `aiosmtpd`，监听随机端口，不需要外部邮件服务。`auth_server` 会把 `spring.mail.host` / `port` 指向它；测试可以用 `smtp_server.wait_for_mail(email)` 等邮件，或用 `wait_for_code(email)` 读取 6 位验证码。

邮件相关测试也可以直接查询 `email_verification_codes` 表；`support/email_flow.py` 封装了发送验证码、读取验证码、清理重发冷却和插入已知验证码等常用操作。

图形验证码测试使用 `support/captcha.py` 插入已知答案的挑战（默认 `ABCDE`），避免依赖图片识别；`issue_captcha()` 用于真实签发接口并支持 `headers` 参数（可通过 `X-Forwarded-For` 区分客户端 IP，便于隔离内存限流状态），`insert_captcha()` 用于构造登录、发信等正向路径。清空 `captcha_challenges` 表不会重置内存限流状态。

### 5.4 fixture 速查

| fixture | 作用域 | 说明 |
| --- | --- | --- |
| `run_dir` | session | 本次运行的 `.artifacts/<run-id>/` 目录 |
| `mysql_server` | session | 容器或外部 MySQL |
| `smtp_server` | session | 进程内假 SMTP |
| `server_factory` | session | server 工厂，按需启动独立 server 进程 |
| `default_server` | session | 关闭图形/邮箱验证码和提交限流的通用 server |
| `auth_server` | session | 打开图形/邮箱验证码（图形验证码限流默认关闭）和 OpenAPI，SMTP 指向假服务 |
| `lease_server` | function | 初始租约 2 秒、扫描间隔 250 毫秒、最大 3 次尝试 |
| `progress_server` | session | 5 秒初始租约、200 毫秒扫描、completed 保留 1 秒、清理间隔 100 毫秒 |
| `limits_server` | session | 测试点 64 字节、代码 32 字符、测试点最多 2 个 |
| `review_server` | session | 关闭自动发布，用于审核和可见性 |
| `captcha_limit_server` | session | 图形验证码功能与限流均开启，最小间隔 2 秒，独立数据库（图形验证码限流 API/压力用例） |
| `submission_rate_limit_server` | session | 开启提交限流，最小间隔 2 秒，独立数据库（普通 API 限流用例） |
| `submission_rate_limit_stress_server` | session | 开启提交限流，最小间隔 30 秒，独立数据库（提交限流压力用例） |
| `stress_server` | function | 300 秒初始租约、30 秒扫描，供并发和压力用例使用 |
| `queue_server` / `protocol_server` / `e2e_server` | session | 独立数据库的内部协议、队列和 e2e server |
| `judge_agent` | session | 连接 `e2e_server` 的 agent，节点 `judge-e2e`，并发 2 |
| `admin_token` | function | `default_server` 的管理员 token |
| `client` | function | `default_server` 的 `ApiClient` |
| `db` | function | `default_server` 的数据库连接 |
| `clean_db` | function | 清空所有表并重新导入 `seed.sql` |

`auth_server` 的邮箱验证码配置为：重发间隔 1 秒、每小时最多 3 次、最多 3 次尝试、有效期 10 分钟；图形验证码已启用但限流继承测试 YAML 默认关闭。需要其他配置时在 `ServerOptions.extra_yaml` 中覆盖 `ioj.*`。

`default_server` 关闭验证码和提交限流；测试 YAML 默认关闭提交与图形验证码限流，只影响测试 server。生产默认需要图形验证码，提交与图形验证码限流的开关/间隔以部署文档 §3.1 为准；`auth_server` 会显式打开图形验证码功能，但不会打开图形验证码限流。

## 6. 测试标记

标记在 `pyproject.toml` 中声明，pytest 以 `--strict-markers` 运行：

| 标记 | 含义 | 依赖 |
| --- | --- | --- |
| `api` | 公开 HTTP API、数据库、OpenAPI、权限矩阵 | MySQL |
| `judge` | WS 判题协议、Agent 启动、内存租约、逐点进度、队列 | MySQL；`judge/test_agent_bootstrap.py` 使用假 Isolate；缓存用例 `test_testcase_cache.py` 标记为 `e2e` / `isolate` |
| `e2e` | 真实 judge-agent + 真实 Isolate（部分 e2e 用例只标 `e2e`，如 `test_task_heartbeat_e2e.py`） | MySQL、Isolate、编译工具 |
| `stress` | 并发、吞吐、限流压力 | MySQL |
| `isolate` | 需要可执行的 Isolate | 通常与 `e2e` 同时使用 |
| `slow` | 耗时明显较长 | 不单独增加依赖 |
| `mysql` | 保留标记，当前用例未使用 | MySQL |

`stress` 标记不绑定目录：`judge/test_token_comparison_concurrency.py` 位于 `judge/`，使用 `stress` / `isolate` / `slow`，需要真实 Agent 和 Isolate；`stress/test_interactor_concurrency.py` 位于 `stress/`，使用 `stress` / `e2e` / `isolate`，也需要真实 Agent 和 Isolate；`judge/test_task_heartbeat_stress.py` 位于 `judge/`，使用 `judge` / `stress`，只使用假 WS 客户端；`judge/test_claim_concurrency.py` 和 `judge/test_result_delete_race.py` 使用 `judge` / `slow` / `stress`，使用 `stress_server`，不需要 Isolate。

以下筛选命令在 `server-tests` 目录执行：

```bash
uv run pytest -m 'api or judge'
uv run pytest -m 'not e2e and not stress'
uv run pytest -m 'e2e'
uv run pytest -m 'stress and isolate'
uv run pytest -m stress
```

压力用例的并发数、轮数和断言阈值以脚本顶部常量为准（例如 `stress/test_hot_endpoints.py` 的 `CONCURRENCY` / `ROUNDS`）。失败时先看断言输出和 `.artifacts` 下的日志，不要通过放宽阈值来消除竞态。

## 7. 编写测试

### 7.1 新增用例

1. 按主题选择 `api/`、`judge/` 或 `stress/`；同类场景扩展现有脚本，不相关的场景单独建脚本。
2. 给用例加至少一个类别标记（`api` / `judge` / `stress`）。依赖真实 Isolate 时加 `isolate`；属于 e2e 流程的再加 `e2e`；压力用例可只标 `stress` + `isolate`（如 `test_token_comparison_concurrency.py`）。
3. 优先复用 `support/factories.py` 的注册、建题、提交和等待函数；需要底层控制时再用 `ApiClient` 或 `Database`。
4. 测试数据加唯一后缀；不要假设执行顺序、固定 id 或其他用例留下的数据。
5. 先跑单个文件，再跑所属类别，最后跑 `uv run pytest -m 'not e2e and not stress'`。
6. 接口、字段、错误码或状态机有变化时，同步更新 `docs/api/` 对应文档；数据模型变化时同步更新 `docs/server/02-database.md`。

### 7.2 断言与等待

- 以统一响应里的 `code` 判断业务成功或失败：`assert_ok()` 同时检查 HTTP 200 和 `code == 0`；`assert_error(code, status=...)` 同时检查错误码和可选的 HTTP 状态。
- 不要只断言 HTTP 200；失败响应的 `message`、`data` 为 `null` 的情况以及空集合语义按 [API 通用约定](../api/README.md) 检查。
- 等待异步状态用 `wait_submission`、`wait_until` 或 `wait_node_online`，不要写固定 `sleep`；需要模拟过期时直接改数据库时间。
- 断言日志或错误信息时只匹配稳定关键字，不要依赖完整堆栈、时间戳或随机 id。
- 测试数据尽量通过 API 创建；直接写数据库只用于构造边界条件、控制时间或验证落库结果。

### 7.3 OpenAPI

接口或 DTO 变化后，先在仓库根目录重新生成契约：

```bash
./mvnw -Popenapi -pl server -am package
```

该命令会覆盖 `openapi/ioj-api-v1.json`，生成过程不需要 MySQL。确认 `git diff openapi/ioj-api-v1.json` 符合预期后，在 `server-tests` 下运行：

```bash
uv run pytest api/test_openapi.py -q
```

测试会启动启用 OpenAPI 的 server，比较 `/v3/api-docs` 与仓库文件，不一致时输出 DeepDiff。生成和测试都通过后，在同一次修改中更新 `docs/api/` 对应接口文档；不要通过放宽测试或删除断言来绕过。`openapi/ioj-api-v1.json` 已包含 `GET /api/v1/submissions/progress`；内部 HTTP/WS 接口由 `paths-to-exclude: /internal/**` 排除，不应出现在契约中。

### 7.4 数据库脚本

测试每次建库都会执行 `schema.sql` 和 `seed.sql`，所以表结构、索引、种子数据改动后，在 `server-tests` 目录至少运行：

```bash
uv run pytest -m 'not e2e and not stress'
```

这会真实执行所有 mapper SQL 和建表脚本。`schema.sql` 以 MySQL 8 为目标版本，不是幂等脚本；测试通过独立数据库避免重复执行。

## 8. CI 与部署门禁

`.github/workflows/backend-tests.yml` 在以下场景运行：

- PR 修改 `server/**`、`judge-protocol/**`、`judge-core/**`、`judge-agent/**`、`server-tests/**`、`openapi/**`、根 POM、`mvnw` / `mvnw.cmd`、`.mvn/**` 或工作流自身；
- 手动 `workflow_dispatch`；
- 被 `deploy-server.yml` 通过 `workflow_call` 调用。

| job | 内容 |
| --- | --- |
| `build` | `./mvnw -B -Dmaven.test.skip=true package`，上传 server/agent jar |
| `api` | 下载 jar，执行 `uv run pytest -m 'not e2e and not stress'` |
| `e2e` | 下载 jar，执行 `uv run pytest -m e2e` |
| `stress` | 下载 jar，执行 `uv run pytest -m stress` |

三个测试 job 都运行在 `ubuntu-24.04`，使用 Temurin JDK 21、uv、Docker 和仓库内的 `install-isolate` action；测试前执行 `uv sync --frozen`，并用 `sg isolate -c` 运行 pytest、以 `--junitxml=reports/<job>.xml` 输出报告。三个 job 都会执行 `install-isolate`，其中 `api` job 不需要真实 Isolate，`e2e` job 需要；`stress` job 中 `judge/test_token_comparison_concurrency.py`（`stress`/`isolate`）与 `stress/test_interactor_concurrency.py`（`stress`/`e2e`/`isolate`）启动真实 Agent/Isolate，其余 stress 用例不需要真实 Isolate。`api`、`e2e`、`stress` 在 `build` 之后并行执行；测试报告写入 `server-tests/reports/`，日志目录 `.artifacts/` 和报告会以 `if: always()` 上传为 artifact。

`deploy-server.yml` 和 `deploy-judge.yml` 都在 `main` 分支相关路径变化或手动触发时运行，先通过 `workflow_call` 调用 `backend-tests.yml`；`deploy` job 使用 `needs: test`，只有 `api`、`e2e`、`stress` 全部通过才会在部署机构建并部署（server 或 judge-agent）；工作流会跳过落后于最新 main 的 commit，健康检查失败且存在 `.bak` 时恢复上一版 jar。PR 和手动运行 `backend-tests.yml` 只跑测试，不部署。部署步骤和 Secrets 见 [部署与运维 §9.1](04-deployment.md#91-ci-部署)。

> `stress/test_rate_limits.py` 是验证码签发限流的并发回归：同 IP 10 个并发请求在最小间隔 2 秒下严格仅 1 个成功，其余返回 `429` + `1006`，数据库该 IP 仅 1 条记录；不同 IP 10 个并发请求全部成功。限流由 `CaptchaRateLimiter` 基于 `IntervalRateLimiter` 的进程内 `ConcurrentHashMap.compute` 单 key 原子检查保证，状态保存在主服务器 JVM 内存中，重启清零；不再使用 `StripedLock` 或数据库计数查询。不要通过放宽间隔/断言或移除 CI 用例来绕过失败。

## 9. 排障

以下命令除非特别说明，均在 `server-tests` 目录执行；需要修改 jar 或仓库文件时回到仓库根目录。以下验证命令块均假设当前已在 `server-tests` 目录。

### 9.1 现象：Docker 不可用或 MySQL 容器启动失败

**可能原因**

- 当前用户不在 `docker` 组，或 Docker daemon 未启动；
- Docker 端口被占用，或镜像拉取失败；
- 外部 MySQL 地址、账号或权限不正确。

**处理**

1. 确认 Docker 可用：`docker info --format '{{.ServerVersion}}'`。
2. 用户刚加入 `docker` 组时重新登录，或在当前 shell 用 `sg docker -c 'uv run pytest -m "not e2e and not stress"'`。
3. 仍不可用时改用外部 MySQL：设置 `IOJ_TEST_DB_HOST`、`IOJ_TEST_DB_PORT`、`IOJ_TEST_DB_USER`、`IOJ_TEST_DB_PASSWORD`。
4. 容器模式失败时查看 `docker compose` 日志；测试会自动选择空闲端口，通常不需要手动改端口。

**验证**

```bash
uv run pytest api/test_api_flow.py -q
```

### 9.2 现象：e2e 报 Isolate 权限错误或启动失败

**可能原因**

- 当前用户不在 `isolate` 组，`/usr/bin/isolate` 不可执行；
- `isolate.service` 未启动或 cgroup 委派失败；
- Agent 找不到 Isolate，或编译工具不在 Isolate 可见的路径中。

**处理**

1. 按 [Isolate 沙箱运维](06-isolate.md) 安装并检查 `isolate --check-config`。
2. 执行 `sudo usermod -aG isolate "$(id -un)"`，重新登录；当前 shell 用 `sg isolate -c 'uv run pytest -m e2e'`。
3. 确认 `systemctl is-active isolate.service` 为 `active`。
4. 需要非默认路径时设置 `IOJ_TEST_ISOLATE_BINARY`；工具链不在系统目录时设置 `IOJ_TEST_AGENT_PATH`。

**验证**

```bash
sg isolate -c 'isolate --check-config'
sg isolate -c 'uv run pytest -m e2e'
```

### 9.3 现象：server 或 agent 启动超时

**可能原因**

- jar 不存在或过期，自动构建失败；
- JDK 版本不对，或 `JAVA_HOME` 指向了错误的 Java；
- 数据库连接失败，或临时配置中的端口被占用；
- Agent 的工具链探测失败，以退出码 `78` 拒绝启动。

**处理**

1. 在仓库根目录手动构建：`./mvnw -B -Dmaven.test.skip=true package`。
2. 修改主代码后用 `IOJ_TEST_REBUILD=1` 强制重建；需要固定 jar 时设置 `IOJ_TEST_SERVER_JAR` / `IOJ_TEST_AGENT_JAR`。
3. 查看 `server-tests/.artifacts/<run-id>/<name>/server.log` 或 `agent.log` 的尾部。
4. Agent 启动失败时检查 `g++`、`gcc`、`javac`、`java`、`python3` 是否可用，以及 Isolate 路径是否正确。

**验证**

```bash
IOJ_TEST_REBUILD=1 uv run pytest api/test_api_flow.py -q
```

### 9.4 现象：OpenAPI 测试报告 drift

**可能原因**

Controller、DTO、校验注解或安全配置变化后，没有同步 `openapi/ioj-api-v1.json`。

**处理**

1. 按 §7.3 在仓库根目录重新生成 `openapi/ioj-api-v1.json`。
2. 在 `server-tests` 下运行 `uv run pytest api/test_openapi.py -q`，阅读剩余 DeepDiff。
3. 同一次修改中更新 `docs/api/` 对应接口文档。
4. 不要删除断言或放宽比较范围来消除 drift。

**验证**

```bash
uv run pytest api/test_openapi.py -q
```

## 10. 维护约定

- 测试目录、依赖、fixture、标记、环境变量或 CI 测试流程变化时，同步更新本文档。
- 修改 `ProtocolVersion.CURRENT` 或 WS 消息类型时，同步更新 `server-tests/support/settings.py` 的 `PROTOCOL_VERSION`、`judge/test_internal_protocol.py` 的版本断言、`judge/test_interactive_protocol.py` 的 v8 协议/旧版本拒绝断言、`docs/api/judge/`、`docs/server/11-interactive.md` 和部署升级说明。
- 修改 `pyproject.toml` 依赖后在 `server-tests` 目录运行 `uv lock` 并提交 `uv.lock`；CI 使用 `uv sync --frozen`，锁文件不一致会失败。
- 测试专用环境变量以本文档为准；部署和运行时环境变量见 [部署与运维](04-deployment.md)，不要在两处重复维护默认值。
- `schema.sql` / `seed.sql` 变化时，除了更新 [数据库设计](02-database.md)，还要跑一遍 API/judge 用例，因为测试会在真实 MySQL 8 上执行它们。
- 接口或 DTO 变化时，按 §7.3 重新生成 `openapi/ioj-api-v1.json` 并同步更新 `docs/api/`。
- 新增文档或调整本文档标题后，更新 [后端文档索引](README.md) 和 [文档总索引](../README.md) 中的链接。

## 相关文档

- [开发指南](05-development.md)
- [判题设计](03-judge.md)
- [Isolate 沙箱运维](06-isolate.md)
- [部署与运维](04-deployment.md)
- [数据库设计](02-database.md)
- [后端文档索引](README.md)
