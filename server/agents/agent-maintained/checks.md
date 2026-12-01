# 后端代码检查报告

- 检查日期：2026-12-01
- 检查范围：`server`、`judge-protocol`、`judge-core`、`judge-agent` 的全部主代码、Mapper XML、`db/schema.sql`、配置文件和现有测试；不包含 `client` 与 `docs`。
- 检查方式：
  1. 全量静态阅读（Java、MyBatis XML、SQL、YAML）；
  2. Maven 单元测试与集成测试；
  3. 基于 H2 内存库的短时并发/边界测试（每次执行均控制在 60 秒以内）。
- 环境限制：本机没有可用的生产 MySQL 账号，也没有 Isolate/SMTP 生产环境；并发测试使用 H2 MySQL 模式，不能完全代表 MySQL/InnoDB 的锁、隔离级别和 `TEXT` 字节限制。涉及 MySQL 特有行为的结论已标注为“静态分析”。

## 一、结论摘要

| 编号 | 级别 | 问题 | 状态 |
| --- | --- | --- | --- |
| C-01 | 严重 | 构建产物携带未跟踪配置中的判题 key、SMTP 密码和 JWT 回退密钥 | 已确认（检查了当前 jar） |
| C-02 | 严重 | 事务内 `REQUIRES_NEW` 造成数据库连接池自锁 | 已复现（20 并发错误验证码注册，13 个 500） |
| H-01 | 高 | `PageQuery` 的 `offset` 整数溢出导致分页 500 | 已复现（3 个列表接口） |
| H-02 | 高 | 并发新增测试点 `ordinal` 竞争导致 500 | 已复现（20 并发，7 个 500） |
| H-03 | 高 | 请求体没有大小上限，测试点和 bundle 全量进内存 | 静态分析 + 配置核对 |
| H-04 | 高 | Catalog 每次请求全量 UNION + 排序，`count` 再跑一遍 | 静态分析，需大数据量基准 |
| H-05 | 高 | 测试数据变更与 claim/下载并发时 bundle 哈希不一致 | 静态分析 |
| M-01 | 中 | `judge_message` 按字符截断，但 MySQL `TEXT` 上限是字节 | 静态分析 |
| M-02 | 中 | 题目删除与 claim/结果写入的锁顺序相反，仍有死锁可能 | 静态分析，需 MySQL 验证 |
| M-03 | 中 | 租约回收一次加载全部过期任务，没有批量上限 | 静态分析 |
| M-04 | 中 | 账号枚举面、认证/提交接口缺少限流 | 静态分析 + 现有代码路径 |
| M-05 | 中 | 无条件信任 `X-Forwarded-For` 会绕过按 IP 的 CAPTCHA 限额 | 配置核对 |
| M-06 | 中 | `/meta/tags`、`/meta/scopes` 每次请求执行关联计数查询，无缓存 | 静态分析 |
| M-07 | 中 | claim 查询缺少 `(status, language, id)` 索引，`FOR UPDATE` 可能锁住被跳过的行 | 静态分析 |
| M-08 | 中 | `CHECKER_ERROR` 的协议注释说“应重试”，服务端按终态处理 | 静态分析 |
| L-01 | 低 | 默认管理员口令、默认 JWT 密钥等初始化/回退值 | 配置核对 |
| L-02 | 低 | 锁表/取消标记等小型内存泄漏与竞态 | 静态分析 |
| L-03 | 低 | 未使用字段/方法、Javadoc 与实现不一致 | 静态分析 |
| L-04 | 低 | 公开提交列表可能暴露已下架题目的标题 | 静态分析 |
| L-05 | 低 | 仅 H2 测试，没有 MySQL/Testcontainers 并发测试 | 测试覆盖检查 |

所有现有自动化测试均通过；上述问题主要是边界、并发、配置和容量方面的风险，不是现有测试失败。

## 二、严重问题

### C-01 构建产物携带未跟踪配置中的真实凭据

**位置**

- `judge-agent/src/main/resources/application-test.yml`（被 `judge-agent/.gitignore` 忽略，未纳入 Git）第 12 行：`ioj.agent.key` 有明文默认值；同文件第 11 行的 `server-url` 指向生产域名，看起来是真实节点配置。
- `server/src/main/resources/application-deployment.yml`（被 `server/.gitignore` 忽略，未纳入 Git）第 35、63 行：SMTP 密码与 JWT secret 有硬编码回退值。
- 当前构建产物中已经包含这些文件：
  - `judge-agent/target/judge-agent-0.0.1-SNAPSHOT.jar` → `BOOT-INF/classes/application-test.yml`
  - `server/target/server-0.0.1-SNAPSHOT.jar` → `BOOT-INF/classes/application-deployment.yml`

**验证**

```text
$ git check-ignore -v server/src/main/resources/application-deployment.yml judge-agent/src/main/resources/application-test.yml
server/.gitignore:7:src/main/resources/application-deployment.yml ...
judge-agent/.gitignore:2:src/main/resources/application-test.yml ...

$ unzip -l judge-agent/target/judge-agent-0.0.1-SNAPSHOT.jar | grep application
BOOT-INF/classes/application-test.yml
...
$ unzip -l server/target/server-0.0.1-SNAPSHOT.jar | grep application
BOOT-INF/classes/application-deployment.yml
```

为避免二次泄露，本文不记录 key、密码和 secret 的具体值。

**影响**

- 拿到 `judge-agent` jar 的人可以直接使用其中的判题 key 领取任务、下载隐藏测试数据、上报判题结果。
- 拿到 `server` jar 的人可以伪造任意用户的 JWT（如果生产环境没有覆盖 `IOJ_JWT_SECRET`），并可使用其中的 SMTP 账号发信。
- `.gitignore` 只阻止提交到 Git，不会阻止 Maven `resources` 插件把文件复制进 `target/classes` 和 fat jar。`deploy-server.yml` 在部署机上执行 `mvn clean verify`，如果部署机保留了这个本地配置文件，jar 就会带上它。

**建议**

1. **立即轮换**当前 `application-test.yml` 中的判题 key，以及 `application-deployment.yml` 中出现的 SMTP 密码/JWT secret；轮换后检查历史 jar、备份和分发目录。
2. 移除所有 `:默认值` 形式的敏感配置；生产环境缺少 `IOJ_JWT_SECRET`、`IOJ_MAIL_PASSWORD` 时应启动失败，而不是使用回退值。
3. 把本地/生产配置移到仓库外的 `/etc/ioj/`，通过 `spring.config.additional-location` 或 `--spring.config.location` 加载。
4. 在 Maven `resources` 配置中排除 `application-deployment.yml`、`application-test.yml` 等本地文件；CI 使用干净 checkout，构建后执行一次 `unzip -l`/secret scan，确认 jar 中没有凭据。

### C-02 事务内 `REQUIRES_NEW` 造成数据库连接池自锁

**位置**

- `server/src/main/java/me/iynotuo/judge/user/service/UserService.java`
  - `register`：第 56 行 `@Transactional`
  - `login`：第 97 行 `@Transactional`
  - `resetPassword`：第 165 行 `@Transactional`
- `server/src/main/java/me/iynotuo/judge/captcha/CaptchaAttemptRecorder.java` 第 23、28 行：`@Transactional(propagation = REQUIRES_NEW)`
- `server/src/main/java/me/iynotuo/judge/user/service/EmailCodeAttemptRecorder.java` 第 35 行：`@Transactional(propagation = REQUIRES_NEW)`

**机制**

外层 `@Transactional` 在事务开始时已经从 Hikari 获取一个连接。随后调用的 `REQUIRES_NEW` 会挂起外层事务并再获取第二个连接。Hikari 配置为：

```yaml
# server/src/main/resources/application.yaml
hikari:
  maximum-pool-size: 10
  connection-timeout: 5000
```

当同时有 10 个登录/注册请求处在“外层事务等内层事务”的状态时，10 个连接全部被外层事务占住，内层事务等待 5 秒后超时，返回 500。登录成功路径也会调用 `CaptchaAttemptRecorder.markConsumed`（`REQUIRES_NEW`），因此不只是失败路径有风险。

**复现**

测试方式：H2 + 测试 profile，启动时覆盖 `ioj.email-code.enabled=true`、`ioj.email-code.max-attempts=100`，使用本地假 SMTP 接收一封验证码邮件，然后对同一邮箱并发发送 20 个“错误验证码”的注册请求（每个请求的用户名不同）。

结果：

```text
register wrong-code concurrent: {500: 13, 400: 7}, wall=5.11s
HikariPool-1 - Connection is not available, request timed out after 5000ms
(total=10, active=10, idle=0, waiting=9)
```

**影响**

- 10 个并发认证请求即可让连接池进入自锁，其他所有需要数据库的请求也一起 500。
- 登录成功路径（CAPTCHA 消费）和密码重置失败路径存在同一机制；本次测试因测试 profile 关闭 CAPTCHA，未单独复现登录成功路径，但代码路径相同。
- 这是“正常并发 + 错误输入”即可触发的可用性问题，不需要攻击者拥有特殊权限。

**建议**

1. 不要把 `REQUIRES_NEW` 放在持有外层事务的方法里。
2. `login` 不需要事务：先校验 CAPTCHA，再查用户、校验密码、更新 `last_login_at`、签发 token；`last_login_at` 的更新可以单独提交，失败也不影响登录。
3. `register` / `resetPassword` 把验证码校验放到事务外；只在“插入用户/更新密码 + consume 验证码”这一小段使用 `TransactionTemplate` 或独立的事务方法。
4. 如果确实需要独立的失败计数事务，使用独立的数据源/连接池，或把失败计数改成异步写入，不要让请求线程同时占用两个连接。
5. 增加一个并发测试：把 Hikari 池调小（例如 2），并发触发错误验证码，断言不会出现 `SQLTransientConnectionException`。

## 三、高优先级问题

### H-01 分页 `offset` 整数溢出导致 500

**位置**

- `server/src/main/java/me/iynotuo/judge/common/api/PageQuery.java` 第 23-25 行：

```java
public int offset() {
    return (page - 1) * size;
}
```

`page` 只限制了下界，没有上限；`(page - 1) * size` 使用 `int`，当 `page` 接近 `Integer.MAX_VALUE` 时会溢出成负数。

**复现**

先创建一条提交，然后请求：

```text
GET /api/v1/submissions?problemId=1&page=2147483647&size=100  -> 500
GET /api/v1/problems/mine?page=2147483647&size=100           -> 500
GET /api/v1/catalog?page=2147483647&size=100                 -> 500
```

日志：

```text
org.springframework.dao.DataIntegrityViolationException:
Invalid value "-200" for parameter "result OFFSET"
```

**影响**

任何匿名用户都可以用超大 `page` 触发 500 和错误日志；不会造成数据损坏，但会污染监控，并让列表接口的健壮性不符合预期。MySQL 下可能表现为 SQL 语法错误。

**建议**

- 给 `PageQuery` 增加最大页数（例如 1,000,000），或在 `offset()` 中用 `long` 计算并夹到 `Integer.MAX_VALUE`；
- 超出范围时返回 400 或空页，不要交给数据库；
- 为四个列表接口补一个边界测试。

### H-02 并发新增测试点 `ordinal` 竞争导致 500

**位置**

- `server/src/main/java/me/iynotuo/judge/problem/service/TestcaseService.java` 第 59-65 行：先 `countByProblemId`，再 `findMaxOrdinal(...) + 1`，然后插入。
- `server/src/main/resources/db/schema.sql` 第 117 行：`UNIQUE (problem_id, ordinal)`。

两个并发请求会读到同一个最大 ordinal，其中一个插入成功，另一个触发唯一键冲突，`GlobalExceptionHandler` 没有把 `DuplicateKeyException` 转成 409/400，最终 500。

**复现**

对同一题目并发发送 20 个 `POST /api/v1/problems/{id}/testcases`：

```text
concurrent add: {200: 13, 500: 7}
DuplicateKeyException: Unique index ... UK_TESTCASES_PROBLEM_ORDINAL ... (problem_id, ordinal)
```

**影响**

- 作者双击“添加测试点”或并行上传时会看到 500，且该次数据没有保存。
- 同样的竞态也会让 `max-testcases` 限制在并发下被突破。

**建议**

- 在 `add` 中先对 `problems` 行加锁（`SELECT ... FOR UPDATE`），再计算 `maxOrdinal`；或者用一条 `INSERT ... SELECT COALESCE(MAX(ordinal),0)+1` 并配合唯一键重试。
- 捕获 `DuplicateKeyException` 并重试一次/返回 409，而不是 500。
- 将测试点数量检查也放在同一锁内。
- 增加并发测试。

### H-03 请求体没有大小上限，测试数据与 bundle 全量进内存

**位置**

- `server/src/main/resources/application.yaml` 没有 JSON 请求体上限；Tomcat 的 `max-http-form-post-size` 只作用于表单，不限制 JSON。
- `server/src/main/java/me/iynotuo/judge/problem/service/TestcaseService.java`：
  - `replace` 第 83-105 行：整个 `List<TestcaseRequest>` 已反序列化后才逐条检查；
  - `validate` 第 118-128 行：对每条输入/输出调用 `getBytes(UTF_8)`，会额外分配字节数组。
- `server/src/main/java/me/iynotuo/judge/judge/service/JudgeTaskService.java`：
  - `buildTask` 第 158-167 行：把一道题的全部测试点加载成 `List<JudgeTestCase>` 再计算 ZIP 哈希；
  - `testcases` 第 200-216 行：把全部测试点加载成 List，再流式写 ZIP。
- 配置允许的上限：默认单条 4 MB，生产 profile 单条 10 MB；单题最多 100 条。

**影响**

- 一道生产配置的上限题可以产生约 100 × 10 MB × 2 = 2 GB 的请求/数据量；默认配置也有约 800 MB。
- 请求反序列化、`getBytes`、List 和 ZIP 中间数据会同时存在；多个判题机同时下载同一道大题的 bundle，会让服务端内存迅速上升。
- 这不是需要判题权限的攻击才能触发：题目作者可以合法上传大数据，判题 Agent 会合法下载。
- 当前 Hikari 只有 10 个连接，一次大 bundle 的 claim 还会长时间持有事务和连接。

**建议**

1. 在 Servlet Filter 中按 `Content-Length` 和实际读取字节数限制 JSON 请求体（例如 16-32 MB），超限返回 413/400。
2. 增加“单题测试点总字节数”限制，而不仅是单条限制。
3. `testcases` 接口改为从 JDBC `ResultSet` 直接流式写入 `ZipOutputStream`，不要在内存里构造 `List<JudgeTestCase>`。
4. bundle 哈希也改为流式计算，或异步预计算；不要在 claim 事务中加载全部测试点。
5. 对同一道题的 bundle 生成/下载加并发限制或本地磁盘缓存。

### H-04 Catalog 每次请求全量 UNION + 排序，`count` 再跑一遍

**位置**

- `server/src/main/resources/mapper/CatalogMapper.xml` 第 18-147 行：`unionBody` 把本地题和外部题 UNION ALL。
- 第 149-196 行：`findPage` 在派生表外 `ORDER BY`、`LIMIT/OFFSET`；`count` 再次执行同一个 `unionBody`。

**问题**

- 派生表包含全部 `PUBLISHED` 本地题和全部外部题，外层再按混合字段排序；MySQL 通常需要先物化整个 UNION 结果，再 filesort，最后取一页。
- `count` 和 `findPage` 各执行一次，等于一次页面请求做两遍全量扫描/聚合。
- `title LIKE '%keyword%'` 无法使用普通索引。
- 该接口是公开 GET，没有缓存或限流。

**影响**

数据量到达数千到数万道题后，公开目录页可能成为最慢、最容易打满连接池的接口；在并发目录请求下，10 个数据库连接和 30 秒 statement timeout 会放大问题。本次 H2 小数据量压测（200 并发，0.17 s）不能代表生产数据量。

**建议**

- 分别对本地题和外部题做索引友好的分页查询，再在应用层归并；或维护一张物化的 `catalog_items` 表/Search 索引。
- 缓存总数和热门筛选结果；至少给 `/catalog` 和 `/meta/*` 加短 TTL 缓存。
- 用生产规模数据（建议 1 万题以上）做 `EXPLAIN` 和 p95 基准，而不是只用 H2。
- 关键词搜索如需保留，考虑前缀索引或全文索引，避免前置 `%`。

### H-05 测试数据变更与 claim/下载并发时 bundle 哈希不一致

**位置**

- `JudgeTaskService.buildTask` 第 153-170 行：先读 bundle 缓存/测试点，计算 `bundleSha256`，再返回 task。
- `JudgeTaskService.testcases` 第 200-216 行：下载时重新读取当前测试点。
- `judge-agent/src/main/java/me/iynotuo/judge/agent/TestcaseCache.java` 第 123-127 行：下载后重新计算 SHA-256，与 task 中的 `bundleSha256` 比较，不一致就抛异常。
- `AgentRunner.execute` 第 190-203 行：异常最终上报 `SYSTEM_ERROR`。

**并发时序**

1. claim 读到测试数据 T1，计算 H1；
2. 作者提交 `PUT /problems/{id}/testcases`，测试数据变成 T2，并清空缓存；
3. Agent 下载 `/internal/judge/tasks/{id}/testcases`，服务端返回 T2；
4. Agent 计算 T2 的哈希，不等于 H1，抛异常并上报 `SYSTEM_ERROR`。

另外，`TestcaseBundleHashService.getOrCompute` 在锁内只比较版本；如果版本已变化，它返回的是“旧测试数据算出的 hash”，但没有让调用方重新加载数据，这个 hash 仍可能和后续下载内容不一致。

**影响**

作者在比赛/评测过程中修测试数据，会让正在 claim/下载的提交变成 `SYSTEM_ERROR`，而不是自动重试或重新领取。属于“数据变更与评测并发”的正确性问题。

**建议**

- task 中携带 `testcaseVersion`，bundle 下载接口按版本返回；版本不匹配时返回 409 并让 Agent 重新 claim。
- 或者服务端持久化/缓存一份 bundle 快照，claim 和下载使用同一个快照。
- `getOrCompute` 发现版本变化时，应返回“需要重试”的明确结果，而不是返回基于旧数据计算的 hash。
- Agent 遇到哈希不一致时，应按可重试错误处理（重新 claim），不要直接写终态 `SYSTEM_ERROR`。

## 四、中优先级问题

### M-01 `judge_message` 按字符截断，但 MySQL `TEXT` 上限是字节

**位置**

- `server/src/main/java/me/iynotuo/judge/judge/service/JudgeResultService.java`：
  - 第 36 行：`TEXT_LIMIT = 65_536`
  - 第 86-87 行：`truncate(result.judgeMessage(), TEXT_LIMIT)`
  - 第 129-134 行：`truncate` 使用 `String.length()`。
- `server/src/main/resources/db/schema.sql` 第 196 行：`judge_message TEXT NULL`。

MySQL `TEXT` 最大 65,535 **字节**；`String.length()` 是 UTF-16 字符数。一个 65,536 个 ASCII 字符的字符串就已经超过上限；中文/emoji 会更早超限。严格模式下 `UPDATE` 会报 `Data too long for column 'judge_message'`，结果写不进去，提交会停在 `JUDGING` 直到租约回收。

**建议**

- 按 UTF-8 字节截断到安全值（例如 60,000 字节），或把列改成 `MEDIUMTEXT`；
- `compile_message` 是 `MEDIUMTEXT`，风险较小，但也可以统一按字节处理；
- 加一个接近上限的集成测试。

### M-02 题目删除与 claim/结果写入的锁顺序相反，仍有死锁可能

**位置**

- `ProblemService.delete` 第 107-112 行：`DELETE FROM problems`，通过外键级联删除 `submissions` 等子表；InnoDB 先锁 `problems`，再锁子表行。
- `JudgeResultService.apply` 第 68 行：`findByIdForUpdate` 先锁 `submissions` 行，第 104-105 行再更新 `problems.accepted_count`。
- `JudgeTaskService.claim` 第 82 行：先 `FOR UPDATE` 锁 `submissions`；冷缓存时 `buildTask` 会写 `problem_testcase_bundles`，外键检查可能对 `problems` 加共享锁。

当作者/管理员删除一道题，同时判题机正在 claim 或上报 ACCEPTED 结果时，两个事务分别持有 `problems` 和 `submissions` 的锁，再互相等待，InnoDB 会检测死锁并回滚其中一个，表现为 500/409。

**建议**

- 优先考虑软删除（置为 `HIDDEN`/`DELETED`），由后台任务异步清理；不要在线级联删除大量提交。
- 如果必须硬删除，在 claim/结果路径中统一锁顺序（例如先锁 `problems` 再锁 `submissions`），或在删除前检查并拒绝存在 `PENDING/JUDGING` 提交的题目。
- 用 MySQL/Testcontainers 写一个“删除 vs 结果上报/claim”的并发测试；H2 不能验证 InnoDB 的锁顺序。

### M-03 租约回收一次加载全部过期任务，没有批量上限

**位置**

- `server/src/main/java/me/iynotuo/judge/judge/service/JudgeLeaseReaper.java` 第 40-46 行。
- `server/src/main/resources/mapper/SubmissionMapper.xml` 第 147-152 行：`findExpiredLeases` 没有 `LIMIT`。

判题机集体掉线后可能积累大量过期 `JUDGING` 行。一次 `reap()` 会把它们全部读进内存，再逐条执行 `requeueExpiredLease`/`failExpiredLease`（自动提交）。这会让定时任务线程长时间占用数据库，期间其他定时任务也被延迟。

**建议**

- 按 `LIMIT 500` 分批处理，循环直到没有数据或达到单次时间预算；
- 批量更新时仍按主键逐条执行，保留现有的防死锁锁顺序；
- 记录每次回收数量和处理耗时，设置告警阈值。

### M-04 账号枚举面、认证/提交接口缺少限流

**位置**

- `UserService.register` 第 59-64 行：先检查用户名/邮箱是否存在，再校验邮箱验证码。
- `UserService.resetPassword` 第 171-178 行：先检查邮箱是否存在/是否被封禁，再校验验证码。
- `UserService.login` 第 102-104 行：用户不存在时直接返回，不执行 BCrypt，存在时执行，存在时间差。
- `SubmissionService.submit` 没有按用户/时间窗口的提交限流。
- `SecurityConfig` 没有统一的 HTTP 限流；CAPTCHA 只保护发码和登录，不保护注册/找回密码的探测路径。

**影响**

- 攻击者可以用无效验证码反复调用注册/找回密码，通过 `EMAIL_TAKEN` / `USER_NOT_FOUND` 等不同错误枚举已注册邮箱和用户名；这与发码接口要求 CAPTCHA 的防探测目标不一致。
- 已认证用户可以无限提交，单条代码 64 KB，能快速填充 `submissions` 和判题队列。
- 登录的 BCrypt 时间差可用于辅助枚举账号（有 CAPTCHA 时成本较高）。

**建议**

- 注册/找回密码先验证验证码，再返回账号相关错误；或者统一返回模糊错误，并加按 IP/账号的滑动窗口限流。
- 对提交增加 per-user 速率限制和“未完成提交数”上限。
- 登录对不存在的用户也执行一次 dummy BCrypt，降低时间差。
- 对 `/api/v1/auth/**`、`/api/v1/submissions` 和公开目录接口加反向代理限流。

### M-05 无条件信任 `X-Forwarded-For` 会绕过按 IP 的 CAPTCHA 限额

**位置**

- `server/src/main/resources/application.yaml` 第 4-6 行：

```yaml
server:
  forward-headers-strategy: framework
```

- `CaptchaController` 使用 `request.getRemoteAddr()`；在 `framework` 策略下，这个值来自客户端可伪造的 `X-Forwarded-For`/`Forwarded` 头。

如果服务直接暴露在公网，或者反向代理没有覆盖客户端传入的头，攻击者每次换一个 `X-Forwarded-For` 就能绕过 `issue-per-minute-per-ip`/`issue-per-hour-per-ip`，同时也会影响未来的按 IP 限流。

**建议**

- 在反向代理层强制覆盖 `X-Forwarded-For`，并用防火墙保证应用端口不可从公网直达；
- 如果无法保证，关闭 `forward-headers-strategy`，或只在可信代理网段启用；
- 对代理来源做白名单校验，不要直接信任任意客户端头。

### M-06 `/meta/tags`、`/meta/scopes` 每次请求执行关联计数查询

**位置**

- `server/src/main/resources/mapper/TagMapper.xml` 第 32-41 行：每个 tag 两个相关子查询。
- `server/src/main/resources/mapper/ProblemScopeMapper.xml` 第 20-29 行：每个 scope 两个相关子查询。
- `MetaService.tags()` / `scopes()` 没有缓存。

这些接口是公开 GET，标签/分类数量增长或题目量变大后，每次请求都会做多次计数；没有频率限制。

**建议**

- 加短 TTL 缓存（例如 30-60 秒），题目/标签变更时失效；
- 或维护计数表，在题目/标签写入时增量更新；
- 给公开接口加缓存头和反向代理缓存。

### M-07 claim 查询缺少 `(status, language, id)` 索引

**位置**

- `server/src/main/resources/mapper/SubmissionMapper.xml` 第 69-82 行：

```sql
SELECT id FROM submissions
WHERE status = 'PENDING' AND language IN (...)
ORDER BY id LIMIT 1
FOR UPDATE
```

- `server/src/main/resources/db/schema.sql` 第 263 行只有 `idx_submissions_status (status, id)`。

在 MySQL 的 `FOR UPDATE` 锁定读下，查询可能沿着 `(status, id)` 扫描并锁住语言不匹配的 PENDING 行；多个判题机领取不同语言的任务时会互相阻塞。队列较大时，每次 claim 都要从最早的行开始扫描。

**建议**

- 增加 `(status, language, id)` 复合索引；
- 评估按语言分队列或使用 `SKIP LOCKED`（MySQL 8.0+），但要注意与现有租约逻辑的兼容性；
- 用 MySQL 压测多语言并发 claim。

### M-08 `CHECKER_ERROR` 的协议注释与最终处理不一致

**位置**

- `judge-protocol/src/main/java/me/iynotuo/judge/protocol/SubmissionStatus.java` 第 17-21 行：注释说 `CHECKER_ERROR` 是系统侧失败，“should be retried”。
- `JudgeResultService.apply` 第 57-109 行：任何 `isFinished()` 状态都会直接写终态，包括 `CHECKER_ERROR` 和 `SYSTEM_ERROR`，不会重新入队。
- `docs/server/03-judge.md` 又把 `CHECKER_ERROR` 描述为终态、需要人工重跑。

**建议**

- 明确产品语义：如果希望自动重试，`CHECKER_ERROR`/agent 侧 `SYSTEM_ERROR` 不应写 `judged_at` 终态，而应增加 `attempt_count` 并回到 `PENDING`；如果不重试，更新协议 Javadoc 和前端提示，避免承诺自动重试。
- 增加一条测试固定该行为。

## 五、低优先级与可维护性

### L-01 默认初始化值

- `server/src/main/resources/application.yaml` 第 61 行仍有开发用 JWT 默认值；`JwtTokenProvider` 只检查长度，不拒绝这个已知默认值。生产漏配环境变量时仍可启动。建议在非 `test`/`dev` profile 下拒绝已知默认值。
- `server/src/main/resources/db/seed.sql` 第 6-9 行创建 `admin/admin123456`；如果生产初始化后忘记改密码，等于公开管理员账号。建议生产不自动 seed 管理员，或首次登录强制改密。
- 文档已提示这些默认值，但代码没有 fail-fast 保护。

### L-02 小型锁表/状态竞态

- `TestcaseBundleHashService` 第 31 行 `ConcurrentHashMap<Long, ReentrantLock>` 只增不减；每道题一个 entry，长期运行会缓慢增长。
- `TestcaseCache` 第 52 行同样只增不减。
- `AgentRunner` 第 56 行 `cancelledTasks` 与第 55 行 `taskHeartbeatDeadlines` 在“心跳线程与执行线程同时结束”时可能残留一个 entry；如果同一个 submission ID 将来被重新领取，残留的取消标记会让新任务直接跳过。建议在任务开始/结束时用更明确的 `TaskState` 原子状态替代两个 map，或在 claim 新任务时清理旧状态。
- `AgentRunner.heartbeat` 在单线程 `@Scheduled` 上串行发送所有任务心跳；一个 30 秒超时的网络请求会延迟其他任务的心跳。可改为每个任务独立异步心跳或有界并发。

### L-03 未使用/文档不一致的代码

- `JwtTokenProvider.parseUserId` 未被调用。
- `LanguageCommands.requiresCompile` 未被调用。
- `SandboxCommand.shellWrapper` 始终为 `null`；`StreamCollector.truncated()` 未被使用。
- `ServerJudgeProperties.LanguageConfig.runWrapper` 的 Javadoc 说 `{command}` 会被替换，但 Isolate 引擎并不读取；文档已说明它是保留字段，建议把 Javadoc 改成“保留字段”或直接移除，避免误导。
- `Sandbox` 接口注释提到“local implementation”，但仓库里只有 `IsolateSandbox`；建议清理注释。
- MySQL 8.0.20+ 中 `ON DUPLICATE KEY UPDATE ... VALUES(col)` 已废弃，`SubmissionCaseMapper.xml` 和 `ProblemTestcaseBundleMapper.xml` 仍在用；当前可用，但建议改为行别名形式并保留 H2 兼容性测试。

### L-04 公开提交列表可能暴露已下架题目的标题

`SubmissionService.page` / `SubmissionMapper.xml` 第 46-55 行只按 `problem_id`、`user_id`、`status` 过滤，没有过滤 `problems.status`。题目被设为 `HIDDEN` 后，历史提交仍会在公开列表中返回该题标题。若这不是产品预期，建议在列表查询中隐藏非 `PUBLISHED` 题目的标题/记录，或至少只返回“已下架题目”。

### L-05 认证过滤器加载完整用户行

`JwtAuthenticationFilter` 第 49 行使用 `userMapper.findById`，会查询 `password_hash`、`email` 等认证不需要的列；每个带 token 的请求都会多加载敏感字段。建议增加一个只返回 `id/username/nickname/role/status/token_version` 的轻量查询。

### L-06 测试覆盖与工程化

- 现有测试全部基于 H2，没有 MySQL/Testcontainers profile；InnoDB 行锁、间隙锁、`TEXT` 字节限制、大小写排序规则都没有被覆盖。
- 没有并发测试覆盖 claim/result/reaper/测试点新增等刚修过死锁的路径；`DistributedJudgeIntegrationTest` 是顺序执行的。
- 没有请求体大小、分页溢出、null 列表元素、连接池耗尽、大测试点内存占用的回归测试。
- 数据库只有手写 `schema.sql` + 迁移脚本，没有 Flyway/Liquibase；建议至少增加 schema 版本检查和启动时校验。
- 没有静态分析（SpotBugs/ErrorProne/Checkstyle）和 secret scan；建议加入 CI。

## 六、测试执行报告

### 6.1 自动化测试

执行方式：Maven 离线模式，按模块运行现有测试。

```text
server:
  - 单元测试 16 个：SubmissionServiceTest(2)、JwtTokenProviderTest(5)、
    JudgeTestcaseBundleWriterTest(1)、JudgeLeaseReaperTest(2)、
    TestcaseBundleHashServiceTest(5)、ServerApplicationTests(1)
  - 集成测试 28 个：AdminMeta(1)、AdminModeration(1)、ApiFlow(1)、
    Captcha(1)、CaptchaRateLimit(1)、Checker(1)、DistributedJudge(4)、
    EmailVerification(8)、LimitConfig(1)、PasswordReset(7)、
    TokenVersion(1)、OpenApiSpecification(1)

judge-core:
  - ProgramAnswerCheckerTest(9)、OutputComparatorTest(5)、
    IsolateMetaTest(4)、IsolateSandboxCommandTest(2)

judge-agent:
  - AgentBootstrapTest(5)、AgentRunnerTest(2)、AgentTaskMapperTest(2)、
    HttpJudgeAgentClientTest(2)、JudgeAgentApplicationTest(1)、
    TestcaseCacheTest(6)
```

结果：**82 个测试全部通过，0 failures / 0 errors / 0 skipped**。最长的 `DistributedJudgeIntegrationTest` 约 7.28 秒，所有测试类和单次执行都在 60 秒以内。

### 6.2 并发/边界测试（H2）

| # | 场景 | 规模 | 结果 | 说明 |
| --- | --- | --- | --- | --- |
| 1 | 同一题并发提交 | 40 并发 | 40/40 200，0.19 s | H2、小数据量；未观察到死锁，但不能证明 MySQL 行为 |
| 2 | 公开目录/题目详情 | 200 并发 | 全部 200，0.17 s / 0.14 s | 数据量很小，不代表生产目录性能 |
| 3 | 同一题并发新增测试点 | 20 并发 | 13 个 200，7 个 500 | `DuplicateKeyException`，对应 H-02 |
| 4 | 并发错误验证码注册 | 20 并发 | 7 个 400，13 个 500 | Hikari `active=10, waiting=9`，对应 C-02 |
| 5 | 超大 `page` | 1 次/接口 | 3/3 500 | `OFFSET -200`，对应 H-01 |
| 6 | null 列表元素 | 2 次 | 2/2 500 | `samples:[null]`、`testcases:[null]`，NPE |

每次压测脚本都控制在 10 秒以内；没有单次测试超过 60 秒。

## 七、建议修复顺序

1. **立即**：轮换并移除 C-01 中的判题 key、SMTP 密码、JWT secret；检查并清理当前 jar/备份/分发目录。
2. **上线前**：修复 C-02 的连接池自锁（这是 10 并发认证即可触发的 500）。
3. **本周**：修复 H-01、H-02、null 校验（都是小改动，能直接消除已复现的 500）；给测试数据/提交请求加大小上限并改造 bundle 流式处理（H-03）。
4. **随目录数据增长前**：用 MySQL 生产规模数据做 H-04 的查询计划和基准；按需物化/缓存。
5. **评测可靠性**：处理 H-05、M-01、M-02、M-03，并补 MySQL 并发测试。
6. **安全加固**：M-04、M-05、L-01，以及 M-06/M-07 的限流与索引优化。

## 八、检查边界声明

- 本次没有修改任何源代码、SQL、配置或测试；只追加了本文件。
- 没有连接生产 MySQL、真实 SMTP 或 Isolate；涉及 InnoDB 锁、`TEXT` 字节、生产数据量的结论是静态分析，建议用 MySQL/Testcontainers 复测后再关闭。
- 没有使用或验证 `application-test.yml` 中的判题 key；该文件中的凭据应按已泄露处理并轮换。
