# API 通用约定

本文说明 iOJ HTTP API 的地址、认证、统一响应、分页、时间格式、错误码、权限可见性和版本策略，是前端接口与内部判题接口共用的约定。具体接口按调用方拆分：

- 前端 / 外部调用方：[前端 API 索引](frontend/README.md)。
- 判题 Agent（内部）：[内部判题 API 索引](judge/README.md)。

> 返回目录：[文档总索引](../README.md)

## 1. 地址与请求格式

| 项 | 说明 |
| --- | --- |
| 前端 Base URL | `http://<host>:8080/api/v1` |
| 内部判题 HTTP Base URL | `http://<host>:8080/internal/judge`；不经过 `/api/v1` |
| 内部判题 WebSocket | `ws://<host>:8080/internal/judge/ws`；TLS 时为 `wss://`；不经过 `/api/v1` |
| OpenAPI | 构建后发布在 `/openapi/ioj-api-v1.json`；接口变更后在仓库根目录执行 `./mvnw -Popenapi -pl server -am package` 重新生成，再按 [后端测试 §7.3](../server/10-testing.md#73-openapi) 校验并同步更新 `docs/api/`；前端用 `openapi-typescript` 生成类型 |
| 请求格式 | 普通 JSON 请求使用 `Content-Type: application/json`，UTF-8；测试数据 ZIP 导入接口（`/api/v1/problems/{problemId}/testcases/archive`）使用 `Content-Type: multipart/form-data`，文件部分名为 `file`，详见[题目与测试数据](frontend/03-problems.md#8-测试数据) |
| 字段命名 | JSON 使用 camelCase，大小写敏感；JSON 请求体里多传的字段会被忽略 |
| 测试点 ID | 测试点响应中的 `id` 是 JSON 字符串（标准十进制表示，内部为随机正 `Long`，值可能超过 JS 安全整数 `2^53 - 1`）；`testcaseId` 路径参数也使用十进制字符串，服务端解析为 `long`。前端应按字符串原样保存、比较和拼接 URL，不要做 `Number(...)`、`parseInt` 或 `parseFloat` 转换；题目等其他实体 id 仍为 JSON 数字，内部判题 API 的 `testcaseId` / `testcaseRefs[].id` 仍为整数 / `long` |
| 成功 HTTP 状态 | 所有业务成功都返回 `200`，包括创建与删除；不使用 `201` / `204` |
| 时间 | 本地时间字符串，无时区后缀，例如 `2026-10-30T11:18:05`；可能带小数秒，按字符串或日期库解析。站内生成时间取决于 server JVM 时区，部署环境应统一设置 `TZ=Asia/Shanghai`（未设置时可能是 UTC）；外部题的 `time` 固定为中国时区（UTC+8）的裸时间字符串 |
| 枚举 | 大写英文，例如 `EASY`、`PUBLISHED`、`WRONG_ANSWER` |
| 数值单位 | 时间 `ms`，内存 `KB` 或 `MB`，字节数按 UTF-8 计算 |

## 2. 认证

### 2.1 用户与管理员

除标注“公开”的接口外，都需要登录后拿到的 JWT：

```http
Authorization: Bearer <token>
```

- 登录和注册成功都会签发 JWT，默认有效期 7 天（`604800` 秒），没有 refresh token。
- 登录响应的用户信息在 `data.user`；注册响应的用户字段与 `token`、`tokenType`、`expiresIn` 平铺在 `data` 下。
- 服务端无 session；每次请求都会重新校验账号状态、角色和令牌版本。
- 修改密码、重置密码或调用 `POST /api/v1/auth/logout-all` 会使该账号之前签发的所有 JWT 立即失效。
- 管理员修改角色或封禁用户后，对方下一次请求立即按新角色/状态处理；封禁后已有 token 也会被拒绝。
- 公开接口携带无效 token 时按未登录处理，不会返回 `401`；需要登录的接口返回 `401` + `1002`。

### 2.2 判题 Agent

内部判题接口使用管理员创建的 API key，不使用用户 JWT：

```http
Authorization: Bearer <judge-key>
```

- key 的明文只在创建响应中出现一次；服务端只保存 SHA-256 哈希和前 12 位前缀。
- key 可以设置过期时间，也可以被禁用或删除；失效后 HTTP 内部接口返回 `401`，已建立的 WS 连接会被服务端关闭并重排任务。禁用/删除立即触发关闭；过期由连接层 WS 心跳（`ping`/`pong`）检查周期关闭。
- 用户 JWT 不得访问 `/internal/judge/**`，判题 key 也不得访问 `/api/v1/**`；两类凭据不得混用。
- 一个 key 只对应一个判题节点。

> **内部接口**：`/internal/judge/**` 仅供判题 Agent 使用，不得暴露到公网或写进公开调用示例。部署时用内网地址或限制来源 IP。

## 3. 统一响应

所有 JSON **HTTP** 接口返回同一个信封（内部 testcase 下载成功时直接返回 `application/zip` 二进制流，失败时才返回统一错误信封）：

```json
{
  "code": 0,
  "message": "ok",
  "data": {}
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `code` | integer | `0` 成功；非 `0` 为业务错误码 |
| `message` | string | 成功固定 `ok`；失败为可直接展示给用户的提示 |
| `data` | object / array / null | 业务数据；无返回值的接口为 `null` |

> 内部判题 WebSocket 不使用该信封，而是 `{ "type": "...", "payload": {...} }`；详见 [内部判题 API](judge/01-internal-api.md)。

判断成功与否只看 `code == 0`，不得只看 HTTP 状态码。错误示例：

```json
{
  "code": 1001,
  "message": "password: 密码长度需为 8-64 位; email: 邮箱格式不正确",
  "data": null
}
```

约定：

- 值为 `null` 的字段仍会出现在 JSON 中；判断“有没有值”请用 `!= null`。
- 空列表返回 `[]`，空对象返回 `{}`，不会用 `null` 代替空集合。
- 参数校验失败时 `message` 会拼接多个字段原因，格式为 `字段: 原因; 字段: 原因`。
- 服务端不会返回堆栈、SQL 或内部类名。

## 4. 分页

使用分页的列表接口统一使用 `page` + `size`；返回裸数组的列表接口不使用分页，排序规则见各接口文档：

| 参数 | 默认 | 说明 |
| --- | --- | --- |
| `page` | 1 | 页码，从 1 开始；小于 1 会被纠正为 1 |
| `size` | 20 | 每页条数；小于 1 会被纠正为 1，大于 100 会被纠正为 100 |

```json
{
  "items": [],
  "total": 0,
  "page": 1,
  "size": 20
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `items` | array | 当前页数据；没有数据或页码超出范围时为 `[]` |
| `total` | integer | 满足筛选条件的总条数，不是总页数 |
| `page` / `size` | integer | 实际生效的页码和条数 |

列表接口的排序字段和方向在各接口文档中说明；分页列表未特别说明时按 id 倒序（最新的在前），非分页参考数据列表按各接口文档的排序规则。

## 5. 错误码

### 5.1 通用与安全

| code | HTTP | 含义 | 调用方处理建议 |
| --- | --- | --- | --- |
| `0` | 200 | 成功 | — |
| `1000` | 400 / 405 / 415 | 请求参数或上传内容格式/大小错误 | 检查参数名、类型、枚举值和请求格式；`405` 是方法不支持，`415` 是 `Content-Type` 与接口不匹配；ZIP 上传的格式/大小/缺文件错误也使用 `1000`，详见 §5.3 说明 |
| `1001` | 400 | 参数校验失败 | 按 `message` 提示用户 |
| `1002` | 401 | 未登录或登录已失效 | 清除本地 token，跳转登录 |
| `1003` | 403 | 没有权限 | 提示无权限；后台页面需校验角色 |
| `1004` | 404 | 资源不存在 | 跳 404 页或刷新列表 |
| `1005` | 409 | 资源已存在或状态冲突 | 提示更换信息或稍后重试 |
| `1006` | 429 | 请求过于频繁 | 稍后重试；图形验证码签发接口和提交接口（按 `message` 中等待秒数提示）会使用 |
| `1500` | 500 | 服务器内部错误 | 提示稍后重试，并记录请求 id/时间便于排查 |

### 5.2 账号

| code | HTTP | 含义 |
| --- | --- | --- |
| `2001` | 404 | 用户不存在 |
| `2002` | 409 | 用户名已被占用 |
| `2003` | 409 | 邮箱已被注册 |
| `2004` | 403 | 账号已被禁用 |
| `2005` | 401 | 用户名或密码错误 |
| `2006` | 400 | 原密码不正确 |
| `2007` | 400 | 邮箱验证码缺失、为空、错误、已过期、已使用或尝试次数超限 |
| `2008` | 429 | 验证码发送过于频繁 |
| `2009` | 503 | 邮件发送失败 |
| `2010` | 400 | 图形验证码缺失、为空、错误、已过期、已使用、次数超限或用途不匹配 |

### 5.3 题目与提交

| code | HTTP | 含义 |
| --- | --- | --- |
| `3001` | 404 | 题目不存在 |
| `3002` | 403 | 题目尚未发布（仅作者和管理员可访问/提交） |
| `3003` | 400 | 题目至少需要一个测试点 |
| `3004` | 404 | 测试点不存在或不属于该题 |
| `3005` | 400 | 测试点数量超出上限 |
| `3006` | 409 | 题目不是草稿状态，无法执行该操作（`PROBLEM_NOT_DRAFT`）；仅 `DRAFT` 可修改/删除题目、写测试点、写判题器和写交互器，非草稿提交审核也返回该错误码 |
| `3007` | 400 | 交互题必须配置交互器（`PROBLEM_INTERACTOR_REQUIRED`）；交互题提交审核或管理员发布时校验 |
| `4001` | 404 | 提交记录不存在 |
| `4002` | 400 | 语言不受支持 |
| `4003` | 400 | 代码长度超出限制 |

题目类型与源码互斥约定：`problemType=STANDARD` 只能配置非空判题器（checker），`problemType=INTERACTIVE` 只能配置非空交互器（interactor）；错误类型下上传非空另一类源码返回 `409 + 1005`；切换 `problemType` 时若被切走类型对应的源码非空也返回 `409 + 1005`（需先清空，服务端不会自动删除）；清空源码不受类型限制。

> 同一个业务错误可能由不同 HTTP 状态承载，例如 `1000` 可能配 `400`、`405` 或 `415`。前端必须以 `code` 为准，HTTP 状态只用于网络层判断。

测试数据 ZIP 导入接口（`POST` / `PUT /api/v1/problems/{problemId}/testcases/archive`）沿用上述错误码：

- `400` + `1000`：缺少或空的 `file` 部分、ZIP 为空/损坏/加密/截断/CRC 错误/包含多余条目或目录、ZIP 包或 `testcases.json` 解压后超过大小上限、`testcases.json` 非合法 UTF-8、JSON 语法/类型错误、数组后有多余内容、单条 `input`/`output` 超过大小上限，以及 multipart 解析失败或上传触发 Spring multipart 限制。
- `400` + `1001`：元素缺少 `input`/`output`、值为 `null`，或 `input`/`output` 字段重复。
- `400` + `3005`：替换或追加后的测试点总数超过 `ioj.problem.max-testcases`。
- `415` + `1000`：`Content-Type` 不是 `multipart/form-data`；`405` + `1000`：请求方法不支持。

默认大小和并发限制见 [部署与运维 §3.1](../server/04-deployment.md#31-主服务器环境变量)，完整请求、响应与失败表见 [题目与测试数据 §8](frontend/03-problems.md#8-测试数据)。若部署在 Nginx 后面且代理请求体上限不足，Nginx 可能先返回没有统一信封的 `413`。

## 6. 枚举速查

| 枚举 | 取值 | 使用位置 |
| --- | --- | --- |
| 用户角色 | `USER` / `ADMIN` | 用户资料、管理后台、权限判断 |
| 用户状态 | `ACTIVE` / `BANNED` | 管理后台封禁/解封 |
| 难度 | `EASY` / `MEDIUM` / `HARD` / `UNKNOWN` | 题目、统一题库；本地题不得创建 `UNKNOWN` |
| 题目类型 | `STANDARD` / `INTERACTIVE` | `POST/PUT /problems` 请求、题目详情；标准题只能配 checker，交互题只能配 interactor |
| 题目状态 | `DRAFT` / `PENDING_REVIEW` / `PUBLISHED` | 我的题目、审核列表、题目详情、状态接口 |
| 语言 | `JAVA` / `CPP` / `C` / `PYTHON3` | 提交、语言列表 |
| 图形验证码用途 | `LOGIN` / `EMAIL_SENDING` | `POST /api/v1/captcha` 的 `purpose` |
| 邮箱验证码用途 | `REGISTER` / `RESET_PASSWORD` | 服务端内部；注册码与重置码不得混用 |
| 标签匹配模式 | `ANY` / `ALL` | 统一题库的 `tagMatch` |
| 排序方向 | `ASC` / `DESC` | 统一题库的 `order` |
| 统一题库排序 | `DEFAULT` / `RATING` / `ACCEPTED` / `SUBMISSIONS` / `ACCEPTANCE_RATE` | 统一题库的 `sort` |
| 判题状态 | `PENDING` / `JUDGING` / `ACCEPTED` / `WRONG_ANSWER` / `TIME_LIMIT_EXCEEDED` / `MEMORY_LIMIT_EXCEEDED` / `OUTPUT_LIMIT_EXCEEDED` / `RUNTIME_ERROR` / `COMPILATION_ERROR` / `CHECKER_ERROR` / `SYSTEM_ERROR` | 提交列表/详情、逐测试点结果 |

题目状态含义：

| 状态 | 含义 | 公开可见 | 说明 |
| --- | --- | --- | --- |
| `DRAFT` | 草稿 | 否 | 新题初始状态（所有用户包括管理员）；仅作者和管理员可见；唯一可修改/删除题目、写测试点和判题器/交互器的状态；作者/管理员可提交测试 |
| `PENDING_REVIEW` | 待审核 | 否 | 作者提交审核且 `ioj.problem.auto-publish=false` 时进入；仅作者和管理员可见；禁止修改（需先转回 `DRAFT`，否则 `409 + 3006`）；作者/管理员可提交测试 |
| `PUBLISHED` | 已发布 | 是 | 可公开浏览与题库检索；所有登录用户可提交；交互题发布时必须已配置非空交互器（`400 + 3007`）；禁止修改（需先转回 `DRAFT`，否则 `409 + 3006`） |

状态迁移入口：

- 作者使用 `PATCH /api/v1/problems/{id}/status`：目标 `DRAFT` 可从任意状态转回（幂等）；目标 `PENDING_REVIEW` 仅从 `DRAFT` 提交，先要求至少 1 条测试点（`400 + 3003`），再要求 `INTERACTIVE` 题交互器源码非空白（`400 + 3007`）；通过后 `ioj.problem.auto-publish=true` 时实际直接变为 `PUBLISHED`，否则为 `PENDING_REVIEW`；该规则对所有作者（含管理员）统一生效。
- 管理员使用 `PATCH /api/v1/admin/problems/{id}/status`：可从任意状态切换为任意保留状态；设为 `PUBLISHED` 要求至少 1 条测试点（`400 + 3003`），且 `INTERACTIVE` 题要求交互器源码非空白（`400 + 3007`，校验顺序为测试点优先）。
- 非 `DRAFT` 状态的题目修改/删除、测试点写接口、判题器写接口、交互器写接口均返回 `409 + 3006`；作者或管理员需先转回 `DRAFT`。
- 题目创建与全量更新必须显式传 `problemType`（`STANDARD` / `INTERACTIVE`）；详情同时返回 `hasChecker`、`hasInteractor` 布尔值，不返回两类源码。

## 7. 可见性与权限

角色只有 `USER` 和 `ADMIN`；题目管理、测试数据等资源在服务端按“作者 / 管理员 / 本人”判断。提交列表和提交详情是公开接口，不做资源级权限判断。

| 操作 | 匿名 | 登录用户 | 题目作者 | 管理员 |
| --- | --- | --- | --- | --- |
| 注册、登录、找回密码、获取图形验证码 | 可以 | 可以 | 可以 | 可以 |
| 浏览已发布题目、统一题库、参考数据 | 可以 | 可以 | 可以 | 可以 |
| 上传题目 | 不可以 | 可以 | 可以 | 可以 |
| 作者提交审核 / 转回草稿（`PATCH /problems/{id}/status`） | 不可以 | 不可以 | 仅本人题目 | 仅本人题目（管理员非作者不可，`403 + 1003`） |
| 编辑 / 删除题目（仅 `DRAFT`） | 不可以 | 不可以 | 可以（仅 `DRAFT`） | 可以（仅 `DRAFT`） |
| 提交代码（`PUBLISHED`） | 不可以 | 可以 | 可以 | 可以 |
| 提交代码（`DRAFT` / `PENDING_REVIEW`） | 不可以 | 不可以 | 可以 | 可以 |
| 查看提交列表（不含代码和判题信息） | 可以 | 可以 | 可以 | 可以 |
| 查看提交详情（代码、编译信息、判题信息、逐点结果） | 可以 | 可以 | 可以 | 可以 |
| 查看隐藏测试点 / 判题器源码 / 交互器源码 | 不可以 | 不可以 | 可以（任意状态只读） | 可以（任意状态只读） |
| 写测试点 / 写判题器 / 写交互器（仅 `DRAFT`） | 不可以 | 不可以 | 可以（仅 `DRAFT`） | 可以（仅 `DRAFT`） |
| 查看未发布题目详情（`DRAFT` / `PENDING_REVIEW`） | 不可以 | 不可以 | 可以 | 可以 |
| 管理员设置题目状态、用户管理 | 不可以 | 不可以 | 不可以 | 可以 |
| 维护标签/Scope 字典、管理判题 key、查看判题节点 | 不可以 | 不可以 | 不可以 | 可以 |

权限判定：`/api/v1/admin/**` 需要 `ADMIN` 角色；题目、测试点、判题器、交互器等资源按作者与管理员判断；题目、测试点、判题器、交互器的写接口还要求题目处于 `DRAFT`（非草稿 `409 + 3006`）；错误类型下上传非空另一类源码或切换 `problemType` 时另一类源码非空返回 `409 + 1005`；作者状态接口 `PATCH /api/v1/problems/{id}/status` 只允许题目作者本人（管理员非作者 `403 + 1003`）；提交列表和提交详情是公开接口，不做资源级权限判断。实现架构见 [架构设计](../server/01-architecture.md#6-权限模型)。

> `GET /api/v1/submissions` 不按题目可见性过滤：`DRAFT` / `PENDING_REVIEW` 题目的提交摘要也可能被公开列出。`GET /api/v1/submissions/{id}` 同样不按题目可见性过滤：未发布题目的提交代码、编译信息和判题信息也对匿名用户公开。未发布题目的“不可见”只约束题面详情；如果业务要求更严格的隔离，需要在服务端补过滤，前端不得依赖列表为空来判断题目未发布。

> `GET /api/v1/submissions/progress` 和 `GET /api/v1/submissions/{id}` 都公开逐点结果和 `cases[].message`。提交详情还返回代码、`compileMessage` 和顶层 `judgeMessage`；progress 只读内存，不返回这些字段，completed 条目默认保留 60 秒（周期清理最长约 70 秒）。

## 8. 跨域、限流与幂等

### 8.1 CORS

- 默认只允许 `http://localhost:5173`；通过 `IOJ_CORS_ORIGINS` 配置，多个来源用逗号分隔。
- 允许方法：`GET` / `POST` / `PUT` / `PATCH` / `DELETE` / `OPTIONS`；请求头不限；允许携带凭据（`allowCredentials=true`），暴露响应头 `Authorization`，预检缓存 `maxAge=3600` 秒。
- 带 `Authorization` 的跨域请求会先发 `OPTIONS` 预检，预检不会返回 `1002`。
- 前后端同域部署时通常不会触发 CORS；分域部署必须把前端来源加入配置。
- 内部判题 WS 不受上述浏览器 CORS 白名单约束（服务端允许任意 Origin）；安全边界是 judge key 与内网限制。公网 Nginx 不得暴露 `/internal/judge/ws`。

### 8.2 限流

公开 API 没有全局限流；以下接口有专门的频率限制：

| 接口 | 限制 | 错误 |
| --- | --- | --- |
| `POST /api/v1/captcha` | 单 IP 最小申请间隔（`LOGIN` / `EMAIL_SENDING` 共用；默认值见部署文档 §3.1） | `429` + `1006` |
| `POST /api/v1/submissions` | 同一登录用户最小提交间隔（管理员豁免；默认值见部署文档 §3.1） | `429` + `1006` |
| `POST /api/v1/auth/email-codes` | 同邮箱重发冷却、每小时上限 | `429` + `2008` |
| `POST /api/v1/auth/password-reset-codes` | 同上，与注册验证码共用配额 | `429` + `2008` |

图形验证码签发接口对同一 IP 实施最小申请间隔，超限返回 `429` + `1006`，`message` 形如「图形验证码获取过于频繁，请 X 秒后再试」（等待秒数向上取整且至少 1 秒，当前不返回 `Retry-After`）；被拒绝请求不创建验证码、不延长冷却，前端应按 `message` 中的等待秒数提示，不要自动重试。开关与默认值见 [部署与运维 §3](../server/04-deployment.md#3-配置项)，主服务器运行约束见 [架构设计 §5](../server/01-architecture.md#5-判题流程分布式异步)，行为细节见 [账号与用户](frontend/01-auth.md#11-创建图形验证码)。

提交接口对普通登录用户实施最小提交间隔（管理员豁免），前端仍必须做防重复点击，并对 `429` + `1006` 按 `message` 中的等待秒数提示；开关与默认值见 [部署与运维 §3](../server/04-deployment.md#3-配置项)，主服务器运行约束见 [架构设计 §5](../server/01-architecture.md#5-判题流程分布式异步)，行为细节见 [提交与评测](frontend/04-submissions.md#1-提交代码)。

### 8.3 幂等

- 普通创建接口不幂等：成功放行的重复提交会创建多条记录（例如间隔结束后的重复提交代码）；普通用户在最小提交间隔内的重复请求返回 `429` + `1006`。图形验证码在最小间隔内的重复申请同样返回 `429` + `1006`，不会创建新记录；间隔结束后再次成功申请仍会创建新验证码记录。
- 判题结果通过 WS `task_result` 回报，按 `claimToken` 幂等：同一 token 重复回报在 `task_result_ack` 中返回成功但不重复写；旧 token 返回 `success=false` + `code=1005`。在判题结果回报场景中，HTTP `409` 只用于仍走 HTTP 的 testcase 下载等接口；公开 API 的资源冲突仍按错误码表返回 `409` + 对应错误码。
- 删除接口重复调用可能返回 `404`，调用方必须把“已不存在”视为目标状态。
- 测试数据 ZIP 导入接口同样不幂等：`POST /archive` 重复提交会重复追加测试点；`PUT /archive` 每次都会替换全部测试点并重新生成 `id`、bundle 和 `createdAt`（内容以最后一次请求为准），网络超时后重试前应先通过 `GET /testcases` 确认。详见 [题目与测试数据](frontend/03-problems.md#8-测试数据)。

## 9. 版本策略

- 前端接口使用 `/api/v1` 前缀；新增可选字段视为兼容变更，删除字段、改变字段含义或枚举取值视为不兼容变更。
- 不兼容变更必须新增版本前缀或提供迁移期。
- 已废弃：`GET /api/v1/problems`（题目列表）。登录状态下返回 `405` + `1000`，未登录时可能先返回 `401`；替代接口为 `GET /api/v1/catalog`。
- 不兼容变更（按已确认方案直接修改现有 v1，不新增版本前缀，无新旧类型并存期）：测试点接口响应中的 `id` 由 JSON 数字改为十进制字符串，`GET/DELETE /api/v1/problems/{problemId}/testcases/{testcaseId}` 的 `testcaseId` 路径参数在 OpenAPI 中由 `integer/int64` 改为 `string`（服务端仍解析为 `long`）；内部判题 API 不受影响。前端需重新生成 OpenAPI 类型，并在保存、比较和拼接 URL 时把测试点 id 作为字符串处理，不要使用 `Number(...)`、`parseInt` 或 `parseFloat`；详见 [题目与测试数据](frontend/03-problems.md#8-测试数据)。
- 不兼容变更（按已确认方案直接修改现有 v1，不新增版本前缀，无新旧类型并存期）：题目状态枚举移除 `HIDDEN`（仅保留 `DRAFT` / `PENDING_REVIEW` / `PUBLISHED`）；`POST /api/v1/problems` 对所有用户一律创建为 `DRAFT`；仅 `DRAFT` 可修改/删除题目、写测试点与判题器，非草稿返回 `409 + 3006`；新增作者状态接口 `PATCH /api/v1/problems/{id}/status` 与 `GET /api/v1/problems/mine` 的 `status` 筛选，`GET /api/v1/admin/problems` 的状态枚举同步移除 `HIDDEN`。前端需重新生成 OpenAPI 类型并按新流程适配，详见 [题目与测试数据](frontend/03-problems.md) 与 [管理后台](frontend/05-admin.md)。
- 不兼容变更（按已确认方案直接修改现有 v1，不新增版本前缀，无新旧类型并存期）：`POST /api/v1/problems` 与 `PUT /api/v1/problems/{id}` 新增必填字段 `problemType`（`STANDARD` / `INTERACTIVE`，缺失或 `null` 返回 `400 + 1001`，非法枚举返回 `400 + 1000`）；题目详情新增 `problemType`、`hasInteractor`；新增 `GET/PUT /api/v1/problems/{id}/interactor` 与错误码 `3007`；checker/interactor 严格互斥，错误类型上传非空源码或切换类型时另一类源码非空返回 `409 + 1005`。前端需重新生成 OpenAPI 类型并按新流程适配，详见 [题目与测试数据](frontend/03-problems.md) 与 [管理后台](frontend/05-admin.md)。
- 内部判题协议使用独立版本号（当前 `8`），详见 [内部判题 API](judge/README.md)。v6 使用 `/internal/judge/ws` 作为控制面；v7 增加 setup 阶段的 `task_heartbeat` 和 `hello_ack.taskHeartbeatIntervalMs`；v8 增加 `JudgeTask.problemType`、`JudgeTask.interactorCode`，bootstrap 移除 `checkerEnabled` 并新增 `interactorProbeCommands`；server 与所有 Agent 必须同时升级，不支持 v7/v6 Agent 混跑。
- 协议版本不兼容时，Agent 启动拉取 `/config` 会以退出码 `78` 拒绝启动；已运行的旧 Agent 在 WS `hello` 阶段会被 `1008` 关闭并按退避重连，不能领取任务。交互题要求 Agent 启动前 `ioj.judge.isolate.box-id-count >= 2`，不足时 Agent 退出 `78` 且不请求 `/config`、不建立 WS（详见 [判题 Agent 部署与运维](../server/07-judge-agent.md)）。

## 10. 相关文档

- [前端 API 索引](frontend/README.md)
- [内部判题 API](judge/README.md)
- [后端总览](../server/README.md)
- [架构设计](../server/01-architecture.md)
