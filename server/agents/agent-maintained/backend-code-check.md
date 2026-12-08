# 后端代码检查报告（2026-12-08 死锁专项复检）

- 检查日期：2026-12-08
- 检查范围：`server`、`judge-protocol`、`judge-core`、`judge-agent`
- 检查基线：当前工作区。本轮代码包含未提交的判题调度重构（`JudgeTaskClaimer`、`PendingSubmissionQueue`、`PendingSubmissionRecovery`、`JudgeTaskRequeuer` 等）；本次检查未修改任何源码、配置或测试。
- 数据库：MySQL 8.4.11，`ioj_check`，库/连接/表的 collation 均为 `utf8mb4_0900_ai_ci`（已按本轮要求重建表）。
- 隔离级别：服务端未显式设置，MySQL 默认 **REPEATABLE READ**；死锁测试均在此默认级别下进行。
- 结论：**旧 claim 批量 `SELECT ... FOR UPDATE` 死锁已修复**，8 Agent 并发领取 2300 个任务为 0 错误、0 重复领取。**但“ACCEPTED 结果回报 vs 删除题目”仍存在稳定死锁：20 轮中 19 轮结果回报返回 500**，这是本轮最需要处理的死锁问题。

## 0. 结论摘要

| 级别 | 数量 | 主要问题 |
| --- | ---: | --- |
| P0 | 2 | ACCEPTED 结果回报与删除题目死锁；部署配置中的疑似真实凭据 |
| P1 | 2 | 验证码尝试次数并发绕过 + Hikari 连接池耗尽；测试点上传无请求体上限、内存放大 |
| P2 | 10 | 同一 key 更换 nodeId 返回 500、分页整数溢出、`judge_message` 溢出、事件队列无周期对账、协议版本未校验、跨 key 结果可写、负数指标、key 删除历史引用大更新、OpenAPI 契约缺口、catalog 代码仍依赖排序规则 |
| P3 | 11 | claim 延迟/吞吐权衡、每次 claim 都更新 node、队列无界、调度线程池 1、Agent 心跳串行、CI 未覆盖 judge 模块等 |

### 死锁专项结论

| 场景 | 本轮结果 | 判断 |
| --- | --- | --- |
| 旧版 8 Agent 批量 claim | 上一轮 431 次 claim 中 67 次 500（15.5%） | 旧问题 |
| 新版 8 Agent claim（2300 任务） | **0 次 claim 500，0 重复领取** | **已修复** |
| 删除 judge key vs claim（含 20k 历史引用） | 0 次 claim 500；删除 166ms | **已修复/未复现** |
| 删除题目 vs claim（5 轮） | 0 次 claim 500 | **已修复/未复现** |
| ACCEPTED 结果回报 vs 删除题目 | **19/20 结果回报 500** | **仍存在，P0** |
| WRONG_ANSWER 结果回报 vs 删除题目 | 0/10 结果回报 500 | 对照实验，确认与 `accepted_count` 更新有关 |
| reaper/release 后重新 claim | 正常 | 通过 |
| 启动恢复 2000 条 PENDING | 正常入队 | 通过 |

## 1. 本轮构建与测试基线

```bash
./mvnw -B verify
```

| 模块 | 测试数 | 结果 |
| --- | ---: | --- |
| judge-protocol | 5 | 通过 |
| judge-core | 20 | 通过 |
| judge-agent | 18 | 通过 |
| server | 50 | 通过 49，跳过 1 |
| **合计** | **93** | **92 通过，1 跳过** |

跳过的测试是新增的 `MySqlClaimConcurrencyIntegrationTest`：

```text
Could not find a valid D| 删除 judge key vs claim（含 20k 历史引用） | 0 次 claim 500；删除 166ms | **已修复/未复现** |
ocker environment
Tests run: 1, Failures: 0, Errors: 0, Skipped: 1
```

本机没有 Docker，所以 Testcontainers 测试被跳过；本轮使用真实 MySQL 8.4.11 手工复现了 claim 并发，并额外覆盖了 Testcontainers 测试没有覆盖的“结果回报 vs 删除题目”路径。建议 CI 保留 Docker，并增加后者的回归测试。

## 2. P0 问题

### P0-1 ACCEPTED 结果回报与删除题目死锁

**状态：已复现，20 轮中 19 轮结果回报 500。**

**测试方法**

每轮：

1. 创建一道带 1 个测试点的题目；
2. 提交代码并用一个 Agent claim；
3. 同时执行：
   - Agent 回报 `ACCEPTED` 结果（包含 1 个 ACCEPTED case）；
   - 题目作者删除该题目；
4. 记录两个请求的 HTTP 状态。

**结果**

| 轮次 | 结果回报 | 删除题目 |
| ---: | --- | --- |
| 1 | 404（题目已删除） | 200 |
| 2-20 | **500（服务器内部错误）** | 200 |

```text
19/20 result = (500, 1500)
20/20 delete = (200, 0)
```

服务端异常：

```text
org.springframework.dao.DeadlockLoserDataAccessException
Deadlock found when trying to get lock; try restarting transaction
### SQL:
UPDATE problems SET accepted_count = accepted_count + 1 WHERE id = ?
```

**对照实验**

把结果状态改为 `WRONG_ANSWER`（不执行 `increaseAcceptedCount`）后重复 10 轮：

```text
result: 9 × 409, 1 × 404
delete: 10 × 200
0 次 500
```

这确认死锁不是 `DELETE` 本身或 claim 路径，而是 **ACCEPTED 结果在持有 submission 行锁后更新 problem 行** 与 **删除题目在持有 problem 行锁后级联删除 submission 行** 的锁顺序相反。

**根因**

`JudgeResultService.apply`（`server/src/main/java/me/iynotuo/judge/judge/service/JudgeResultService.java`）：

1. `:68` `submissionMapper.findByIdForUpdate(submissionId)` 先锁 submission 行；
2. `:103` `submissionCaseWriter.replace(...)` 写逐测试点结果；
3. `:104-106` `problemMapper.increaseAcceptedCount(problemId)` 再锁 problem 行。

`ProblemService.delete`（`server/src/main/java/me/iynotuo/judge/problem/service/ProblemService.java:123-132`）：

1. `problemMapper.deleteById(id)` 先锁 problem 行；
2. `submissions.problem_id` 的 `ON DELETE CASCADE`（`server/src/main/resources/db/schema.sql:183`）级联删除 submission 行；
3. 提交事务后才删除 testcase 文件。

两个事务的锁顺序：

```text
结果回报：submission → problem
删除题目：problem → submissions
```

因此形成经典的 ABBA 死锁；MySQL 回滚其中一个事务，当前结果回报路径没有重试，直接返回 500。

**修复建议**

- 删除题目改为**软删除/异步清理**：先标记 `deleted_at`/`HIDDEN` 并提交，再由后台任务分批删除 submissions/testcase；不要在单个事务中同时持有 problem 行锁并级联删除大量 submission。
- 或者把删除题目拆成两个事务：
  1. 先标记题目不可用（提交）；
  2. 再删除 submissions/题目（不持有 problem 行锁时做级联）。
- 如果保留当前同步删除，则结果回报路径必须统一锁顺序（先 problem 后 submission）并重新校验 claim，或对 `DeadlockLoserDataAccessException` 做有限重试；但“删除题目”仍会与结果回报争用，建议优先采用异步清理。
- 增加“ACCEPTED 结果回报 vs 删除题目”的 MySQL 集成测试；当前 `MySqlClaimConcurrencyIntegrationTest` 只测 claim，不覆盖该路径。

### P0-2 部署配置中包含疑似真实凭据

**状态：静态确认，未修改。**

- `server/src/main/resources/application-deployment.yml:35`
  `spring.mail.password` 默认值是一个看起来可用的 16 位邮箱授权码；
- 同文件 `:63`
  `ioj.jwt.secret` 默认值是一个固定 64 字节 JWT 密钥；
- `server/src/main/resources/application.yaml:61`
  默认 JWT 密钥为 `ioj-development-secret-key-please-change-me`。

影响与建议同上一轮：任何能读仓库的人都能获得这些默认值；如果部署时忘记覆盖，JWT 可被伪造、SMTP 账号可能被直接使用。建议立即轮换、删除默认值、改为启动时强制外部注入，并检查 git 历史。

## 3. P1 问题

### P1-1 验证码尝试次数并发绕过 + Hikari 连接池耗尽

**状态：已复现（2026-12-08 当前代码）。**

**尝试次数绕过**

- 配置：CAPTCHA `max-attempts=3`；
- 对同一张 CAPTCHA 并发提交 10 个错误答案：

```text
7 次返回“图形验证码错误，还可尝试 2 次”
3 次返回 500
数据库 attempts = 7（大于 3）
```

- 同一模式对邮箱验证码也成立：10 个并发错误注册中，邮箱验证码 `attempts` 可超过 5；本轮由于连接池先被耗尽，10 个注册全部 500，`attempts` 停在 0，但代码路径与 CAPTCHA 相同。

根因：

- `CaptchaService.verifyAndConsume`（`:97-139`）和 `EmailCodeService.verify`（`:169-203`）先读取 `attempts`，再通过 `CaptchaAttemptRecorder` / `EmailCodeAttemptRecorder` 的 `REQUIRES_NEW` 执行 `attempts = attempts + 1`；
- 读和写不在同一锁/事务里，所有并发请求基于旧快照计算 `remaining`/`invalidate`；
- `incrementAttempts` 没有 `WHERE attempts < max` 条件。

**连接池耗尽**

- Hikari：`maximum-pool-size: 10`、`connection-timeout: 5000`（`application.yaml:16-19`）；
- `UserService.login/register/resetPassword` 是 `@Transactional`（`UserService.java:56,97,165`），内部调用 `REQUIRES_NEW`；
- 10 路并发错误登录/注册即可占满连接池，出现：

```text
org.springframework.transaction.CannotCreateTransactionException:
Could not open JDBC Connection for transaction
Caused by: java.sql.SQLTransientConnectionException:
Connection is not available, request timed out after 5000ms
```

本轮日志中 13 次 `CannotCreateTransactionException`：3 次来自 CAPTCHA 登录，10 次来自并发注册。

**建议**

- 把“读取 + 校验 + 计数 + 失效”做成单条原子 SQL，例如：
  `UPDATE ... SET attempts = attempts + 1, expires_at = IF(attempts + 1 >= ?, NOW(), expires_at) WHERE id = ? AND consumed_at IS NULL AND attempts < ?`
  再根据 affected rows 决定是否继续；
- 不要把 `REQUIRES_NEW` 嵌套在已持有业务连接的 `@Transactional` 方法中；把验证阶段和写入阶段拆开，验证阶段使用单连接/单事务；
- 对登录、注册、找回密码增加按 IP/账号的独立限流；
- 连接池扩容只能缓解，不能替代事务重构。

### P1-2 测试点上传无请求体上限，内存放大约 5 倍

**状态：已复现（当前代码）。**

`PUT /api/v1/problems/{id}/testcases` 接受 `List<TestcaseRequest>`；`max-testcases=100`、单字段 4MB（默认），理论单请求体最大 800MB。

本轮实测：

| 请求体 | 结果 | 服务端 RSS |
| ---: | --- | ---: |
| 50 个测试点 × 1MB 输入 + 1MB 输出 = 100MB | 200，0.8s | 468MB → 956MB（+488MB） |

原因：

- Spring/Tomcat 没有配置 JSON 请求体上限；
- Jackson 先把整个数组解析成 `String`；
- `TestcaseService.validate` 对每个字段执行 `getBytes(UTF_8)`，额外复制；
- 之后还要写 ZIP、计算 SHA-256、构建 manifest。

建议：配置全局请求体上限、测试点上传改流式/分片、减少 `getBytes` 副本、增加用户级速率限制。

## 4. P2 问题

### P2-1 同一 key 更换 nodeId 时 claim 返回 500

**状态：已复现。**

`judge_nodes.key_id` 有唯一约束（`schema.sql:65-66`），但 `JudgeNodeService.ensureNode` 先按 `nodeId` 查，再插入：

- 同一个 key 已经注册了 node A；
- Agent 用同一个 key 但新的 node B 发 claim；
- `ensureNode` 找不到 node B，插入时撞 `uk_judge_nodes_key`，返回 500。

实测：

```text
same key new node claim: HTTP 500, code 1500
same node claim: HTTP 200
日志：Duplicate entry '54' for key 'judge_nodes.uk_judge_nodes_key'
```

正常 Agent 应保持 nodeId 稳定；但更换 `IOJ_JUDGE_NODE_ID` 是常见运维操作，服务端应返回 409/400 并提示“key 已绑定其他 node”，而不是 500。建议捕获 `DuplicateKeyException`，或按 `key_id` 查询现有 node 并校验。

### P2-2 分页参数整数溢出导致 500

**状态：已复现。**

`PageQuery.offset()`（`server/src/main/java/me/iynotuo/judge/common/api/PageQuery.java:23-24`）返回 `int`：

```java
return (page - 1) * size;
```

`GET /api/v1/submissions?page=2147483647&size=100` 和 `/api/v1/catalog?page=2147483647&size=100` 均返回 500，日志出现 `OFFSET -200` 的 SQL 语法错误。建议改为 `long` 或对 `page` 做上限裁剪。

### P2-3 `judge_message` 的 TEXT 长度与截断逻辑不匹配

**状态：已复现。**

`schema.sql:173` 的 `judge_message` 是 `TEXT`（65,535 字节），但 `JudgeResultService.java:37` 的 `TEXT_LIMIT = 65_536` 按字符截断（`:87`）。提交 70,000 字符的 `judgeMessage`：

```text
HTTP 500
MysqlDataTruncation: Data too long for column 'judge_message' at row 1
```

建议改为 `MEDIUMTEXT`，或按 UTF-8 字节安全截断。

### P2-4 事件队列没有周期对账，直接 SQL/运维插入的 PENDING 不会入队

**状态：设计确认；API 路径已做压力验证。**

新调度器只从 `PendingSubmissionQueue` 取候选：

- `SubmissionService.submit` 发布 `SubmissionPendingEvent`，`PendingSubmissionListener` 在 `BEFORE_COMMIT` 入队；
- `PendingSubmissionRecovery` 只在应用启动时扫描 PENDING；
- 没有周期性 DB 对账。

因此：

- 直接 SQL 插入、数据导入、其他服务写入的 PENDING 行不会被 claim，直到下次重启；
- 如果队列因为某个 bug/异常丢失 id，PENDING 行会一直卡住到重启；
- 单机部署假设写在 `PendingSubmissionRecovery` 注释中；多实例需要共享队列/leader lock。

本轮 2000 条 API 提交 + 8 Agent 压测没有丢失 id（2000 claimed，PENDING=0，0 错误），但建议增加周期性对账（例如每 30s 扫描 PENDING id 与队列差集）或持久化 outbox，避免“只能靠重启恢复”。

### P2-5 `protocolVersion` 仍未校验

**状态：已复现。**

`JudgeTaskClaimRequest` 有 `protocolVersion`，`JudgeTaskService.claim` 没有读取。实测：

```text
POST /internal/judge/tasks/claim
{"nodeId":"proto-new-node","maxTasks":1,"languages":[...],"protocolVersion":1}
HTTP 200，返回任务
```

服务端 bootstrap 会返回当前协议版本，Agent 启动时会检查；但 claim 不应依赖客户端自觉。建议在 claim 时拒绝不兼容版本（409/400）。

### P2-6 跨 key 可回报结果、负数指标可写入

**状态：已复现。**

- Agent A 领取任务后，Agent B 使用同一个 `claimToken` 回报结果：HTTP 200，结果被接受；`JudgeResultService.apply` 接收 `keyId` 但只用于日志，没有校验 `submission.judge_key_id == keyId`。
- `timeUsedMs=-5, memoryUsedKb=-10` 的 ACCEPTED 结果被接受并写入数据库；`validateCases` 只校验逐测试点数值，没有校验总体字段。
- case ordinal 只校验 `>0` 和重复，没有校验不超过题目测试点数量。

建议：结果回报绑定 key id，校验总体时间/内存非负，按 claim 时的 testcase 数量校验 ordinal。

### P2-7 删除 judge key 会批量更新历史 submission

**状态：已复现。**

`schema.sql:185` 的 `judge_key_id` 使用 `ON DELETE SET NULL`，而结果回报不会清空该列。实测 20,000 条历史引用 + 活跃 claim：

```text
delete key: HTTP 200, 166ms
claim 500: 0
```

当前规模可接受，但历史提交达到数十万时，删除 key 会形成长事务并锁大量 submissions 行。建议改为禁用 key（软删除），或异步批量清理历史归属。

### P2-8 OpenAPI 契约仍不完备

**状态：已确认（`mvn verify` 的 OpenAPI 漂移测试通过，但语义缺口仍在）。**

当前 `openapi/ioj-api-v1.json`：

- 47 个 operation，**0 个 `summary`/`description`**；
- `components.securitySchemes` 为空，所有 operation 都没有 `security`；
- 响应只有 `200` + `default`，没有 400/401/403/404/409/429/503；
- `default` 错误 schema 只有 `code`、`message`，实际错误体还有 `data: null`；
- `ProblemSaveRequest.difficulty` 仍包含 `UNKNOWN`，但服务端拒绝；
- `UpdateProblemStatusRequest.status` 仍包含 `DRAFT`/`PENDING_REVIEW`，但服务端只接受 `PUBLISHED`/`HIDDEN`；
- `@NotBlank` 仍没有体现为 `minLength:1`（title/description/account/email/nickname 等）。

相关代码：`OpenApiConfig.java`、`OpenApiSpecificationTest.java:39-45`、`ProblemSaveRequest.java:23-28`、`UpdateProblemStatusRequest.java:9`。建议定义 Bearer security scheme、错误响应组件、`@Operation`/`@Parameter`/`@Schema`，并修正枚举/最小长度。

### P2-9 catalog 代码仍依赖数据库排序规则

**状态：当前环境通过，代码仍有隐患。**

本轮数据库/连接/表均为 `utf8mb4_0900_ai_ci`，`GET /api/v1/catalog` 返回 200；但 `CatalogMapper.xml:22/28/97` 仍使用：

```sql
CAST(NULL AS CHAR(32))
CAST(NULL AS CHAR(512))
```

这些 CAST 使用连接排序规则。上一轮在 `utf8mb4_general_ci` 表 + 默认连接排序规则下复现过：

```text
Illegal mix of collations for operation 'UNION'
HTTP 500
```

也就是说，当前只是**通过数据库配置规避**；如果按 `docs/server/04-deployment.md` 使用 `utf8mb4_general_ci`，或连接排序规则与表不一致，catalog 会再次 500。建议把 CAST 改成普通 `NULL AS ...`，并增加 MySQL catalog 集成测试。

### P2-10 旧 claim 死锁已修复，但 claim 延迟/吞吐有代价

**状态：已复现（新架构）。**

8 Agent、2000 条 SQL PENDING + 300 条 API 提交、默认 REPEATABLE READ、batch 10：

```text
完成 2300，claim 500 = 0，重复领取 = 0
claim p50 170.2ms / p95 233.3ms / p99 353.2ms
result p50 83.9ms / p95 106.5ms
submit p50 88.1ms / p95 109.0ms
总耗时 33.7s（约 68 任务/s）
```

claim-only（382 个任务、8 Agent、无结果回报）：

```text
2184 次 claim 调用，382 个任务，0 错误
p50 4.2ms，p99 206.5ms
```

旧架构上一轮约 80 任务/s、claim p50 24ms；新架构用单任务事务换掉了 gap lock 死锁，但每批 10 个任务产生约 10 次事务提交，满负载下 claim 延迟明显上升。俱乐部规模可接受；如果追求高吞吐，可考虑批量 CAS/减少提交次数，但要保留 `SKIP LOCKED`/单行 CAS 的死锁安全性。

## 5. P3 与可维护性

- `JudgeNodeService.ensureNode` 在每次 claim 都执行一次写事务；空轮询也会更新 `judge_nodes`，8 Agent 高频轮询时是额外写入。可缓存节点状态/降低更新频率。
- `PendingSubmissionQueue` 使用 `ConcurrentSkipListSet`，无界；大量积压时占用内存。可增加上限/监控。
- `PendingSubmissionRecovery` 在启动时逐条处理过期租约，单条异常会中止整个恢复（外层只 catch 一次）；`failPendingOverAttempts` 更新 0 行时该 PENDING id 不会入队，可能留到下次重启。
- `JudgeLeaseReaper` 的 `findExpiredLeases` 没有 `LIMIT`/分页，大规模过期租约时一次加载全部；可参考 recovery 的 batch 方式。
- 服务端 `@EnableScheduling` 未配置线程池大小，reaper、节点离线、验证码清理共用一个调度线程；大量租约回收会阻塞其他任务。
- Agent 侧 `AgentRunner.heartbeat()` 在单线程上串行发节点心跳和所有任务心跳，任意 HTTP 慢请求会延迟其他任务心跳；建议异步/并行。
- `IsolateSandbox.execProcess` 在中断时只退出等待，没有 `destroyForcibly` 子进程；`shutdownNow` 可能留下 isolate 进程。
- 判题工作目录和 `SandboxFiles.createDir` 使用 777；共享判题机上其他本地用户可读源码/期望输出，建议 770 + 专用 group。
- `runWrapper` 仍是死配置（`ServerJudgeProperties.java:64`、`JudgeProperties.java:73`）；`SubmissionCaseMapper.xml` 的 `VALUES()` 在 MySQL 8.0.20+ 已弃用。
- `.github/workflows/deploy-server.yml:81` 仍是 `./mvnw -B -pl server -am clean verify`，不会运行 judge-core/judge-agent 的 38 个测试；新增的 Testcontainers 测试也需要 Docker。
- 现有 H2 测试不能覆盖 MySQL 排序规则/行锁行为；本轮新增的 `MySqlClaimConcurrencyIntegrationTest` 是正确方向，但本机无 Docker 时被跳过，且只覆盖 claim，不覆盖结果回报 vs 删除题目。

## 6. 已验证正常的行为

- 旧版 claim 死锁修复有效：8 Agent、2300 任务，0 claim 500、0 重复领取、2300 条 ACCEPTED。
- claim-only 382 个任务，0 错误、0 重复。
- 删除 judge key vs claim（5 轮、8 key）0 次 500；20k 历史引用 + 活跃 claim，删除 166ms、0 次 claim 500。
- 删除题目 vs claim（5 轮、300 条提交/轮）0 次 claim 500；删除 21-258ms。
- ACCEPTED 结果 vs 删除题目：仍失败（P0-1）；WRONG_ANSWER 对照 0/10 500。
- reaper 将过期租约改回 PENDING 并可再次 claim；release 后可再次 claim。
- 启动恢复 2000 条 PENDING 成功入队；2000 条 API 提交 + 8 Agent 压测无 PENDING 遗留。
- 当前 0900 collation 下 `GET /catalo通过数据库配置规避g` 200；上一轮 general_ci 下 1271 的复现仍说明代码有环境依赖。
- `mvn verify` 92 通过、1 跳过；OpenAPI 漂移测试通过。
- 鉴权隔离（隐藏题目/测试点/checker、提交详情脱敏）上一轮已验证，本轮代码未改动相关路径。

## 7. 复现与环境

### 构建

```bash
./mvnw -B verify
```

### 服务端（本轮）

```bash
IOJ_DB_HOST=127.0.0.1 IOJ_DB_PORT=3306 IOJ_DB_NAME=ioj_check \
IOJ_DB_USER=ioj_check IOJ_DB_PASSWORD='<password>' \
IOJ_JWT_SECRET='<secret>' \
IOJ_TESTCASE_ROOT=/tmp/opencode/ioj-check/testcases \
IOJ_CAPTCHA_ENABLED=false IOJ_EMAIL_CODE_ENABLED=false \
IOJ_JUDGE_LEASE_SECONDS=300 IOJ_JUDGE_REAPER_INTERVAL_MS=1000 \
java -jar server/target/server-0.0.1-SNAPSHOT.jar --server.port=18081
```

默认 REPEATABLE READ；未设置 `connectionCollation`，数据库/表均为 `utf8mb4_0900_ai_ci`。

### 关键证据

- `/tmp/opencode/ioj-check/logs/mvn-verify-rerun.log`：92 通过、1 跳过。
- `/tmp/opencode/ioj-check/logs/server-rerun.log`：catalog 200、启动恢复。
- `/tmp/opencode/ioj-check/logs/server-stress.log`：新版 claim 2300 任务，0 错误、0 重复。
- `/tmp/opencode/ioj-check/logs/server-problemdel.log`：结果回报 vs 删除题目 19/20 500、`judge_message` 500、分页 500、key/node duplicate。
- `/tmp/opencode/ioj-check/logs/server-auth.log`：CAPTCHA/邮箱验证码并发、连接池耗尽。
- `/tmp/opencode/ioj-check/scripts/`：本轮复现脚本（未提交）。
- 测试库 `ioj_check` 仍保留本轮测试数据；server 和 agent 已停止。清理：

```sql
DROP DATABASE IF EXISTS ioj_check;
DROP USER IF EXISTS 'ioj_check'@'localhost';
DROP USER IF EXISTS 'ioj_check'@'127.0.0.1';
```

本次检查只写入了本报告，没有修改源码、配置或测试文件。
