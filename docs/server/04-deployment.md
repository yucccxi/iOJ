# 部署与运维

本文说明 iOJ 主服务器与判题机的环境要求、数据库初始化、环境变量、systemd/Nginx、备份恢复、升级回滚和上线检查，读者为部署与运维人员。操作前需已具备 JDK 21、MySQL 8、目标 Linux 主机及 SSH/systemd 权限；判题机的 Isolate 细节见 [Isolate 沙箱运维](06-isolate.md)，Agent 细节见 [判题 Agent 部署与运维](07-judge-agent.md)。

> 返回目录：[后端文档索引](README.md)

## 1. 环境要求

| 组件 | 版本 | 说明 |
| --- | --- | --- |
| JDK | 21 | 主服务器和 Agent 都运行 Java 21 |
| MySQL | 8.0+ | 主服务器使用；必须支持 `FOR UPDATE`、`utf8mb4` |
| Maven | 3.9+（或用仓库自带 `./mvnw`） | 构建 |
| 判题工具链 | `g++`（C++17）、`gcc`（C11）、`python3` | **仅判题机**按需要的语言安装；默认 checker/interactor 探针均执行 `g++ --version`，因此默认还需要 `g++`（除非调整探针配置） |
| 判题沙箱 | Isolate | **仅判题机，必需**：`isolate.service` 运行中，Agent 用户可执行 `/usr/bin/isolate`；Agent 没有无沙箱回退；`box-id-count` 默认 `2`、必须 `>= 2`（不足启动退出 `78`） |
| 主服务器磁盘 | 持久化磁盘 | testcase 文件仓库默认 `./data/testcases`；ZIP 上传临时文件（默认单次最多 1 GiB）、staging 和替换期间旧 bundle 共存需要额外磁盘；生产建议使用独立分区/磁盘并纳入备份 |
| 系统 | Linux | 主服务器可用 Linux；判题机依赖 cgroup v2、`/bin/bash` |

```bash
# Debian/Ubuntu 判题机依赖
sudo apt install -y openjdk-21-jdk g++ gcc python3 isolate
sudo systemctl enable --now isolate.service
sudo usermod -aG isolate "$USER"     # 官方包是 setuid，非必需；收紧权限时使用，改后需重新登录
isolate --check-config
```

> 如果发行版仓库没有 `isolate` 包，按 [Isolate 沙箱运维](06-isolate.md) 添加官方仓库或从源码安装。

> Isolate 是判题 Agent 的必需依赖。Agent 只提供 Isolate 执行引擎，没有本机进程或无沙箱回退；`isolate` 不可执行时，Agent 会在启动自检或判题阶段失败。

## 2. 初始化数据库

以下命令在**仓库根目录**执行；数据库密码用强随机值替换 `<db-password>`：

```bash
mysql -uroot -p <<'SQL'
CREATE DATABASE ioj DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE USER 'ioj'@'localhost' IDENTIFIED BY '<db-password>';
GRANT ALL PRIVILEGES ON ioj.* TO 'ioj'@'localhost';
FLUSH PRIVILEGES;
SQL

mysql -uioj -p ioj < server/src/main/resources/db/schema.sql
mysql -uioj -p ioj < server/src/main/resources/db/seed.sql   # admin / admin123456，登录后立刻改密码
```

> `seed.sql` 可重复执行（内部使用 `INSERT IGNORE`）；`schema.sql` 重复执行会报表已存在。
>
> **破坏性操作**：需要清空重来时执行 `DROP DATABASE ioj;` 再 `CREATE DATABASE ioj DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;`，然后重新执行两个脚本。该操作会删除整个 `ioj` 库的用户、题目、提交记录和判题 key；不会删除 `${IOJ_TESTCASE_ROOT}` 下的 testcase 文件，需要清理时必须另行备份并删除。
>
> testcase 内容存放在 `${IOJ_TESTCASE_ROOT}` 下的文件仓库，不写入 MySQL；备份和容量规划必须把该目录计算在内。

## 3. 配置项

以下默认值来自版本控制中已跟踪的 `server/src/main/resources/application.yaml` 和 `judge-agent/src/main/resources/application.yaml`。未纳入版本控制的本地配置或 profile 不作为文档依据，也不能据其默认值判断生产行为。生产环境必须用环境变量覆盖数据库、JWT、SMTP 和判题 key。

### 3.1 主服务器环境变量

主服务器的判题配置分为 `ioj.judge.dispatch.*`、`ioj.judge.ws.*`、`ioj.judge.languages.*`、`ioj.judge.checker.probe-commands` 和 `ioj.judge.interactor.probe-commands`。主服务器没有引擎、沙箱、编译超时或 checker/interactor 运行限制配置；checker 与 interactor 均无 `enabled` 开关，两组探针默认均为 `["g++ --version"]`，作为 YAML/Spring 配置键配置（不是 `IOJ_JUDGE_CHECKER_ENABLED` 之类的环境变量占位符）。

| 环境变量 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `IOJ_DB_HOST` / `IOJ_DB_PORT` / `IOJ_DB_NAME` | string / integer / string | 否 | `127.0.0.1` / `3306` / `ioj` | 数据库地址 |
| `IOJ_DB_USER` / `IOJ_DB_PASSWORD` | string | 是 | `ioj` / `ioj` | 数据库账号密码，**必须覆盖** |
| `IOJ_JWT_SECRET` | string | 是 | 开发用弱密钥 | 令牌签名密钥，至少 32 字节，**必须覆盖**；过短会导致启动失败 |
| `IOJ_OPENAPI_ENABLED` | boolean | 否 | `false` | 是否启用 Springdoc 的 `/v3/api-docs` 端点；生产保持关闭，调试或生成前端类型时临时开启 |
| `IOJ_CORS_ORIGINS` | string | 否 | `http://localhost:5173` | 允许的前端来源，多个用逗号分隔 |
| `IOJ_PROBLEM_AUTO_PUBLISH` | boolean | 否 | `true` | 作者通过 `PATCH /api/v1/problems/{id}/status` 提交草稿审核时是否直接变为 `PUBLISHED`（`true`）或进入 `PENDING_REVIEW` 等待管理员审核（`false`）；对所有作者（含管理员）统一生效；`POST /api/v1/problems` 始终创建 `DRAFT`，不受此开关影响；对外开放注册时建议设为 `false` |
| `IOJ_PROBLEM_MAX_TESTCASES` | integer | 否 | `100` | 单题测试点数量上限 |
| `IOJ_PROBLEM_MAX_TESTCASE_BYTES` | integer | 否 | `33554432` | 单条测试点 `input`/`output` 各自的 UTF-8 字节上限（默认 32 MiB） |
| `IOJ_PROBLEM_MAX_TESTCASE_ARCHIVE_BYTES` | integer | 否 | `1073741824` | 上传测试数据 ZIP 压缩包（multipart `file` 部分）的实际字节上限（默认 1 GiB） |
| `IOJ_PROBLEM_MAX_TESTCASE_JSON_BYTES` | integer | 否 | `1073741824` | ZIP 内 `testcases.json` 解压后的实际字节上限（默认 1 GiB） |
| `IOJ_PROBLEM_MAX_TESTCASE_IMPORT_CONCURRENCY` | integer | 否 | `2` | 同时解析的 ZIP 测试数据导入请求数上限；小于 1 时按 1 处理；在主服务器内存中生效 |
| `IOJ_TESTCASE_ROOT` | string | 否 | `./data/testcases` | testcase 文件仓库根目录；生产必须指向持久化磁盘，建议使用绝对路径 |
| `IOJ_SUBMISSION_MAX_CODE_LENGTH` | integer | 否 | `65536` | 单次提交代码字符数上限 |
| `IOJ_SUBMISSION_RATE_LIMIT_ENABLED` | boolean | 否 | `true` | 是否启用提交接口用户级最小间隔限流；`false` 时所有用户直接放行且不写内存状态 |
| `IOJ_SUBMISSION_RATE_LIMIT_MIN_INTERVAL_SECONDS` | integer | 否 | `5` | 同一普通用户两次提交的最小间隔（秒）；`<= 0` 关闭间隔检查；管理员豁免 |
| `IOJ_JUDGE_INITIAL_LEASE_MS` | integer | 否 | `20000` | task 下发后的初始内存租约 |
| `IOJ_JUDGE_PROGRESS_LEASE_MULTIPLIER` | number | 否 | `2` | 每个测试点完成后乘以有效时限的租约倍数 |
| `IOJ_JUDGE_PROGRESS_LEASE_EXTRA_MS` | integer | 否 | `10000` | 每个测试点完成后追加的租约毫秒数 |
| `IOJ_JUDGE_TASK_HEARTBEAT_INTERVAL_MS` | integer | 否 | `5000` | setup 阶段任务心跳间隔；通过 `hello_ack.taskHeartbeatIntervalMs` 下发；`0` 时 Agent 不启动任务心跳 |
| `IOJ_JUDGE_TASK_HEARTBEAT_LEASE_MS` | integer | 否 | `30000` | 每次 setup 心跳续租的基准；实际为 `max(配置值, 3 × interval)`（`interval > 0` 时） |
| `IOJ_JUDGE_SETUP_MAX_MS` | integer | 否 | `600000` | 从任务注册到首个 `case_progress` 的 setup 总上限；实际 setup deadline 为注册时刻 + `max(initialLeaseMs, setupMaxMs)` |
| `IOJ_JUDGE_LEASE_SCAN_INTERVAL_MS` | integer | 否 | `1000` | 内存过期租约扫描间隔 |
| `IOJ_JUDGE_DISPATCH_INTERVAL_MS` | integer | 否 | `1000` | dispatcher 兜底 tick 间隔 |
| `IOJ_JUDGE_RECONCILE_INTERVAL_MS` | integer | 否 | `30000` | PENDING 队列对账间隔 |
| `IOJ_JUDGE_COMPLETED_PROGRESS_RETENTION_MS` | integer | 否 | `60000` | completed progress 在内存中的保留时间 |
| `IOJ_JUDGE_PROGRESS_CLEANUP_INTERVAL_MS` | integer | 否 | `10000` | completed progress 清理间隔 |
| `IOJ_JUDGE_MAX_ATTEMPTS` | integer | 否 | `3` | 任务最多被下发次数；达到后判 `SYSTEM_ERROR` |
| `IOJ_JUDGE_NODE_OFFLINE_SECONDS` | integer | 否 | `90` | 超过该秒数没有任何入站 WS 消息则视为离线 |
| `IOJ_JUDGE_RECOVERY_BATCH_SIZE` | integer | 否 | `500` | 启动恢复和对账扫描的批大小 |
| `IOJ_JUDGE_WS_PING_INTERVAL_MS` | integer | 否 | `15000` | 服务端连接层 ping 间隔 |
| `IOJ_JUDGE_WS_MAX_MESSAGE_BYTES` | integer | 否 | `1048576` | 单条入站 WS 消息上限 |
| `IOJ_JUDGE_WS_SEND_BUFFER_BYTES` | integer | 否 | `4194304` | 出站 WS 缓冲区上限 |
| `IOJ_JUDGE_WS_SEND_TIME_LIMIT_MS` | integer | 否 | `10000` | 单次出站发送的最长阻塞时间 |
| `IOJ_JUDGE_WS_HELLO_TIMEOUT_MS` | integer | 否 | `5000` | 连接建立后等待 `hello` 的时间 |
| `IOJ_MAIL_HOST` / `IOJ_MAIL_PORT` | string / integer | 启用邮箱验证时是 | `smtp.localhost.invalid` / `25` | SMTP 服务器；默认值来自受跟踪配置，生产环境必须覆盖 |
| `IOJ_MAIL_USERNAME` / `IOJ_MAIL_PASSWORD` | string | 视 SMTP 服务而定 | 空 | SMTP 认证信息 |
| `IOJ_MAIL_SMTP_AUTH` / `IOJ_MAIL_SSL` / `IOJ_MAIL_STARTTLS` | boolean | 否 | `false` / `false` / `false` | 加密与认证开关：465 用 SSL，587 用 STARTTLS |
| `IOJ_MAIL_FROM` | string | 启用邮箱验证时是 | `no-reply@localhost` | 发件人地址；必须与 SMTP 服务允许的身份匹配 |
| `IOJ_EMAIL_CODE_ENABLED` | boolean | 否 | `true` | 注册是否必须邮箱验证；`false` 时发码/找回密码接口返回 `1000`，注册不再校验验证码，找回密码不可用 |
| `IOJ_EMAIL_CODE_TTL_MINUTES` | integer | 否 | `10` | 验证码有效期（分钟） |
| `IOJ_EMAIL_CODE_RESEND_INTERVAL_SECONDS` | integer | 否 | `60` | 同一邮箱的重发冷却（秒） |
| `IOJ_EMAIL_CODE_MAX_PER_HOUR` | integer | 否 | `5` | 同一邮箱每小时最多发码次数 |
| `IOJ_EMAIL_CODE_MAX_ATTEMPTS` | integer | 否 | `5` | 单个验证码允许输错的次数；达到上限立即作废 |
| `IOJ_EMAIL_CODE_SUBJECT` / `IOJ_EMAIL_CODE_SUBJECT_RESET` | string | 否 | `iOJ 邮箱验证码` / `iOJ 找回密码验证码` | 注册与找回密码邮件的主题 |
| `IOJ_CAPTCHA_ENABLED` | boolean | 否 | `true` | 是否启用图形验证码；关闭后登录/发码不再要求验证码，签发接口返回 `1000` |
| `IOJ_CAPTCHA_TTL_SECONDS` | integer | 否 | `120` | 图形验证码有效期 |
| `IOJ_CAPTCHA_MAX_ATTEMPTS` | integer | 否 | `3` | 单张图形验证码最大输错次数 |
| `IOJ_CAPTCHA_CODE_LENGTH` | integer | 否 | `5` | 图片字符数 |
| `IOJ_CAPTCHA_RATE_LIMIT_ENABLED` | boolean | 否 | `true` | 是否启用图形验证码申请 per-IP 最小间隔限流；`false` 时直接放行且不写内存状态 |
| `IOJ_CAPTCHA_RATE_LIMIT_MIN_INTERVAL_SECONDS` | integer | 否 | `2` | 同一 IP 两次成功签发图形验证码的最小间隔（秒）；`<= 0` 关闭间隔检查；`LOGIN` / `EMAIL_SENDING` 共用；共享 NAT 可调大或关闭 |
| `IOJ_CAPTCHA_CLEANUP_RETENTION_HOURS` | integer | 否 | `24` | 过期图形验证码保留时间 |

> 图形验证码功能关闭（`IOJ_CAPTCHA_ENABLED=false`）时，签发接口优先返回 `400` / `1000`，不触碰限流器。

`ioj.datasource-check.enabled` 是 YAML 键（默认 `true`），不是环境变量；启动自检失败会打印实际生效的 URL/用户名并终止启动。

> setup 心跳参数在 `register`/`heartbeat` 时计算，启动时没有配置校验或 warn。`setup-max-ms` 低于初始租约时不会调低初始租约，实际 cap 取两者较大值；`task-heartbeat-lease-ms` 低于 `3 × interval` 时按后者放大。心跳只改内存，不写数据库，不需要 schema 迁移。

`ioj.judge.dispatch.startup-recovery-enabled` 是 Spring 配置键（默认 `true`），`application.yaml` 未提供对应的环境变量占位符；无数据库、仅生成文档或仅提供元数据的进程可设为 `false`（`-Popenapi` 构建已自动设置），生产环境保持默认。

`ioj.submission.rate-limit.cleanup-interval-ms` 是 Spring 配置键（默认 `600000` ms），控制提交限流过期内存条目的清理间隔；`application.yaml` 未提供对应的环境变量占位符，可通过启动参数覆盖。清理只遍历内存、不访问数据库。

`ioj.captcha.rate-limit.cleanup-interval-ms` 是 Spring 配置键（默认 `600000` ms），控制图形验证码限流过期内存条目的清理间隔；`application.yaml` 未提供对应的环境变量占位符，可通过启动参数覆盖。清理只遍历内存、不访问数据库。

测试数据 ZIP 导入相关配置说明：

- `server/src/main/resources/application.yaml` 设置 Spring multipart 键 `spring.servlet.multipart.max-file-size: 1GB`、`max-request-size: 1100MB`、`file-size-threshold: 0`。这些是 YAML 键，不是 `IOJ_*` 环境变量；上传文件会落到 Servlet 容器临时目录而不是常驻堆内存。
- 应用层按 `IOJ_PROBLEM_MAX_TESTCASE_ARCHIVE_BYTES`（默认 1 GiB）精确检查 ZIP 文件部分；如果调大该值超过 1 GiB，必须同时覆盖 Spring multipart 上限（通过 Spring 配置/启动参数或对应环境变量），否则请求会在进入业务校验前被拦截。
- 应用层超限、缺少 `file` 部分或 multipart 解析异常会转换为统一信封 `400` + `1000`（Spring multipart 超限的提示为“上传文件大小超过限制”）；Nginx 先超限时返回没有统一信封的 `413`。
- 默认 32 MiB 字段上限与 `IOJ_PROBLEM_MAX_TESTCASE_IMPORT_CONCURRENCY` 共同影响 JVM 堆峰值：每个并发解析的单个字符串字段可能占用最多约 `max-testcase-bytes` 的瞬时内存；生产需按实际配置评估 `-Xmx`，必要时降低导入并发。
- 上传临时文件和 staging 的磁盘要求见 §7。

`ioj.judge.languages` 不是单个环境变量，而是在 `server/src/main/resources/application.yaml` 中按语言配置的命令快照；修改后重启 server。Agent 只在进程启动时拉取一次 `/config`：命令快照变化会随下一次 WS `task.languageConfig` 生效，语言集合变化必须逐台重启 Agent。

### 3.2 判题 Agent 环境变量

| 环境变量 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `IOJ_JUDGE_SERVER_URL` | string | 是 | `http://127.0.0.1:8080` | 主服务器 HTTP(S) 地址；Agent 自动推导 `ws://` / `wss://` 并连接 `/internal/judge/ws` |
| `IOJ_JUDGE_KEY` | string | 是 | 空 | 管理员创建的 judge key；明文只保存到权限受控的本地环境文件 |
| `IOJ_JUDGE_NODE_ID` | string | 否 | `judge-1` | Agent 实例唯一 id，一台 Agent 一个 |
| `IOJ_JUDGE_CONCURRENCY` | integer | 否 | `1` | 单 Agent 并发评测数 |
| `IOJ_JUDGE_WS_CONNECT_TIMEOUT_SECONDS` | integer | 否 | `10` | WS 连接超时 |
| `IOJ_JUDGE_WS_RECONNECT_MIN_MS` | integer | 否 | `1000` | WS 重连最小退避 |
| `IOJ_JUDGE_WS_RECONNECT_MAX_MS` | integer | 否 | `30000` | WS 重连最大退避 |
| `IOJ_JUDGE_RESULT_ACK_TIMEOUT_SECONDS` | integer | 否 | `10` | 等待 `task_result_ack` 的超时 |
| `IOJ_JUDGE_REQUEST_TIMEOUT_SECONDS` | integer | 否 | `30` | HTTP config/testcase 请求超时 |
| `IOJ_JUDGE_CONFIG_FETCH_RETRIES` / `IOJ_JUDGE_CONFIG_FETCH_RETRY_DELAY_MS` | integer | 否 | `5` / `2000` | 启动配置拉取重试次数与间隔 |
| `IOJ_JUDGE_PROBE_TIMEOUT_MS` | integer | 否 | `5000` | 单条工具链探测超时 |
| `IOJ_JUDGE_AGENT_VERSION` | string | 否 | `0.0.1` | Agent 上报的版本号 |
| `IOJ_TESTCASE_CACHE_ENABLED` | boolean | 否 | `true` | 是否启用测试数据缓存；关闭后每个 testcase 都直接下载 |
| `IOJ_TESTCASE_CACHE_DIR` | string | 否 | `./cache/testcases` | 缓存根目录，测试用例保存为 `{problemId}/{testcaseId}.zip`；相对路径按 Agent 工作目录解析，生产建议指向持久化磁盘 |
| `IOJ_TESTCASE_CACHE_MAX_BYTES` | integer | 否 | `2147483648` | 缓存 ZIP 总量上限（2 GiB）；`0` 或负数表示不限制；当前题目的 ZIP 不会被本次淘汰删除 |
| `IOJ_ISOLATE_BINARY` | string | 否 | `/usr/bin/isolate` | Isolate 可执行文件路径 |
| `IOJ_ISOLATE_BOX_ID_START` / `IOJ_ISOLATE_BOX_ID_COUNT` | integer | 否 | `1` / `2` | Agent 本机 box 编号区间；`count` 必须 `>= 2`（不足启动退出 `78`），普通题占 1 个、交互题每测试点原子占 2 个；并发部署建议 `>= 2 * concurrency`。旧的 `IOJ_JUDGE_CHECKER_ENABLED`/`ioj.judge.checker.enabled`/`interactor.enabled` 已移除，旧配置不再生效 |

Agent 的语言列表和语言命令不来自本地配置：启动时从主服务器拉取 `requiredLanguages`、`languages` 和 `probeCommands`，全部探测通过后才建立 WS 并发送 `hello`。

生产环境建议把 `IOJ_TESTCASE_CACHE_DIR` 指向持久化磁盘（例如 `/var/lib/ioj-agent/cache`），不要使用容器临时层或默认的相对目录；缓存布局、LRU 和权限见 [判题 Agent 部署与运维 §5](07-judge-agent.md#5-配置来源)。

Agent 的 YAML 顶层判题参数是 `ioj.judge.max-output-bytes`、`ioj.judge.max-compile-output-bytes`、`ioj.judge.isolate.*`、`ioj.judge.checker.*` 和 `ioj.judge.interactor.*`。判题器/交互器编译超时分别由 `ioj.judge.checker.compile-timeout-ms` / `ioj.judge.interactor.compile-timeout-ms` 配置，Agent 没有外层编译超时参数；两套配置均无 `enabled` 开关。`ioj.judge.isolate.box-id-count` 默认 `2`，必须 `>=2`（`<2` 时 Agent 启动退出 `78`，不请求 `/config`、不建立 WS/不注册节点）。

### 3.3 判题器与交互器配置归属

判题器/交互器配置分属两个进程，不得只改主服务器：

| 进程 | 配置项 | 类型 | 必填 | 默认值 | 作用 |
| --- | --- | --- | --- | --- | --- |
| 主服务器 | `ioj.judge.checker.probe-commands` | string[] | 否 | `["g++ --version"]` | bootstrap 下发的 checker 探针命令；无 `enabled` 开关 |
| 主服务器 | `ioj.judge.interactor.probe-commands` | string[] | 否 | `["g++ --version"]` | bootstrap 下发的 interactor 探针命令；无 `enabled` 开关 |
| Agent | `ioj.judge.checker.time-limit-ms` / `memory-limit-mb` | integer | 否 | `2000` / `512` | Agent 执行 checker 时的 CPU / 内存限制 |
| Agent | `ioj.judge.checker.compile-timeout-ms` / `compile-memory-mb` | integer | 否 | `30000` / `512` | Agent 编译 checker 时的 CPU / 内存限制；墙钟为 CPU 秒向上取整 + 3 |
| Agent | `ioj.judge.checker.source-file` / `compile-command` / `message-limit-bytes` | string / integer | 否 | `checker.cpp` / `g++ -O2 -std=c++17 -pipe -o checker checker.cpp` / `1024` | Agent 编译 checker 的文件名、命令和消息上限 |
| Agent | `ioj.judge.interactor.time-limit-ms` / `memory-limit-mb` | integer | 否 | `2000` / `512` | Agent 执行 interactor 时的 CPU / 内存限制 |
| Agent | `ioj.judge.interactor.compile-timeout-ms` / `compile-memory-mb` | integer | 否 | `30000` / `512` | Agent 编译 interactor 时的 CPU / 内存限制；墙钟为 CPU 秒向上取整 + 3 |
| Agent | `ioj.judge.interactor.source-file` / `compile-command` / `message-limit-bytes` | string / integer | 否 | `interactor.cpp` / `g++ -O2 -std=c++17 -pipe -o interactor interactor.cpp` / `1024` | Agent 编译 interactor 的文件名、命令和消息上限 |

> 结论：远程判题的 checker/interactor 运行限制以 **Agent 本地 YAML**（`ioj.judge.checker.*` / `ioj.judge.interactor.*`）为准；两类程序始终支持，均已移除 `enabled` 开关及 `IOJ_JUDGE_CHECKER_ENABLED`。主服务器只下发源码和两组探针命令；checker 或 interactor 探针缺失/失败时 Agent 启动退出 `78`，必须同时配置每台 Agent。

### 3.4 SMTP 与发件配置

```bash
# 465（隐式 SSL，最常见）
IOJ_MAIL_HOST=smtp.example.com
IOJ_MAIL_PORT=465
IOJ_MAIL_USERNAME=no-reply@example.com
IOJ_MAIL_PASSWORD='授权码/密码'
IOJ_MAIL_SMTP_AUTH=true
IOJ_MAIL_SSL=true
IOJ_MAIL_FROM='iOJ <no-reply@example.com>'

# 587（STARTTLS）
IOJ_MAIL_PORT=587
IOJ_MAIL_SSL=false
IOJ_MAIL_STARTTLS=true
```

- 发件域名建议配好 SPF/DKIM，否则验证码邮件容易进垃圾箱（这一步在 DNS 侧，不在本仓库）。
- SMTP 凭据必须通过环境变量提供，不得写入版本控制文件；若凭据曾出现在提交历史中，必须立即轮换并清理历史，不得只删除文件内容。
- 发信是**同步**的（在请求线程里发），SMTP 超时被限制为 connection 5 s / read 10 s / write 10 s；SMTP 挂掉时表现为发码接口 `503` + `2009`，不会拖住整个服务。
- 自测：先调用 `POST /api/v1/captcha` 获取 `purpose=EMAIL_SENDING` 的图形验证码，再带 `captchaId`/`captchaCode` 调用发码接口：`curl -s -X POST localhost:8080/api/v1/auth/email-codes -H 'Content-Type: application/json' -d '{"email":"you@example.com","captchaId":"<captcha-id>","captchaCode":"<captcha-code>"}'`；或仅在临时关闭 `IOJ_CAPTCHA_ENABLED=false` 的环境自测。同时 `journalctl -u ioj -f` 看 `验证码已发送 email=...`。
- `IOJ_EMAIL_CODE_ENABLED=false` 可用于临时关掉验证（例如 SMTP 还没配好、需要先开放注册）；关闭后 `POST /auth/email-codes`、`/auth/password-reset-codes`、`/auth/password-resets` 返回 `400/1000`，找回密码不可用，旧验证码也不再校验。

其余可调项（测试点上限、代码长度、判题超时等）见 `application.yaml` 中的 `ioj.problem`、`ioj.submission`、`ioj.judge`。

生成一个合格的密钥：

```bash
openssl rand -base64 48
```

## 4. 构建与启动

```bash
# 在仓库根目录执行
./mvnw -Dmaven.test.skip=true clean package
ls server/target/server-0.0.1-SNAPSHOT.jar
ls judge-agent/target/judge-agent-0.0.1-SNAPSHOT.jar

# 启动主服务器（主服务器不再需要 Isolate；本地验证可临时加 IOJ_CAPTCHA_ENABLED=false）
IOJ_DB_USER=<db-user> \
IOJ_DB_PASSWORD='<db-password>' \
IOJ_DB_NAME=ioj \
IOJ_JWT_SECRET='<jwt-secret>' \
java -jar server/target/server-0.0.1-SNAPSHOT.jar
```

### 4.1 systemd 托管主服务器

以下示例假设已创建非 root 系统用户 `ioj`（主服务器）和 `judge`（判题机），并准备好应用目录：

```bash
# 主服务器
sudo useradd --system --home /opt/ioj --shell /usr/sbin/nologin ioj
sudo install -d -o ioj -g ioj /opt/ioj

# 判题机
sudo useradd --system --home /opt/ioj-agent --shell /usr/sbin/nologin judge
sudo install -d -o judge -g judge /opt/ioj-agent

# 将构建产物安装到 systemd 使用的路径
sudo install -o ioj -g ioj -m 0644 server/target/server-0.0.1-SNAPSHOT.jar /opt/ioj/server.jar
sudo install -o judge -g judge -m 0644 judge-agent/target/judge-agent-0.0.1-SNAPSHOT.jar /opt/ioj-agent/judge-agent.jar
```

把环境变量放在权限为 `0640`、属主为 `root`、属组为运行服务组的 `EnvironmentFile` 中，不得把密码或密钥写进 unit 文件：

```bash
# 把 ioj 换成实际运行用户组；文件属主 root、属组 ioj、权限 0640
sudo install -d -m 0755 /etc/ioj
sudo install -m 0640 -o root -g ioj /dev/null /etc/ioj/server.env
sudo install -d -m 0700 -o ioj -g ioj /var/lib/ioj/testcases
sudo editor /etc/ioj/server.env
```

`/etc/ioj/server.env` 示例（值全部替换为真实值，不得提交到 Git）：

```bash
IOJ_DB_HOST=127.0.0.1
IOJ_DB_PORT=3306
IOJ_DB_NAME=ioj
IOJ_DB_USER=<db-user>
IOJ_DB_PASSWORD=<db-password>
IOJ_JWT_SECRET=<at-least-32-bytes>
IOJ_TESTCASE_ROOT=/var/lib/ioj/testcases
TZ=Asia/Shanghai
IOJ_CORS_ORIGINS=https://<frontend-host>
IOJ_MAIL_HOST=<smtp-host>
IOJ_MAIL_PORT=465
IOJ_MAIL_USERNAME=<smtp-user>
IOJ_MAIL_PASSWORD=<smtp-password>
IOJ_MAIL_SMTP_AUTH=true
IOJ_MAIL_SSL=true
IOJ_MAIL_FROM=no-reply@example.com
```

`/etc/systemd/system/ioj.service`：

```ini
[Unit]
Description=iOJ server
After=network.target mysql.service

[Service]
Type=simple
User=ioj
WorkingDirectory=/opt/ioj
EnvironmentFile=/etc/ioj/server.env
ExecStart=/usr/bin/java -Xms256m -Xmx512m -jar /opt/ioj/server.jar
Restart=on-failure
RestartSec=5
SuccessExitStatus=143
LimitNOFILE=65536

[Install]
WantedBy=multi-user.target
```

```bash
sudo systemctl daemon-reload && sudo systemctl enable --now ioj
sudo journalctl -u ioj -f
```

> 主服务器默认监听 `8080`。生产环境通过 `SERVER_PORT` 或 `--server.port` 改端口时，必须同步调整 Nginx 的 `proxy_pass`。`ioj.problem.auto-publish`、CORS 和 SMTP 都由环境变量覆盖，不得依赖本地未跟踪配置。

> 主服务器不需要安装 Isolate，也不需要配置判题并发；判题能力来自 Agent。

> systemd 示例的 `-Xmx512m` 只是基础配置。启用 32 MiB 默认字段上限和 ZIP 批量导入后，应按 `IOJ_PROBLEM_MAX_TESTCASE_BYTES`、`IOJ_PROBLEM_MAX_TESTCASE_IMPORT_CONCURRENCY` 和实际并发评估堆大小，避免大字符串字段解析导致 OOM；上传临时文件由 Servlet 容器临时目录承载，也要确认该目录所在磁盘有足够空间。

### 4.2 判题 Agent 部署

判题机安装 Isolate 和工具链后，部署 `judge-agent.jar`：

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
sudo install -m 0640 -o root -g judge /dev/null /etc/ioj/judge-agent.env
sudo install -d -m 0700 -o judge -g judge /var/lib/ioj-agent/cache
sudo editor /etc/ioj/judge-agent.env
```

```bash
IOJ_JUDGE_SERVER_URL=http://<server-internal-ip>:8080
IOJ_JUDGE_KEY=<judge-key>
IOJ_JUDGE_NODE_ID=judge-1
IOJ_JUDGE_CONCURRENCY=2
IOJ_TESTCASE_CACHE_DIR=/var/lib/ioj-agent/cache
IOJ_ISOLATE_BOX_ID_START=1
IOJ_ISOLATE_BOX_ID_COUNT=2
```

```bash
sudo systemctl daemon-reload && sudo systemctl enable --now ioj-judge-agent
sudo journalctl -u ioj-judge-agent -f
```

Agent 启动时会在请求 `/internal/judge/config` 之前先校验 `ioj.judge.isolate.box-id-count >= 2`，不足直接以退出码 `78` 拒绝启动（不请求配置、不建立 WS、不注册节点）；随后拉取配置，按主服务器的 `requiredLanguages` 逐项探测语言工具链，并始终探测 `checkerProbeCommands` 与 `interactorProbeCommands`（默认 `g++ --version`）及 Isolate；缺任意语言或任一探针失败都会以退出码 `78` 拒绝启动。安装对应工具包或调整探针配置后重启即可。

- 一个 Agent 进程使用一个 key 和一个 `nodeId`
- 同一台机器跑多个 Agent 时，给每个进程分配不同的 `IOJ_ISOLATE_BOX_ID_START` / `IOJ_ISOLATE_BOX_ID_COUNT`
- Agent 只需要出站访问主服务器的 HTTP 与 WS，不需要公网入站端口
- 主服务器只负责任务调度；**没有在线 Agent 时提交保持 `PENDING`**，不会在 server 上本地执行

## 5. Nginx 反向代理

```nginx
server {
    listen 443 ssl http2;
    server_name oj.example.com;

    ssl_certificate     /etc/letsencrypt/live/oj.example.com/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/oj.example.com/privkey.pem;

    # 前端静态资源
    root /var/www/oj;
    index index.html;
    location / { try_files $uri $uri/ /index.html; }

    # 后端
    location /api/ {
        proxy_pass http://127.0.0.1:8080;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        client_max_body_size 1100m;   # 允许 1 GiB 测试数据 ZIP 加 multipart 开销；按实际上限调整
        proxy_read_timeout 300s;      # 大文件上传和解析耗时较长，按网络与磁盘调整
    }
}
```

注意：

- 大文件 ZIP 上传还需保证代理超时足够（`proxy_read_timeout`，必要时调整 `proxy_send_timeout` 和 `client_body_timeout`），并为 Nginx 请求体缓冲临时目录预留磁盘空间；Nginx 超过 `client_max_body_size` 时会先返回没有统一信封的 `413`。
- **不得给公网 Nginx 增加 `location /internal/`**。判题 Agent 必须通过内网地址访问主服务器（例如 `http://<server-ip>:8080`），或者单独开一个只允许判题网段的内部 server block。若必须经 Nginx 转发，必须限制来源 IP：

  ```nginx
  location /internal/judge/ {
      allow <judge-agent-ip>;
      deny all;
      proxy_pass http://127.0.0.1:8080;
      proxy_http_version 1.1;
      proxy_set_header Upgrade $http_upgrade;
      proxy_set_header Connection "upgrade";
      proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
      proxy_read_timeout 120s;   # 必须大于 WS ping 间隔（默认 15s）
  }
  ```

  `/internal/judge/ws` 必须与 `/internal/judge/**` 一样只允许判题网段访问；`proxy_read_timeout` 必须大于 `IOJ_JUDGE_WS_PING_INTERVAL_MS`，否则长连接会被代理提前断开。
- 前后端同域部署时 CORS 基本不会触发；分域部署时必须把前端域名加到 `IOJ_CORS_ORIGINS`。
- `X-Forwarded-For` 必须由可信 Nginx 设置；后端已开启 `server.forward-headers-strategy=framework`，图形验证码的按 IP 限流依赖这里拿到真实客户端 IP。不得把 8080 直接暴露到公网。
- 前端图片/题面里的 Markdown 由前端渲染，后端不做 HTML 转义，注意前端的 XSS 处理（推荐 DOMPurify）。

## 6. 判题机部署建议

判题机需要 Isolate 与对应语言工具链。以 Debian 13 为例：

```bash
sudo apt install isolate g++ gcc python3 openjdk-21-jdk
sudo systemctl enable --now isolate.service
sudo usermod -aG isolate <运行 Agent 的用户>   # 官方包是 setuid，非必需；收紧权限时使用，改后需重新登录
isolate --check-config
```

- 运行 Agent 的用户必须能执行 `/usr/bin/isolate`；否则启动时会报 `isolate binary is not executable`。
- Debian 的 JDK 必须把 `/etc/java-21-openjdk` 只读绑定进沙箱（已作为默认 `extra-dirs`）。
- `box-id-start` 默认从 1 开始，避开 root 手工测试留下的 box 0；同一台机器多个 Agent 请分配不同区间。
- 详细安装与验证命令见 [06-isolate.md](06-isolate.md)。

推荐拓扑：

```mermaid
flowchart LR
    N[Nginx] --> W[主服务器<br/>Web + 调度 + MySQL]
    W --> DB[(MySQL)]
    A1[Judge Agent 1<br/>Isolate] -- WS + HTTP --> W
    A2[Judge Agent 2<br/>Isolate] -- WS + HTTP --> W
```

注意：

- 主服务器只负责任务调度和结果落库，不加载 Isolate，也不执行用户代码。
- 主服务器的 WS session、内存租约、pending queue、普通用户提交限流状态、图形验证码申请限流状态和 ZIP 导入解析并发信号量都保存在主服务器进程内存中；两类限流状态重启清零，重启后由启动恢复重排任务并重建队列。运行约束见 [架构设计 §5](01-architecture.md#5-判题流程分布式异步)。
- Agent 不需要对外开放端口，只需要能出站访问主服务器的 HTTP 与 WS。
- 同一台机器多个 Agent 的 `box-id-start` / `box-id-count` 不得重叠；每个 Agent 的 `box-id-count` 至少为 2（默认 2），普通题占 1 个 box、交互题每个测试点占 2 个，并发场景建议 `box-id-count >= 2 * concurrency`。
- 任务租约由主服务器的内存版 `JudgeLeaseReaper` 回收；首个 `case_progress` 前 Agent 可发 `task_heartbeat` 延长 setup 租约（受 `setup-max-ms` 上限约束），之后由 `case_progress` 的进度租约接管。WS 断线/连接层心跳超时会立即重排该连接的任务，不等租约到期。
- 重启时启动恢复会重排**所有** `JUDGING`（内存租约和 WS 连接已丢失），并重建 `PENDING` 队列。
- 运行时直接执行 SQL 插入 `PENDING` 会在下一个 30 秒对账周期进入内存队列，不需要重启 server。
- 一个 key 对应一个 `nodeId`；更换 key 或 nodeId 时先停旧 Agent，再启用新 key。禁用/删除旧 key 会关闭其 WS 连接并重排任务。

## 7. 备份与恢复

testcase 文件不在 MySQL 中，备份必须同时覆盖数据库和 testcase 根目录。以下命令假设 `${IOJ_TESTCASE_ROOT}` 为 `/var/lib/ioj/testcases`：

```bash
# 每天凌晨备份（保留 14 天）；建议在停止写入或维护窗口执行
mysqldump -uioj -p'<db-password>' --single-transaction --routines --triggers ioj \
  | gzip > /backup/ioj-$(date +%F).sql.gz
sudo tar -C /var/lib/ioj -czf /backup/testcases-$(date +%F).tar.gz testcases
find /backup -name 'ioj-*.sql.gz' -mtime +14 -delete
find /backup -name 'testcases-*.tar.gz' -mtime +14 -delete

# 恢复：先恢复数据库，再恢复 testcase 目录
sudo systemctl stop ioj
gunzip -c /backup/ioj-2026-10-29.sql.gz | mysql -uioj -p'<db-password>' ioj
sudo tar -C /var/lib/ioj -xzf /backup/testcases-2026-10-29.tar.gz
sudo chown -R ioj:ioj /var/lib/ioj/testcases
sudo systemctl start ioj
```

> 数据库和 testcase 目录必须来自同一时点；只恢复其中一个会造成题目元数据与测试数据错配。备份期间最好停止 server 或避免 testcase 写操作。

testcase 目录建议使用独立持久化磁盘，权限仅允许运行 server 的用户访问（例如 `/var/lib/ioj/testcases`，属主 `ioj:ioj`、权限 `0700`）。单题上限约为 `IOJ_PROBLEM_MAX_TESTCASES × 2 × IOJ_PROBLEM_MAX_TESTCASE_BYTES`（input/output 各一份；按默认值 `100 × 2 × 32 MiB ≈ 6.4 GiB`，再加 ZIP 开销），另需为历史备份和其他题目预留空间，并监控 `du -sh "${IOJ_TESTCASE_ROOT}"`。ZIP 批量导入还会产生以下额外磁盘占用：

- 上传临时文件：`spring.servlet.multipart.file-size-threshold: 0` 使每个上传请求先写入 Servlet 容器临时目录，单个文件最多可达 `IOJ_PROBLEM_MAX_TESTCASE_ARCHIVE_BYTES`（默认 1 GiB），并发上传请求可能叠加；需为临时目录预留空间并确认其位于可用磁盘。
- staging 目录：解析阶段在 `${IOJ_TESTCASE_ROOT}/.staging/<uuid>/` 生成新 bundle，失败或完成后清理，异常退出残留会在下次启动时清理；替换提交时新 bundle 与旧 bundle 在 manifest 切换前同时存在，磁盘峰值约为新旧数据之和。
- 导入并发受 `IOJ_PROBLEM_MAX_TESTCASE_IMPORT_CONCURRENCY`（默认 2）限制，容量规划应按“上传临时文件 + staging + 旧数据 + 新数据”的峰值预留余量。

## 8. 日志与监控

- 主服务器日志：`journalctl -u ioj`。判题完成日志形如 `远程判题完成 submissionId=1 status=ACCEPTED keyId=1 nodeId=judge-1`。
- Agent 日志：`journalctl -u ioj-judge-agent`。启动日志包含 `nodeId`、server URL、并发和语言。
- 建议监控：
  - 待判队列：`SELECT COUNT(*) FROM submissions WHERE status='PENDING'`
  - 卡住的提交：`SELECT COUNT(*) FROM submissions WHERE status='JUDGING'`；租约在内存，无法用 SQL 直接查，需结合节点状态和 Agent 日志
  - 判题失败率：`SELECT status, COUNT(*) FROM submissions GROUP BY status`
  - 在线节点：`SELECT COUNT(*) FROM judge_nodes WHERE status='ONLINE'`
  - 主服务器 testcase 磁盘（含 `.staging`）：`du -sh "${IOJ_TESTCASE_ROOT}"`
  - 主服务器上传临时目录与 testcase 磁盘：确认 Servlet 容器临时目录（如 `java.io.tmpdir`）和 `${IOJ_TESTCASE_ROOT}` 均有足够空间
  - 判题机磁盘：`/tmp`（判题临时目录）与 `/var/lib/isolate`
- 健康检查：主服务器任意公开接口，例如 `GET /api/v1/meta/languages` 返回 200；节点状态用 `GET /api/v1/admin/judge-nodes`（管理员）。

## 9. 升级与回滚

> 本版本将 `problems.status` 枚举缩减为 `DRAFT` / `PENDING_REVIEW` / `PUBLISHED`（移除 `HIDDEN`），`schema.sql` 中该列默认值改为 `DRAFT`；同时 `problems` 表新增 `problem_type VARCHAR(16) NOT NULL DEFAULT 'STANDARD'` 和 `interactor_code MEDIUMTEXT NULL` 两列。升级已有数据库前，需确认存量 `HIDDEN` 题目已转换为 `DRAFT`，并确保已有库已补上 `problem_type`/`interactor_code` 两列（`schema.sql` 不用于修改已有库；按 `docs/spec/01-directory.md` 仓库文档不维护完整迁移脚本，但升级前必须完成这两项数据库前置变更，既有行默认视为 `STANDARD`，旧 server 可忽略新列）。新库直接用 `schema.sql` 初始化即可。升级前先备份数据库和当前 jar：

```bash
mysqldump -uioj -p'<db-password>' --single-transaction --routines --triggers ioj \
  | gzip > /backup/ioj-before-upgrade-$(date +%F-%H%M).sql.gz
sudo tar -C /var/lib/ioj -czf /backup/testcases-before-upgrade-$(date +%F-%H%M).tar.gz testcases
sudo cp /opt/ioj/server.jar /opt/ioj/server.jar.bak
sudo cp /opt/ioj-agent/judge-agent.jar /opt/ioj-agent/judge-agent.jar.bak
```

```bash
# 在仓库根目录执行；主服务器
git pull
./mvnw -B -pl server -am clean package
sudo systemctl stop ioj
sudo cp server/target/server-0.0.1-SNAPSHOT.jar /opt/ioj/server.jar
sudo systemctl start ioj

# 判题机（v8 不兼容 v7：需在维护窗口升级所有 Agent；旧 Agent 启动会退出 78）
# 升级前同步配置：box-id-count >= 2（并发建议 >= 2*concurrency），移除 IOJ_JUDGE_CHECKER_ENABLED/checker.enabled
./mvnw -B -pl judge-agent -am clean package
sudo systemctl stop ioj-judge-agent
sudo cp judge-agent/target/judge-agent-0.0.1-SNAPSHOT.jar /opt/ioj-agent/judge-agent.jar
sudo systemctl start ioj-judge-agent
```

回滚：

```bash
# 只回滚程序：server 与所有 Agent 必须同时回到同一协议版本
sudo systemctl stop ioj ioj-judge-agent
sudo cp /opt/ioj/server.jar.bak /opt/ioj/server.jar
sudo cp /opt/ioj-agent/judge-agent.jar.bak /opt/ioj-agent/judge-agent.jar
sudo systemctl start ioj ioj-judge-agent

# 如需恢复升级前的数据库和 testcase 数据：先停止服务，再恢复数据，最后启动
sudo systemctl stop ioj ioj-judge-agent
gunzip -c /backup/ioj-before-upgrade-<timestamp>.sql.gz | mysql -uioj -p'<db-password>' ioj
sudo tar -C /var/lib/ioj -xzf /backup/testcases-before-upgrade-<timestamp>.tar.gz
sudo chown -R ioj:ioj /var/lib/ioj/testcases
sudo systemctl start ioj ioj-judge-agent
```

> 恢复数据库会覆盖升级后产生的数据；只有在确认数据可以丢弃或已另行备份时才能执行。v8 不兼容 v7：升级方案必须是维护窗口内同时升级 server 和所有 Agent，或先停掉所有旧 Agent，再升级 server 并逐台启动 v8 Agent。
>
> 新启动/重启的旧 Agent 会在 `/config` 校验时发现版本不匹配，以退出码 `78` 拒绝启动；已运行的旧 Agent 不会重新拉 `/config`，它会在 WS `hello` 阶段被 `1008` 关闭（reason 为“协议版本不匹配，请升级判题 Agent”），按退避重连且不能领取任务。排障先看 `ProtocolVersion` 和发布说明。
>
> 当前协议版本为 `8`。v6 删除 HTTP claim/task heartbeat/result/release 并新增 `/internal/judge/ws`；v7 在 WS 控制面上增加 setup 阶段 `task_heartbeat` 和 `hello_ack.taskHeartbeatIntervalMs`，任务租约和逐点进度仍在主服务器内存；v8 增加 `JudgeTask.problemType`/`interactorCode`，bootstrap 移除 `checkerEnabled` 并新增 `interactorProbeCommands`，server 与所有 Agent 必须同时升级。`lease_expires_at`/`idx_submissions_lease` 暂时保留但代码不使用，不需要执行删除迁移。回滚必须同时回滚主服务器和所有 Agent 到同一旧协议版本（v7 或更早）；只回滚 server 会让 v8 Agent 在 `/config`（重启时）或 WS `hello`（已运行时）因协议不匹配被拒绝。
>
> **本次 v8 配置与客户端升级前置条件**：
> - 所有 Agent 的 `ioj.judge.isolate.box-id-count`（`IOJ_ISOLATE_BOX_ID_COUNT`）必须 `>= 2`，并发场景建议 `>= 2 * concurrency`；小于 2 的 Agent 会以退出码 `78` 拒绝启动。
> - 移除已废弃的 `IOJ_JUDGE_CHECKER_ENABLED`、`ioj.judge.checker.enabled`、`interactor.enabled` 设置；主服务器与 Agent 的 checker/interactor 探针默认均为 `g++ --version`，需确保判题机装有相应编译器或同步调整探针配置。
> - `POST/PUT /api/v1/problems` 新增必填 `problemType`（`STANDARD` / `INTERACTIVE`），题目详情新增 `problemType`/`hasInteractor`，新增 `GET/PUT /api/v1/problems/{id}/interactor` 与错误码 `3007`。旧前端不传 `problemType` 会得到 `400 + 1001`，需同步发布前端更新（建议前端更新先于或与后端同窗口上线，后端上线前避免旧前端写题目）；前端需重新生成 OpenAPI 类型并适配交互器与 `409 + 1005` 互斥规则。

### 9.1 CI 部署

仓库提供四个 GitHub Actions 工作流，它们只是把上述步骤自动化，不是唯一部署方式：

| 工作流 | 触发 | 做什么 |
| --- | --- | --- |
| `.github/workflows/backend-tests.yml` | PR 修改 `server/**`、`judge-protocol/**`、`judge-core/**`、`judge-agent/**`、`server-tests/**`、`openapi/**`、根 POM、`mvnw` / `mvnw.cmd`、`.mvn/**` 或工作流自身；也支持手动触发和 `workflow_call` | 构建 jar；在 `server-tests` 下分 api、e2e、stress 三组运行 pytest，细节见 [后端测试](10-testing.md) |
| `.github/workflows/deploy-server.yml` | `main` 分支上 `server/**`、`judge-protocol/**`、`judge-core/**`、`openapi/**`、根 POM、`mvnw` / `mvnw.cmd`、`.mvn/**`、`backend-tests.yml` 或工作流自身变化；也支持手动触发 | 先调用 `backend-tests.yml`；通过后 SSH 到部署机，拉取对应 commit（落后于最新 `main` 则跳过），执行 `./mvnw -B -pl server -am clean package -Dmaven.test.skip=true`，替换 jar、重启 `ioj.service` 并做健康检查；健康检查默认 `http://127.0.0.1:8082/api/v1/meta/tags`（可用 `IOJ_HEALTH_URL` 覆盖），失败且存在 `.bak` 时恢复上一版并重启 |
| `.github/workflows/deploy-judge.yml` | `main` 分支上 `judge-agent/**`、`judge-protocol/**`、`judge-core/**`、根 POM、`mvnw` / `mvnw.cmd`、`.mvn/**`、`backend-tests.yml` 或工作流自身变化；也支持手动触发 | 先调用 `backend-tests.yml`；通过后 SSH 到部署机，拉取对应 commit（落后于最新 `main` 则跳过），执行 `./mvnw -B -pl judge-agent -am clean package -Dmaven.test.skip=true`，替换 `/home/deploy/oj-judge/judge-agent-0.0.1-SNAPSHOT.jar`，重启 `ioj-judge.service`；健康检查要求服务保持 active 且 MainPID 在 30 秒内稳定，失败且存在 `.bak` 时恢复上一版 jar 并重启 |
| `.github/workflows/deploy-client.yml` | `main` 分支上 `client/**` 或工作流自身变化；也支持手动触发 | 安装 pnpm/Node，执行 `pnpm lint`、`pnpm format:check`、构建前端，通过 rsync 同步 `dist/` 到静态站点目录 |

测试失败会阻止 `deploy-server` 与 `deploy-judge` 部署；`deploy-server` 和 `deploy-judge` 共用 `production-deploy` concurrency group 与部署机 `/home/deploy/ioj-build.lock`，避免并发构建/替换。CI 在部署机实际使用 `/home/deploy/oj-backend/server.jar` 与 `/home/deploy/oj-judge/judge-agent-0.0.1-SNAPSHOT.jar`，分别重启 `ioj.service` 与 `ioj-judge.service`；§4 的 `/opt/...` 是手工 systemd 示例，二者不要混用。测试分组、依赖和排障见 [后端测试](10-testing.md)。

主机、SSH key、known_hosts 等通过 GitHub Secrets 提供；仓库和文档中不保存这些值。使用 CI 前先确认服务器上的部署目录、服务名和权限与工作流一致。

## 10. 上线安全检查清单

- [ ] `IOJ_JWT_SECRET` 已替换为随机 48 字节，且不写在仓库里
- [ ] 数据库密码已替换，MySQL 只监听内网/本机
- [ ] 管理员密码已从 `admin123456` 改掉
- [ ] `IOJ_PROBLEM_AUTO_PUBLISH` 按开放程度设置（仅影响作者提交草稿审核的结果，创建题目始终为 `DRAFT`）
- [ ] 已有数据库升级时，存量 `HIDDEN` 题目已按运维流程转为 `DRAFT`，且已有库已补上 `problems.problem_type`、`problems.interactor_code` 两列（新库无需处理）
- [ ] 主服务器未配置本地判题，仅负责调度；至少有一个 Agent 在线
- [ ] Agent 的 `box-id-count >= 2`（并发建议 `>=2*concurrency`），且已移除 `IOJ_JUDGE_CHECKER_ENABLED`/`checker.enabled`/`interactor.enabled`；判题机已安装 checker/interactor 默认探针所需的 `g++`（或已调整探针配置）
- [ ] 已在 `/api/v1/admin/judge-keys` 为每台判题机创建独立 key，旧 key 已禁用
- [ ] 判题机已安装 Isolate，`isolate.service` 为 active，运行用户能执行 `isolate --version`，`isolate --check-config` 通过
- [ ] Agent 配置的 `IOJ_JUDGE_SERVER_URL` 使用内网地址；公网 Nginx 未暴露 `/internal/judge/**` 或 `/internal/judge/ws`；内网代理已配置 WebSocket upgrade 和足够的 `proxy_read_timeout`
- [ ] 主服务器与所有 Agent 的 `ProtocolVersion.CURRENT` 一致（当前 `8`）；v8 不支持 v7/v6 Agent 混跑，升级/回滚在维护窗口内同时处理
- [ ] 前端已同步本次破坏性契约：`POST/PUT /problems` 必填 `problemType`，题目详情包含 `problemType`/`hasInteractor`，并使用新的交互器接口与错误码 `3007`/`409 + 1005` 规则
- [ ] Agent 配置的 key 只出现在权限 `0640`（属主 `root`、属组为运行服务组）的环境文件中，没有写进仓库
- [ ] `IOJ_TESTCASE_ROOT` 指向持久化磁盘，目录属主为运行 server 的用户且权限为 `0700`；数据库和 testcase 目录都已纳入备份
- [ ] `IOJ_PROBLEM_MAX_TESTCASE_BYTES`（默认 32 MiB）、`IOJ_PROBLEM_MAX_TESTCASE_ARCHIVE_BYTES`（默认 1 GiB）、`IOJ_PROBLEM_MAX_TESTCASE_JSON_BYTES`（默认 1 GiB）和 `IOJ_PROBLEM_MAX_TESTCASE_IMPORT_CONCURRENCY`（默认 2）符合预期；调大 ZIP 上限时已同步调整 Spring multipart 和 Nginx
- [ ] 上传临时目录和 `${IOJ_TESTCASE_ROOT}`（含 `.staging`）磁盘空间充足；JVM 堆大小已按测试数据导入上限与并发评估
- [ ] `IOJ_TESTCASE_CACHE_DIR` 指向持久化磁盘，目录属主为运行 Agent 的用户且权限为 `0700`；`IOJ_TESTCASE_CACHE_MAX_BYTES` 符合磁盘容量
- [ ] 同一台机器多个 Agent 的 `box-id-start/count` 已分段，且每个 Agent 的 `count >= 2`（并发部署按 `>= 2 * concurrency` 评估）
- [ ] Nginx 已开启 HTTPS；`client_max_body_size` 覆盖测试数据 ZIP 上限加 multipart 开销（默认至少 `1100m`），代理超时足够大文件上传与解析
- [ ] 备份任务已配置并验证过一次恢复
- [ ] SMTP 已配置并实测过一封验证码邮件（`IOJ_MAIL_HOST` / `IOJ_MAIL_FROM` 必填，凭据不得写入受版本控制的文件）
- [ ] 若数据库、JWT 或 SMTP 凭据曾进入 Git 历史，已在对应服务端轮换，而不是只删除文件
- [ ] `IOJ_EMAIL_CODE_*` 限流值符合预期（冷却、每小时上限、输错上限），或确认已显式关闭邮箱验证
- [ ] `IOJ_SUBMISSION_RATE_LIMIT_ENABLED` / `IOJ_SUBMISSION_RATE_LIMIT_MIN_INTERVAL_SECONDS` 符合预期（默认开启、间隔 5 秒），或确认已显式关闭；提交限流状态保存在主服务器内存，重启清零
- [ ] `IOJ_CAPTCHA_RATE_LIMIT_ENABLED` / `IOJ_CAPTCHA_RATE_LIMIT_MIN_INTERVAL_SECONDS` 符合预期（默认开启、间隔 2 秒；共享 NAT 可调大或关闭），且可信 Nginx 已正确设置 `X-Forwarded-For`；图形验证码限流状态保存在主服务器内存，重启清零
- [ ] Agent 用户为非 root，`/tmp` 与 `/var/lib/isolate` 有足够空间或独立配额
- [ ] 主服务器与判题机时间同步（`timedatectl`），避免 JWT、日志和诊断时间漂移

## 11. 常见启动错误排查

### 11.1 启动报 `数据库连接失败` / `IllegalStateException`（或 `CannotCreateTransactionException`）

当前应用启动时先由 `DataSourceHealthCheck` 做数据库连通性自检，失败会打印实际生效的 JDBC URL 与用户名并抛出 `IllegalStateException` 终止启动；`CannotCreateTransactionException` 通常出现在关闭自检或运行期首次事务拿不到连接时。底层原因看日志里的 `Caused by`：

| Caused by | 含义 | 处理 |
| --- | --- | --- |
| `Access denied for user 'ioj'@'localhost' (using password: YES)` | 进程仍在用默认账号 `ioj/ioj`，说明 `IOJ_DB_USER` / `IOJ_DB_PASSWORD` 没生效 | 确认变量设置在**实际启动的进程**上（IDEA Run Configuration / systemd / 当前 shell） |
| `Access denied for user 'xxx '@'localhost'` | 用户名或密码值前后带了空格/引号 | 去掉引号与多余空格 |
| `Unknown database 'ioj '` | `IOJ_DB_NAME` 值里带了空格或分号 | 同上 |
| `Communications link failure` / `Connection refused` | `IOJ_DB_HOST/PORT` 不对，或 MySQL 未启动/未监听 TCP | `ss -ltnp \| grep 3306`，也可以改 `IOJ_DB_HOST=127.0.0.1` |
| `Public Key Retrieval is not allowed` | 自定义 JDBC URL 时丢了参数 | 保留 `allowPublicKeyRetrieval=true&useSSL=false` |

本项目在启动阶段会先做一次连通性自检（`DataSourceHealthCheck`）：

- 成功：`数据库连接正常: MySQL 8.4.11，当前库=ioj，账号=<db-user>@localhost`
- 失败：打印**实际生效的 JDBC URL 与用户名**（不打印密码）并终止启动，不会再拖到第一个请求才报错

三种正确的环境变量写法（以下命令在仓库根目录执行）：

```bash
# 1) bash：一行一个 export（不得用分号把它们串成一行）
export IOJ_DB_HOST=localhost
export IOJ_DB_NAME=ioj
export IOJ_DB_USER=<db-user>
export IOJ_DB_PASSWORD='<db-password>'
export IOJ_JWT_SECRET="$(openssl rand -base64 48)"
cd server && ./mvnw spring-boot:run
```

```text
2) IntelliJ IDEA：Run/Debug Configurations → Environment variables
   分号分隔，等号两边不得有空格：
   IOJ_DB_HOST=localhost;IOJ_DB_NAME=ioj;IOJ_DB_USER=<db-user>;IOJ_DB_PASSWORD=<db-password>;IOJ_JWT_SECRET=<jwt-secret>
```

```ini
# 3) systemd：敏感变量放 EnvironmentFile（属主 root、属组服务组、0640），不要写进 unit
# /etc/systemd/system/ioj.service 中：
EnvironmentFile=/etc/ioj/server.env

# 非敏感变量可按需使用 Environment=：
Environment=IOJ_DB_HOST=localhost
Environment=IOJ_DB_NAME=ioj
```

> 反例：`export IOJ_DB_HOST=localhost; IOJ_DB_NAME=ioj; IOJ_DB_USER=...` 在 bash 里只有第一个是 `export`，
> 后面的 `IOJ_DB_NAME=ioj` 会被当成"临时变量 + 空命令"，进程最终仍使用默认账号 `ioj/ioj`，
> 于是日志出现 `Access denied for user 'ioj'@'localhost'`。

