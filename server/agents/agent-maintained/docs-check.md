# 文档检查报告

- 检查时间：2026-12-01
- 当前 HEAD：`52cec7d`（`docs(server/api): 更新后端技术文档和前端测试数据相关 api.`）
- 检查依据：`server/agents/docs.md`、`server`、`judge-core`、`judge-agent`、`judge-protocol` 中已跟踪的代码与配置
- 检查范围：`docs/` 全量 23 个 Markdown 文件；`docs/client` 按规范由前端维护，仅做规范提示
- 检查方式：逐篇阅读 + 代码/配置比对 + 链接、锚点、标题、表格、代码块机械检查
- 工作区状态：只有 `server/agents/AGENTS_README.md` 有未提交修改；`docs/` 全部已跟踪

## 0. 结论摘要

| 级别 | 数量 | 说明 |
| --- | ---: | --- |
| P1 | 1 | 通用认证约定与注册接口实际行为冲突 |
| P2 | 7 | 测试数据迁移后的残留说法、失效的扩展点说明、测试覆盖描述不实、缓存/重试说明与代码不一致 |
| P3 | 11 | 细节不一致、规范提示和前端维护目录问题 |
| 机械检查 | 13 BLOCK / 6 WARN | 13 个 BLOCK 全部在 `docs/client/`；其余文档的 H1、标题层级、表格列数、代码块语言、相对链接和锚点均通过 |

测试数据迁移到本地文件仓库、协议 v5、按 testcase 下载与缓存的主体文档已经同步，未发现会直接导致判题协议错误的文档问题。

## 1. P1：注册也会返回 token，通用认证约定仍只写登录

**位置**：`docs/api/README.md:33`

```text
- 令牌由 `POST /api/v1/auth/login` 返回，默认有效期 7 天（`604800` 秒），没有 refresh token。
```

**代码事实**：

- `server/src/main/java/me/iynotuo/judge/user/service/UserService.java:56-95`：`register` 在插入用户后调用 `updateLastLogin`，签发 token，并返回 `RegisterResponse`。
- `server/src/main/java/me/iynotuo/judge/user/dto/RegisterResponse.java`：用户字段与 `token`、`tokenType`、`expiresIn` 平铺。
- `docs/api/frontend/01-auth.md:215-283` 与 `docs/api/frontend/README.md:56-57` 已按“注册即登录”更新。

**影响**：只读通用约定的调用方会认为注册后必须再调用登录接口，可能丢弃注册响应里的 token；与 01-auth 的“不需要再调用登录”直接矛盾。

**建议**：

```text
- 登录和注册成功都会签发 JWT，默认有效期 7 天（`604800` 秒），没有 refresh token。
- 登录响应的用户信息在 `data.user`；注册响应的用户字段与 `token`、`tokenType`、`expiresIn` 平铺在 `data` 下。
```

## 2. P2：测试数据迁移后残留的 MySQL / 整题 bundle 说法

### 2.1 架构取舍表仍写“测试点存 MySQL”

**位置**：`docs/server/01-architecture.md:195`

```text
| 测试点存 MySQL | 备份/事务/权限最简单 | 单点上限受 `max_allowed_packet` 限制（默认 64 MB，足够）；超大测试集改对象存储 |
```

**代码事实**：testcase 已迁移到 `${IOJ_TESTCASE_ROOT}` 下的文件仓库，`docs/server/02-database.md:152-169` 和 `docs/server/03-judge.md:169-178` 也已明确说明“不在数据库”。该行仍把 MySQL 当作当前方案，并继续把 `max_allowed_packet` 作为上限依据。

**建议**：改成“测试数据存本地文件仓库”的取舍，说明备份要同时覆盖数据库和 testcase 目录，限制来自磁盘容量而不是 MySQL packet。

### 2.2 部署/ FAQ 仍让运维为大测试点调 `max_allowed_packet`

**位置**：

- `docs/server/04-deployment.md:51`：`以容纳较大的测试点与源码`
- `docs/server/README.md:245`：`500 且日志提示 packet，调大 MySQL 的 max_allowed_packet`
- `docs/api/frontend/06-reference.md:66`：`MySQL packet 限制 ... 调大 MySQL max_allowed_packet`

**代码事实**：testcase 的 `input`/`output` 不再写入 MySQL；`server/src/main/java/me/iynotuo/judge/testcase/FileSystemTestcaseRepository.java` 直接写文件。上传大测试数据不会再触发 MySQL packet 限制。

**影响**：运维会去调一个与故障无关的参数，真正的 413/磁盘/单条字节上限反而被忽略。

**建议**：删除这三处 packet 说明；大测试数据失败只保留 `1000`（单条字节）、`3005`（数量）、`413`（Nginx body）和磁盘容量四类原因。

### 2.3 Agent 缓存章节仍用“整题 bundle”措辞

**位置**：`docs/server/04-deployment.md:115-117`

```text
| `IOJ_TESTCASE_CACHE_ENABLED` | ... | 关闭后每个 bundle 任务都直接下载 |
| `IOJ_TESTCASE_CACHE_DIR` | ... | 缓存根目录 ... |
| `IOJ_TESTCASE_CACHE_MAX_BYTES` | ... | 缓存 bundle 总大小上限 ... 单题 bundle 超过上限时仍会保留 |
```

**代码事实**：`judge-agent/src/main/java/me/iynotuo/judge/agent/TestcaseCache.java` 按 `{problemId}/{testcaseId}.zip` 缓存；关闭或目录不可用时逐个下载 testcase；LRU 统计的是各 testcase 的 ZIP。协议 v5 已没有整题 bundle。`docs/server/07-judge-agent.md:158-177` 的描述是正确的。

**建议**：把 115-117 行改为“每个 testcase ZIP”“缓存总量按 ZIP 统计”，并说明当前题目的 ZIP 不会被本次淘汰删除。

### 2.4 开发指南仍描述已被删除的本地判题事务流程

**位置**：`docs/server/05-development.md:248`

```text
| 事务 + 长任务 | 判题在事务外执行，`persist` 才开事务；不得在 `claimNext()` 事务里调用引擎。`judge()` 内部调用 `persist()` 属于自调用，`@Transactional` 不生效，所以那里改用 `TransactionTemplate` 显式控制事务 |
```

**代码事实**：`server` 已无本地判题引擎、`claimNext()`、`persist()` 或 `judge()` 事务流程；`grep` 只能找到 `ProblemService` 使用 `TransactionTemplate` 处理“先提交数据库再删 testcase 目录”。远程判题由 `JudgeTaskService`/`JudgeResultService` 短事务完成。

**建议**：改成当前的分层：`JudgeTaskService.claim` 短事务锁任务；`JudgeResultService.apply` 短事务落库；Agent 在事务外执行；`ProblemService.delete` 使用 `TransactionTemplate` 避免长事务持锁。

### 2.5 后端总览声称“含真实编译运行的端到端测试”

**位置**：`docs/server/README.md:17`

```text
| 测试 | JUnit 5 + AssertJ + H2（MySQL 兼容模式），含真实编译运行的端到端测试 |
```

**代码事实**：

- `docs/server/05-development.md:198` 明确写“仓库不包含依赖真实 Isolate 的端到端自动化测试”。
- `judge-core` 的 `ProgramAnswerCheckerTest` 使用 `FakeSandbox`；`IsolateSandboxCommandTest` 只构造命令行；server 集成测试提交后只断言 `PENDING`。
- 测试中没有任何真实的 `javac` / `g++` / `isolate` 执行。

**建议**：改为“H2 集成测试 + fake sandbox 单元测试；真实 Isolate 通过 06-isolate.md §7/§8 手工验证”。

### 2.6 `Sandbox.supportsAuthorCode()` 不存在

**位置**：

- `docs/server/03-judge.md:92`：`题目有 checker_code 且沙箱支持作者代码 -> ProgramAnswerChecker；否则 -> TextAnswerChecker；不支持时 -> DisabledAnswerChecker`
- `docs/server/05-development.md:146`：`Sandbox.supportsAuthorCode() 返回 false 的沙箱 ...`

**代码事实**：

- `judge-core/src/main/java/me/iynotuo/judge/core/sandbox/Sandbox.java` 只有 `name()`、`exec()`、`close()`，没有 `supportsAuthorCode()`。
- `judge-core/src/main/java/me/iynotuo/judge/core/answer/AnswerCheckerFactory.java:38-45` 的实际选择是：
  1. 没有非空 `checkerCode` -> `TextAnswerChecker`；
  2. 有 checker 但 `ioj.judge.checker.enabled=false` -> `DisabledAnswerChecker`；
  3. 否则 -> `ProgramAnswerChecker`。
  它不检查沙箱能力。

**建议**：删除“沙箱支持作者代码”的描述，改为“按 `checkerCode` 是否存在和 Agent 本地 `checker.enabled` 决定”；如果要保留扩展点，应先实现该接口再写入文档。

### 2.7 重试建议与当前 Agent 行为不一致

**位置**：`docs/api/judge/01-internal-api.md:673,675`

```text
| bundle 下载失败 | 用同一 token 重试；收到 409 时放弃任务 |
| result 返回 409 | 租约已失效或被重领，不得继续重试 |
```

**代码事实**：

- `judge-agent/src/main/java/me/iynotuo/judge/agent/AgentRunner.java:199-209`：只有 `TestcaseChangedException` 会 release；其他下载异常走 `systemError` 并回报，不会“用同一 token 重试”。
- `AgentRunner.java:217-232`：`reportWithRetry` 对 `reportResult` 的所有异常都按 1 s / 2 s / 5 s 重试，包括 HTTP 409；这与“不得继续重试”相反。

**建议**：先确认期望行为。若文档是目标契约，应让 Agent 对 bundle 下载做同 token 重试、对 result 409 停止；若维持代码现状，则应把文档改为“下载失败按 SYSTEM_ERROR 结束；result 409 当前也会重试三次”。不要让文档和实现长期两套说法。

## 3. P3：细节不一致与规范提示

### 3.1 MLE 排障仍写“Isolate 未启用 `--cg`”

**位置**：`docs/server/03-judge.md:298`

```text
| 内存超限没有判成 MLE | Isolate 未启用 `--cg`，或 meta 缺少 `cg-oom-killed` | ... |
```

**代码事实**：`judge-core/src/main/java/me/iynotuo/judge/core/sandbox/IsolateSandbox.java:151-160` 每次 `--run` 都添加 `--cg`；`docs/server/06-isolate.md:518` 也写“后端已默认带 `--cg`，只影响手工调试”。该行是既有问题，本次未修改。

**建议**：改为“Isolate 服务/cgroup 未启用，或 meta 缺少 `cg-oom-killed`”；若指手工命令，明确标注“手工命令遗漏 `--cg`”。

### 3.2 Agent key 环境文件权限 0600 与 0640 混用

**位置**：

- `docs/api/judge/01-internal-api.md:18`：`权限 0600 的环境文件`
- `docs/api/judge/01-internal-api.md:683`：`权限 0600 的环境文件`
- `docs/server/04-deployment.md:204`、`docs/server/07-judge-agent.md:205,298`：`0640`（属主为运行用户）

**建议**：统一为部署文档的 `0640`（root:judge 或运行用户），或统一说明“0600/0640 均可，取决于属主”。

### 3.3 Vite 开发服务器不是只监听 `127.0.0.1`

**位置**：`docs/server/05-development.md:230`

```text
Vite 开发服务器默认监听 `127.0.0.1:5173`
```

**代码事实**：`client/vite.config.ts:18-22` 设置 `host: true`，即监听所有接口；端口仍是 5173。

**建议**：改为“默认监听 `5173` 端口（`host: true`，局域网可访问）”，或把 `host` 改成 `127.0.0.1` 后再保留原说法。

### 3.4 时间“默认 Asia/Shanghai”没有配置保证

**位置**：`docs/api/README.md:19`

```text
服务端默认使用 `Asia/Shanghai`
```

**代码事实**：`server/src/main/resources/application.yaml:12` 只在 JDBC URL 中设置 `serverTimezone=Asia/Shanghai`；`LocalDateTime.now()` 使用 JVM 默认时区，仓库中没有 `spring.jackson.time-zone` 或 systemd `TZ` 设置。部署机如果是 UTC，接口返回的时间会是 UTC 且无时区后缀。

**建议**：在部署文档中明确设置 `TZ=Asia/Shanghai` / `-Duser.timezone=Asia/Shanghai`，或把 API 文档改成“时区取决于服务端 JVM，部署时应统一设置”。

### 3.5 租约次数的“超过”与“达到”不一致

**位置**：`docs/server/03-judge.md:126`、`docs/server/README.md:193`

文档写“超过 `max-attempts` 后改判 `SYSTEM_ERROR`”；`JudgeLeaseReaper` 的实际条件是 `attempt_count < maxAttempts` 才重新排队，否则失败，即 `attempt_count >= max-attempts` 就判失败。`docs/api/judge/01-internal-api.md:660` 的 `>=` 是正确的。

**建议**：统一为“达到 `max-attempts` 后”。

### 3.6 监控 SQL 的边界与回收器不一致

**位置**：`docs/server/04-deployment.md:431`

```sql
SELECT COUNT(*) FROM submissions WHERE status='JUDGING' AND lease_expires_at < NOW()
```

`JudgeLeaseReaper` 和 `SubmissionMapper.findExpiredLeases` 使用 `lease_expires_at <= now`。监控查询会漏掉“刚好到期”的任务。

**建议**：改为 `<= NOW()`，与租约半开区间一致。

### 3.7 `cases[].message` / `judgeMessage` 的说明过宽

**位置**：

- `docs/api/frontend/06-reference.md:21`：`judgeMessage ... 判题器准备/运行失败时可能有值`
- `docs/api/frontend/06-reference.md:27`：`cases[].message ... 通过/答案错误时一般为 null`

**代码事实**：

- `ProgramAnswerChecker.verify` 的运行时失败（超时、崩溃、非法退出码）返回 `Verdict.checkerError`，写入的是 `cases[].message`，不是 `judgeMessage`；只有编译/准备阶段失败才写 `judgeMessage`（`docs/server/03-judge.md:35` 已正确说明）。
- checker 返回 1/2 时会把 stdout 写入 `cases[].message`，所以“答案错误时一般为 null”对 checker 题不成立。

**建议**：把 21 行改成“判题器编译/准备失败时可能有值”；27 行改成“内置文本比对 WA 一般为 null；checker 判定的 WA 可能带说明”。

### 3.8 架构文档代码结构漏掉独立的 `testcase/` 包

**位置**：`docs/server/01-architecture.md:71`

`problem/` 被描述为“含测试点”，但实际 `server/src/main/java/me/iynotuo/judge/testcase/` 是独立包，包含 `TestcaseRepository`、`FileSystemTestcaseRepository`、manifest、ZIP 和 SHA-256。`docs/server/README.md:42-43` 和 `docs/server/05-development.md:40` 已更新，只有架构文档没同步。

**建议**：在 01 的包列表中增加 `testcase/`，并把 `problem/` 的说明改为“testcase API 编排”。

### 3.9 “现有测试”表漏了 3 个测试类

**位置**：`docs/server/05-development.md:170-196`

表中未列出：

- `JudgeProtocolTest`（`judge-protocol`）
- `JudgeLeaseReaperTest`（`server/judge/service`）
- `SubmissionServiceTest`（`server/submission/service`）

这些测试文件都存在。`docs/server/README.md:159-176` 的“主要测试类”可以不求全，但 05 写的是“现有测试”，建议补上或改成“主要测试”。

### 3.10 默认管理员密码出现时缺少“首次使用后立即修改”提示

**位置**：

- `docs/server/02-database.md:12`：`初始管理员（admin / admin123456）`
- `docs/server/06-isolate.md:470`：自测命令中的 `"password":"admin123456"`

规范 §4.5 要求默认账号或初始密码只能作为首次启动示例出现，并且必须同时提示“首次使用后立即修改”。`docs/server/README.md:94`、`docs/server/04-deployment.md:44`、根 `README.md:31` 都有提示，但上面两处没有。

**建议**：在 02 的表格下方和 06 的示例前补一句提示，或把 06 的示例改成 `<admin-password>` 占位符。

### 3.11 OpenAPI 静态端点没有文档入口

**代码事实**：`server/pom.xml` 把 `openapi/` 复制到 `static/openapi`，`SecurityConfig` 放行 `GET /openapi/**`，`OpenApiSpecificationTest` 还会请求 `/openapi/ioj-api-v1.json`。但 `docs/` 中没有说明这个端点、生成方式或 `openapi/ioj-api-v1.json` 的更新流程（只在测试表里出现过文件名）。

**建议**：在 `docs/api/README.md` 的“地址与请求格式”或 `docs/server/05-development.md` 的测试章节补一句：OpenAPI 文件随构建发布到 `/openapi/ioj-api-v1.json`，前端用 `openapi-typescript` 生成类型，改接口后运行 `OpenApiSpecificationTest` 并提交 `openapi/ioj-api-v1.json`。

## 4. `docs/client`：前端维护目录的规范提示

规范 §1.1 明确“`docs/client` 由前端负责人维护，后端无需介入”，因此以下问题不计入后端修复项，但全量检查确实存在：

| 位置 | 问题 | 规范 |
| --- | --- | --- |
| `docs/client/` | 缺少 `README.md` | §1.4 |
| `docs/client/RULES.md`、`TODO.md` | 文件名大写，仅 `README.md` 例外 | §2.1 |
| `docs/client/RULES.md`、`TODO.md` | 没有被任何 `README.md` 链接；`docs/README.md` 也未列出 | §1.4 |
| `docs/client/RULES.md:3,40`、`TODO.md:3` | `file:///Users/fallingsakura/...` 作者机器绝对路径，且指向未跟踪的全局文件 | §4.5、§1.5 |
| `docs/client/RULES.md:23` | `~/Library/pnpm/bin/pnpm` | §4.5（用户目录路径） |
| `docs/client/RULES.md:83` | `/opt/homebrew/bin/rsync` | §4.5（macOS 特定路径） |
| `docs/client/TODO.md:26` | 链接到 `client/.review/...`，该目录被 `client/.gitignore` 忽略 | §1.5、§4.5 |
| `docs/client/RULES.md:9` | 正文引用 `.review/`（即使不是链接） | §1.5 |
| `docs/client/*` | 开头缺少指向 `docs/README.md` 的“返回目录” | §3.2 |

机械检查结果为 13 BLOCK、4 WARN；另有 `~/Library` 和 `.review` 两处需人工判断。建议前端负责人补充 `docs/client/README.md`、把小写文件名改为 `rules.md` / `todo.md`、删除个人路径和 `.review` 引用，或在规范中明确 `docs/client` 不纳入统一索引。

## 5. 已核对通过的部分

以下内容与当前代码一致，未发现需要修改的问题：

- **协议 v5**：`ProtocolVersion.CURRENT = 5`；`docs/api/README.md`、`docs/api/judge/README.md`、`docs/api/judge/01-internal-api.md`、`docs/server/01-architecture.md`、`03-judge.md`、`04-deployment.md`、`07-judge-agent.md` 的版本号一致。
- **JudgeTask**：`problemId`、`testcaseRefs`（`id`、`ordinal`、`sha256`、`size`）与服务端 `JudgeTaskService.buildTask`、协议 DTO 一致；文档已删除整题 `bundleSha256` / `testcaseBundleUrl` 的当前描述。
- **testcase 文件仓库**：`manifest.json` 字段、随机正 `Long` id、随机 32 位十六进制 bundle 名、单个 ZIP 两个条目、逐 ZIP SHA-256、`problemId` 读写锁、临时文件 + 原子替换、`max(ordinal)+1`、`PUT` 重置 `1..N`、`deleteProblem` 清理目录，均与 `FileSystemTestcaseRepository` 一致。
- **testcase 下载接口**：`GET /internal/judge/tasks/{submissionId}/testcases/{testcaseId}?claimToken=&sha256=`、`Content-Type: application/zip`、`Content-Disposition`、`Cache-Control: no-store`、`409` 条件与 `JudgeTaskService.testcaseBundle` 一致。
- **Agent 缓存**：按 `problemId + testcaseId`、`.zip` / `.sha256`、哈希校验、临时文件、原子替换、mtime LRU、`max-bytes`、POSIX 权限、禁用/目录不可用时逐个下载，均与 `TestcaseCache` 一致。
- **租约与结果**：`claim_token` fencing、`lease_expires_at > now` 续租、`<= now` 回收、`max-attempts`、`accepted_count`、重复结果幂等、旧 token 409，均与 `JudgeTaskService` / `JudgeResultService` / `JudgeLeaseReaper` 一致。
- **服务端配置**：`IOJ_TESTCASE_ROOT`、`IOJ_PROBLEM_*`、`IOJ_SUBMISSION_MAX_CODE_LENGTH`、`IOJ_JUDGE_*`、`IOJ_MAIL_*`、`IOJ_EMAIL_CODE_*`、`IOJ_CAPTCHA_*` 的默认值与 `server/src/main/resources/application.yaml` 一致。
- **Agent 配置**：`IOJ_JUDGE_*`、`IOJ_TESTCASE_CACHE_*`、`IOJ_ISOLATE_*` 的默认值与 `judge-agent/src/main/resources/application.yaml` 一致；`heartbeat-tick-ms` 虽不在 `AgentProperties` 字段中，但由 `@Scheduled` 直接读取，文档的默认值描述仍然有效。
- **注册接口**：`RegisterResponse` 扁平结构、`token` / `tokenType` / `expiresIn`、`last_login_at`、`OpenAPI` 的 `ApiResponseRegisterResponse` 与代码一致；01-auth 和前端 README 已同步（仅通用约定漏改）。
- **API 契约**：题目、Catalog、testcase、提交、管理后台、判题 key/节点的端点、字段、权限、分页和主要错误码与 Controller/DTO/Service 一致。
- **数据库**：`schema.sql` 的表、列、外键行为、索引、枚举与 02-database 一致；`judge_key_id` 的 `SET NULL`、`judge_nodes` 的 `CASCADE`、testcase 不在数据库等描述正确。
- **链接与结构**：除 `docs/client` 外，机械检查未发现标题层级、表格列数、代码块语言、相对链接或锚点错误。

## 6. 建议修复顺序

1. 先改 `docs/api/README.md:33`（P1，认证契约）。
2. 再清理测试数据迁移残留：`01-architecture.md:195`、`04-deployment.md:51,115-117`、`server/README.md:245`、`06-reference.md:66`。
3. 修正实现说明：`05-development.md:248`、`03-judge.md:92`、`05-development.md:146`、`server/README.md:17`。
4. 最后处理 P3 细节和 `docs/client` 的前端侧规范问题。

## 7. 检查边界

- 本次只检查文档，没有修改 `docs/`、`server/`、`judge-*` 或 `openapi/`。
- 未使用任何被 `.gitignore` 忽略的文件作为文档依据；`server/src/main/resources/application-deployment.yml` 等未跟踪 profile 未参与结论。
- 机械检查中的 2 条凭据 WARN 是 `docs/server/04-deployment.md:541,557` 的 `your_password` 占位示例，属于误报。
