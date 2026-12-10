# 开发指南

本文说明 iOJ 的模块与分层约定、扩展方式、测试方法和常见踩坑，读者为后端、判题模块和前端开发人员。运行环境与配置见 [部署与运维](04-deployment.md)，接口契约见 [前端 API 文档](../api/frontend/README.md)。

> 返回目录：[后端文档索引](README.md)

## 1. 代码结构

```text
iOJ/                         # 父 POM，聚合 judge-protocol / judge-core / judge-agent / server
├── judge-protocol/          # 主服务器与判题 Agent 共用
│   ├── SubmissionStatus
│   ├── Language
│   ├── JudgeTask / JudgeTestcaseRef / JudgeLanguageConfig
│   ├── JudgeResult / JudgeCaseResult
│   ├── JudgeTaskClaimRequest / JudgeTaskClaimResponse
│   ├── TestcaseBundleFormat
│   └── ProtocolVersion
├── judge-core/              # 判题执行核心
│   ├── JudgeContext / JudgeSubmission / JudgeProblem / JudgeTestcase
│   ├── JudgeOutcome / OutputComparator / LanguageCommands
│   ├── config               JudgeProperties / LanguageConfig / Isolate / Checker
│   ├── sandbox              Sandbox（接口）/ IsolateSandbox / SandboxCommand / SandboxResult
│   │                        SandboxFiles / Limits / Commands / IsolateMeta / StreamCollector
│   ├── answer               AnswerChecker（接口）/ TextAnswerChecker / ProgramAnswerChecker
│   │                        DisabledAnswerChecker / AnswerCheckerFactory
│   └── engine               JudgeEngine（接口）/ IsolateJudgeEngine
├── judge-agent/             # 独立判题进程
│   ├── AgentRunner / AgentTaskMapper / AgentProperties
│   ├── TestcaseCache / TestcaseZipReader
│   └── HttpJudgeAgentClient
├── server-tests/            # Python + pytest 黑盒测试（api / judge / stress）
└── server/                  # Web API + 数据库 + 调度
    └── me.iynotuo.judge
        ├── ServerApplication.java
        ├── common           ApiResponse / PageQuery / PageResult / JsonResponses / ErrorCode / 业务枚举
        ├── config           SecurityConfig / ServerJudgeProperties / *Properties
        ├── security         JwtTokenProvider / JwtAuthenticationFilter / JudgeKeyAuthenticationFilter / LoginUser / Rest*Handler
        ├── user             entity / mapper / service / controller / dto / mail
        ├── problem          entity / mapper / service / controller / dto
        ├── testcase         TestcaseRepository / FileSystemTestcaseRepository / manifest / ZIP
        ├── submission       entity / mapper / service / controller / dto
        └── judge            JudgeTaskService / JudgeResultService / JudgeLeaseReaper
                             JudgeKeyService / JudgeNodeService
```

`server` 只依赖 `judge-protocol`，不依赖 `judge-core`；`judge-core` 的 `JudgeProperties` 是 Agent/Core 的执行配置。`server-tests` 是独立的 Python 测试工程，不参与 Maven 构建。

分层职责：

| 层 | 做什么 | 不做什么 |
| --- | --- | --- |
| Controller | 参数绑定、`@Valid`、`@PreAuthorize`、把 `LoginUser` 传给 Service、包装 `ApiResponse` | 不写业务分支、不碰 Mapper |
| Service | 事务边界、权限与领域校验、组装 VO | 不处理 HTTP 细节 |
| Mapper | SQL（XML），入参是实体或 `Criteria`/`@Param` | 不含业务判断 |
| judge-core/engine | 编排判题（编译 → 逐点运行 → 判定 → 聚合），返回 `JudgeOutcome` | 不直接写数据库（由 `JudgeResultService` 落库） |
| judge-core/sandbox | 起进程、加限额、读回输出（`IsolateSandbox` 实现） | 不知道"答案""判定""提交" |
| judge-core/answer | 判定一个测试点是否正确（文本比对 / 作者判题器） | 不知道沙箱命令行和引擎流程 |

约定：

- **构造器注入**（不用 `@Autowired` 字段注入），便于单元测试。
- 对外模型用 `record`；MyBatis 结果行用 `@Data` POJO（`*Row`、`TestcaseSummaryVO`），因为 MyBatis 对 record 构造器映射需要额外配置。
- 数据库实体不直接序列化给前端；`UserVO` 里永远没有 `passwordHash`，`TestcaseDetailVO` 只给作者。
- 异常统一抛 `BusinessException(ErrorCode.XXX)`，不得返回 `null` 让上层猜。

## 2. 新增一个接口（示例：题目统计）

需求：`GET /api/v1/problems/{id}/stats` 返回提交数、通过数、通过率、不同通过人数。

1. **DTO**（`problem/dto/ProblemStatsVO.java`）

```java
package me.iynotuo.judge.problem.dto;

public record ProblemStatsVO(long submitCount, long acceptedCount, double acceptRate, long solvedUsers) {
}
```

2. **Mapper**（`ProblemMapper` + XML）

```java
ProblemStatsRow findStats(@Param("problemId") Long problemId);
```

```xml
<select id="findStats" resultType="me.iynotuo.judge.problem.mapper.ProblemStatsRow">
    SELECT p.submit_count, p.accepted_count,
           (SELECT COUNT(DISTINCT user_id) FROM submissions s
             WHERE s.problem_id = p.id AND s.status = 'ACCEPTED') AS solved_users
    FROM problems p WHERE p.id = #{problemId}
</select>
```

3. **Service**（`ProblemService#getStats`）：查不到题目抛 `PROBLEM_NOT_FOUND`，计算 `acceptRate` 时避免除零。

4. **Controller**：加到 `ProblemController`：

```java
@GetMapping("/{id}/stats")
public ApiResponse<ProblemStatsVO> stats(@PathVariable Long id) {
    return ApiResponse.ok(problemService.getStats(id));
}
```

5. **Security**：`GET /api/v1/problems/{id}` 由 `/api/v1/problems/*` 放行，但该规则只匹配单段路径；新增 `/api/v1/problems/{id}/stats` 这类两段接口时，必须在 `SecurityConfig` 显式加规则，并放在更宽的规则之前。否则该接口默认要求登录，匿名请求返回 `401`。

6. **测试**：在 `server-tests/api/` 下新增或扩展现有 `test_*.py`；接口流程可参考 `test_api_flow.py`，权限矩阵参考 `test_security_matrix.py`，OpenAPI 变更跑 `test_openapi.py`（见第 6 节）。

## 3. 新增一门语言

1. `judge-protocol/src/main/java/me/iynotuo/judge/protocol/Language.java` 加枚举值（如 `GO`）。数据库存的就是枚举名。
2. `application.yaml`：

```yaml
ioj:
  judge:
    languages:
      GO:
        display-name: Go 1.22
        source-file: main.go
        compile-command: go build -o main main.go
        run-command: ./main
        time-multiplier: 1.5
        isolate-processes: 1
        isolate-memory-extra-mb: 16
        probe-commands:
          - go version
```

> `run-wrapper` 是协议保留字段，当前 Isolate 引擎不使用；新增语言可以不配置。

3. 判题机安装 `go`，重启 Agent。`GET /meta/languages` 会自动出现新语言，前端无需改代码。

`probe-commands` 是必填项：Agent 启动时逐条执行，每条退出码必须为 0；任意语言缺少探测命令或探测失败，Agent 都会以退出码 `78` 拒绝启动。`source-file` 和 `run-command` 也不得为空。

## 4. 替换沙箱或判题流程

见 `03-judge.md` 的「判题执行位置与引擎」与 §2.1「代码分层」。要点：

- 当前只有 `IsolateJudgeEngine` 一个引擎，固定驱动 `IsolateSandbox`；没有按配置切换引擎的机制。
- 优先只写一个 `Sandbox` 实现（`me.iynotuo.judge.core.sandbox` 包）：把"起进程、加限额、读回输出"做完，然后在 `IsolateJudgeEngine` 中替换 `new IsolateSandbox(...)`。新沙箱应保持与 Isolate 相同的限额语义和 `SandboxResult` 字段。
- 真要替换整条流程时，实现 `JudgeEngine`（放在 `me.iynotuo.judge.core.engine` 包，与现有实现同级）并替换 `IsolateJudgeEngine` 的 Bean 注册。两个实现同时标注 `@Component` 会导致 `JudgeEngine` 注入冲突，必须先移除或停用旧实现。
- 返回的 `JudgeOutcome` 语义要与现有引擎一致：`status` 取第一个失败测试点的状态，`cases` 按执行顺序，失败即停。
- **不得自己判断"答案对不对"**：把选手输出交给 `AnswerChecker`（由 `AnswerCheckerFactory` 创建），这样文本比对与作者判题器对新引擎自动生效。
- `MEMORY_LIMIT_EXCEEDED` 通过沙箱的 `SandboxResult.outOfMemory()` 判定，同时写入 `memoryUsedKb`（`IsolateSandbox` 已提供参考实现）。
- 题目有 `checkerCode` 且 Agent 本地 `checker.enabled=true` 时使用 `ProgramAnswerChecker`；`checker.enabled=false` 时 `AnswerCheckerFactory` 返回 `DisabledAnswerChecker`（判 `CHECKER_ERROR`）。
- 修改后确认 Agent 启动日志/失败信息符合预期，并在真实 Isolate 环境验证编译、运行、超时、内存超限和清理路径。

## 5. 数据库脚本规则

- `schema.sql` 以 **MySQL 8** 为目标版本，`server-tests` 会在真实 MySQL 8 上执行它；建表语句不带 `ENGINE/CHARSET/COMMENT`，库级字符集由 `CREATE DATABASE ... utf8mb4` 指定。
- 改表时同步更新 `schema.sql` 与 `02-database.md`。
- 判题 claim 使用内存队列 + `markClaimed ... WHERE id=? AND status='PENDING'` 的 CAS，不使用 `PENDING` 范围的 `SELECT ... FOR UPDATE`，也无须 `SKIP LOCKED`。MySQL 默认隔离级别下的并发回归由 `server-tests/judge/test_claim_concurrency.py` 覆盖。
- Mapper SQL 直接在 MySQL 8 上执行：`CAST(NULL AS BIGINT)` 会语法错误，需要占位空列时写 `NULL AS column_alias` 或 `CAST(NULL AS SIGNED)`；字符/整数类型可用 `CAST(NULL AS CHAR(n))` / `CAST(NULL AS INTEGER)`。测试会真实执行所有 mapper SQL。

## 6. 测试

后端测试已从 Maven 工程迁移到 `server-tests/`：Python 3.12+ + pytest 黑盒测试，直接启动打包后的 server/agent 进程，不再使用 JUnit 或 H2。Maven 只负责构建，`./mvnw test` 不包含后端测试。

### 6.1 运行测试

前置条件：

- JDK 21（构建 server/agent jar）和仓库自带的 `./mvnw`；
- Python 3.12+ 与 [uv](https://docs.astral.sh/uv/)；
- Docker（默认启动 MySQL 8 容器），或通过 `IOJ_TEST_DB_HOST` / `IOJ_TEST_DB_PORT` / `IOJ_TEST_DB_USER` / `IOJ_TEST_DB_PASSWORD` 指向外部 MySQL；
- 只有 `e2e` 用例需要真实 Isolate（安装见 [06-isolate.md](06-isolate.md)）；`test_agent_bootstrap.py` 用假 Isolate 验证拒绝启动路径。

```bash
cd server-tests
uv sync --frozen

# API、内部协议、租约/队列等，不依赖真实 Isolate
uv run pytest -m 'not e2e and not stress'

# 真实 Isolate 端到端（四语言、判题器、输出比对、缓存）
uv run pytest -m e2e

# 并发与压力
uv run pytest -m stress
```

- `uv run pytest` 默认执行全部用例（含 e2e/stress）；本地没有 Docker 或 Isolate 时不要直接跑。
- 测试在 `support/server.py` 中按需构建 jar：jar 不存在时执行 `./mvnw -q -Dmaven.test.skip=true package`。修改主代码后设置 `IOJ_TEST_REBUILD=1` 强制重建，或先手动打包。
- 测试进程、server/agent 日志和 testcase 根目录在 `server-tests/.artifacts/<runid>/`；该目录已被 gitignore。
- 需要固定 Isolate 路径时设置 `IOJ_TEST_ISOLATE_BINARY`。

### 6.2 测试组织

| 目录/文件 | 覆盖内容 |
| --- | --- |
| `api/` | 公共 HTTP API：注册登录、JWT、图形/邮箱验证码、统一题库/外部题库、题目与测试点、判题器、提交、管理员、限额、权限矩阵 |
| `api/test_openapi.py` | 启动启用 OpenAPI 的 server，对比 `/v3/api-docs` 与 `openapi/ioj-api-v1.json`，并验证静态契约可访问 |
| `judge/test_internal_protocol.py` | 内部协议：claim、测试用例下载与 SHA-256、心跳、结果回报、重复回报、release、鉴权 |
| `judge/test_agent_bootstrap.py` | Agent 启动：协议配置、工具链探测、缺少 Isolate 拒绝启动 |
| `judge/test_claim_concurrency.py` | 20 个消费者并发 claim，确认无重复、无死锁 |
| `judge/test_lease_reaper.py` / `test_pending_queue.py` / `test_queue_recovery.py` | 租约回收、内存队列顺序/去重、server 重启后的 PENDING/租约恢复 |
| `judge/test_judge_e2e.py`、`test_program_checker.py`、`test_output_comparator.py`、`test_testcase_cache.py`、`test_isolate_command.py` | 真实 Isolate：CPP/C/PYTHON3/JAVA AC、WA/CE/RE/TLE、Special Judge、输出比对、缓存刷新、命令行限额 |
| `stress/` | 热点接口并发、提交突发、验证码/限流并发 |

标记：`api`、`judge`、`e2e`、`stress`、`mysql`、`isolate`、`slow`；`-m` 可组合筛选。

### 6.3 测试基础设施

- `conftest.py` 负责会话级 MySQL、假 SMTP（`aiosmtpd`）、`ServerFactory` 和常用 fixture；每个 server 使用独立数据库 `ioj_test_<runid>_<name>`，启动时执行 `schema.sql` 与 `seed.sql`。
- `support/server.py` 生成 server 的临时 YAML 配置，并用 `java -jar` 启动进程；`ServerOptions` 控制验证码、邮件、OpenAPI、自动发布、租约、reaper、限额等配置。
- 常用 server fixture：
  - `default_server`：关闭图形/邮箱验证码，用于大多数 API 流程；
  - `auth_server`：打开验证码与邮件，SMTP 指向本地假服务，用于注册/找回密码；
  - `lease_server`：2 秒租约、250 毫秒 reaper，用于租约回收；
  - `limits_server`：收紧测试点字节数、数量与代码长度，用于限额边界；
  - `review_server`：关闭自动发布，用于审核可见性；
  - `protocol_server` / `queue_server` / `stress_server` / `e2e_server`：内部协议、队列、压力与 e2e 场景。
- 需要特殊配置时用 `server_factory.start(ServerOptions(...))` 启动独立实例，不要修改全局 fixture；需要独立数据时用 `clean_db` 或独立数据库，避免断言总数时互相干扰。
- 生产默认行为不变：注册默认需要图形验证码；`default_server` 只是在测试配置中关闭了它，`auth_server` 会显式打开。

### 6.4 调度队列边界

- 当前只支持单个主服务器实例；多实例会让启动恢复和 reaper 互相干扰。
- 启动恢复只处理租约已过期的 `JUDGING`；未过期任务由原 Agent 继续持有，等 reaper 在租约到期后处理。
- 运行时直接执行 SQL 插入 `PENDING` 不会自动进入内存队列，必须重启 server 触发启动恢复；当前没有定期对账。
- 队列允许存在陈旧 id；claim 的 `markClaimed` 条件更新会在数据库侧丢弃它们。

## 7. 前端与辅助工具

正式前端在 `client/`（React 19 + Vite + TanStack Router/Query + Tailwind）。开发时在 `client/` 下执行：

```bash
pnpm install
pnpm dev
```

Vite 开发服务器默认监听 `5173` 端口（`host: true`，局域网可访问），并把 `/api` 代理到 `IOJ_API_PROXY_TARGET`（见 `client/.env.example`）；后端默认只允许 `http://localhost:5173` 跨域，改端口时同步设置 `IOJ_CORS_ORIGINS`。

正式前端是 `client/`；仓库不把其他本地客户端作为发布产物或文档依据。

外部题库同步脚本在 `scripts/sync_clist_problems.py`，使用方法见 [外部题库同步](09-catalog-sync.md)。

## 8. 框架注意事项

| 主题 | 说明 |
| --- | --- |
| Jackson 3 | Boot 4 默认使用 Jackson 3（包名 `tools.jackson.*`）。DTO 用 record 即可；`JsonNode.asString()` 替代了 `asText()` |
| jjwt | `jjwt-jackson` 依赖 Jackson 2（`com.fasterxml.*`），与 Jackson 3 共存无冲突，只用于 JWT 内部序列化 |
| Spring Security 7 | 无 `WebSecurityConfigurerAdapter`；用 `SecurityFilterChain` Bean。没有配 `UserDetailsService`，因此在 `ServerApplication` 里排除了 `UserDetailsServiceAutoConfiguration`，避免启动时打印随机密码 |
| 枚举写入数据库 | MyBatis 默认 `EnumTypeHandler` 存 `name()`，读取按名字映射，所以枚举改名等于要重建数据，**不得随意重命名** |
| LocalDateTime | MyBatis 自动映射 `DATETIME`；Jackson 3 序列化为 ISO-8601，前端按字符串处理即可 |
| 自增主键 | `<insert useGeneratedKeys="true" keyProperty="id">`，插入后实体 id 会被回填；但 **`insertBatch`（`<foreach>`）不会回填**，批量插入后需要按唯一键再查一次（参考 `ProblemService` 的样例批量写入） |
| 事务 + 长任务 | `JudgeTaskService.claim` 和 `JudgeResultService.apply` 都使用短事务；Agent 在事务外执行判题。`ProblemService.delete` 用 `TransactionTemplate` 先提交数据库删除，再清理 testcase 目录，避免长事务持锁 |
| 事务 + 抛异常 | 想让"失败也要留痕"的写入（例如验证码输错次数）不被外层事务回滚，必须走**另一个 Bean** 的 `@Transactional(propagation = REQUIRES_NEW)`（见 `EmailCodeAttemptRecorder`）。同一个类里自调用不会经过代理，`REQUIRES_NEW` 等于没写 |
| 邮件 | `spring-boot-starter-mail` 只在设置了 `spring.mail.host` 时才会创建 `JavaMailSender`；`ioj.email-code.enabled=true` 的上下文必须有这个 Bean，否则启动即失败（有意的 fail-fast）。发信逻辑藏在 `EmailCodeSender` 接口后面，测试使用本地假 SMTP 服务接收邮件，不连真实邮箱 |

## 9. 代码风格与协作

- 4 空格缩进；类/方法命名用英文，注释与用户可见文案用中文。
- 一个文件一个公开类；Controller 按资源聚合，不得按一个接口一个类的方式拆分。
- 新增错误码加到 `ErrorCode`（业务号段：用户 2xxx、题目 3xxx、提交 4xxx）。
- 提交前先执行 `./mvnw -B -Dmaven.test.skip=true package`，再在 `server-tests` 下跑 `uv run pytest -m 'not e2e and not stress'`；改 SQL 时至少跑这组 API/judge 用例（测试会真实执行所有 mapper 和 `schema.sql`）。
- Git 提交信息建议：`feat(problem): 支持按标签筛选`、`fix(judge): 修复 Java 超时判定`。
- 前端字段变更属于破坏性变更，需同步更新 [前端 API 文档](../api/frontend/README.md)。

## 10. 已知简化与后续方向

| 简化 | 影响 | 改进 |
| --- | --- | --- |
| 正式前端尚未完成 | `client/` 目前只有题库等页面的骨架 | 按 [前端 API 文档](../api/frontend/README.md) 对接，服务端契约保持稳定 |
| 无 refresh token | 7 天后需重新登录 | 增加 refresh token + 轮换 |
| 无提交频率限制 | 恶意用户可以刷提交 | 每用户每分钟限 N 次（Redis 或 DB 计数） |
| 无比赛/榜单 | 只能练题 | 新增 contest 相关表与聚合查询 |
| 判题 Agent 使用 Isolate 沙箱 | 需要安装与授权（不在 `isolate` 组则无法执行） | 按 06-isolate.md 配置；server 不执行判题，Agent 没有无沙箱回退 |
| 计数冗余字段 | 极端并发下可能略有偏差 | 定时对账任务修正 `submit_count` / `accepted_count` |
| 无审计日志 | 管理员操作不可追溯 | 增加 `admin_audit_logs` |

