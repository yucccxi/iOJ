# 开发指南

本文说明 iOJ 的模块与分层约定、扩展方式、测试入口和常见踩坑，读者为后端、判题模块和前端开发人员。运行环境与配置见 [部署与运维](04-deployment.md)，接口契约见 [前端 API 文档](../api/frontend/README.md)。

> 返回目录：[后端文档索引](README.md)

## 1. 代码结构

```text
iOJ/                         # 父 POM，聚合 judge-protocol / judge-core / judge-agent / server
├── judge-protocol/          # 主服务器与判题 Agent 共用
│   ├── ProblemType
│   ├── SubmissionStatus
│   ├── Language
│   ├── JudgeTask / JudgeTestcaseRef / JudgeLanguageConfig
│   ├── JudgeResult / JudgeCaseResult
│   ├── JudgeHello / JudgeHelloAck / JudgeCaseProgress
│   ├── JudgeTaskHeartbeat
│   ├── JudgeTaskResult / JudgeTaskResultAck / JudgeTaskCancelled / JudgeTaskRelease
│   ├── JudgeWsMessage / JudgeWsMessageType / JudgePing / JudgePong / JudgeWsError
│   ├── TestcaseBundleFormat
│   └── ProtocolVersion
├── judge-core/              # 判题执行核心
│   ├── JudgeContext / JudgeSubmission / JudgeProblem / JudgeTestcase
│   ├── JudgeOutcome / OutputComparator / LanguageCommands
│   ├── config               JudgeProperties / LanguageConfig / Isolate / Checker / Interactor
│   ├── sandbox              Sandbox（接口）/ IsolateSandbox / SandboxCommand / SandboxResult
│   │                        InteractiveCommand / InteractiveResult / SandboxFiles / Limits / Commands / IsolateMeta / StreamCollector
│   ├── answer               AnswerChecker（接口）/ TextAnswerChecker / ProgramAnswerChecker
│   │                        ProgramMessages / AnswerCheckerFactory
│   └── engine               JudgeEngine（接口）/ IsolateJudgeEngine（含交互题分支）
├── judge-agent/             # 独立判题进程
│   ├── AgentRunner / AgentBootstrap / DefaultAgentBootstrap / AgentTaskMapper / AgentProperties
│   ├── JudgeAgentWebSocketClient / JudgeAgentEvent
│   ├── TestcaseCache / TestcaseZipReader
│   ├── HttpJudgeAgentClient（只保留 config/testcase 下载）
│   └── TaskCancelledException（下载取消）
├── server-tests/            # Python + pytest 黑盒测试（api / judge / stress）
└── server/                  # Web API + 数据库 + 调度
    └── me.iynotuo.judge
        ├── ServerApplication.java
        ├── common           ApiResponse / PageQuery / PageResult / JsonResponses / ErrorCode / 业务枚举
        ├── config           SecurityConfig / ServerJudgeProperties / *Properties
        ├── security         JwtTokenProvider / JwtAuthenticationFilter / JudgeKeyAuthenticationFilter / LoginUser / Rest*Handler
        ├── user             entity / mapper / service / controller / dto / mail
        ├── problem          entity / mapper / service / controller / dto（TestcaseArchiveService 编排 ZIP 导入）
        ├── testcase/        文件仓库与 ZIP 批量导入
        │   ├── archive      TestcaseArchiveParser（ZIP/JSON 流式解析）
        │   ├── bundle       TestcaseZipReader / TestcaseZipWriter / StagedTestcaseWriter / StagedTestcase
        │   ├── model        TestcaseBundle / TestcaseContent / TestcaseInfo / TestcaseInput / TestcaseManifest / TestcaseRef
        │   └── repository   TestcaseRepository / FileSystemTestcaseRepository / TestcaseRepositoryProperties / TestcaseStaging 及异常
        ├── submission       entity / mapper / service / controller / dto
        └── judge            JudgeTaskService / JudgeResultService / JudgeKeyService / JudgeNodeService
            └── ws           JudgeWebSocketConfig / JudgeWebSocketHandler / JudgeSessionRegistry
                             JudgeTaskDispatcher / JudgeActiveTaskRegistry / JudgeCompletedProgressCache
                             JudgeConnectionHeartbeat / JudgeLeaseReaper / JudgeProgressCleanup
```

`server` 只依赖 `judge-protocol`，不依赖 `judge-core`；`judge-core` 的 `JudgeProperties` 是 Agent/Core 的执行配置。`server-tests` 是独立的 Python 测试工程，不参与 Maven 构建。

> v7 引入并被当前 v8 沿用的 Agent 本地任务状态以 `claimToken` 为作用域：`AgentRunner` 的 `runningTasks` 用 token 作为 key，收到 `task_cancelled` 只取消匹配 token 的 `RunningTask`；同一 submission 的新 claim 不受旧 claim 取消状态影响。`TestcaseCache` / `HttpJudgeAgentClient` 在下载过程中检查取消并抛 `TaskCancelledException`，`execute` 捕获后不发送 release、不回报结果；HTTP 409/测试用例哈希变化仍走 `TestcaseChangedException` 并发送 `task_release`。v8 交互题执行期间轮询 `cancelled`（及线程中断），取消时终止双方进程、唤醒阻塞 FIFO open、关闭 NIO 通道/管道并在 `finally` 清理两个 box、FIFO 与临时目录。

分层职责：

| 层 | 做什么 | 不做什么 |
| --- | --- | --- |
| Controller | 参数绑定、`@Valid`、`@PreAuthorize`、把 `LoginUser` 传给 Service、包装 `ApiResponse` | 不写业务分支、不碰 Mapper |
| Service | 事务边界、权限与领域校验、组装 VO | 不处理 HTTP 细节 |
| Mapper | SQL（XML），入参是实体或 `Criteria`/`@Param` | 不含业务判断 |
| Judge WS handler | 解析 `{type,payload}`、校验消息、管理连接生命周期 | 不直接写 SQL；注册后的消息交给单线程 executor，`hello` 注册阶段仍在容器线程执行 DB 校验；DB/调度交给 Service |
| judge-core/engine | 编排判题（编译 → 逐点运行 → 判定 → 聚合），返回 `JudgeOutcome` | 不直接写数据库（由 `JudgeResultService` 落库） |
| judge-core/sandbox | 起进程、加限额、读回输出（`IsolateSandbox` 实现） | 不知道"答案""判定""提交" |
| judge-core/answer | 判定一个测试点是否正确（文本比对 / 作者判题器） | 不知道沙箱命令行和引擎流程 |

约定：

- **构造器注入**（不用 `@Autowired` 字段注入），便于单元测试。
- 对外模型用 `record`；MyBatis 结果行用 `@Data` POJO（`*Row`）；`TestcaseSummaryVO` 是服务层组装的响应 DTO，不作为 mapper `resultType`。
- 数据库实体不直接序列化给前端；`UserVO` 里永远没有 `passwordHash`，`TestcaseDetailVO` 只给作者和管理员。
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

6. **测试**：在 `server-tests/api/` 下新增或扩展现有 `test_*.py`；接口流程可参考 `test_api_flow.py`，权限矩阵参考 `test_security_matrix.py`；OpenAPI 变更先按 §6.1 重新生成契约，再跑 `test_openapi.py`（见 [后端测试](10-testing.md)）。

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

3. 重新构建并部署 server 与所有 judge-agent jar（`Language` 是 `judge-protocol` 共享枚举），在判题机安装 `go` 后重启 Agent。`GET /api/v1/meta/languages` 会自动返回新语言配置，前端无需改 API 调用；语法高亮等展示能力按需扩展。

`probe-commands` 是必填项：Agent 启动时逐条执行，每条退出码必须为 0；任意语言缺少探测命令或探测失败，Agent 都会以退出码 `78` 拒绝启动。`source-file` 和 `run-command` 也不得为空。

## 4. 替换沙箱或判题流程

见 `03-judge.md` 的「判题执行位置与引擎」与 §2.1「代码分层」。要点：

- 当前只有 `IsolateJudgeEngine` 一个引擎，固定驱动 `IsolateSandbox`；没有按配置切换引擎的机制。
- 优先只写一个 `Sandbox` 实现（`me.iynotuo.judge.core.sandbox` 包）：把"起进程、加限额、读回输出"做完，然后在 `IsolateJudgeEngine` 中替换 `new IsolateSandbox(...)`。新沙箱应保持与 Isolate 相同的限额语义和 `SandboxResult` 字段；若需支持交互题，还必须实现 `Sandbox.execInteractive(InteractiveCommand)`（默认实现抛 `UnsupportedOperationException`），保证双 box 原子借还、FIFO 桥接、双向输出计数、取消唤醒和清理，否则交互题任务会失败。
- 真要替换整条流程时，实现 `JudgeEngine`（放在 `me.iynotuo.judge.core.engine` 包，与现有实现同级）并替换 `IsolateJudgeEngine` 的 Bean 注册。两个实现同时标注 `@Component` 会导致 `JudgeEngine` 注入冲突，必须先移除或停用旧实现。
- 返回的 `JudgeOutcome` 语义要与现有引擎一致：`status` 取第一个失败测试点的状态，`cases` 按执行顺序，失败即停；交互器/判题器编译或准备失败返回 `CHECKER_ERROR` 且不产生 cases，交互题判定优先级与消息规则见 `03-judge.md` §3 与 `11-interactive.md`。
- **不得自己判断"答案对不对"**：标准题把选手输出交给 `AnswerChecker`（由 `AnswerCheckerFactory` 创建），这样文本比对与作者判题器对新引擎自动生效；交互题由引擎调用 `Sandbox.execInteractive` 按交互器退出码/消息协议判定，不要绕开 `ProgramMessages` 的截断与消息规则。
- `MEMORY_LIMIT_EXCEEDED` 通过沙箱的 `SandboxResult.outOfMemory()` 判定，同时写入 `memoryUsedKb`（`IsolateSandbox` 已提供参考实现）。
- 标准题有 `checkerCode` 时使用 `ProgramAnswerChecker`，没有则使用 `TextAnswerChecker`；checker 始终启用、无 `enabled` 开关（Agent 启动阶段探针失败会退出 `78`）；checker/interactor 严格互斥由题目接口层保证，交互题不走 `AnswerChecker`。
- 修改后确认 Agent 启动日志/失败信息符合预期，并在真实 Isolate 环境验证编译、运行、超时、内存超限、交互题双 box/FIFO 与清理路径。

## 5. 数据库脚本规则

- `schema.sql` 以 **MySQL 8** 为目标版本，`server-tests` 会在真实 MySQL 8 上执行它；建表语句不带 `ENGINE/CHARSET/COMMENT`，库级字符集由 `CREATE DATABASE ... utf8mb4` 指定。
- 改表时同步更新 `schema.sql` 与 `02-database.md`。
- 判题 claim 使用内存队列 + `markClaimed ... WHERE id=? AND status='PENDING'` 的 CAS，不使用 `PENDING` 范围的 `SELECT ... FOR UPDATE`，也无须 `SKIP LOCKED`。claim SQL 不写 `lease_expires_at`；dispatcher 在发送 WS `task` 前登记内存租约，发送失败时移除租约、释放 claim 并回队。并发回归由 `server-tests/judge/test_claim_concurrency.py`（并发 WS 连接）覆盖。
- Mapper SQL 直接在 MySQL 8 上执行：`CAST(NULL AS BIGINT)` / `CAST(NULL AS INTEGER)` 会语法错误，需要占位空列时写 `NULL AS column_alias`、`CAST(NULL AS SIGNED)` 或 `CAST(NULL AS CHAR(n))`。测试会真实执行所有 mapper SQL。

## 6. 测试

后端测试在 `server-tests/`，是 Python 3.12+ + pytest 黑盒测试：直接启动打包后的 server/agent 进程，不使用 JUnit、H2 或 mock HTTP。Maven 只负责构建，`./mvnw test` 不包含后端测试。

```bash
cd server-tests
uv sync --frozen
uv run pytest -m 'not e2e and not stress'
```

- 默认由 Docker 启动 MySQL 8，也可用 `IOJ_TEST_DB_HOST` 等变量指向外部 MySQL；`e2e` 用例还需要真实 Isolate。
- 测试目录、fixture、标记、CI 和排障见 [后端测试](10-testing.md)。
- `schema.sql` / `seed.sql` 改动后至少跑一遍 API/judge 用例；测试会在真实 MySQL 8 上执行它们。调度队列的启动恢复和运行时插入边界见 [判题设计](03-judge.md)。

### 6.1 手动生成 OpenAPI

`openapi/ioj-api-v1.json` 是受版本控制的 API 契约。普通构建只把仓库中的文件复制进 jar，不会生成或修改它。接口或 DTO 变更后，在仓库根目录执行：

```bash
./mvnw -Popenapi -pl server -am package
```

该 profile 会启动应用并请求 `/v3/api-docs`，覆盖 `openapi/ioj-api-v1.json` 后同步到 jar；启动时关闭数据库自检和启动恢复，因此生成过程不需要 MySQL。生成后先检查 `git diff openapi/ioj-api-v1.json`，确认变更符合预期，再在 `server-tests` 下运行 `uv run pytest api/test_openapi.py -q`。

只生成到临时目录做对比时，加 `-Dopenapi.output=<目录>`；例如：

```bash
./mvnw -Popenapi -pl server -am package -Dopenapi.output=/tmp/ioj-openapi
```

## 7. 前端与辅助工具

正式前端在 `client/`（React 19 + Vite + TanStack Router/Query + Tailwind）。开发时在 `client/` 下执行：

```bash
pnpm install
pnpm dev
```

Vite 开发服务器默认监听 `5173` 端口（`host: true`，局域网可访问），并把 `/api` 代理到 `IOJ_API_PROXY_TARGET`（见 `client/.env.example`）；后端默认只允许 `http://localhost:5173` 跨域，改端口时同步设置 `IOJ_CORS_ORIGINS`。

正式前端是 `client/`；仓库不把其他本地客户端作为发布产物或文档依据。

外部题库数据维护方式和当前限制见 [外部题库数据维护](09-catalog-sync.md)；当前仓库没有自动同步脚本。

## 8. 框架注意事项

| 主题 | 说明 |
| --- | --- |
| Jackson 3 | Boot 4 默认使用 Jackson 3（包名 `tools.jackson.*`）。DTO 用 record 即可；`JsonNode.asString()` 替代了 `asText()`。`TestcaseArchiveParser` 使用流式 `JsonParser` + `StreamReadConstraints`（最大嵌套深度 16、字符串长度受 `max-testcase-bytes` 约束）解析大测试数据 JSON，不要改成一次性读取整个 ZIP/JSON 到内存 |
| jjwt | `jjwt-jackson` 依赖 Jackson 2（`com.fasterxml.*`），与 Jackson 3 共存无冲突，只用于 JWT 内部序列化 |
| Spring Security 7 | 无 `WebSecurityConfigurerAdapter`；用 `SecurityFilterChain` Bean。没有配 `UserDetailsService`，因此在 `ServerApplication` 里排除了 `UserDetailsServiceAutoConfiguration`，避免启动时打印随机密码 |
| 枚举写入数据库 | MyBatis 默认 `EnumTypeHandler` 存 `name()`，读取按名字映射，所以枚举改名等于要重建数据，**不得随意重命名** |
| LocalDateTime | MyBatis 自动映射 `DATETIME`；Jackson 3 序列化为 ISO-8601，前端按字符串处理即可 |
| 自增主键 | `<insert useGeneratedKeys="true" keyProperty="id">`，插入后实体 id 会被回填；但 **`insertBatch`（`<foreach>`）不会回填**，需要生成键时按业务唯一键重新查询 |
| 事务 + 长任务 | `JudgeTaskClaimer.claimOne` 的 CAS 和 `JudgeResultService.apply` 都使用短事务；`buildTask` 在 claim 事务外读取 testcase manifest，dispatcher 在发送前登记内存租约并在发送失败时回滚。`ProblemService.update`（类型切换）、`updateChecker`、`updateInteractor`、`updateStatus`、`updateStatusByAuthor`、`delete` 均在事务内先通过 `ProblemMapper.findByIdForUpdate` 锁定单题行（事务内不做文件/网络 I/O），串行化 checker/interactor 互斥、发布校验与删除；`ProblemService.delete` 用 `TransactionTemplate` 先提交数据库删除，再清理 testcase 目录，避免长事务持锁 |
| 事务 + 抛异常 | 想让"失败也要留痕"的写入（例如验证码输错次数）不被外层事务回滚，必须走**另一个 Bean** 的 `@Transactional(propagation = REQUIRES_NEW)`（见 `EmailCodeAttemptRecorder`）。同一个类里自调用不会经过代理，`REQUIRES_NEW` 等于没写 |
| 邮件 | `spring-boot-starter-mail` 只在设置了 `spring.mail.host` 时才会创建 `JavaMailSender`；`ioj.email-code.enabled=true` 的上下文必须有这个 Bean，否则启动即失败（有意的 fail-fast）。默认 `application.yaml` 提供占位 host `smtp.localhost.invalid`，因此未配置真实 SMTP 时应用可启动但发信失败（`503` / `2009`）；发信逻辑藏在 `EmailCodeSender` 接口后面，测试使用本地假 SMTP 服务接收邮件，不连真实邮箱 |

## 9. 代码风格与协作

- 4 空格缩进；类/方法命名用英文，用户可见文案用中文；注释优先中文，历史代码未统一前不强制重写。
- 一个文件一个公开类；Controller 按资源聚合，不得按一个接口一个类的方式拆分。
- 新增错误码加到 `ErrorCode`（业务号段：用户 2xxx、题目 3xxx、提交 4xxx）。WS ack 复用同一套业务码，不新增 HTTP 状态映射。
- 提交前先执行 `./mvnw -B -Dmaven.test.skip=true package`，再在 `server-tests` 下跑 `uv run pytest -m 'not e2e and not stress'`；改 SQL 时至少跑这组 API/judge 用例（测试会真实执行所有 mapper 和 `schema.sql`）；接口或 DTO 变更时按 §6.1 重新生成 OpenAPI 契约。
- Git 提交信息建议：`feat(problem): 支持按标签筛选`、`fix(judge): 修复 Java 超时判定`。
- 前端字段变更属于破坏性变更，需同步更新 [前端 API 文档](../api/frontend/README.md)。

## 10. 已知简化与后续方向

| 简化 | 影响 | 改进 |
| --- | --- | --- |
| 正式前端仍有占位页面 | 题库列表/筛选、题目详情与提交、提交列表、登录、注册、找回密码等核心页面已实现；个人中心、活动、收藏、讨论、贡献题目等页面仍为占位 | 按 [前端 API 文档](../api/frontend/README.md) 继续补齐，服务端契约保持稳定 |
| 无 refresh token | 7 天后需重新登录 | 增加 refresh token + 轮换 |
| 接口仅有进程内最小间隔限流 | 普通用户提交与图形验证码签发均按用户/IP 最小间隔限制（管理员豁免与开关/默认值见部署文档 §3.1）；均无累计配额，状态保存在主服务器内存中，重启清零 | 需要更强限流或持久化限流状态时增加每用户累计配额，或改用 Redis/DB 存储计数 |
| 无比赛/榜单 | 只能练题 | 新增 contest 相关表与聚合查询 |
| 判题 Agent 使用 Isolate 沙箱 | 需要安装与授权（不在 `isolate` 组则无法执行） | 按 06-isolate.md 配置；server 不执行判题，Agent 没有无沙箱回退 |
| 计数冗余字段 | 极端并发下可能略有偏差 | 定时对账任务修正 `submit_count` / `accepted_count` |
| 无审计日志 | 管理员操作不可追溯 | 增加 `admin_audit_logs` |

