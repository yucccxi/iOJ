# 数据库设计

本文说明 iOJ 的数据库文件、ER 关系、表结构、枚举、索引、事务边界、容量估算和初始化方式，读者为后端开发与运维人员。阅读前建议了解 MySQL 8 基础；表结构以 `server/src/main/resources/db/schema.sql` 为准。

> 返回目录：[后端文档索引](README.md)

## 1. 文件与初始化

| 文件 | 用途 |
| --- | --- |
| `server/src/main/resources/db/schema.sql` | 建表脚本。目标版本 MySQL 8；`server-tests` 会在真实 MySQL 8 上执行该脚本 |
| `server/src/main/resources/db/seed.sql` | 初始管理员（admin / admin123456，首次启动后立即修改密码）、常用标签与保留 scope `LOCAL` |

数据库与账号创建、授权步骤见 [部署与运维 §2](04-deployment.md#2-初始化数据库)。数据库就绪后，以下命令在**仓库根目录**执行：

```bash
mysql -uioj -p ioj < server/src/main/resources/db/schema.sql
mysql -uioj -p ioj < server/src/main/resources/db/seed.sql
```

> `schema.sql` 里没有 `ENGINE/CHARSET` 子句；库级字符集请在 `CREATE DATABASE` 时指定 `utf8mb4`。
>
> `seed.sql` 使用 `INSERT IGNORE`，可以重复执行；`schema.sql` 不是幂等的（重复执行会报表已存在）。
>
> **破坏性操作**：需要重建时先 `DROP DATABASE ioj;` 再重新 `CREATE DATABASE ioj ...`，然后依次执行两个脚本。该操作会删除库中的用户、题目、提交记录和判题 key；不会删除 `${IOJ_TESTCASE_ROOT}` 下的 testcase 文件，需要清理时必须另行备份并删除。执行前必须备份数据库和 testcase 目录。

## 2. ER 图

```mermaid
erDiagram
    users ||--o{ problems : "author_id"
    scopes ||--o{ problems : "scope_id"
    scopes ||--o{ external_problems : "scope_id"
    users ||--o{ submissions : "user_id"
    problems ||--o{ problem_samples : "problem_id"
    problems ||--o{ problem_tags : "problem_id"
    tags ||--o{ problem_tags : "tag_id"
    external_problems ||--o{ external_problem_tags : "external_problem_id"
    tags ||--o{ external_problem_tags : "tag_id"
    problems ||--o{ submissions : "problem_id"
    submissions ||--o{ submission_cases : "submission_id"
    users ||--o{ judge_keys : "created_by"
    judge_keys ||--o| judge_nodes : "key_id"
    judge_keys ||--o{ submissions : "judge_key_id"
    judge_nodes ||--o{ submissions : "judge_node_id"
    email_verification_codes {
        BIGINT id PK
        VARCHAR email
        VARCHAR purpose
        INT attempts
        DATETIME expires_at
    }
```

> `judge_nodes` 与 `submissions` 之间只有逻辑关联（`judge_node_id`），没有外键：节点可能被删除或改名，而历史提交仍要保留当时的节点标识。`submissions.judge_key_id` 指向 `judge_keys`，删除 key 时置为 `NULL`。

## 3. 枚举取值（均为 VARCHAR，取值由应用层枚举/常量保证）

| 字段 | 取值 | 说明 |
| --- | --- | --- |
| `users.role` | `USER` / `ADMIN` | 普通用户 / 管理员 |
| `users.status` | `ACTIVE` / `BANNED` | 封禁后 JWT 仍有效但请求会被判为未登录 |
| `problems.difficulty` | `EASY` / `MEDIUM` / `HARD` | 难度筛选 |
| `external_problems.difficulty` | `EASY` / `MEDIUM` / `HARD` / `UNKNOWN` | 外部题由 rating 推导的档位；无 rating 为 `UNKNOWN` |
| `problems.problem_type` | `STANDARD` / `INTERACTIVE` | 题目类型；既有行默认 `STANDARD`，新题由 `ProblemSaveRequest.problemType` 显式指定 |
| `problems.status` | `DRAFT` / `PENDING_REVIEW` / `PUBLISHED` | 草稿 / 待审核 / 已发布；新题初始为 `DRAFT`，仅 `DRAFT` 可修改/删除题目、写测试点、写判题器和写交互器 |
| `submissions.language` | `JAVA` / `CPP` / `C` / `PYTHON3` | 与 `ioj.judge.languages` 的 key 一致 |
| `submissions.status` | `PENDING` / `JUDGING` / `ACCEPTED` / `WRONG_ANSWER` / `TIME_LIMIT_EXCEEDED` / `MEMORY_LIMIT_EXCEEDED` / `OUTPUT_LIMIT_EXCEEDED` / `RUNTIME_ERROR` / `COMPILATION_ERROR` / `CHECKER_ERROR` / `SYSTEM_ERROR` | 提交总状态 |
| `submission_cases.status` | 同上（不含 `PENDING`/`JUDGING`） | 单测试点状态 |
| `email_verification_codes.purpose` | `REGISTER` / `RESET_PASSWORD` | 发码用途：注册 / 找回密码。**码与用途绑定**，注册码不得用于重置，反之亦然 |
| `captcha_challenges.purpose` | `LOGIN` / `EMAIL_SENDING` | 图形验证码用途：登录 / 发送邮箱验证码 |
| `judge_nodes.status` | `ONLINE` / `OFFLINE` | 判题节点 WS 连接状态 |

枚举都用字符串而不是 TINYINT：可读性高、排查问题时不用查字典、加值时不用改表。代价是多占几个字节，俱乐部规模完全无感。

> 例外：`problems.rating` 是**数值**列（`INT`，0-5000，可空），用于“按难度分筛选/排序”。它和 `difficulty` 并列存放、互不推导：`difficulty` 给只认档位的老页面用，`rating` 给需要细粒度筛选的新页面用。两者可能不一致（例如 `difficulty='EASY'` 而 `rating=2200`），这是当前有意接受的取舍。

## 4. 表结构

### 4.1 users —— 用户

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| id | BIGINT | PK, AUTO_INCREMENT | |
| username | VARCHAR(32) | NOT NULL, UNIQUE | 登录名，3-32 位字母数字下划线 |
| email | VARCHAR(128) | NOT NULL, UNIQUE | 可用于登录 |
| password_hash | VARCHAR(100) | NOT NULL | BCrypt，**任何接口都不返回** |
| token_version | INT | NOT NULL DEFAULT 0 | JWT 版本；修改/重置密码或登出所有设备时 +1，旧 token 立即失效 |
| nickname | VARCHAR(32) | NOT NULL | 展示名 |
| role | VARCHAR(16) | NOT NULL DEFAULT 'USER' | `USER` / `ADMIN` |
| status | VARCHAR(16) | NOT NULL DEFAULT 'ACTIVE' | `ACTIVE` / `BANNED` |
| created_at | DATETIME | NOT NULL | |
| updated_at | DATETIME | NOT NULL | |
| last_login_at | DATETIME | NULL | 注册成功和登录成功时更新 |

索引：`uk_users_username`、`uk_users_email`（唯一索引同时承担"注册去重"和"并发注册兜底"）。

### 4.2 scopes —— 题目 scope

外部 OJ 平台/比赛 scope 由管理员维护；此外有一行系统保留 scope `LOCAL`，所有本地题都引用它，上传/编辑题目时客户端不得指定 scope。`LOCAL` 由 `schema.sql`（新库）与 `seed.sql`（旧库补建）写入，不得改名或删除。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| id | BIGINT | PK, AUTO_INCREMENT | |
| name | VARCHAR(128) | NOT NULL, UNIQUE | scope 名，如 `LOCAL`、`Codeforces`、`AtCoder`；唯一键大小写不敏感 |
| created_at | DATETIME | NOT NULL | 创建时间 |

`problems.scope_id` 与 `external_problems.scope_id` 都是指向本表的外键（`ON DELETE` 无级联，删除在用 scope 会被数据库拒绝）。本地题的 `scope_id` 恒为 `LOCAL` 的 id（服务端在创建/更新时自动写入）；外部题保留各自平台 scope，scope 改名对外部题自动生效。`LOCAL` 在应用层禁止改名/删除，避免本地题失去 scope。

### 4.3 problems —— 题目

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| id | BIGINT | PK, AUTO_INCREMENT | |
| title | VARCHAR(128) | NOT NULL | 标题 |
| difficulty | VARCHAR(16) | NOT NULL DEFAULT 'EASY' | 难度档位（`EASY`/`MEDIUM`/`HARD`），与 `rating` 相互独立 |
| rating | INT | NULL | 数值难度分（0-5000），用于列表筛选/排序；未评分为 `NULL`（接口统一返回 `-1`），服务端**不会**由 `difficulty` 推算 |
| description | MEDIUMTEXT | NOT NULL | 题面（纯文本/Markdown） |
| input_format | MEDIUMTEXT | NULL | 输入格式说明 |
| output_format | MEDIUMTEXT | NULL | 输出格式说明 |
| hint | MEDIUMTEXT | NULL | 提示 |
| scope_id | BIGINT | NULL, FK → scopes.id | 题目 scope；本地题固定为 `LOCAL` 的 id，由服务端在创建/更新时写入（请求体不接收 `scopeId`）。见 4.2 |
| checker_code | MEDIUMTEXT | NULL | 自定义判题器（Special Judge）源码，C++（兼容 C 风格）；仅 `STANDARD` 题可配置非空值；`NULL` 或空白表示用内置的 `OutputComparator` 逐行 token 比较：按行、按单个空格拆 token，只忽略行尾空格和文末空行，行首/行中空格、Tab 和行数敏感 |
| problem_type | VARCHAR(16) | NOT NULL, DEFAULT `'STANDARD'` | 题目类型：`STANDARD` / `INTERACTIVE`；已有行默认 `STANDARD`；切换类型时若被切走类型对应源码非空返回 `409 + 1005`，不自动删除源码 |
| interactor_code | MEDIUMTEXT | NULL | 交互题交互器源码（C++17，`g++` 编译）；`NULL` 或空白表示未配置；与 `checker_code` 严格互斥（`STANDARD` 只能有 checker、`INTERACTIVE` 只能有 interactor）；接口层限制 65536 字符；不进入公开查询，详情只返回 `hasInteractor` |
| time_limit_ms | INT | NOT NULL DEFAULT 1000 | 时间限制（毫秒，基准值） |
| memory_limit_mb | INT | NOT NULL DEFAULT 256 | 内存限制 |
| author_id | BIGINT | FK → users.id | 上传者 |
| status | VARCHAR(16) | NOT NULL DEFAULT 'DRAFT' | 见枚举表；新题创建为 `DRAFT`，仅 `DRAFT` 可写；作者可提交审核（`auto-publish` 决定直接 `PUBLISHED` 或 `PENDING_REVIEW`），管理员可设置任意保留状态 |
| submit_count | INT | NOT NULL DEFAULT 0 | 提交次数（冗余计数） |
| accepted_count | INT | NOT NULL DEFAULT 0 | 通过次数（冗余计数） |
| created_at / updated_at | DATETIME | NOT NULL | |

`checker_code` / `interactor_code` / `problem_type` 的几条约定：

- 判题器与交互器都是**出题者上传的 C++（C++17）源码**，判题时在 Isolate 沙箱里用 `g++` 编译后运行（见 `03-judge.md` §9、`11-interactive.md`）。`STANDARD` 题只允许非空 `checker_code`，`INTERACTIVE` 题只允许非空 `interactor_code`；错误类型上传非空另一类源码返回 `409 + 1005`，清空操作在任意类型下允许（但仍要求 `DRAFT`）。
- 判题器/交互器的时限、内存、编译限制**不在数据库里**，而由运行它们的 Agent 本地配置：`ioj.judge.checker.*` / `ioj.judge.interactor.*`（两套均无 `enabled` 开关）；主服务器只下发源码、`problemType`、bootstrap 的 `checkerProbeCommands` 与 `interactorProbeCommands` 探针命令。探针缺失或失败 Agent 启动退出 `78`，Agent 始终支持 checker/interactor。原因是判题器/交互器需要的内存通常比选手程序大一个量级，而“某道题需要更久的交互器”这类需求可以在俱乐部规模下直接整体调大 Agent 配置。
- `checker_code` 与 `interactor_code` **不会**出现在 `ProblemMapper.findById` 的查询里：公开的 `GET /problems/{id}` 与判题取数是不同的查询（独立 `findCheckerCode` / `findInteractorCode`），避免判题逻辑通过公开接口泄漏。列表接口同样不返回，详情接口只返回 `hasChecker` / `hasInteractor` 布尔值。
- 修改判题器/交互器分别走独立端点 `PUT /problems/{id}/checker`、`PUT /problems/{id}/interactor`，**不并入** `PUT /problems/{id}`：后者是整体替换，客户端漏传一次就会静默清空源码；`PUT /problems/{id}` 只更新 `problem_type` 并做互斥校验，不修改两类源码。
- 交互题提交审核或管理员设为 `PUBLISHED` 时，除至少 1 条测试点（`400 + 3003`）外还要求 `interactor_code` 去空白后非空（`400 + 3007`，测试点校验优先）。

`submit_count` / `accepted_count` 是冗余字段：列表页要展示通过率，如果每次都 `COUNT(submissions)` 会拖慢列表。计数只在题目当前为 `PUBLISHED` 时更新：

- `submit_count`：仅当提交创建时题目状态为 `PUBLISHED` 才 `+1`（条件更新 `WHERE id = ? AND status = 'PUBLISHED'`）；`DRAFT` / `PENDING_REVIEW` 期间的测试提交仍创建记录并评测但不计数；校验失败、被限流拒绝也不计数。
- `accepted_count`：判题结果为 `ACCEPTED` 时，结果事务提交后由 `SubmissionAcceptedListener` 在独立事务中执行条件更新，仅当题目此时存在且当前状态为 `PUBLISHED` 才 `+1`（`WHERE id = ? AND status = 'PUBLISHED'`）；影响 0 行（题目不存在或未发布）时跳过并记录 debug 日志；失败只记录日志，不回滚提交结果，仍作为冗余的“通过提交数”展示，与主流 OJ 一致。
- 异步边界：`DRAFT` / `PENDING_REVIEW` 期间的提交在题目发布后才判完 AC 会计入 `accepted_count`；`PUBLISHED` 期间的提交在题目转回非 `PUBLISHED` 后才判完 AC 不会计入；移动题目状态不修改历史提交记录和已有计数。

### 4.4 problem_samples —— 题面展示样例

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| id | BIGINT | PK, AUTO_INCREMENT | |
| problem_id | BIGINT | FK → problems.id, `ON DELETE CASCADE` | |
| ordinal | INT | NOT NULL | 展示顺序，从 1 开始 |
| input_data | MEDIUMTEXT | NOT NULL | |
| output_data | MEDIUMTEXT | NOT NULL | |
| explanation | MEDIUMTEXT | NULL | 样例解释 |

唯一键 `uk_samples_problem_ordinal (problem_id, ordinal)`。**样例是公开的**，与判题数据分开存放，避免"样例即测试点"导致的泄漏。

### 4.5 本地 testcase 文件仓库（不在数据库）

testcase 内容不再存 MySQL。每道题在 `ioj.testcase.root`（环境变量 `IOJ_TESTCASE_ROOT`，默认值见 [部署与运维 §3.1](04-deployment.md#31-主服务器环境变量)）下有一个目录：

```text
${IOJ_TESTCASE_ROOT}/
├── .staging/                    # ZIP 导入临时目录（UUID 子目录，失败/完成后清理，启动时清理残留）
└── {problemId}/
    ├── manifest.json
    ├── 7f3c1a9e5b2d4c6f8a0e1d2c3b4a5968.zip
    └── c4e2b1a09f8d7c6b5a4938271605f4e3.zip
```

- bundle 文件名是随机 32 位十六进制字符串，不使用 `ordinal`。
- 每个 ZIP 单独计算 SHA-256，并且只包含两个条目：`<random>.in` 和 `<random>.out`；不再有整题 bundle。
- `manifest.json` 是当前 testcase 集合的唯一事实来源，记录 `id`、`ordinal`、`bundle`、`sha256`、`bundleSize`、`inputBytes`、`outputBytes`、`createdAt`。
- `id` 是由文件仓库生成的随机正 `Long`，只在题目内唯一；对外 HTTP API 以十进制字符串返回；新增、替换、删除时由 `problemId` 级别的读写锁保护。
- `ordinal` 从 1 开始，仅用于展示和判题结果编号；删除中间 testcase 后不重排，后续新增使用 `max(ordinal) + 1`；`PUT /testcases` 全量替换会重置为 `1..N`。
- 写入先落到临时文件，再原子移动到目标文件；`manifest.json` 也通过临时文件原子替换。失败或崩溃可能留下孤立 bundle，但 manifest 不会指向不存在的文件。
- ZIP 批量导入（`/testcases/archive`）：解析阶段不持有题目写锁，在根目录 `.staging/<uuid>/` 下生成新 bundle；全部校验完成后在题目写锁内原子移动 bundle、原子替换 `manifest.json`（`PUT` 替换重置 `ordinal` 为 `1..N`，`POST` 追加在锁内检查数量上限并使用 `max(ordinal) + 1`），失败时删除本次已移动的新 bundle、旧 manifest 保持不变；替换提交完成后才删除旧 bundle，因此提交瞬间新旧 bundle 同时存在；staging 在成功/失败后清理，启动时清理残留 `.staging`。
- testcase 不在数据库中；原有 JSON 测试数据 HTTP API 的 URL 与请求字段保持不变，但响应中的测试点 `id` 与 `testcaseId` 路径参数对外为十进制字符串（内部存储与 manifest 仍为 `long`）；ZIP 批量导入接口与完整契约见 [题目与测试数据 API](../api/frontend/03-problems.md#8-测试数据)。

### 4.6 tags / problem_tags —— 标签

`tags`：`id BIGINT PK AUTO_INCREMENT`、`name VARCHAR(32) NOT NULL UNIQUE`。

`problem_tags`：联合主键 `(problem_id, tag_id)`，两个外键均 `ON DELETE CASCADE`，额外索引 `idx_problem_tags_tag (tag_id)` 支持"按标签找题"。

上传/编辑题目时 `tagIds` 传**已存在**的标签 id（≤10 个）：服务端先按 id 批量校验，全部存在才写关联表；不存在返回 `400/1000`，**不会**自动创建标签。标签字典只由管理员通过 `POST/PUT/DELETE /admin/tags` 维护。

### 4.7 submissions —— 提交记录

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| id | BIGINT | PK, AUTO_INCREMENT | |
| problem_id | BIGINT | FK → problems.id, CASCADE | |
| user_id | BIGINT | FK → users.id, CASCADE | |
| language | VARCHAR(16) | NOT NULL | `JAVA`/`CPP`/`C`/`PYTHON3` |
| code | MEDIUMTEXT | NOT NULL | 源代码（默认最多 65536 字符，由 `ioj.submission.max-code-length` / `IOJ_SUBMISSION_MAX_CODE_LENGTH` 校验） |
| status | VARCHAR(24) | NOT NULL DEFAULT 'PENDING' | 判题状态 |
| time_used_ms | INT | NULL | 已执行测试点的最大耗时 |
| memory_used_kb | INT | NULL | 内存峰值（Agent 从 Isolate meta 的 `cg-mem` 写入；meta 未提供该字段时为 `null`，见 03-judge.md） |
| compile_message | MEDIUMTEXT | NULL | 编译错误输出 |
| judge_message | TEXT | NULL | 整体结果说明。正常终态为最后一条 `submission_cases.message`（可能为 `null`，AC 可能为 `congratulations!`，WA 可能包含首个不一致的期望 token；交互题可能为交互器 stdout 或选手异常固定文案）；`SYSTEM_ERROR` 和判题器/交互器编译或准备失败为顶层错误说明；编译错误为 `null`，编译输出见 `compile_message`。不含完整测试数据或完整标准答案 |
| judge_key_id | BIGINT | FK → judge_keys.id, SET NULL | 领取任务的 Agent key；用于审计和历史 |
| judge_node_id | VARCHAR(64) | NULL | 领取任务的节点 id |
| claim_token | VARCHAR(64) | NULL | 当前 claim 的 fencing token；WS 进度/结果写入时校验 |
| claimed_at | DATETIME | NULL | 最近一次 WS 下发任务时间；仅用于诊断 |
| lease_expires_at | DATETIME | NULL | **已废弃**：任务租约已迁到主服务器内存，代码不读、不写；列和索引暂时保留供回滚 |
| attempt_count | INT | NOT NULL DEFAULT 0 | 被 Agent 领取的次数，防止坏任务无限重试 |
| created_at | DATETIME | NOT NULL | 提交时间 |
| judged_at | DATETIME | NULL | 判题完成时间 |

> 任务租约不再存数据库：`JudgeActiveTaskRegistry` 在内存维护 deadline，reaper 只对真正过期的条目做一次 DB 条件更新。v7 引入的 setup `task_heartbeat`（当前协议 v8 仍使用）同样只修改内存 deadline，不写数据库；`lease_expires_at`/`idx_submissions_lease` 仍仅为回滚保留，后续手动删除时再同步本文与 `schema.sql`。

### 4.8 submission_cases —— 逐测试点结果

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| id | BIGINT | PK, AUTO_INCREMENT | |
| submission_id | BIGINT | FK → submissions.id, CASCADE | |
| case_ordinal | INT | NOT NULL | 对应 testcase manifest 中的 `ordinal` |
| status | VARCHAR(24) | NOT NULL | 单点状态 |
| time_used_ms | INT | NULL | |
| memory_used_kb | INT | NULL | |
| message | VARCHAR(1024) | NULL | 该测试点的结果说明，最多 1024 字符。内置比较器 AC 为 `congratulations!`，WA 为首个不一致 token 的说明（可能包含首个期望 token）；自定义 checker 取 exit 0/1/2 的 stdout（会去除首尾空白并按 1024 字符截断；exit 0/1 空输出为 `null`，exit 2 空输出为 `Presentation Error`）；交互题交互器退出 0/1/2 的消息规则同 checker，交互器故障为 `CHECKER_ERROR` 诊断，交互题选手 TLE/MLE/OLE 使用固定文案、RE 固定为 `Killed by signal`/`Non-zero exit code`（**不写入选手 stderr**）；交互器编译/准备失败不产生逐点记录。提交详情和 progress 接口对所有调用方返回 |

唯一键 `uk_submission_cases_ordinal (submission_id, case_ordinal)`。`SubmissionCaseWriter` 使用“按 `(submission_id, case_ordinal)` upsert + 删除本次结果中不存在的旧序号”的方式写入，避免重判时先删后插产生的间隙锁死锁；重复回报或重判都幂等。

`compileMessage`、`judge_message` 和逐点 `message` 在提交详情接口中对所有调用方公开；progress 接口公开逐点 `cases` 和 `message`，但不返回代码、`compileMessage` 和顶层 `judge_message`。WA 的 `judge_message` / 逐点 `message` 可能包含首个不一致的期望 token，公开后任何人都能借此推断部分测试数据。交互题选手 stderr 仅内部诊断，绝不写入上述公开字段，避免选手通过 stderr 泄露交互中收到的数据/答案。

### 4.9 external_problems —— 外部 OJ 题目（仅元数据）

只存“指路牌”：题名、scope、难度分、链接，以及原站的提交/通过次数。**不存题面、不存测试数据、不参与判题**，所以 `submit_count` / `accepted_count` 由导入或管理员维护，
本站不会因为有人提交而加 1。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| id | BIGINT | PK, AUTO_INCREMENT | |
| scope_id | BIGINT | NOT NULL, FK → scopes.id | scope（OJ 平台或比赛），**与本地题共用同一张 scope 表**；scope 名由 `JOIN scopes` 取得 |
| code | VARCHAR(32) | NULL, UNIQUE | 原站题目的短标识，如 `CF_2278G`、`AT_ABC482_G`；用于导入去重和排查。数据库允许 `NULL` 以兼容历史/人工导入；新导入行应尽量提供非空 `code` |
| title | VARCHAR(200) | NOT NULL | 题目名称（`LIKE` 搜索） |
| rating | INT | NULL | 该平台的难度分（刻度随来源不同，跨平台不可比）；为 `NULL` 时接口返回 `-1` |
| difficulty | VARCHAR(16) | NOT NULL DEFAULT 'UNKNOWN' | 由 rating 推导的档位：Codeforces `<1400` / `1400–1999` / `≥2000`，AtCoder `<800` / `800–1599` / `≥1600`；rating 为空归为 `UNKNOWN` |
| time | DATETIME | NULL | clist 返回的 `time`，已从 UTC 转换为中国时区（UTC+8）；通常是题目所属比赛开始时间，AtCoder 镜像题可能是训练赛时间。通过 `GET /catalog` 的 `time` 返回，本地题为 `null` |
| submit_count | INT | NOT NULL DEFAULT 0 | 提交次数（**来自原站/人工导入，本站不累加**） |
| accepted_count | INT | NOT NULL DEFAULT 0 | 通过次数（同上，仅用于展示与通过率） |
| url | VARCHAR(512) | NOT NULL, UNIQUE | 原题链接；唯一键同时承担“防重复导入” |
| created_at / updated_at | DATETIME | NOT NULL | |

`code` 是外部题在原站的短标识，由人工导入或外部工具写入；它既是导入查重标识，也会通过 `GET /catalog` 返回给前端（本地题为 `null`）；外部题的定位仍以 `id` + `url` 为准。两个唯一键分工如下：

- `uk_external_problems_url`：同一链接不得重复导入；
- `uk_external_problems_code`：同一原站题号（如 `CF_2278G`）不得重复；`NULL` 不参与唯一性冲突。新导入行应写入非空 `code`，历史或人工导入行可以为空。

### 4.10 external_problem_tags —— 外部题目标签

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| external_problem_id | BIGINT | FK → external_problems.id, CASCADE | |
| tag_id | BIGINT | FK → tags.id, CASCADE | 与本地题目共用 `tags` |

联合主键 `(external_problem_id, tag_id)`，额外索引 `idx_external_problem_tags_tag (tag_id)`。

> 为什么标签要两张关联表（`problem_tags` + `external_problem_tags`）而不是一张多态表：多态表（`target_type` + `target_id`）无法建外键，删题/删标签都要应用层清理，容易留悬挂引用；两张关联表虽然多一个 mapper，但级联、改名校验、索引都是数据库替你保证的。
>
> 标签“使用次数”要同时统计两张表：
> ```sql
> SELECT
>   (SELECT COUNT(*) FROM problem_tags          WHERE tag_id = ?)
> + (SELECT COUNT(*) FROM external_problem_tags WHERE tag_id = ?) AS usage;
> ```

外部题标签关联保存在 `external_problem_tags`；当前仓库没有自动写入该关联的同步脚本。需要人工维护时，先确认 `tags` 中存在目标标签，再写入关联；管理员删除仍被引用的标签时可用 `force=true` 解除关联（见 [管理后台](../api/frontend/05-admin.md#33-删除标签)）。

### 4.11 email_verification_codes —— 邮箱验证码

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| id | BIGINT | PK, AUTO_INCREMENT | 自增值同时充当“发出顺序” |
| email | VARCHAR(128) | NOT NULL | 已 `trim` + 小写化的地址；不同大小写形式视为同一邮箱，不依赖数据库 collation 做归一化 |
| purpose | VARCHAR(16) | NOT NULL DEFAULT `'REGISTER'` | 发码用途，见 §3 枚举 |
| code | VARCHAR(16) | NOT NULL | 6 位数字明文。有效期短且一次性使用，六位数字做哈希等于没哈希，所以不存摘要 |
| attempts | INT | NOT NULL DEFAULT 0 | 已输错次数；达到 `ioj.email-code.max-attempts` 即作废该行 |
| expires_at | DATETIME | NOT NULL | 过期时间 = 发码时间 + `ioj.email-code.ttl-minutes`；作废时直接置为当前时间 |
| consumed_at | DATETIME | NULL | 非空表示已成功使用，不可重放 |
| created_at | DATETIME | NOT NULL | 发码时间，同时用于冷却与每小时上限的统计 |

要点：

- **不做外键**：验证码发生在建号之前，`users` 里还没有对应行。
- 每次发码插一行而不是覆盖：历史行本身就是限流台账。
  - 冷却：`ORDER BY id DESC LIMIT 1` 取最新一行的 `created_at`。
  - 每小时上限：`COUNT(*)` 最近一小时的行数。
- “作废”复用 `expires_at`（置为当前时间），不额外加 `invalidated_at` 列；查询只认 `expires_at > now` 的行。
- 清理：`@Scheduled` 每小时删除 `expires_at < now - cleanup-retention-hours` 的行，保留最近一天便于排查误报。该 DELETE 幂等，重复执行无害。

### 4.12 captcha_challenges —— 图形验证码

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| id | VARCHAR(32) | PK | 128 位随机值，作为对外 `captchaId` |
| purpose | VARCHAR(16) | NOT NULL | `LOGIN` / `EMAIL_SENDING` |
| code_hash | VARCHAR(64) | NOT NULL | `SHA-256(captchaId + ":" + code)` 的十六进制值，不存明文 |
| attempts | INT | NOT NULL DEFAULT 0 | 已输错次数；达到 `ioj.captcha.max-attempts` 后作废 |
| expires_at | DATETIME | NOT NULL | 过期时间 |
| consumed_at | DATETIME | NULL | 成功使用或达到错误上限后写入，非空即不可用 |
| client_ip | VARCHAR(45) | NOT NULL | 客户端 IP，规范化后写入，仅作诊断/审计，不参与当前限流查询 |
| created_at | DATETIME | NOT NULL | 签发时间（仅记录，不再用于分钟/小时限流窗口） |

要点：

- **不做外键**：验证码发生在登录之前，没有稳定的用户身份。
- 每次成功申请插一行；图形验证码申请限流状态保存在主服务器 JVM 内存中（`CaptchaRateLimiter` / `IntervalRateLimiter`），不再以本表作为 IP 限流台账；被限流拒绝的请求不插入记录。
- `client_ip` 与 `idx_captcha_ip_created` 仅供诊断/历史兼容，当前不再用于限流查询。
- `@Scheduled` 每小时清理 `expires_at < now - cleanup-retention-hours` 的行，保留 24 小时便于排查。
- 验证码答案只存 hash；`max-attempts` 在配置文件中，不重复入库。

### 4.13 judge_keys —— 判题 Agent API key

管理员为每台判题机创建一个 key。数据库只存 SHA-256 hash，明文只在创建响应中出现一次。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| id | BIGINT | PK, AUTO_INCREMENT | |
| name | VARCHAR(128) | NOT NULL | 节点名/备注 |
| key_prefix | VARCHAR(16) | NOT NULL | 展示用前缀，如 `jsk_3f9a2c7e` |
| key_hash | VARCHAR(64) | NOT NULL, UNIQUE | SHA-256 hex |
| enabled | BOOLEAN | NOT NULL DEFAULT TRUE | 禁用后现有 WS 连接会关闭，且无法再建立新连接或下发任务 |
| expires_at | DATETIME | NULL | 可选过期时间；过期在连接层 WS 心跳（`ping`/`pong`）检查时关闭连接 |
| last_used_at | DATETIME | NULL | 仅在成功下发任务时更新；没有任务下发不会刷新 |
| created_by | BIGINT | FK → users.id, SET NULL | 创建者 |
| created_at | DATETIME | NOT NULL | |

### 4.14 judge_nodes —— 判题节点

Agent 通过 WS `hello` 注册自己；所有 Agent 必须支持主服务器的全部语言，dispatcher 只向在线且有空闲槽位的节点下发任务。

| 字段 | 类型 | 约束 | 说明 |
| --- | --- | --- | --- |
| id | VARCHAR(64) | PK | Agent 配置的 `nodeId` |
| key_id | BIGINT | NOT NULL, UNIQUE, FK → judge_keys.id CASCADE | 一个 key 对应一个节点 |
| hostname | VARCHAR(128) | NULL | 主机名 |
| version | VARCHAR(32) | NULL | Agent 版本 |
| languages | VARCHAR(255) | NULL | 逗号分隔，如 `JAVA,CPP,PYTHON3` |
| max_concurrency | INT | NOT NULL DEFAULT 1 | 节点并发上限 |
| running_tasks | INT | NOT NULL DEFAULT 0 | 保留/诊断字段；执行期间不再更新，运行时数量以管理接口的内存叠加值为准 |
| isolate_version | VARCHAR(64) | NULL | Isolate 版本 |
| status | VARCHAR(16) | NOT NULL DEFAULT 'ONLINE' | `ONLINE` / `OFFLINE`；由 WS 连接建立/关闭驱动 |
| last_heartbeat_at | DATETIME | NULL | WS 连接建立/断开时间；在线时管理接口显示查询时刻。连接层 ping/pong 活跃度由 `JudgeConnection` 内存维护，setup `task_heartbeat` 不写此字段 |
| created_at / updated_at | DATETIME | NOT NULL | |

## 5. 索引设计与关键 SQL

| 索引 | 服务的查询 |
| --- | --- |
| `idx_problems_status_id (status, id)` | 按 `status` 过滤并按 `id` 排序的管理/内部查询；公开题库走 `CatalogMapper.xml` 的 UNION 查询，默认按 `sort_time` 排序 |
| `idx_problems_status_rating (status, rating)` | 题库列表按难度分筛选：`WHERE status='PUBLISHED' AND rating BETWEEN ? AND ?` |
| `idx_problems_author (author_id, id)` | "我上传的题目" |
| `idx_problems_scope (scope_id, id)` | 按 scope 找题、以及删除 scope 前的占用检查 |
| `idx_problems_difficulty (difficulty)` | 难度筛选 |
| `idx_problem_tags_tag (tag_id)` | 按标签筛选（`EXISTS` 子查询） |
| `idx_external_problems_scope_rating (scope_id, rating)` | 外部题按 scope + 难度筛选 |
| `idx_external_problems_rating (rating, id)` | 外部题按难度区间筛选 |
| `idx_external_problems_difficulty (difficulty)` | 外部题按 `EASY` / `MEDIUM` / `HARD` / `UNKNOWN` 筛选 |
| `idx_external_problems_time (time)` | 外部题按比赛/题目时间排序或筛选 |
| `uk_external_problems_url (url)` | 外部题按链接去重 |
| `uk_external_problems_code (code)` | 外部题按原站题号去重（`NULL` 不冲突） |
| `idx_external_problem_tags_tag (tag_id)` | 外部题按标签筛选 |
| `idx_submissions_problem (problem_id, id)` | 题目下的提交列表 |
| `idx_submissions_user (user_id, id)` | 用户的提交记录 |
| `idx_submissions_status (status, id)` | 按状态筛选提交；启动恢复扫描 `JUDGING`/`PENDING`；不再用于 claim 的范围锁定读 |
| `idx_submissions_lease (status, lease_expires_at)` | **已废弃**；租约在内存，索引暂时保留供回滚 |
| `idx_submissions_judge_key (judge_key_id, status)` | 按节点/key 排查任务 |
| `idx_judge_keys_prefix (key_prefix)` | 保留；当前应用查询未按前缀过滤（列表按 `id DESC`），仅供人工排查/后续使用 |
| `idx_judge_nodes_heartbeat (last_heartbeat_at)` | 保留；当前离线由 WS 连接关闭/连接层心跳超时驱动，不再按该索引扫描 |
| `idx_email_verification_codes_email (email, purpose, id)` | 取该邮箱最新的验证码、统计最近一小时发码数 |
| `idx_email_verification_codes_expires (expires_at)` | 定时清理过期行 |
| `idx_captcha_ip_created (client_ip, created_at)` | 保留；当前不用于图形验证码限流查询 |
| `idx_captcha_expires (expires_at)` | 定时清理过期图形验证码 |

判题领取使用“内存待判队列 + CAS”，不再从数据库范围扫描 `PENDING`：

1. `PendingSubmissionQueue` 保存候选提交 id，按 id 升序提供 `pollFirst()`。
2. `JudgeTaskClaimer.claimOne` 在单任务短事务中执行条件更新：

```sql
UPDATE submissions
SET status = 'JUDGING',
    judge_key_id = ?,
    judge_node_id = ?,
    claim_token = ?,
    claimed_at = NOW(),
    attempt_count = attempt_count + 1
WHERE id = ?
  AND status = 'PENDING';
```

3. 更新影响 0 行说明 id 已被其他 claim 领取、已回滚或不是 `PENDING`，队列直接丢弃该陈旧 id。
4. 更新成功后提交事务，再在事务外调用 `buildTask` 读取题目和 testcase manifest，避免持有提交行锁做文件 I/O。
5. `task` 通过 WS 发送成功后才在内存登记租约；发送失败释放 claim。`lease_expires_at` 不参与该流程。

队列是候选来源，数据库仍是持久化事实来源；每次 claim 都由上述 CAS 兜底。

## 6. 事务与一致性

- 创建/更新题目：`problems` + `problem_samples` + `problem_tags` 在同一个事务内完成；`ProblemService.update`（类型切换/全量更新）、`updateChecker`、`updateInteractor`、`updateStatus`、`updateStatusByAuthor`、`delete` 均先在事务内通过 `ProblemMapper.findByIdForUpdate` 执行 `SELECT ... FOR UPDATE` 锁定题目行，再校验互斥/发布不变量并写入；只锁单题行、事务内不做文件或网络 I/O，防止并发绕过 checker/interactor 互斥与交互题发布校验。
- testcase 文件写入：按 `problemId` 获取读写锁，先写 bundle 临时文件并原子移动，最后原子替换 `manifest.json`；ZIP 批量导入先解析到 `.staging/<uuid>/`，再在题目写锁内提交（失败回滚本次移动的新 bundle），不参与数据库事务。
- 提交：全部业务校验通过后，先在内存中做普通用户最小提交间隔检查（管理员跳过；`SubmissionRateLimiter` / `IntervalRateLimiter`，不访问数据库、不参与数据库事务），通过后再在题目当前为 `PUBLISHED` 时条件更新 `problems.submit_count`（否则跳过计数更新，仅检查题目仍存在）、插入 `submissions`，同一事务；校验失败请求不调用限流器、不占配额、不刷新冷却时间，被限流拒绝的请求不写数据库、不增加 `submit_count`。放行后如果数据库写入异常回滚，已记录的限流时间戳不会退还。提交、release、断线重排、租约回收和启动恢复都会发布 `SubmissionPendingEvent`（或直接加入队列），由监听器把 id 加入内存队列。回滚最多留下陈旧 id，由 claim 的 CAS 丢弃。
- 图形验证码签发：先检查功能开关并规范化 IP，再在内存中做按 IP 最小间隔检查并记录放行时间，之后插入 `captcha_challenges`；限流状态不参与数据库事务，也不随插入失败回滚；被限流拒绝的请求不插入记录；放行后数据库插入失败时已记录的时间戳不退还（保守行为，避免并发绕过）。
- 领取任务：每个候选 id 在 `JudgeTaskClaimer` 的独立短事务中执行 `markClaimed ... WHERE id=? AND status='PENDING'`；`buildTask` 在该事务提交后执行，不在事务内读取 testcase 文件。
- 启动恢复：`PendingSubmissionRecovery` 先把所有 `JUDGING` 重排/失败（内存租约和 WS 连接都已丢失），再扫描 `PENDING` 重建队列；达到 `max-attempts` 的任务标记 `SYSTEM_ERROR`。队列标记 ready 之前 dispatcher 不下发任务。
- 判题落库：条件更新 `submissions`（校验 `claim_token` 和 `JUDGING`）→ upsert `submission_cases` 并删除本次结果中不存在的旧序号；结果事务提交后，`SubmissionAcceptedListener` 通过 `AcceptedCountUpdater` 在独立事务中条件更新 `accepted_count + 1`（仅当题目当前存在且状态为 `PUBLISHED`），否则跳过并记录 debug 日志，失败只记录日志，不回滚结果。
- 租约回收：reaper 扫描内存过期任务；未达 `max-attempts` 改回 `PENDING` 并重新入队，达到上限改判 `SYSTEM_ERROR`。setup 心跳只延长内存租约并受 `setup-max-ms` 上限约束，不落库；WS 连接关闭会立即触发同样的重排，不等租约过期。所有时间使用服务器时钟。
- 删除题目：外键 `ON DELETE CASCADE` 清理样例、标签关联与提交记录；testcase 目录由 `TestcaseRepository.deleteProblem` 在数据库删除后清理，失败时保留孤儿目录供后续处理。
- 注册时验证码与建号的关系：`verify` 只读校验，`users` 插入与 `markConsumed` 在**同一个事务**里，所以插库失败时验证码仍可用、成功时不可能被重放；而“输错次数 +1”走 `REQUIRES_NEW`（`EmailCodeAttemptRecorder`），否则它会随注册事务的回滚一起丢失，尝试次数上限就永远触发不了。

### 6.1 队列与内存状态边界

- WS session、内存租约、队列、普通用户提交限流状态和图形验证码申请限流状态都保存在主服务器进程内存中。
- 普通用户提交最小间隔状态和图形验证码申请最小间隔状态都保存在主服务器 JVM 内存中（不访问数据库），重启清零；只有邮箱验证码的限流继续使用数据库台账（`email_verification_codes`）。
- 队列由提交、release、断线重排、租约回收、启动恢复和 30 秒 `PendingSubmissionReconciliation` 对账填充。
- 运行时直接执行 SQL 插入 `PENDING` 会在下一个对账周期（`ioj.judge.dispatch.reconcile-interval-ms`，默认值见部署文档 §3.1）被发现，不需要重启；对账只读取 `PENDING`，不依赖 `lease_expires_at`。
- 启动恢复会重置**所有** `JUDGING`，包括未过期任务，因为内存租约和 WS 连接在重启后不可恢复。

## 7. 容量估算（俱乐部规模）

| 表 | 估算行数 | 单行大小 | 总量 |
| --- | --- | --- | --- |
| users | 200 | < 1 KB | < 1 MB |
| judge_keys / judge_nodes | 几~几十 | < 1 KB | 可忽略 |
| problems | 500 | 题面 5~50 KB | 5~25 MB |
| submissions | 50000 | 代码 1~5 KB | 50~250 MB |
| submission_cases | 500000 | < 200 B | < 100 MB |
| email_verification_codes | 每天几十行，保留 24 小时 | < 200 B | 可忽略 |
| external_problems / external_problem_tags | 按导入量 | < 500 B（不含索引） | 取决于人工导入规模，见 [外部题库数据维护](09-catalog-sync.md) |
| tags / scopes / problem_samples / problem_tags | 百~千级 | < 1 KB | 可忽略 |
| captcha_challenges | 按日清理，保留 24 小时 | < 1 KB | 可忽略 |

核心表总计 < 500 MB，单机 MySQL 轻松承载。日常备份 `mysqldump --single-transaction` 即可（见 04-deployment.md）。

testcase 内容不在 MySQL 中，容量按 `${IOJ_TESTCASE_ROOT}` 下的文件单独计算；备份数据库时还必须备份该目录。

## 8. 后续扩展建议

| 需求 | 建议改动 |
| --- | --- |
| 比赛/榜单 | 新增 `contests`、`contest_problems`、`contest_registrations`；榜单用 `submissions` 聚合，或单独建 `contest_rank_cache` |
| 题解/评论 | `problem_solutions`、`problem_comments`，加 `visibility` 与审核字段 |
| 收藏/点赞 | `problem_favorites(user_id, problem_id)` 联合主键 |
| 测试数据上对象存储 | 将 `FileSystemTestcaseRepository` 的 bundle 读写替换为对象存储实现，manifest 仍可作为索引 |
| 提交状态审计 | 增加 `submission_events(submission_id, from_status, to_status, created_at)` |

