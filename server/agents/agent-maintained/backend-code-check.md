# 后端代码检查报告

- 检查日期：2026-12-01
- 检查范围：`server`、`judge-protocol`、`judge-core`、`judge-agent`
- 检查基线：当前工作区。`server/agents/AGENTS_README.md` 有未提交修改，`db/migrate-distributed-judge.sql` 处于已暂存删除状态；本次检查未修改任何源码、配置或文档。
- 检查环境：Java 21.0.11、Maven 3.10.0、MySQL 8.4.11、H2 2.4.240（集成测试）、20 核 / 15 GB、Isolate 已安装。
- 结论：**85 个现有测试全部通过**，但 MySQL 真实环境与并发场景暴露出多个现有测试覆盖不到的问题，其中 **3 个 P0**、**4 个 P1**；`GET /catalog` 在文档推荐的数据库配置下完全不可用，以及 8 节点并发 claim 的 15.5% 请求 500，是最需要优先处理的两项。

## 0. 结论摘要

| 级别 | 数量 | 主要问题 |
| --- | ---: | --- |
| P0 | 3 | catalog 在 MySQL 默认配置下 500；并发 claim 在默认隔离级别下死锁；部署配置包含疑似真实凭据 |
| P1 | 4 | 删除 judge key / 题目与在线 claim 竞争导致 500；认证失败计数并发绕过并可能耗尽连接池；测试点上传无请求体上限、内存放大 |
| P2 | 15 | 分页溢出、CAPTCHA 签发限流并发绕过、提交列表线性排序、热门题目行锁热点、key 删除历史引用大更新、Agent 心跳串行、Isolate 中断不杀子进程、沙箱目录 777、`judge_message` 溢出、OpenAPI 契约不完整、缓存淘汰竞争、结果协议校验不足等 |
| P3 | 17 | `runWrapper` 死配置、`VALUES()` 弃用、锁表泄漏、孤儿文件、节点心跳插入竞争、N+1/子查询、每请求 JWT 查库、CI 未覆盖 judge 模块等 |

关键结论：

1. **`GET /api/v1/catalog` 在 `utf8mb4_general_ci` 数据库 + MySQL 8 默认连接排序规则下返回 500**（`Illegal mix of collations for operation 'UNION'`）。这是当前生产文档推荐的建库方式，属于主路径故障。
2. **8 个判题节点并发 claim 时，默认 REPEATABLE READ 隔离级别下 431 次 claim 中有 67 次因死锁返回 500（15.5%）**；切到 READ COMMITTED 后 0 次，说明死锁来自 claim 的 `SELECT ... FOR UPDATE` 加锁方式，而不是业务数据。
3. **现有 85 个测试全部通过并不能证明 MySQL 路径正确**：catalog 的问题只在 MySQL 出现，H2 不会复现；并发 claim、删除题目/ key、"删除题目与在线判题" 等也没有集成测试覆盖。

## 1. 检查方法与测试基线

### 1.1 构建与测试

```bash
./mvnw -B verify
```

| 模块 | 测试数 | 结果 |
| --- | ---: | --- |
| judge-protocol | 5 | 通过 |
| judge-core | 20 | 通过 |
| judge-agent | 18 | 通过 |
| server | 42 | 通过 |
| **合计** | **85** | **全部通过，用时约 18s** |

测试使用 H2（`server/src/test/resources/application-test.yaml`），`OpenApiSpecificationTest` 生成的 `target/openapi.json` 与已提交的 `openapi/ioj-api-v1.json` 一致。

### 1.2 动态测试

- MySQL 8.4.11 测试库 `ioj_check`，导入 `schema.sql` + `seed.sql`。
- 使用真实 MySQL 启动 `server`，通过 HTTP 做功能、并发、性能和内存测试；另启动过真实 `judge-agent` + Isolate 做端到端判题。
- 测试数据规模：3001 道本地题、3000 道外部题、30000 条提交记录、8 个判题节点、100 个测试点的大题目。
- 并发脚本位于 `/tmp/opencode/ioj-check/scripts/`（未提交到仓库）；日志位于 `/tmp/opencode/ioj-check/logs/`。

### 1.3 端到端功能验证（通过）

真实 Agent（Isolate）对同一道 A+B 题目的结果：

| 提交 | 结果 | 端到端耗时 |
| --- | --- | ---: |
| C++ 正确 | `ACCEPTED`，2 个测试点 | 2.5s |
| C++ 错误 | `WRONG_ANSWER` | 1.8s |
| C++ 死循环 | `TIME_LIMIT_EXCEEDED` | 3.1s |
| C++ 语法错误 | `COMPILATION_ERROR` | 1.9s |
| Java 正确 | `ACCEPTED`，73ms / 31MB | 0.6s |
| Python 正确 | `ACCEPTED`，12ms / 3.3MB | 0.3s |
| Special Judge 正确/错误 | `ACCEPTED` / `WRONG_ANSWER`（消息 `expected 5 got 6`） | 正常 |

同时验证了：测试用例 ZIP 下载与 SHA-256 校验、Agent 本地缓存、重复结果幂等、过期租约回收、旧 token 拒绝、隐藏题目/测试点/checker 的权限隔离。

## 2. P0 问题

### P0-1 `GET /api/v1/catalog` 在 MySQL 文档推荐配置下 500

**状态：已复现。**

**现象**

```text
GET /api/v1/catalog
HTTP 500
{"code":1500,"message":"服务器内部错误","data":null}
```

服务端异常：

```text
org.springframework.jdbc.UncategorizedSQLException:
### Error querying database. Cause: java.sql.SQLException:
Illegal mix of collations for operation 'UNION'
SQLState [HY000]; error code [1271]
```

调用栈：`CatalogService.page(CatalogService.java:107)` → `CatalogMapper.count`。

**根因**

`server/src/main/resources/mapper/CatalogMapper.xml` 的 UNION 两端使用了无类型的字符 CAST：

- 第 22 行：`CAST(NULL AS CHAR(32)) AS code`
- 第 28 行：`CAST(NULL AS CHAR(512)) AS url`
- 第 97 行：`CAST(NULL AS CHAR(32)) AS author_nickname`

MySQL 8 中 `CAST(NULL AS CHAR(n))` 使用 **连接排序规则** `utf8mb4_0900_ai_ci`，而按文档创建的库/表是 `utf8mb4_general_ci`：

```text
@@collation_server      = utf8mb4_0900_ai_ci
@@collation_database    = utf8mb4_general_ci
@@collation_connection  = utf8mb4_0900_ai_ci
COLLATION(CAST(NULL AS CHAR(32))) = utf8mb4_0900_ai_ci
COLLATION(external_problems.code) = utf8mb4_general_ci
```

UNION 的 `code` / `url` / `author_nickname` 两端排序规则不一致，MySQL 直接报 1271。`server/src/main/resources/db/schema.sql` 和 `docs/server/04-deployment.md` 都推荐 `utf8mb4_general_ci`，JDBC URL 也没有设置 `connectionCollation`，因此按文档部署就会命中。

**最小复现**

```sql
SELECT 'LOCAL' AS kind, CAST(NULL AS CHAR(32)) AS code, p.title
FROM problems p
UNION ALL
SELECT 'EXTERNAL' AS kind, e.code, e.title
FROM external_problems e
LIMIT 1;
-- ERROR 1271 (HY000): Illegal mix of collations for operation 'UNION'
```

**验证过的修复**

以下三种方式都能让同一条 SQL 通过：

1. 把 `CAST(NULL AS CHAR(n))` 改成 `NULL AS code` / `NULL AS url` / `NULL AS author_nickname`（推荐，最小改动）；
2. 给 CAST 显式加 `COLLATE utf8mb4_general_ci`；
3. 在 JDBC URL 加 `connectionCollation=utf8mb4_general_ci`（只是绕过，不应作为代码修复）。

本次为了继续测试，使用了第 3 种方式启动服务；修复后 `GET /catalog` 返回 200，p50 21.6ms。

**建议**

- 优先采用第 1 种 SQL 写法，去掉无意义的字符 CAST。
- 在 CI 增加 MySQL（Testcontainers 或独立 service）集成测试，至少覆盖 `GET /catalog`；H2 的 `MODE=MySQL` 不会复现 collation 问题。
- `OpenApiSpecificationTest` 已经能发现 spec 漂移，但发现不了这类 SQL 方言问题。

### P0-2 并发 claim 在默认 REPEATABLE READ 下死锁

**状态：已复现。**

**负载**

- 2000 条 PENDING 提交 + 300 条通过 API 新增的提交；
- 8 个判题 key / 8 个 node，`maxTasks=10`，语言包含 JAVA/CPP/C/PYTHON3；
- 每个任务心跳一次并回报 3 个 ACCEPTED case；
- 服务端使用默认 MySQL 隔离级别（REPEATABLE READ），reaper 每秒执行。

**结果**

| 隔离级别 | claim 请求数 | claim 500 | 唯一领取数 | 重复领取 | 最终完成 |
| --- | ---: | ---: | ---: | ---: | ---: |
| REPEATABLE READ（默认） | 431 | **67（15.5%）** | 2300 | 0 | 2300 |
| READ COMMITTED（临时验证） | 467 | **0** | 2300 | 0 | 2300 |

死锁异常全部是：

```text
org.springframework.dao.DeadlockLoserDataAccessException
Deadlock found when trying to get lock; try restarting transaction
### SQL:
SELECT id FROM submissions
WHERE status = 'PENDING' AND language IN (...)
ORDER BY id LIMIT 1
FOR UPDATE
```

**根因**

`JudgeTaskService.claim`（`JudgeTaskService.java:65-101`）在一个事务里循环领取最多 10 个任务，每一步：

1. `lockNextPendingIdForLanguages`（`SubmissionMapper.xml:69-82`）用 `FOR UPDATE` 扫描 `idx_submissions_status(status, id)`；
2. `markClaimed` 更新 `status`、`judge_key_id`、`judge_node_id`、lease 等字段，导致行从 `PENDING` 索引移动到 `JUDGING`，同时更新多个二级索引；
3. 继续下一轮，持有前面任务的行锁，直到整个批次结束。

REPEATABLE READ 下 `FOR UPDATE` 会持有 next-key / gap lock。多个事务同时扫描同一段 `PENDING` 索引、又各自把行改成 `JUDGING` 时，容易在状态索引/lease 索引的插入意向锁与 gap lock 之间形成环，MySQL 选择回滚其中一个事务。Spring 没有对 `DeadlockLoserDataAccessException` 做重试，最终表现为 claim 500。

**修复建议**

- 把 claim 改成单条原子语句或 `SKIP LOCKED`，例如先 `SELECT id ... FOR UPDATE SKIP LOCKED`，或 `UPDATE ... SET status='JUDGING' ... ORDER BY id LIMIT 1` 后按 token 回查；
- 至少把 claim 事务改为单任务粒度，缩短持锁时间；
- 对 claim 单独使用 `READ_COMMITTED`（`@Transactional(isolation = Isolation.READ_COMMITTED)`），并给 `(status, language, id)` 建索引；
- 捕获死锁并做有限次重试，避免把瞬时死锁直接暴露成 500；
- 把 8 节点并发 claim 加入 MySQL 集成测试。

**说明**

本次 READ COMMITTED 验证是通过 Hikari 连接池参数完成的，不是代码修改；它证明死锁来自锁模式，但不能代替代码层面修复。

### P0-3 部署配置中包含疑似真实凭据

**状态：静态确认。**

- `server/src/main/resources/application-deployment.yml:35`：
  `spring.mail.password` 默认值是一个看起来可用的 16 位邮箱授权码；
- 同文件 `:63`：
  `ioj.jwt.secret` 默认值是一个固定 64 字节 JWT 密钥；
- `server/src/main/resources/application.yaml:61`：
  默认 JWT 密钥为 `ioj-development-secret-key-please-change-me`。

影响：

- 任何能读到仓库的人都可以拿到这些默认值；如果部署时忘记用环境变量覆盖，JWT 可被伪造，SMTP 账号也可能被直接使用。
- 即使代码后来删除默认值，凭据仍留在 git 历史中，必须按“已泄露”处理。

建议：

1. 立即轮换 SMTP 授权码和所有使用过该默认 JWT 密钥的部署；
2. 从受版本控制的配置中删除真实默认值，只保留空值/明显不可用的占位符，并在启动时强制要求环境变量；
3. 检查 git 历史，必要时用 secret scanning 清理；
4. 文档中明确“部署 profile 必须使用外部 secret 管理”，不要依赖配置文件默认值。

## 3. P1 问题

### P1-1 删除 judge key 与在线 Agent 竞争：删除本身和 claim 都会 500

**状态：已复现。**

**测试**

8 个 key / node 正常 claim；每轮创建一个目标 key，等其 node 建立后，删除该 key，同时持续 claim。

**结果**

- 5 轮中 **2 轮 `DELETE /api/v1/admin/judge-keys/{id}` 返回 500**；
- 另外 2 轮出现 claim 500；
- 日志中的两类错误：

```text
org.springframework.dao.DeadlockLoserDataAccessException
### SQL: DELETE FROM judge_keys WHERE id = ?

java.sql.SQLIntegrityConstraintViolationException:
Cannot add or update a child row: a foreign key constraint fails
(`ioj_check`.`submissions`, CONSTRAINT `fk_submissions_judge_key` ... ON DELETE SET NULL)
### SQL: UPDATE submissions SET status='JUDGING', judge_key_id=?, ...
```

以及 `INSERT INTO judge_nodes` 在 key 已删除后触发 `fk_judge_nodes_key` 外键错误。

**根因**

- `JudgeKeyService.delete`（`:99-103`）是硬删除；
- 表结构中有两条级联：
  - `judge_nodes.key_id` → `judge_keys.id` `ON DELETE CASCADE`（`schema.sql:65-66`）；
  - `submissions.judge_key_id` → `judge_keys.id` `ON DELETE SET NULL`（`schema.sql:185`）；
- 一条 claim 事务内先后锁 `judge_nodes`、`submissions`、最后 `judge_keys`（`touch`，`JudgeTaskService.java:97`），删除 key 则是反方向先锁 `judge_keys` 再级联 `judge_nodes`/`submissions`，锁顺序相反；
- 删除后，已经通过认证的 claim 仍拿旧 key id 写 `markClaimed`，触发外键错误，而不是返回 401/409。

**建议**

- 优先改成**软删除/禁用**（`enabled=false`、`deleted_at`），不要硬删仍在被引用的 key；
- 若必须硬删，先把在线 node 标记失效，等待/拒绝 in-flight claim，并把 `judge_nodes.key_id` 改为可空或 `ON DELETE SET NULL`；
- claim 开始时用 `SELECT ... FOR UPDATE`/版本号重新确认 key 仍存在，或捕获 FK 异常转成 401；
- 统一锁顺序：先 key，再 node，再 submission；避免 claim 末尾 `touch` 反向锁 key；
- 对 `DELETE FROM judge_keys` 的死锁做重试和明确错误响应。

### P1-2 删除题目与并发 claim：11% claim 请求 500

**状态：已复现。**

**测试**

每轮创建一道带 50 个测试点的题目和 500 条 PENDING 提交，4 个 Agent 持续 claim；随后删除题目。

**结果（5 轮）**

| 轮次 | 删除耗时 | claim 500 |
| ---: | ---: | ---: |
| 1 | 23ms | 1 |
| 2 | 30ms | 5 |
| 3 | 32ms | 2 |
| 4 | 32ms | 6 |
| 5 | 27ms | 2 |

合计 **16 / 140 次 claim 返回 500（约 11.4%）**，全部是：

```text
DeadlockLoserDataAccessException
### SQL: SELECT id FROM submissions ... FOR UPDATE
```

测试时服务端已经使用 READ COMMITTED，说明这不是 P0-2 的 gap lock 问题，而是删除题目级联删除提交与批量 claim 之间的行锁环：

- claim 批量事务持有若干 `submissions` 行锁；
- `DELETE FROM problems` 级联删除该题全部 submissions，需要锁这些行；
- claim 继续扫描下一行时又可能等待删除事务持有的行。

**建议**

- 删除题目改为“先隐藏 + 异步清理”，不要在一个事务里同步级联删除大量提交；
- claim 使用 `SKIP LOCKED`/单任务事务，避免持有整批行锁；
- 删除与 claim 的竞争路径加入重试，或让 claim 在题目被删除时返回 404/409 而不是 500；
- 增加“删除题目 vs 在线判题”的集成测试。

### P1-3 认证失败计数并发绕过，且 `REQUIRES_NEW` 可能耗尽连接池

**状态：已复现（计数绕过稳定复现；连接池 500 为一次性冷启动突发复现，机制已由堆栈确认）。**

**3.1 尝试次数限制可被并发绕过**

- 配置：CAPTCHA `max-attempts=3`，邮箱验证码 `max-attempts=5`；
- 对同一张 CAPTCHA 并发提交 5 个错误答案：5 次都返回“还可尝试 2 次”，数据库 `attempts=5`；
- 并发 10 个错误答案：`attempts=10`，仍有 9 次进入“还可尝试”分支；
- 邮箱验证码并发 10 个错误答案：`attempts=10`，超过配置的 5 次。

根因：

- `CaptchaService.verifyAndConsume`（`:97-139`）和 `EmailCodeService.verify`（`:169-203`）先 `findById/findLatest` 读取 `attempts`，再通过 `CaptchaAttemptRecorder` / `EmailCodeAttemptRecorder` 的 `REQUIRES_NEW`（`CaptchaAttemptRecorder.java:23`、`EmailCodeAttemptRecorder.java:35`）执行 `attempts = attempts + 1`；
- 读和写不在同一个锁/事务里，所有并发请求都基于旧快照计算 `nextAttempts`/`remaining`；
- `incrementAttempts` 没有 `WHERE attempts < max` 条件，也没有 `SELECT ... FOR UPDATE`。

修复建议：

- 把“校验 + 计数 + 失效”做成一条原子语句，例如：
  `UPDATE ... SET attempts = attempts + 1, expires_at = IF(attempts + 1 >= ?, NOW(), expires_at) WHERE id = ? AND consumed_at IS NULL AND attempts < ?`
  然后根据 affected rows 决定是否继续；
- 或在验证事务中对验证码行 `SELECT ... FOR UPDATE`，把读取和递增串行化；
- 保留“错误计数在业务事务回滚后仍然生效”的语义，但不要依赖 `REQUIRES_NEW` 嵌套在已持有连接的调用方事务中。

**3.2 连接池耗尽风险**

- Hikari 配置：`maximum-pool-size: 10`，`connection-timeout: 5000`（`application.yaml:16-19`）；
- `UserService.register` / `login` / `resetPassword` 是 `@Transactional`（`UserService.java:56,97,165`），内部调用 `REQUIRES_NEW` 的 attempt recorder；
- 两者叠加时，每个请求最多同时占用 **2 个连接**；
- 30 路并发错误注册/登录突发时，观察到 **23/30 返回 500**：

```text
org.springframework.transaction.CannotCreateTransactionException:
Could not open JDBC Connection for transaction
Caused by: java.sql.SQLTransientConnectionException:
Connection is not available, request timed out after 5000ms
```

同一突发中邮箱验证码 `attempts=7`（大于 5），CAPTCHA `attempts=7`（大于 3），说明请求既绕过了限制，又把连接池打满。

**建议**

- 按 3.1 重构成单连接原子更新，避免在已持有业务连接时再开 `REQUIRES_NEW`；
- 若必须跨事务记录失败次数，把外层业务事务拆成“验证阶段”和“写入阶段”，验证阶段不持有业务事务连接；
- 连接池大小只作为缓解，不能替代事务设计；
- 对登录、注册、找回密码增加独立的按 IP/账号限流，避免错误请求放大。

### P1-4 测试点上传没有请求体上限，内存放大约 5 倍

**状态：已复现。**

`PUT /api/v1/problems/{id}/testcases` 接受 `List<TestcaseRequest>`；`max-testcases=100`，单字段上限 4MB（默认），理论上单次请求体可达 **100 × 4MB × 2 = 800MB**。

实测：

| 请求体 | 结果 | 服务端 RSS 峰值 |
| ---: | --- | ---: |
| 50 个测试点 × 1MB 输入 + 1MB 输出 = 100MB | 200，0.8s | 428MB → 934MB（+506MB） |
| 100 个测试点 × 1MB + 1MB = 200MB | 200，1.4s | 峰值约 1.2GB |

原因：

- Spring/Tomcat 没有配置 JSON 请求体上限（不是 multipart，`max-http-form-post-size` 不生效）；
- Jackson 先把整个数组解析成 `String`；
- `TestcaseService.validate` 对每个字段执行两次 `getBytes(UTF_8)`（`TestcaseService.java:115-125`），额外复制；
- 之后还要写 ZIP、计算 SHA-256、构建 manifest。

在默认 100 个测试点、4MB 上限下，800MB 请求体可能接近或超过 JVM 默认堆上限（本机约 3.8GB）。该接口只要求登录且是题目作者/管理员，普通用户可以创建题目并上传测试点，因此是可触发的资源耗尽路径。

**建议**

- 在反向代理/Tomcat/Spring 配置全局请求体上限，至少小于 JVM 堆的安全比例；
- 测试点上传改为流式/分片或单个测试点接口（`POST` 已有单条接口），避免一次性把 100 个 4MB 字符串读入内存；
- `validate` 避免 `getBytes` 产生临时副本，可先按字符数快速拒绝，再按 UTF-8 字节精确判断；
- 对上传接口增加用户级速率限制和并发限制。

## 4. P2 问题

### P2-1 分页参数整数溢出导致 500

**状态：已复现。**

`PageQuery.offset()`（`PageQuery.java:23-24`）返回 `int`：

```java
return (page - 1) * size;
```

`GET /api/v1/submissions?page=2147483647&size=100`、`/catalog`、`/problems/mine` 均返回 500，日志：

```text
BadSqlGrammarException
You have an error in your SQL syntax ... near '-200'
```

`(2147483647 - 1) * 100` 溢出为负数，MyBatis 生成 `OFFSET -200`。建议把 `offset` 改为 `long`（Mapper 参数也改为 long），或按最大可表示 offset 对 `page` 做上限裁剪；同时给 `page` 增加合理上限（例如 100000）。

### P2-2 CAPTCHA 签发限流可被并发绕过

**状态：已复现。**

配置 `issue-per-minute-per-ip=60`，但并发 70 个 `POST /api/v1/captcha`（同一 IP）全部返回 200（70/70），耗时约 0.1s。`CaptchaService.issue`（`:61-83`）先 `countByIpSince` 再 `insert`，没有锁/原子计数。

同样模式也存在于 `EmailCodeService.send`（`:99-117`）：先查小时配额/冷却，再插入；并发请求可同时通过。建议用数据库唯一约束/计数行原子更新，或 Redis 计数；至少在插入后用条件更新复查并回滚超限请求。

### P2-3 提交列表随数据量线性变慢

**状态：已复现并 EXPLAIN。**

30000 条提交、同一题目：

```text
GET /submissions?problemId=1&page=1&size=20   p50 43.2ms p95 46.0ms
GET /submissions?problemId=1&page=500&size=20 p50 44.7ms
GET /submissions?problemId=1&page=1500&size=20 p50 46.1ms
16 并发：p50 140.2ms p95 185.9ms
```

`EXPLAIN ANALYZE` 显示 `findPage` 先扫描 30001 行、哈希 join 后再 `Sort: s.id DESC`，没有利用 `idx_submissions_problem(problem_id, id)` 的顺序直接取 20 行：

```text
-> Sort: s.id DESC, limit input to 20 row(s)  (actual time=27.6..27.6 rows=20)
    -> Stream results ... rows=30001
```

建议：先用子查询只取当前页的 20 个 id（利用 `(problem_id, id)` 索引），再 join problems/users；或使用 keyset 分页（`WHERE id < lastId`）替代深 offset。俱乐部规模下 43ms 可接受，但会随提交量线性增长。

### P2-4 热门题目的计数行锁热点

**状态：已复现。**

在 8 Agent 并发评测同一道题时：

```text
提交 p50 80.8ms / p95 99.6ms
结果回报 p50 82.1ms / p95 98.8ms
```

`SubmissionService.submit` 先 `increaseSubmitCount`（`ProblemMapper.xml:94-96`）锁题目行；`JudgeResultService.apply` 对每一条 ACCEPTED 结果执行 `increaseAcceptedCount`（`:104-106`）也锁同一行。单题高并发时所有提交和通过结果都串行化在这一行上。

30000 条提交、2300 条结果的处理能力约 80 条/秒，对当前俱乐部规模够用；但如果要做排行榜/大规模比赛，需要评估异步计数、分片计数或批量合并。

### P2-5 删除 judge key 会批量更新历史提交

**状态：已复现。**

`submissions.judge_key_id` 使用 `ON DELETE SET NULL`（`schema.sql:185`），而结果回报不会清空 `judge_key_id`，所以 key 一旦删除，MySQL 要更新所有历史提交的该列。

实测预置 20000 条关联提交后删除 key：0.18s；如果生产上积累数十万条提交，删除会变成长事务并锁住大量 submissions 行，和 P1-1 的 claim/result 竞争叠加。

建议：不要把历史归属做成强外键级联；可保留不可为空的 `judge_key_name` 快照，或异步批量清理；删除 key 时改为禁用。

### P2-6 Agent 心跳在单线程上串行执行

**状态：静态确认。**

`AgentRunner.heartbeat()`（`:116-154`）由 Spring 默认单线程调度器执行：

1. 先 `safeNodeHeartbeat()`（HTTP 超时默认 30s）；
2. 再遍历所有 active task，逐个同步调用 `heartbeatTask`（同样 30s 超时）。

任意一个 HTTP 请求卡住，后面的任务心跳全部延迟；租约默认 300s、服务端最短 30s，在大量任务或网络抖动时可能造成“任务还在跑但租约已过期”，然后被 reaper 重新领取。建议把节点心跳和每个任务心跳放到独立线程/异步执行，或至少使用很短的超时和并发度；不要让调度线程等待网络。

### P2-7 Isolate 子进程在中断时不会被杀死

**状态：静态确认。**

`IsolateSandbox.execProcess`（`:233-250`）只在 `waitFor` 超时后 `destroyForcibly()`；如果线程被 `shutdownNow` 中断，`waitFor` 抛出 `InterruptedException`，方法直接退出，finally 里的 `isolate --cleanup` 可能在子进程仍在运行时执行。后果是 Agent 关闭/重启时可能留下 isolate 进程或 box 状态，影响下一次判题。

建议：捕获中断后先 `destroyForcibly()` + `waitFor`，再执行 cleanup，并重新抛出中断标志。

### P2-8 判题工作目录权限为 777

**状态：静态确认。**

`IsolateJudgeEngine.judge` 创建临时目录后 `SandboxFiles.setPermissions(work, "rwxrwxrwx")`（`:65-66`）；`SandboxFiles.createDir` 也统一 777（`:38-42`）。工作目录里包含选手源码、输入和期望输出。虽然 Isolate 使用独立 UID，但在共享判题机上，其他本地用户可以读取这些文件。

建议：使用 770 + 专用 group（judge/isolate），或至少 750；确认 Isolate 的 UID/group 映射后收紧。临时目录本身也应放在受限父目录下。

### P2-9 `judge_message` 的 TEXT 长度与截断逻辑不匹配

**状态：已复现。**

`judge_message` 在 `schema.sql:173` 是 `TEXT`（最大 65,535 **字节**），但 `JudgeResultService.java:37` 的 `TEXT_LIMIT = 65_536` 按 **字符** 截断（`:87`）。提交一个 70,000 字符的 `judgeMessage`：

```text
HTTP 500
MysqlDataTruncation: Data truncation: Data too long for column 'judge_message' at row 1
```

事务回滚后提交仍停留在 JUDGING，Agent 重试/租约回收后可能反复失败。建议把列改为 `MEDIUMTEXT`，或按 UTF-8 字节安全截断（例如最多 16,383 个 4 字节字符，或按字节计算），并把上限做成与列定义一致的常量。

### P2-10 OpenAPI 契约不完备、部分枚举不准确

**状态：已确认（生成测试通过，但语义有缺口）。**

`openapi/ioj-api-v1.json` 由 `OpenApiSpecificationTest` 生成并做全量比对，当前有 47 个 operation、47 个唯一 operationId，说明**生成物与代码一致**；问题在于生成代码没有表达足够的契约：

| 问题 | 现状 | 影响 |
| --- | --- | --- |
| 认证声明 | `components.securitySchemes` 为空，所有 operation 都没有 `security` | 前端生成类型无法知道哪些接口需要 Bearer JWT |
| 错误响应 | 每个 operation 只有 `200` + `default` | 没有 400/401/403/404/409/429/503；客户端无法按状态码生成处理逻辑 |
| 错误 schema | `default` 只有 `code`、`message`，实际错误体还有 `data:null` | 生成的错误类型缺少 `data` |
| 描述/摘要 | 47 个 operation 中 0 个有 `summary` 或 `description` | controller 里大量 Javadoc 没有进入机器契约 |
| 枚举 | `ProblemSaveRequest.difficulty` 包含 `UNKNOWN`，但 `ProblemService.applyRequest` 拒绝；`UpdateProblemStatusRequest.status` 包含 `DRAFT`/`PENDING_REVIEW`，但 service 只接受 `PUBLISHED`/`HIDDEN` | 生成的客户端允许提交服务端必然拒绝的值 |
| Bean Validation | `@NotBlank` 没有体现为 `minLength:1`（例如 title、description、account、email、nickname 的 schema 是 `minLength:0`） | 客户端可生成空字符串，服务端再 400 |
| 响应头 | `POST /captcha` 设置 `Cache-Control: no-store`，spec 未声明 | 契约不完整 |
| 错误 schema 复用 | 47 份内联错误 schema | spec 体积和维护成本增加 |

相关代码：

- `OpenApiConfig.java:32-35` 只清空 servers，没有安全方案；
- `OpenApiConfig.java:66-92` 的 `default` 错误 schema 只包含 code/message；
- `OpenApiSpecificationTest.java:39-45` 明确断言“没有全局 security”“login 没有 400”，把当前缺口固化成了测试期望；
- `ProblemSaveRequest.java:23-28` / `UpdateProblemStatusRequest.java:9` 复用了包含非法值的枚举。

**建议**

- 在 `OpenApiConfig` 定义 `@SecurityScheme(name="bearerAuth", type=HTTP, scheme="bearer", bearerFormat="JWT")`，在需要认证的 controller/operation 上加 `@SecurityRequirement`，公开接口显式 `security: []`；
- 定义 `ErrorResponse` 组件（`code`、`message`、`data`），并声明 400/401/403/404/409/429/503；
- 用 `@Operation(summary=..., description=...)`、`@Parameter`、`@Schema(description/example)` 补齐描述；或接入 Javadoc 到 springdoc；
- 为请求 DTO 使用只允许合法值的枚举（例如 `LocalProblemDifficulty`），或在 `@Schema(allowableValues=...)` 中限制；`@NotBlank` 用 `@Schema(minLength=1)` 补足；
- 更新 `OpenApiSpecificationTest` 的期望（当前它反而阻止安全声明加入）。

### P2-11 Testcase 缓存淘汰与其他任务的读取存在竞争

**状态：静态确认。**

`TestcaseCache.evictIfNeeded`（`:173-223`）只持有全局 `evictionLock`，没有持有被淘汰题目的 per-problem `locks`。同一 Agent 并发执行不同题目时，一条线程可以删除另一条线程正在使用的缓存文件；虽然缓存命中路径会捕获 `IOException` 并重新下载，但会造成不必要的下载和抖动。

建议：淘汰时也获取对应 problem 的锁，或至少维护“正在使用”的引用计数；`locks` map 也应在题目完成后清理（当前 `ConcurrentHashMap` 无界增长，`AgentRunner`/`TestcaseCache` 长期运行会累积）。

### P2-12 判题结果协议校验不足

**状态：部分已复现。**

- **空语言列表 = 所有语言**：`JudgeTaskService.claim` 把 `languages=[]` 传给 SQL，`SubmissionMapper.xml:73-78` 对空列表不添加过滤；实测一个只支持 CPP 的请求可以通过 `languages=[]` 领取 JAVA 任务。建议空列表直接 400，或显式定义“空=全部”并记录。
- **`protocolVersion` 被忽略**：`JudgeTaskClaimRequest` 有 `protocolVersion`，`claim` 从未校验；实测传 `protocolVersion=1` 仍能领取当前协议任务。服务端应在 claim 时拒绝不兼容版本（bootstrap 已检查，但 claim 不应依赖客户端自觉）。
- **结果未绑定 key**：`JudgeResultService.apply` 接收 `keyId` 但只用于日志；实测用 key B 回报 key A 领取的任务（持有 claimToken）返回 200。建议校验 `submission.judge_key_id == keyId`，至少记录并拒绝不一致。
- **总体耗时/内存可为负**：`validateCases` 只校验逐测试点数值；实测 `timeUsedMs=-5, memoryUsedKb=-10` 被接受并写入数据库。建议对总体字段做非负校验。
- **case ordinal 未校验上限**：只校验 `>0` 和重复，没有校验不超过题目测试点数量；恶意/错误 Agent 可以写入任意 ordinal。建议按 claim 时的 `testcaseRefs.size()` 校验。

### P2-13 邮件发送配额也存在“先查后写”竞争

**状态：静态确认（与 P2-2 同模式）。**

`EmailCodeService.send`（`:99-117`）先 `countSince` 和 `findLatestSent`，再 `insert`，没有锁；并发请求可以同时通过重发冷却和每小时配额。建议用与 P2-2 相同的原子计数/条件插入方案。

### P2-14 服务端调度线程池只有 1 个

**状态：静态确认。**

`@EnableScheduling` 未配置 `spring.task.scheduling.pool.size`。`JudgeLeaseReaper.reap`、`JudgeNodeService.markOfflineNodes`、`EmailCodeService.cleanup`、`CaptchaService.cleanup` 共用一个线程；一次大量过期租约回收会阻塞节点离线检测和清理任务。建议按任务类型拆分调度器或设置线程池大小，并给 reaper 的批量处理加 `LIMIT`/分批。

### P2-15 CI 没有真正覆盖 judge-core / judge-agent

**状态：静态确认。**

`.github/workflows/deploy-server.yml:81` 使用：

```bash
./mvnw -B -pl server -am clean verify
```

`server` 只依赖 `judge-protocol`，不依赖 `judge-core` / `judge-agent`；`-am` 不会构建这两个模块。因此部署流水线不会运行 judge-core 的 20 个测试和 judge-agent 的 18 个测试。工作流注释说会构建 `judge-core`，与实际依赖图不符。

建议：改为根目录 `./mvnw -B verify`（或显式 `-pl server,judge-core,judge-agent -am`），并加入 MySQL 集成测试/静态检查。

## 5. P3 与可维护性

- `runWrapper` 是死配置：`ServerJudgeProperties.java:64`、`judge-core/.../JudgeProperties.java:73` 都声明了它，`JudgeTaskService` 会下发，但 `IsolateJudgeEngine` 从未读取；文档也承认“保留字段”。建议删除或真正实现，避免误导。
- `SubmissionCaseMapper.xml:16-20` 使用 `ON DUPLICATE KEY UPDATE ... VALUES(...)`，MySQL 8.0.20+ 已弃用，未来版本可能移除；改用行别名或 `AS new ON DUPLICATE KEY UPDATE col = new.col`。
- `FileSystemTestcaseRepository.locks`（`:41`、`:368`）按 problemId 永久累积 `ReentrantReadWriteLock`，长期运行会缓慢泄漏；可在无引用时清理，或改用固定大小的锁分段。
- 测试点文件仓库的孤儿文件：`ProblemService.delete` 吞掉 `deleteProblem` 异常（`:127-131`），`replace`/`delete` 的 `deleteQuietly` 也忽略失败；长期运行可能积累无主 ZIP/manifest，建议加定期孤儿清理任务或在监控中暴露。
- `JudgeNodeService.heartbeat` / `ensureNode`（`:40-100`）是“先 find 再 insert”，两个并发的首次心跳可能撞 `uk_judge_nodes_key` 返回 500；建议捕获 `DuplicateKeyException` 后转为 update。
- `JudgeNodeService.parseLanguages`（`:146-154`）对数据库中的非法枚举值直接 `Language.valueOf`，管理端 `GET /admin/judge-nodes` 可能 500；建议容错跳过并告警。
- `TagMapper.findAllWithUsage` / `ProblemScopeMapper.findAllWithUsage` 使用相关子查询，标签/scope 很多时会退化为 N 次扫描；当前字典规模很小，属于 P3。
- `JwtAuthenticationFilter` 对每个携带 token 的请求都查一次 `users`（`:49`），包括公开接口；俱乐部规模可接受，但可以按 token 版本/短期缓存优化。
- `PageResult.totalPages()` 使用 `int`，当 `total` 很大时可能溢出（`:23-25`）；改为 long 或返回 `long`。
- `TestcaseZipReader` / `HttpJudgeAgentClient` 的 `readAllBytes` 没有大小上限；服务端返回体通常可信，但作为防御性编程应限制错误体/解压大小。
- `JudgeTaskService.claim` 每个任务重复调用 `testcaseRepository.listRefs` 解析同一 manifest；批量领取同一题目时可缓存一次。
- `ProblemService.delete` 在数据库提交后才删文件，删文件失败只记日志；这是有意避免 DB 锁与文件锁交叉，但需要补偿任务。
- `SubmissionCaseWriter` 的 upsert 对 100 个 case 生成一条大 SQL，`rewriteBatchedStatements=true` 对其无帮助；当前 100 个上限可接受。
- `EmailCodeService.send` 在请求线程做 SMTP（连接 5s/读 10s），高峰会占用 Tomcat 线程；已有有界超时，建议后续改异步队列。
- `application.yaml` 的 `forward-headers-strategy: framework` 会信任 `X-Forwarded-*`，直接暴露服务时可用于伪造 CAPTCHA 限流 IP；注释已警告，部署上必须只允许反向代理访问。
- `ProblemService.updateStatus` 先 `requireProblem` 再 `updateStatus`，并发删除时 `UPDATE` 影响 0 行但仍返回成功；可检查 affected rows。
- `SubmissionMapper.countAccepted`（用户是否已通过某题）和 `UserMapper.countAcceptedProblems` 只按 `user_id + problem_id/status` 过滤，现有索引是 `(user_id, id)`；单个用户提交很多时会扫描该用户全部提交。建议增加 `(user_id, problem_id, status)` 复合索引。

## 6. 性能测量

### 6.1 接口延迟（MySQL 8.4，单线程 30 次）

| 接口 | p50 | p95 | p99 |
| --- | ---: | ---: | ---: |
| `GET /catalog`（6k 题） | 21.6ms | 27.4ms | 28.0ms |
| `GET /catalog?keyword=...` | 10.8ms | 13.8ms | 15.7ms |
| `GET /catalog?tagId=...&tagMatch=ALL` | 25.3ms | 28.0ms | 28.1ms |
| `GET /problems/1` | 4.0ms | 5.9ms | 7.9ms |
| `GET /submissions/1` | 3.3ms | 4.1ms | 4.5ms |
| `GET /submissions?problemId=1`（30k 条） | 43.2ms | 46.0ms | 49.8ms |
| `GET /users/2` | 9.2ms | 9.9ms | 10.0ms |
| `GET /meta/tags` | 5.7ms | 6.0ms | 6.5ms |
| `GET /admin/problems` | 10.1ms | 14.5ms | 14.7ms |
| `POST /auth/login`（BCrypt） | 55.4ms | 57.5ms | 57.5ms |

16 并发：

| 接口 | p50 | p95 |
| --- | ---: | ---: |
| `GET /catalog` | 54.1ms | 102.5ms |
| `GET /submissions?problemId=1` | 140.2ms | 185.9ms |
| `GET /problems/1` | 8.5ms | 15.0ms |

### 6.2 判题并发

| 指标 | READ COMMITTED | REPEATABLE READ |
| --- | ---: | ---: |
| claim 请求 | 467 | 431 |
| claim p50 / p95 / p99 | 22.9 / 73.4 / 265.1ms | 24.0 / 56.1 / 62.0ms |
| claim 500 | 0 | 67（15.5%） |
| result p50 / p95 | 83.0 / 98.6ms | 82.1 / 98.8ms |
| submit p50 / p95 | 81.9 / 100.5ms | 80.8 / 99.6ms |
| 完成 / 重复领取 | 2300 / 0 | 2300 / 0 |

### 6.3 回收与上传

- 100 条过期租约：reaper 1.34s 内全部 requeue；late result 返回 409；第 3 次过期后 100 条全部 `SYSTEM_ERROR`，`judged_at` 全部写入。
- 10 个测试点 × 20 次 replace，与 claim 并发：无 500/409；replace p50 7.0ms，max 10.6ms。
- 测试点上传内存放大见 P1-4。

## 7. 已验证正常的行为

- `mvn verify` 85 个测试全绿。
- 真实 Agent + Isolate 的 C++/Java/Python 编译、运行、TLE、RE/CE、Special Judge 全部符合预期。
- claim 不重复领取（2300 个任务，0 重复）；重复结果幂等；旧 token 返回 409；accepted_count 不重复增加。
- reaper 能区分 requeue 与达到 `maxAttempts` 的失败；late result 被拒绝。
- 测试用例 bundle 的 SHA-256 校验、按测试点下载、Agent 缓存命中/落盘正常。
- 隐藏题目、测试点、checker 的权限隔离正确：匿名 401/403，作者/管理员可见；匿名提交详情不返回代码和逐测试点结果。
- 分页参数 `page<1`、`size<1`、`size>100` 会被钳制（正常范围内）。
- 删除题目与“结果回报”并发时，结果返回 409/404，没有出现 500；删除操作本身成功。
- 删除 key 的历史引用更新在 20k 行时耗时 0.18s（但见 P2-5 的规模风险）。

## 8. 优先修复建议

1. **P0-1**：立即去掉 `CatalogMapper.xml` 的字符 `CAST`，并增加 MySQL catalog 集成测试。
2. **P0-2**：重写 claim 的加锁方式（`SKIP LOCKED` / 原子 UPDATE / 单任务事务 / READ_COMMITTED + 重试）；先做 MySQL 8 节点并发回归。
3. **P0-3**：轮换并移除配置中的默认 SMTP/JWT 凭据，改为启动时强制外部注入。
4. **P1-1 / P1-2**：把 judge key、题目删除改成软删除/异步清理；claim 对删除竞争返回 404/409 或重试，不返回 500。
5. **P1-3**：把验证码/邮箱验证码的“读取 + 计数 + 失效”改成单连接原子操作，消除 `REQUIRES_NEW` 嵌套连接；再评估连接池。
6. **P1-4**：增加请求体上限，测试点上传改流式/分片，降低内存复制。
7. **P2**：分页 offset、CAPTCHA 限流、提交列表 SQL、`judge_message` 列类型、OpenAPI 契约。
8. **工程化**：CI 改为根目录 `./mvnw verify`，增加 MySQL 集成测试、并发测试和 secret scanning。

## 9. 复现与证据

- 构建：`./mvnw -B verify`（日志：`/tmp/opencode/ioj-check/logs/mvn-verify.log`）。
- MySQL 测试库：`ioj_check`（`schema.sql` + `seed.sql`）。
- 动态脚本：
  - `/tmp/opencode/ioj-check/scripts/bench.py` 接口延迟；
  - `stress1.py` 8 Agent claim/心跳/结果并发；
  - `reaper.py` 过期租约与旧 token；
  - `keydelete2.py` 删除 key 与 claim 竞争；
  - `problemdelete.py` 删除题目/替换测试点与 claim 竞争；
  - `attempt_race.py`、`login_pool.py`、`register_pool.py` 认证计数与连接池；
  - `memory.py` 测试点上传内存；
  - `e2e.py` 真实 Agent 判题；
  - `result_vs_delete.py` 结果回报与删除题目竞争。
- 关键日志：
  - `/tmp/opencode/ioj-check/logs/server.log`：catalog collation 500；
  - `/tmp/opencode/ioj-check/logs/server-claim-deadlock.log`：REPEATABLE READ claim 死锁；
  - `/tmp/opencode/ioj-check/logs/server-rc.log`：READ COMMITTED 下删除题目/删除 key 的 500；
  - `/tmp/opencode/ioj-check/logs/server-security.log`：认证连接池耗尽、长 judge_message、分页 SQL 错误；
  - `/tmp/opencode/ioj-check/logs/agent.log`：Agent 启动、缓存和 Isolate 执行。
- 测试结束后 server 和 agent 已停止；`ioj_check` 库仍保留测试数据，可按需清理：

```sql
DROP DATABASE IF EXISTS ioj_check;
DROP USER IF EXISTS 'ioj_check'@'localhost';
DROP USER IF EXISTS 'ioj_check'@'127.0.0.1';
```

本次检查只写入了本报告，没有修改源码、配置或测试文件。
