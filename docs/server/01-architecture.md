# 架构设计

本文说明 iOJ 的目标约束、模块边界、请求链路、分布式评测架构、权限模型和关键设计取舍，读者为后端开发与运维人员。阅读前建议先浏览 [后端总览](README.md)。

> 返回目录：[后端文档索引](README.md)

## 1. 目标与约束

- 用户自行上传题目；所有用户（含匿名访客）都能浏览公开内容，登录用户可上传题目和提交代码。
- 面向校内俱乐部：**几十到几百名用户、每天几百次提交**，不需要微服务/MQ/Redis。
- **主服务器只会有一个实例**：不部署多个主服务器实例；主服务器负责 Web、数据库、任务调度，判题执行放在独立判题 Agent 上，可横向增加机器。
- 单人维护友好：一个主服务器 + 一个 MySQL + 若干判题 Agent，备份 = `mysqldump` + `${IOJ_TESTCASE_ROOT}` 目录。
- 判题必须隔离用户代码，且不得让一次死循环拖垮主服务器或判题机。

## 2. 总体架构

```mermaid
flowchart LR
    subgraph Browser
        FE[前端 SPA<br/>React / Vue]
    end

    subgraph Server["主服务器 Spring Boot 4 (Java 21)"]
        F[JwtAuthenticationFilter]
        C[Controller 层]
        S[Service 层]
        M[MyBatis Mapper]
        W[JudgeWebSocketHandler<br/>Session / Dispatcher]
        API[InternalJudgeController / JudgeBootstrapService]
        D[JudgeTaskService / JudgeResultService]
    end

    subgraph Agents["判题 Agent（可多台）"]
        A1[Judge Agent 1<br/>Isolate]
        A2[Judge Agent N<br/>Isolate]
    end

    DB[(MySQL 8)]
    TMP[判题临时目录<br/>/tmp/ioj-isolate-*]

    FE -- HTTPS/JSON --> F --> C --> S --> M --> DB
    S -- 写入 PENDING --> DB
    A1 -- WS hello/task_heartbeat/case_progress/task_result --> W
    W -- WS hello_ack/task/ping --> A1
    A2 -- WS hello/task_heartbeat/case_progress/task_result --> W
    W -- WS hello_ack/task/ping --> A2
    A1 -- HTTP config/testcase --> API
    A2 -- HTTP config/testcase --> API
    API --> M
    W --> D
    D --> M
    A1 -- 编译/运行 用户代码 --> TMP
    A2 -- 编译/运行 用户代码 --> TMP
```

主服务器只负责 Web、数据库和任务调度，不执行用户代码：

| 平面 | 运行位置 | 说明 |
| --- | --- | --- |
| Web | 主服务器 Tomcat 线程池 | 只做 CRUD，不允许在请求线程里判题 |
| 调度 | 主服务器 WS handler / dispatcher / `@Scheduled` | 任务下发、内存租约、逐点进度、断线重排、PENDING 对账 |
| Judge | 独立 Judge Agent 进程 | 编译、运行、比对，集中消耗 CPU/内存 |

WS 会话、租约、逐点进度、普通用户提交限流状态和图形验证码申请限流状态在主服务器内存中；数据库仍是提交状态和终态结果的持久事实来源。提交接口只写 `PENDING` 就返回；主服务器没有本地判题回退，Agent 不在线时提交保持 `PENDING`。

## 3. 代码分层

```text
iOJ/
├── judge-protocol/  ProblemType、SubmissionStatus、Language、JudgeTask / JudgeResult 等内部协议 DTO
├── judge-core/      JudgeContext、JudgeOutcome、JudgeProperties（含 Interactor）、engine / sandbox（含 InteractiveCommand/Result）/ answer（含 ProgramMessages）；交互题分支在 IsolateJudgeEngine
├── judge-agent/     Agent 启动、WS 连接/重连、任务执行（含交互双 box/FIFO 取消清理）、进度/结果回报
└── server/          主服务器：Web API、数据库、调度
    └── me.iynotuo.judge
        ├── common/        统一响应 ApiResponse、分页、ErrorCode、全局异常、业务枚举
        ├── config/        SecurityConfig、JwtProperties、ServerJudgeProperties、*Properties
        ├── security/      JwtTokenProvider、JwtAuthenticationFilter、JudgeKeyAuthenticationFilter、LoginUser
        ├── captcha/       图形验证码签发、校验、图片生成、尝试次数与按 IP 限流/清理
        ├── user/          entity / mapper / service / controller / dto / mail（邮箱验证码发信）
        ├── problem/       entity / mapper / service / controller / dto（题目、样例、testcase API 编排、checker/interactor 源码、ZIP 导入服务、标签、scope、外部题库元数据与统一搜索）
        ├── testcase/      testcase 文件仓库与 ZIP 批量导入
        │   ├── archive/   TestcaseArchiveParser（ZIP/JSON 流式导入解析）
        │   ├── bundle/    TestcaseZipReader / TestcaseZipWriter / StagedTestcaseWriter / StagedTestcase
        │   ├── model/     TestcaseBundle / TestcaseContent / TestcaseInfo / TestcaseInput / TestcaseManifest / TestcaseRef
        │   └── repository/ TestcaseRepository / FileSystemTestcaseRepository / TestcaseStaging / TestcaseRepositoryProperties 及异常
        ├── submission/    提交记录
        └── judge/         JudgeTaskService、JudgeResultService、JudgeKeyService、JudgeNodeService、key/节点管理与调度
            └── ws/        WebSocket handler、session registry、dispatcher、active task、completed cache、cleanup、JudgeLeaseReaper
```

`problem/service/TestcaseArchiveService` 编排测试数据 ZIP 导入：Controller 绑定 `MultipartFile`，`TestcaseArchiveParser` 以流式方式解析到 `${IOJ_TESTCASE_ROOT}/.staging/<uuid>/`，全部校验完成后由 `FileSystemTestcaseRepository` 在题目写锁内原子提交（替换或追加 manifest、移动新 bundle、失败回滚并清理），解析并发由进程内信号量限制。

`server` 只依赖 `judge-protocol`，不依赖 `judge-core`；`JudgeProperties`、引擎、沙箱和输出比对属于 `judge-core`/`judge-agent`。

约定（详见 05-development.md）：

- Controller 只做参数绑定、权限注解和 VO 组装，不写业务分支。
- Service 持有事务边界（`@Transactional`），负责权限校验与领域规则。
- Mapper 只写 SQL；动态查询条件用 `Criteria` POJO 承载；列表行用 `*Row` POJO 接收 join 结果。
- 数据库实体（entity）与对外模型（dto/VO）分离，避免把 `password_hash`、隐藏测试数据、判题器源码、交互器源码等敏感数据泄露给前端；选手提交代码按公开的提交详情契约返回。

## 4. 请求链路（以"提交代码"为例）

```mermaid
sequenceDiagram
    participant U as 前端
    participant F as JwtAuthenticationFilter
    participant C as SubmissionController
    participant S as SubmissionService
    participant M as MyBatis
    participant DB as MySQL

    U->>F: POST /api/v1/submissions + Bearer token
    F->>DB: 查询 users 主键列
    F->>F: 校验 status=ACTIVE，构造 LoginUser 放入 SecurityContext
    F->>C: 放行
    C->>S: submit(LoginUser, SubmitRequest)
    S->>M: 校验题目权限/状态、语言、代码长度、测试点数量
    S->>S: 普通用户检查最小提交间隔（内存，管理员跳过）
    alt 间隔内重复提交
        S-->>U: 429 + 1006（不写数据库）
    else 校验通过且放行
        opt 题目当前为 PUBLISHED
            S->>M: UPDATE problems SET submit_count = submit_count + 1 WHERE id = ? AND status = 'PUBLISHED'
        end
        S->>M: INSERT submissions(status='PENDING')
        S-->>U: 200 SubmissionDetailVO（id、status=PENDING 等）
    end
```

关键点：

- **每个携带 Bearer token 且尚未认证的请求都会查一次 users 表**（`JwtAuthenticationFilter`）。代价是一次主键查询，收益是封禁、改角色、改密/登出所有设备立即生效；旧 token 通过 `users.token_version` 比对失效，不需要额外黑名单表。
- JWT 中仍然带 `username`/`role` 便于日志排查，但**权限判定以数据库为准**。
- 提交权限按题目状态判断：`DRAFT` / `PENDING_REVIEW` 仅作者和管理员可提交（管理员可提交别人的草稿/待审核题），`PUBLISHED` 所有登录用户可提交；任意状态 0 测试点返回 `400 + 3003`。
- 提交的最小间隔检查在全部业务校验通过之后、写数据库之前执行；普通用户按 `userId` 在内存中检查和记录，管理员跳过；被限流拒绝的请求不写数据库、不增加 `submit_count`，限流状态不参与数据库事务。
- 只有题目当前为 `PUBLISHED` 时，提交先条件更新 `problems.submit_count`（`WHERE id = ? AND status = 'PUBLISHED'`）再插入 `submissions`；`DRAFT` / `PENDING_REVIEW` 跳过计数更新，仅检查题目仍存在后插入。对已发布题仍必须先更新 `problems` 再插入，反过来会在外键校验的共享锁上升级锁，导致并发提交死锁。
- 请求线程永远不执行用户代码。

## 5. 判题流程（分布式异步）

```mermaid
sequenceDiagram
    participant Agent as Judge Agent
    participant WS as JudgeWebSocketHandler
    participant API as InternalJudgeController
    participant TS as JudgeTaskService
    participant RS as JudgeResultService
    participant DB as MySQL
    participant E as IsolateJudgeEngine

    Agent->>WS: WS 握手 + hello
    WS->>DB: upsert judge_nodes ONLINE
    WS-->>Agent: hello_ack
    WS->>TS: 从 pendingQueue 取候选，CAS claim
    TS->>DB: UPDATE submissions SET JUDGING, claim_token ...
    alt CAS 更新 1 行
        TS->>TS: buildTask（事务外）
        WS-->>Agent: task(JudgeTask + testcaseRefs + languageConfig)
    else CAS 更新 0 行
        TS->>TS: 丢弃陈旧候选 id
    end
    loop setup 期间（与下载/编译并行，首个 case_progress 之前）
        Agent->>WS: task_heartbeat(submissionId, claimToken)
        WS->>WS: 延长内存 setup 租约（受 setup-max 上限）
    end
    loop 每个 testcaseRef
        Agent->>Agent: 比对本地缓存 testcaseId.sha256
        opt 缓存未命中或哈希不一致
            Agent->>API: GET /tasks/{id}/testcases/{testcaseId}?claimToken=...&sha256=...
            API-->>Agent: ZIP（<random>.in / <random>.out）
        end
    end
    Agent->>E: 编译 → 逐测试点运行 → 判定
    loop 每个完成的测试点
        Agent->>WS: case_progress(ordinal, status, time, memory)
        WS->>WS: 更新内存进度，延长租约
    end
    Agent->>WS: task_result(JudgeResult)
    WS->>RS: apply(submissionId, claimToken, JudgeResult)
    RS->>DB: 条件更新 submissions + submission_cases
    WS-->>Agent: task_result_ack(success)
    Note over RS,DB: 结果事务提交后，仅当题目当前仍存在且状态为 PUBLISHED 时由 AFTER_COMMIT 监听器在独立事务中 accepted_count + 1
```

- **队列 + CAS 领取**：dispatcher 的候选来自内存 `PendingSubmissionQueue`，`markClaimed ... WHERE id=? AND status='PENDING'` 的条件更新决定最终归属；陈旧 id 影响 0 行后丢弃。
- **发送前登记租约**：dispatcher 在发送 WS `task` 前把 active task 登记到 `JudgeActiveTaskRegistry`；发送失败时移除租约、释放 DB claim 并把 id 放回队列。
- **启动恢复**：启动时先将所有节点标记 `OFFLINE`，重排**所有** `JUDGING`（内存租约已丢失），再扫描 `PENDING` 重建队列；队列 ready 前不下发任务。运行期按 `reconcile-interval-ms`（默认 30 秒）对账 `PENDING`。
- **单实例前提**：主服务器只会有一个实例；dispatcher、reaper 和启动恢复均在该实例内运行。WS session、租约、队列、普通用户提交限流状态和图形验证码申请限流状态都保存在该实例内存中，两类限流状态重启清零。
- **启动校验**：Agent 最前面先校验 `ioj.judge.isolate.box-id-count >= 2`（不足直接退出 `78`，不请求 `/config`、不建立 WS、不注册节点），再拉取 `/internal/judge/config` 校验 `protocolVersion`（当前 `8`）、按 `probeCommands` 校验全部 `requiredLanguages`，并始终校验 `checkerProbeCommands` 与 `interactorProbeCommands` 两组探针及 Isolate `--version`/`--check-config`；任一失败就拒绝启动，不会建立 WS。v8 与 v7 不兼容（v8 增加 `JudgeTask.problemType`/`interactorCode`，bootstrap 移除 `checkerEnabled` 并新增 `interactorProbeCommands`），server 和所有 Agent 必须同时升级；旧 Agent 启动时在 `/config` 退出 `78`，已运行 Agent 在 WS `hello` 被 `1008` 关闭后按退避重连，不能领取任务。
- **交互题执行**：`problemType=INTERACTIVE` 时每个测试点原子获取两个 Isolate box（选手 + 交互器），交互器编译一次，双进程通过交互器目录的 `from_contestant`/`to_contestant` FIFO 桥接标准输入/输出；交互器 stdout 为判定说明、stderr 为故障诊断，退出码 0/1/2 同 checker，交互器故障统一 `CHECKER_ERROR`；交互器退出 1/2 的 WA/PE 优先于选手后续异常，退出 0 后给选手 1000ms 退出宽限，只有选手正常退出 0 才 `ACCEPTED`；交互器墙钟取 `max(独立墙钟, 选手墙钟 + 3s)`；耗时/内存只统计选手 meta，选手 stderr 不进入公开消息。取消轮询覆盖等待双 box、FIFO open、转发读写、进程退出与宽限期，并清理两个 box/FIFO/线程/临时目录。详细说明见 [判题设计](03-judge.md) 与 [交互题](11-interactive.md)。
- **短事务**：每个 claim 的 `markClaimed` 和结果落库都是短事务；`buildTask` 在 claim 事务外读取 testcase manifest，判题过程不持有数据库连接。
- **测试数据缓存**：Agent 按 `problemId + testcaseId` 缓存单个测试用例 ZIP，用 `testcaseRefs[].sha256` 判断是否失效；主服务器不主动推送缓存失效通知。
- **过期回收**：`JudgeLeaseReaper` 扫描内存过期租约，把任务重新变回 `PENDING` 并入队；达到 `max-attempts` 后判 `SYSTEM_ERROR`。首个 `case_progress` 前，`task_heartbeat` 只能把 setup deadline 延长到“注册时刻 + `max(initialLeaseMs, setupMaxMs)`”（默认 600s），不能把卡死任务永久保活。
- **断线重排**：WS 关闭/连接层心跳超时会立即重排该连接或节点的任务，不等租约到期。
- **幂等**：同一 `claim_token` 的重复结果在 `task_result_ack` 中返回成功但不重复写；不同 token 的迟到结果返回 `success=false, code=1005`。
- **计数条件**：`ACCEPTED` 结果事务提交后由 `SubmissionAcceptedListener` 在独立事务中通过 `AcceptedCountUpdater` 执行条件更新 `accepted_count + 1`（`WHERE id = ? AND status = 'PUBLISHED'`）；题目不存在或当前非 `PUBLISHED` 时影响 0 行并跳过（记录 debug 日志），监听器失败只记录日志，不回滚或改变已提交结果。已知异步边界：草稿/待审核期间提交在题目发布后才判完 AC 会计入；发布期间提交在题目转回非 `PUBLISHED` 后才判完 AC 不计入。
- **fail-fast**：某个测试点失败后不再执行后续测试点，节省机器资源。
- **主服务器不执行用户代码**：server 不包含本地判题引擎或 worker，只接收 WS 进度/结果并落库。

## 6. 权限模型

用户角色只有 `USER`、`ADMIN`，题目和测试数据等资源级权限在 Service 中判断；提交列表和提交详情是公开接口。判题 Agent 不是用户角色，它使用独立的 judge key，在安全上下文中映射为 `ROLE_JUDGE`，只能访问 `/internal/judge/**`。

### 6.1 题目状态与操作权限

题目状态只保留 `DRAFT` / `PENDING_REVIEW` / `PUBLISHED`（`HIDDEN` 已删除）；新题由 `POST /api/v1/problems` 一律创建为 `DRAFT`（所有用户包括管理员）。

| 状态 | 公开题面/题库 | 查看题面 | 修改/删除题目、写测试点、写判题器/交互器 | 提交代码评测 |
| --- | --- | --- | --- | --- |
| `DRAFT` | 否 | 作者、管理员 | 作者、管理员（仅此状态可写） | 作者、管理员 |
| `PENDING_REVIEW` | 否 | 作者、管理员 | 禁止，需先转 `DRAFT`（`409 + 3006`） | 作者、管理员 |
| `PUBLISHED` | 是 | 所有人 | 禁止，需先转 `DRAFT`（`409 + 3006`） | 所有登录用户 |

- 任意状态 0 条测试点提交代码均返回 `400 + 3003`；测试点/判题器/交互器只读接口（列表、单条详情、`GET /checker`、`GET /interactor`）在任意状态仅作者和管理员可读。题目详情只返回 `hasChecker`/`hasInteractor` 布尔值，不返回两类源码。
- 题目类型 `problemType` 为 `STANDARD` / `INTERACTIVE`，创建和全量更新均必填；`STANDARD` 只能配置非空 checker、`INTERACTIVE` 只能配置非空 interactor，错误类型上传非空源码或切换类型时另一类源码非空返回 `409 + 1005`（清空不受限制）。
- 状态迁移：作者调用 `PATCH /api/v1/problems/{id}/status`，目标 `DRAFT` 可从任意状态转回（幂等），目标 `PENDING_REVIEW` 仅从 `DRAFT`，先校验至少 1 条测试点（`400 + 3003`），交互题再校验非空交互器（`400 + 3007`）；通过后 `auto-publish=true` 实际变为 `PUBLISHED`，否则 `PENDING_REVIEW`（管理员作为作者同样无直接发布豁免）；管理员调用 `PATCH /api/v1/admin/problems/{id}/status` 可从任意状态切换为任意保留状态，设为 `PUBLISHED` 使用相同校验（测试点 `3003` 优先于交互器 `3007`）。
- 非 `DRAFT` 状态调用题目/测试点/判题器/交互器写接口返回 `409 + 3006`（`PROBLEM_NOT_DRAFT`）；非法类型上传/切换返回 `409 + 1005`。

### 6.2 身份权限总表

| 操作 | 匿名 | 登录用户 | 题目作者 | 管理员 |
| --- | --- | --- | --- | --- |
| 注册 / 登录 / 找回密码（邮箱验证码） | ✅ | ✅ | ✅ | ✅ |
| 浏览已发布题目 / 列表 / 题面样例 | ✅ | ✅ | ✅ | ✅ |
| 上传题目（一律创建为 `DRAFT`） | ❌ | ✅ | ✅ | ✅ |
| 作者提交审核 / 转回草稿（`PATCH /problems/{id}/status`） | ❌ | ❌ | ✅（仅本人题目） | ❌（非作者返回 `403 + 1003`，作为作者可调用） |
| 编辑 / 删除题目（仅 `DRAFT`） | ❌ | ❌ | ✅（仅 `DRAFT`） | ✅（仅 `DRAFT`） |
| 提交代码（`PUBLISHED` 题） | ❌ | ✅ | ✅ | ✅ |
| 提交代码（`DRAFT` / `PENDING_REVIEW` 题） | ❌ | ❌ | ✅ | ✅ |
| 查看提交列表（不含代码和判题信息） | ✅ | ✅ | ✅ | ✅ |
| 查看提交详情（代码、编译信息、判题信息、逐点结果） | ✅ | ✅ | ✅ | ✅ |
| 查看实时逐点进度（progress 接口） | ✅ | ✅ | ✅ | ✅ |
| 查看隐藏测试点 / 判题器源码 / 交互器源码（任意状态只读） | ❌ | ❌ | ✅ | ✅ |
| 写测试点 / 写判题器 / 写交互器（仅 `DRAFT`） | ❌ | ❌ | ✅（仅 `DRAFT`） | ✅（仅 `DRAFT`） |
| 查看未发布题目详情（`DRAFT` / `PENDING_REVIEW`） | ❌ | ❌ | ✅ | ✅ |
| 管理员设置题目状态、用户管理 | ❌ | ❌ | ❌ | ✅ |
| 维护标签/Scope 字典、管理 judge key、查看 judge node | ❌ | ❌ | ❌ | ✅ |

实现位置：

- URL 级：`SecurityConfig`（公开接口白名单、`/api/v1/admin/**` 需要 ADMIN；`/api/v1/problems/*/checker`、`/api/v1/problems/*/interactor` 要求登录）。
- 方法级：`@PreAuthorize("hasRole('ADMIN')")` 在管理员 Controller 上。
- 资源级：`ProblemService#assertCanManage`；写接口使用 `ProblemService#requireEditable` / `assertEditable`（仅 `DRAFT`，非草稿 `409 + 3006`）；题目类型切换、checker/interactor 写入、提交审核、管理员发布与删除在事务内通过 `ProblemMapper.findByIdForUpdate` 锁定题目行后再校验/写入，串行化 checker/interactor 互斥与发布不变量（只锁单题行、不做文件/网络 I/O）；作者状态接口 `ProblemService#updateStatusByAuthor` 校验当前用户必须是题目作者本人（管理员非作者 `403 + 1003`）。提交列表和提交详情是公开接口，不做资源级权限判断。

## 7. 安全设计

- 密码：BCrypt（strength 10），只存哈希；登录失败统一提示"用户名或密码错误"。
- JWT：HS256，密钥必须 ≥ 32 字节（启动时校验，太短直接启动失败）；默认 7 天过期；校验 `iss` 与签名。
- 隐藏数据：测试点内容、判题器源码、交互器源码等仍不进入公共响应；交互器源码只随内部任务下发给判题 Agent，交互题运行时 `input.txt`/`answer.txt`/FIFO 只在交互器沙箱目录、选手沙箱不可见，且交互题选手 stderr 不进入公开消息。提交代码、编译信息、判题信息和逐点结果通过提交详情接口对所有调用方公开，包括匿名用户和 `DRAFT` / `PENDING_REVIEW` 未发布题目的提交；progress 接口同样公开逐点结果，但只读内存、不返回代码、编译信息和顶层判题信息（详见 [前端 API 文档](../api/frontend/README.md)）。
- 判题：在独立 Judge Agent 的 Isolate 沙箱内编译与运行（独立 box、cgroup 限制、CPU/墙钟/内存/文件大小/进程数）；主服务器不执行用户代码。详见 03-judge.md。
- 判题 Agent 认证：管理员创建的 API key；数据库只存 SHA-256 hash；`/internal/judge/**`（含 `/internal/judge/ws` 握手）使用独立认证过滤器，不接触用户 JWT。禁用/删除 key 会关闭已有 WS 连接。
- 判题 Agent 网络：只需要出站访问主服务器的 HTTP 与 WS，不需要公网入站端口，也不连接 MySQL；跨不可信网络必须使用 HTTPS/WSS。
- SQL：全部使用 MyBatis `#{}` 预编译参数，动态排序字段不来自用户输入，无拼接注入面。
- CORS：默认只放行 `http://localhost:5173`，通过 `IOJ_CORS_ORIGINS` 配置。
- 错误响应：不返回堆栈与 SQL，只返回 `code` + 可读消息。

## 8. 关键设计取舍

| 决策 | 原因 | 代价 / 何时改 |
| --- | --- | --- |
| 主服务器与判题 Agent 分离 | 判题峰值不抢 Web/数据库 CPU；判题机可横向扩展 | 多一个进程和内部网络；需要 key、租约和结果幂等 |
| 判题 Agent 使用出站 WS 长连接 | 服务端可主动下发任务和逐点进度，去掉 DB 心跳写；判题机仍位于 NAT/内网，不需要入站端口 | 需要 WS 握手/重连、连接层心跳和 setup 任务心跳；主服务器只有一个实例，不做多实例扩展 |
| 数据库持久化 + 内存待判队列 | 少一个组件，数据库仍是事实来源，队列负责顺序与去重 | 主服务器只会有一个实例；重启需要启动恢复；30 秒对账兜底 |
| 租约/进度内存化 | 每个测试点不写 DB，progress 轮询 0 次 DB | 重启丢失进度；断线/重启需要重排；completed 默认保留 60 秒（周期清理最长约 70 秒） |
| 提交最小间隔进程内限流 | 不增加数据库台账或事务，单 key `compute` 原子检查与计数 | 状态只保存在主服务器内存，重启清零；需要持久化限流状态时改用共享存储 |
| 图形验证码申请最小间隔进程内限流 | 每次签发不再做数据库统计查询，去掉 `StripedLock`，单 key `compute` 原子检查与记录 | 状态只保存在主服务器内存，重启清零；`LOGIN` / `EMAIL_SENDING` 共用间隔；共享 NAT 可调大间隔或关闭 |
| 测试数据存本地文件仓库 | 不占数据库、单测试用例 bundle 可独立替换/校验 | 备份必须同时覆盖数据库和 testcase 目录；容量受磁盘限制，超大测试集可改对象存储 |
| 测试数据 ZIP 批量导入采用流式解析 + staging + 写锁内原子提交 | 大测试数据不整包/整 JSON 载入内存，失败不破坏旧数据，解析阶段不阻塞判题读取 manifest | 需要额外临时磁盘（上传临时文件、staging 与替换期间新旧 bundle 共存）；导入并发由进程内信号量限制（默认 2） |
| 交互题双 box + pool 原子分配 | 交互器目录与选手目录完全隔离，交互器/选手有独立 UID、cgroup、资源和 stderr；一次原子借还两个 box 避免并发交互任务 hold-and-wait 死锁 | 每道交互题占用 2 个 box，部署需要 `box-id-count >= 2`（并发建议 `>= 2 * concurrency`）；FIFO 与取消清理复杂度转移给 Agent |
| 每次请求查用户表 | 封禁/提权立即生效 | 多一次主键查询；QPS 上千再考虑缓存 |
| 提交异步、前端轮询 progress | 前端无需 WebSocket；批量接口只读内存 | 每 500-1000 ms 轮询 progress，终态后查详情；completed 默认保留 60 秒（周期清理最长约 70 秒） |
| 输出比对按逐行 token 比较，只忽略行尾空格与文末空行 | 减少"格式错误"类无效 WA | 需要严格/自定义判定的题，作者上传 C++ 判题器（Special Judge，见 03-judge.md §9） |

默认比较按行、按单个空格拆 token；只忽略行尾空格和文末空行，行首/行中空格、Tab 和行数都敏感。完整规则见 [自定义判题器](08-special-judge.md)。
