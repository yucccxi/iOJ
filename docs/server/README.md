# 后端总览

本文是 iOJ 后端文档的入口，说明技术栈、模块划分、快速启动、测试和常见问题，读者为后端开发与运维人员；阅读前需了解项目定位，运行快速开始需 JDK 21 与 MySQL 8。部署细节与完整环境变量表见 [部署与运维](04-deployment.md)，Isolate 沙箱见 [Isolate 沙箱运维](06-isolate.md)，判题 Agent 部署与配置见 [判题 Agent 部署与运维](07-judge-agent.md)。

> 返回目录：[文档总索引](../README.md)

## 1. 技术栈

| 类别 | 选型 |
| --- | --- |
| 语言 / 运行时 | Java 21 |
| 框架 | Spring Boot 4（Spring Framework 7、Spring Security 7、Jackson 3）；版本以根 `pom.xml` 为准 |
| 持久层 | MyBatis 4（XML mapper）+ MySQL 8 |
| 鉴权 | 无状态 JWT（jjwt 0.12.x，版本以 `pom.xml` 为准）+ BCrypt 密码哈希 |
| 邮件 | Spring Mail（Jakarta Mail），注册与找回密码验证码 |
| 参数校验 | Jakarta Validation |
| 测试 | Python 3.12+ + pytest（`server-tests/`）：启动真实 server/agent 进程，API/协议测试使用 MySQL 8；`e2e` 使用真实 Isolate，`stress` 覆盖并发与限流 |
| 评测 | 独立 Judge Agent + Isolate 沙箱；主服务器只负责任务调度与结果落库 |

## 2. 模块与代码结构

```text
iOJ/
├── pom.xml                 # 父 POM，聚合 judge-protocol / judge-core / judge-agent / server
├── judge-protocol/         # 主服务器与判题 Agent 共用的协议 DTO / 枚举（含 ProblemType）
├── judge-core/             # 判题引擎、沙箱、输出比对、Special Judge、交互题执行
├── judge-agent/            # 独立判题进程：WS 连接、测试数据缓存、Isolate 执行（含交互双 box）、进度/结果回报
├── server/                 # 主服务器：REST API、数据库、调度
├── server-tests/           # Python + pytest 黑盒测试（api / judge / stress）
├── client/                 # 正式前端（React，开发中）
└── docs/                   # 项目文档
```

`server/src/main/java/me/iynotuo/judge/` 的包划分：

| 包 | 内容 |
| --- | --- |
| `common/` | 统一响应、分页、错误码、全局异常、业务枚举 |
| `config/` | 安全配置、`ServerJudgeProperties`、配置项、启动自检 |
| `security/` | JWT 签发与校验、判题 key 过滤器、登录身份 |
| `captcha/` | 图形验证码签发、校验、图片生成、尝试次数与内存限流、清理 |
| `user/` | 注册登录、邮箱验证码、个人资料、管理员用户管理 |
| `problem/` | 题目、样例、testcase API 编排、标签、scope、外部题库元数据、统一搜索 |
| `testcase/` | testcase 文件仓库与 ZIP 批量导入：`archive`（流式 ZIP/JSON 解析）、`bundle`（单测试用例 ZIP 读写与 staging writer）、`model`（数据模型）、`repository`（仓库、manifest、staging 与锁） |
| `submission/` | 提交记录与逐测试点结果 |
| `judge/` | 远程任务调度、WS 会话/内存租约、逐点进度、结果落库、key/节点管理；不包含本地判题实现 |
| `judge/ws/` | 内部 WS：握手、session registry、dispatcher、active task、completed cache、cleanup、reaper |

分层约定：`Controller` 只做参数绑定、权限注解和响应包装；`Service` 持有事务与领域规则；`Mapper` 只写 SQL；数据库实体与对外 DTO 分离。详见 [开发指南](05-development.md)。

## 3. 快速开始

### 3.1 环境要求

主服务器：

- JDK 21
- MySQL 8
- 不需要安装 Isolate 或编译器（只负责任务调度，不执行用户代码）
- 不需要单独安装 Maven，仓库自带 `./mvnw`

判题机（每台）：

- Linux（Debian/Ubuntu），cgroup v2，内核 ≥ 5.19
- JDK 21（运行 Agent，也是 Java 评测工具链）
- `g++`（C++17）、`gcc`（C11）、`python3`（按启用的语言安装）；默认 checker/interactor 探针均执行 `g++ --version`，因此默认需要 `g++`（除非调整探针配置）
- Isolate 沙箱（必需）：`isolate.service` 运行中，运行 Agent 的用户能执行 `/usr/bin/isolate`；Agent 只支持 Isolate 执行；`ioj.judge.isolate.box-id-count` 默认 `2`、必须 `>= 2`（不足启动退出 `78`），普通题占 1 个 box、交互题占 2 个，并发场景建议 `>= 2 * concurrency`
- 能出站访问主服务器的内部接口

安装与授权示例（Debian，详见 [Isolate 沙箱运维](06-isolate.md)）：

```bash
sudo apt install isolate openjdk-21-jdk g++ gcc python3
sudo systemctl enable --now isolate.service
sudo usermod -aG isolate "$USER"     # 重新登录后生效；官方 setuid 包可省略
isolate --check-config               # 无输出且退出码为 0 即可
```

> 主服务器没有本地判题回退；没有在线 Agent 时提交保持 `PENDING`。

### 3.2 建库并初始化

```bash
mysql -uroot -p <<'SQL'
CREATE DATABASE ioj DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE USER 'ioj'@'localhost' IDENTIFIED BY '<db-password>';
GRANT ALL PRIVILEGES ON ioj.* TO 'ioj'@'localhost';
FLUSH PRIVILEGES;
SQL

# 在仓库根目录执行
mysql -uioj -p ioj < server/src/main/resources/db/schema.sql
mysql -uioj -p ioj < server/src/main/resources/db/seed.sql
```

`seed.sql` 会创建默认管理员 **admin / admin123456**、10 个常用标签和保留 scope `LOCAL`，**首次登录后请立即修改密码**。

### 3.3 配置与启动

完整环境变量表在 [部署与运维 §3](04-deployment.md#3-配置项)，这里只列启动主服务器必须覆盖的项：

- `IOJ_DB_USER`、`IOJ_DB_PASSWORD`：数据库账号密码。
- `IOJ_JWT_SECRET`：至少 32 字节的随机串，例如 `openssl rand -base64 48`。
- `IOJ_TESTCASE_ROOT`：testcase 文件仓库根目录，生产建议使用持久化绝对路径。
- 邮箱验证与图形验证码默认开启，完整开关、默认值与 SMTP 配置见部署文档 §3.1；本地快速验证可显式设置 `IOJ_EMAIL_CODE_ENABLED=false`、`IOJ_CAPTCHA_ENABLED=false`。

以下命令在**仓库根目录**执行：

```bash
# 构建 server 及其依赖模块
./mvnw -B -pl server -am clean package

# 启动主服务器（默认 8080 端口）；本地快速验证关闭图形验证码，生产环境不要关闭
IOJ_DB_USER=ioj IOJ_DB_PASSWORD='<db-password>' \
IOJ_JWT_SECRET="$(openssl rand -base64 48)" \
IOJ_CAPTCHA_ENABLED=false \
java -jar server/target/server-0.0.1-SNAPSHOT.jar
```

默认端口为 `8080`。需要改端口时使用 `SERVER_PORT` 或 `--server.port`，并同步调整前端代理与 Nginx。上面的 `IOJ_CAPTCHA_ENABLED=false` 仅用于本地验证登录；登录接口默认需要 `purpose=LOGIN` 的图形验证码，完整流程见 [账号与用户](../api/frontend/01-auth.md#32-登录)。

启动时会先做一次数据库连通性检查，成功打印 `数据库连接正常: ...`；失败会打印实际生效的 JDBC URL 与用户名（不打印密码）并终止启动。

验证：

```bash
curl -s http://localhost:8080/api/v1/meta/languages
curl -s -X POST http://localhost:8080/api/v1/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"account":"admin","password":"admin123456"}'
```

创建判题机 key（需要管理员 token）：

```bash
curl -s -X POST http://localhost:8080/api/v1/admin/judge-keys \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"name":"judge-1"}'
```

响应中的 `data.key` 只出现一次，保存到判题机的 `IOJ_JUDGE_KEY`。Agent 的启动与 systemd 配置见 [判题 Agent 部署与运维](07-judge-agent.md)。

### 3.4 运行测试

后端测试在 `server-tests/`（Python 3.12+ + pytest），不参与 Maven reactor。完整的前置条件、目录结构、fixture、标记和 CI 说明见 [后端测试](10-testing.md)。

```bash
cd server-tests
uv sync --frozen
uv run pytest -m 'not e2e and not stress'
```

默认用 Docker 启动 MySQL 8；`e2e` 用例以及带 `isolate` 标记的 `stress` 用例还需要真实 Isolate。外部 MySQL、`e2e` / `stress` 命令和常见问题见 [后端测试](10-testing.md)。

## 4. 数据库与配置

- 建表脚本：`server/src/main/resources/db/schema.sql`（目标版本 MySQL 8）。
- 初始数据：`server/src/main/resources/db/seed.sql`（幂等）。
- testcase 文件仓库：根目录由 `IOJ_TESTCASE_ROOT` 配置（默认值见部署文档 §3.1）；每道题一个 `{problemId}/` 目录，包含 `manifest.json` 和随机命名的单测试用例 ZIP；ZIP 批量导入过程中使用根目录下的 `.staging/<uuid>/` 临时目录，成功/失败后清理，启动时清理残留。
- testcase 目录必须备份；testcase 内容不在数据库中。
- 表结构、索引、容量估算与备份说明见 [数据库设计](02-database.md)。
- 完整环境变量与默认值见 [部署与运维 §3](04-deployment.md#3-配置项)；受版本控制的配置文件是 `server/src/main/resources/application.yaml`。

> `ioj.problem.auto-publish` 只作用于作者提交草稿审核：`POST /api/v1/problems` 对所有用户（包括管理员）一律创建为 `DRAFT`，请求体必须显式提交 `problemType`（`STANDARD` / `INTERACTIVE`）；需先配置至少 1 条测试点（提交代码、提交审核或管理员设为 `PUBLISHED` 前均校验，否则 `400 + 3003`），交互题提交审核/管理员发布还要求配置非空交互器（否则 `400 + 3007`，测试点校验优先），再由作者调用 `PATCH /api/v1/problems/{id}/status` 提交审核。`auto-publish=true` 时提交审核直接变为 `PUBLISHED`；`false` 时进入 `PENDING_REVIEW`，由管理员通过 `PATCH /api/v1/admin/problems/{id}/status` 审核为 `PUBLISHED` 或设为其他保留状态。该开关对所有作者统一生效，管理员没有直接发布豁免。仅 `DRAFT` 可修改/删除题目、写测试点、写判题器和写交互器（非草稿返回 `409 + 3006`）；`STANDARD` 只能配置非空 checker、`INTERACTIVE` 只能配置非空 interactor，错误类型上传或切换类型时另一类源码非空返回 `409 + 1005`。作者可随时将自己的题目转回 `DRAFT` 再编辑。

## 5. 评测概览

- 主服务器只负责调度和结果落库，不执行用户代码；没有在线 Agent 时提交保持 `PENDING`。
- Agent 启动时先校验 `box-id-count >= 2`（不足退出 `78`，不请求 `/config`、不注册节点），再拉取语言、协议 v8 与 checker/interactor 两组探测命令，校验全部工具链后建立 WS、发送 `hello`；缺少任意语言或任一探针失败会拒绝启动。
- 待判任务由内存队列提供候选，`markClaimed ... WHERE id=? AND status='PENDING'` CAS 领取；dispatcher 在发送 `task` 前登记内存租约（发送失败时移除租约、释放 claim 并回队），首个 `case_progress` 前由 `task_heartbeat` 延长 setup 租约（受 `setup-max-ms` 上限约束），之后由 `case_progress` 按进度租约延长；过期由内存版 `JudgeLeaseReaper` 回收，达到最大尝试次数判 `SYSTEM_ERROR`。
- WS session、租约、队列、普通用户提交限流状态和图形验证码申请限流状态都保存在主服务器内存中（两类限流状态重启清零）；启动恢复会重排所有 `JUDGING`，并重建 `PENDING` 队列；运行中的 30 秒对账会补入直接 SQL 插入的 `PENDING`。
- testcase 存在 server 本地文件仓库；WS `task` 消息下发 `testcaseRefs`，每个测试用例单独打包为随机命名的 ZIP，并携带各自的 SHA-256；`task` 还携带 `problemType` 与对应源码（`checkerCode` 或 `interactorCode`）。
- Agent 按 `problemId + testcaseId` 缓存；只下载缺失或哈希变化的测试用例。除当前题目的缓存外，其余缓存按最近修改时间淘汰，总量受 `IOJ_TESTCASE_CACHE_MAX_BYTES` 限制；当前题目的 ZIP 不在本次淘汰中删除。
- 默认输出比对按逐行 token 比较：统一换行格式，按行、按单个空格拆 token，只忽略行尾空格与文末空行；行首/行中空格、Tab 和行数都敏感。题目带自定义 C++ 判题器时按退出码 0/1/2/其他判定，0/1/2 的 stdout 作为该测试点的结果说明，exit 2 空输出为 `Presentation Error`。
- 交互题（`problemType=INTERACTIVE`）编译交互器一次，每个测试点原子获取两个 Isolate box，分别运行选手与交互器，通过 `from_contestant`/`to_contestant` FIFO 桥接标准输入/输出；交互器退出码 0/1/2 使用与 checker 相同的判定协议，交互器故障统一 `CHECKER_ERROR`；交互器退出 1/2 的 WA/PE 优先于选手后续异常，交互器退出 0 后还要求选手正常退出 0 才 `ACCEPTED`；交互器 AC 后给予 1000ms 退出宽限，交互器墙钟为 `max(独立墙钟, 选手墙钟 + 3s)`；耗时/内存只统计选手进程，选手 stderr 不公开。
- 失败即停：某个测试点未通过后不再执行后续测试点，所以 `cases` 可能少于测试点总数。

状态机、沙箱参数、语言配置和 Special Judge 细节见 [判题设计](03-judge.md)；出题者编写判题器的说明见 [自定义判题器](08-special-judge.md)，交互题协议与出题说明见 [交互题](11-interactive.md)。

## 6. 接口

- 前端接口统一前缀 `/api/v1`，响应为 `{ code, message, data }`，完整契约见 [前端 API 文档](../api/frontend/README.md)。
- 判题 Agent 接口前缀 `/internal/judge`；控制面为 `/internal/judge/ws`，只保留 config 与 testcase 下载走 HTTP。使用独立 Bearer key，见 [内部判题 API](../api/judge/README.md)。
- 常用自测：

```bash
curl -s localhost:8080/api/v1/meta/languages | jq
curl -s "localhost:8080/api/v1/catalog?page=1&size=5" | jq
```

## 7. 开发约定

- 分层：`Controller` → `Service` → `Mapper`；对外 DTO 与数据库实体分离，敏感字段不进入响应。
- 统一用构造器注入；业务异常抛 `BusinessException(ErrorCode.XXX)`，由全局异常处理器转成统一响应。
- 新增接口 / 语言 / 评测引擎的步骤见 [开发指南](05-development.md)。
- 改表结构时同步更新 `db/schema.sql` 与 [数据库设计](02-database.md)；`schema.sql` 以 MySQL 8 为目标版本，`server-tests` 会在真实 MySQL 8 上执行。
- 文档与代码同一次提交更新：接口行为、字段、错误码、配置项和状态机变化都必须同步更新对应文档。

## 8. 常见问题

| 现象 | 处理 |
| --- | --- |
| 启动日志报 `数据库连接失败` / `IllegalStateException`（关闭启动自检时可能表现为 `CannotCreateTransactionException`） | 看启动日志里的“实际使用的 JDBC URL / 用户名”：多是 `IOJ_DB_*` 没设置在**当前进程**上。bash 中一行一个 `export`；systemd 用 `EnvironmentFile`；IDEA 在 Run Configuration 的环境变量里配置 |
| 启动报端口占用 | 换端口：`--server.port=8081`，并同步调整前端代理与 Nginx |
| 提交一直“排队中” | 没有在线 Agent：检查 `GET /api/v1/admin/judge-nodes`、Agent 日志、`IOJ_JUDGE_KEY` 是否正确；确认 Agent 支持该语言 |
| 提交一直“评测中” | 检查 Agent WS 连接和节点是否 ONLINE；正常断线会立即回 `PENDING`，半开连接最多等 `node-offline-seconds`；再查 Agent 日志和内存租约 |
| Agent 启动报 `ioj.agent.key 未配置` | 没有设置管理员创建的 `IOJ_JUDGE_KEY` |
| Agent WS 握手 / config 返回 `401` | key 错误、被禁用或已过期；重新创建/启用 key |
| Agent WS `hello` 被 `1008` 关闭或注册后收到 `error` | 查看 close reason：协议版本不一致、缺少主服务器要求的语言、同一 `nodeId` 已绑定其他 key，或一个 key 绑定了另一个 `nodeId`。当前协议版本为 `8`；旧 Agent 启动时 `/config` 不匹配会退出 `78`，已运行 Agent 在 WS `hello` 被关闭后按退避重连，不能领取任务。`nodeId` 冲突时换一个 `IOJ_JUDGE_NODE_ID`，或删除旧 key 后重建 |
| Agent 启动退出 `78`，日志提示 `box-id-count` 当前值不足 | `ioj.judge.isolate.box-id-count < 2`（默认 2）；交互题每个测试点需要同时占用 2 个 Isolate box；此时尚未请求 `/config`、节点不会注册 | 将 `IOJ_ISOLATE_BOX_ID_COUNT`（或 `ioj.judge.isolate.box-id-count`）设为 `>= 2`，并发部署建议 `>= 2 * concurrency` 后重启 |
| Agent 启动 `判题机能力校验失败`，日志含 `CHECKER` 或 `INTERACTOR` | checker/interactor 探针缺失或失败，默认均执行 `g++ --version`；也可能是语言工具链或 Isolate 探针失败 | 按日志安装对应编译器或调整主服务器 `ioj.judge.checker.probe-commands` / `ioj.judge.interactor.probe-commands`；确认 `g++`/Isolate 可用后重启 |
| 交互题提交显示 `CHECKER_ERROR` | 交互器编译/准备失败、运行超时、OOM、崩溃/信号、非法退出码、向选手输出超限，或题目是交互题但缺少交互器 | 查看 `judgeMessage`/Agent 日志中的 interactor 诊断；用 `GET /api/v1/problems/{id}/interactor` 复核源码与 `ioj.judge.interactor.*` 配置，并通知出题者 |
| 注册返回 `2009` / 收不到验证码邮件 | 看日志中的 `验证码邮件发送失败`：检查 `IOJ_MAIL_HOST`、端口/加密方式（465 用 SSL，587 用 STARTTLS）以及 `IOJ_MAIL_FROM` 是否与 SMTP 账号匹配 |
| 注册返回 `2008` | 同邮箱 60 秒冷却 / 每小时上限默认 5 次；按 `message` 提示用户等待 |
| 本地开发不想配 SMTP | 设 `IOJ_EMAIL_CODE_ENABLED=false`，注册不再校验验证码 |
| 登录/发码返回 `2010` | 图形验证码错误、过期、已使用或 purpose 不匹配；重新获取验证码 |
| 获取图形验证码返回 `1006` | 同一 IP 距上次成功签发未满最小间隔（`LOGIN` / `EMAIL_SENDING` 共用）；按 `message` 中的等待秒数提示。默认值与限流开关见部署文档 §3.1；限流状态在主服务器内存，重启清零 |
| 本地开发不想输入图形验证码 | 设 `IOJ_CAPTCHA_ENABLED=false` |
| 启动报 `isolate binary is not executable` | 运行用户没有执行权限：`sudo usermod -aG isolate <user>` 后重新登录，确认 `isolate --version` 可用 |
| `isolate --init` 报 `This box belongs to a different user` | box 编号被其他用户（常见 root）占用：换 `box-id-start`，或让原用户 `isolate --box-id=N --cleanup` |
| 编译报 `javac: No such file or directory` | 沙箱内无法跟随 `/etc/alternatives`：保持 `resolve-executables: true`，或改用绝对路径 |
| JVM 报 `Error loading java.security file` | `extra-dirs` 缺少 `/etc/java-21-openjdk`（Debian） |
| JVM 报 `pthread_create failed (EAGAIN)` | `isolate-processes` 太小：Java 建议 64 |
| 评测报编译错误但代码没问题 | 评测机缺少工具链：`apt install -y g++ gcc python3`；Java 代码需使用 `public class Main` |
| `schema.sql` 执行报“表已存在” | 该脚本不是幂等的；请在空库执行，不要对已有库重复执行 |
| 题目编辑/删除/写测试点/写判题器或交互器返回 `409 + 3006` | 题目当前不是 `DRAFT` | 作者调用 `PATCH /api/v1/problems/{id}/status` 转回 `DRAFT`，或管理员通过 `PATCH /api/v1/admin/problems/{id}/status` 设置后再操作；只读接口不受影响 |
| 写判题器/交互器或切换 `problemType` 返回 `409 + 1005` | 标准题上传非空交互器、交互题上传非空判题器，或切换类型时另一类源码非空 | 先在 `DRAFT` 状态下用对应源码接口清空另一类源码，再切换/配置；清空操作不受互斥限制 |
| 创建题目后题库看不到/提交审核直接发布 | `POST /problems` 恒为 `DRAFT`；`auto-publish` 只控制提交审核结果 | 读响应 `status`；配置至少 1 条测试点（交互题还须配置非空交互器）后提交审核，详见 [题目与测试数据](../api/frontend/03-problems.md) |
| 上传较大的测试数据失败 | 按错误码和日志区分：`1000`/`1001`/`3005`/`415` 与字段、ZIP/JSON、数量、请求格式有关；`413` 是代理上限；同时检查堆、导入并发和磁盘空间。完整对照见本节表下说明 |
| 测试环境与线上行为不一致 | 测试默认启动 MySQL 8 容器；需要与线上版本一致时用 `IOJ_TEST_DB_HOST`、`IOJ_TEST_DB_PORT`、`IOJ_TEST_DB_USER`、`IOJ_TEST_DB_PASSWORD` 指向外部 MySQL，详见 [后端测试](10-testing.md) |

> 测试数据上传失败对照：
> - `400` + `1000`：单条 `input`/`output` 超过 `IOJ_PROBLEM_MAX_TESTCASE_BYTES`（默认 32 MiB），ZIP 包超过 `IOJ_PROBLEM_MAX_TESTCASE_ARCHIVE_BYTES`（默认 1 GiB），`testcases.json` 解压后超过 `IOJ_PROBLEM_MAX_TESTCASE_JSON_BYTES`（默认 1 GiB），ZIP 为空/损坏/截断/CRC 错误/加密/含额外条目或目录，`testcases.json` 非合法 UTF-8 或 JSON 语法/类型错误，缺少/空的 `file` 部分或 multipart 解析失败（具体原因看 `message`）。
> - `400` + `1001`：`input`/`output` 缺失、为 `null`，或 ZIP 接口中字段重复。
> - `400` + `3005`：测试点数量超过 `IOJ_PROBLEM_MAX_TESTCASES`。
> - `415` + `1000`：ZIP 接口必须使用 `multipart/form-data`，JSON 接口必须使用 `application/json`。
> - `413`：调大 Nginx `client_max_body_size`，默认 1 GiB ZIP 至少按 `1100m` 配置（允许 multipart 开销）。
> - 同时检查 JVM 堆、`IOJ_PROBLEM_MAX_TESTCASE_IMPORT_CONCURRENCY`（默认 2）、上传临时目录以及 `${IOJ_TESTCASE_ROOT}`/`.staging` 的磁盘空间；配置默认值见 [部署与运维 §3.1](04-deployment.md#31-主服务器环境变量)，容量与代理要求见 [部署与运维 §5](04-deployment.md#5-nginx-反向代理) 与 [§7](04-deployment.md#7-备份与恢复)，完整接口失败表见 [题目与测试数据](../api/frontend/03-problems.md#8-测试数据)。

## 9. 文档索引与阅读顺序

| 文档 | 读者 | 内容 |
| --- | --- | --- |
| [后端总览](README.md) | 后端、运维、新成员 | 技术栈、模块结构、快速启动、测试入口、常见问题 |
| [架构设计](01-architecture.md) → [数据库设计](02-database.md) → [判题设计](03-judge.md) | 后端 | 目标约束、模块边界、数据模型、分布式判题与状态机 |
| [部署与运维](04-deployment.md) → [Isolate 沙箱运维](06-isolate.md) → [判题 Agent 部署与运维](07-judge-agent.md) | 运维 | 建库、环境变量、systemd/Nginx、备份回滚、Isolate 与 Agent 部署 |
| [开发指南](05-development.md) → [自定义判题器](08-special-judge.md) → [交互题](11-interactive.md) | 开发、出题者 | 分层约定、扩展步骤、数据库脚本规则、Checker 协议与示例、交互题协议与示例 |
| [外部题库数据维护](09-catalog-sync.md) → [后端测试](10-testing.md) | 后端、运维 | 外部题库表与查看方式、pytest 测试与 CI 门禁 |

## 相关文档

- [架构设计](01-architecture.md)
- [数据库设计](02-database.md)
- [判题设计](03-judge.md)
- [部署与运维](04-deployment.md)
- [开发指南](05-development.md)
- [Isolate 沙箱运维](06-isolate.md)
- [判题 Agent 部署与运维](07-judge-agent.md)
- [自定义判题器](08-special-judge.md)
- [外部题库数据维护](09-catalog-sync.md)
- [后端测试](10-testing.md)
- [交互题](11-interactive.md)
- [前端 API 文档](../api/frontend/README.md)
- [内部判题 API](../api/judge/README.md)
