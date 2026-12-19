# 前端 API 索引

本文面向前端与外部调用方，按业务领域列出 iOJ 的 HTTP API 契约：参数、权限、响应字段、错误码和副作用。通用约定（认证、统一响应、分页、错误码总表）见 [API 通用约定](../README.md)。

> 返回目录：[API 通用约定](../README.md) ｜ [文档总索引](../../README.md)

## 1. 阅读顺序

| 顺序 | 文档 | 覆盖资源 |
| --- | --- | --- |
| 1 | [账号与用户](01-auth.md) | 图形验证码、邮箱验证码、注册、登录、找回密码、个人资料 |
| 2 | [统一题库与参考数据](02-catalog.md) | 本地题 + 外部 OJ 的统一搜索、语言、标签、scope |
| 3 | [题目与测试数据](03-problems.md) | 题目详情/CRUD、判题器、交互器、隐藏测试点（含 ZIP 批量导入）、我的题目 |
| 4 | [提交与评测](04-submissions.md) | 提交代码、提交列表/详情、实时逐点进度、评测状态、交互题消息规则 |
| 5 | [管理后台](05-admin.md) | 题目审核、用户角色/封禁、标签、scope、判题 key、判题节点 |
| 6 | [参考与排障](06-reference.md) | 可能为 `null` 的字段、状态补充、常见现象与处理、枚举补充 |

## 2. 调用方与认证

| 调用方 | 凭据 | 使用范围 |
| --- | --- | --- |
| 匿名访客 | 无 | 公开题库、已发布题目详情、公开提交列表/详情（详情包含代码与判题信息） |
| 登录用户 | `Authorization: Bearer <jwt>` | 提交、上传题目、维护自己的资料 |
| 管理员 | 同上，且 `role=ADMIN` | `/api/v1/admin/**` |
| 判题 Agent | `Authorization: Bearer <judge-key>` | `/internal/judge/**`，见 [内部判题 API](../judge/README.md) |

令牌缺失或过期时，公开接口按未登录处理；需要登录的接口返回 `401` + `1002`。修改密码、重置密码、`logout-all` 会让旧 token 立即失效。

## 3. 页面与接口对照

| 页面 | 需要的接口 |
| --- | --- |
| 登录 / 注册 | `POST /captcha`、`POST /auth/email-codes`、`POST /auth/register`、`POST /auth/login`、`GET /auth/me` |
| 找回密码 | `POST /captcha`、`POST /auth/password-reset-codes`、`POST /auth/password-resets` |
| 题库首页 | `GET /catalog?scopeId={LOCAL id}`、`GET /meta/tags`、`GET /meta/scopes` |
| 统一搜索（本地 + 外部） | `GET /catalog`、`GET /meta/tags`、`GET /meta/scopes` |
| 题目详情 | `GET /problems/{id}`（含 `problemType`、`hasChecker`、`hasInteractor`）、`GET /submissions?problemId={id}`、`POST /submissions` |
| 提交结果 | `GET /submissions/progress?ids=...`（轮询）、终态后 `GET /submissions/{id}`、`GET /submissions?userId={id}` |
| 我的题目 | `GET /problems/mine`（支持 `status` 筛选）、`PUT /problems/{id}`、`DELETE /problems/{id}`、`PATCH /problems/{id}/status`（作者提交审核 / 转回草稿） |
| 上传 / 编辑题目 | `GET /meta/tags`、`GET /meta/languages`、`POST /problems`（创建为 `DRAFT`，必须传 `problemType`）、`PUT /problems/{id}`（仅 `DRAFT`，必须显式传 `problemType`） |
| 测试数据管理 | `GET/POST/PUT /problems/{problemId}/testcases`、`POST/PUT /problems/{problemId}/testcases/archive`（ZIP 追加/替换）、`GET/DELETE /problems/{problemId}/testcases/{testcaseId}`；读接口任意状态可用，写接口仅 `DRAFT`（否则 `409 + 3006`） |
| 判题器与交互器管理 | `GET/PUT /problems/{id}/checker`、`GET/PUT /problems/{id}/interactor`：读接口任意状态可读，写接口仅 `DRAFT`（否则 `409 + 3006`）；`STANDARD` 只能配 checker、`INTERACTIVE` 只能配 interactor，错误类型上传非空源码或切换类型时另一类源码非空返回 `409 + 1005` |
| 个人主页 | `GET /users/by-id/{id}`、`GET /users/by-username/{username}`、`GET /submissions?userId={id}` |
| 账号设置 | `PATCH /users/me`、`PUT /users/me/password`、`POST /auth/logout-all` |
| 后台 · 审核 | `GET /admin/problems?status=PENDING_REVIEW`（状态仅 `DRAFT` / `PENDING_REVIEW` / `PUBLISHED`）、`GET /problems/{id}`、`PATCH /admin/problems/{id}/status`（可设置任意保留状态） |
| 后台 · 用户 | `GET /admin/users`、`PATCH /admin/users/{id}/role`、`PATCH /admin/users/{id}/status` |
| 后台 · 标签 | 列表 `GET /meta/tags`；写操作 `POST /admin/tags`、`PUT /admin/tags/{id}`、`DELETE /admin/tags/{id}` |
| 后台 · Scope | 列表 `GET /meta/scopes`；写操作 `POST /admin/scopes`、`PUT /admin/scopes/{id}`、`DELETE /admin/scopes/{id}` |
| 后台 · 判题机 | `GET/POST /admin/judge-keys`、`PATCH/DELETE /admin/judge-keys/{id}`、`GET /admin/judge-nodes` |

## 4. 关键流程

### 4.1 注册与登录

1. 需要验证码的页面先获取图形验证码（发邮箱码用 `purpose=EMAIL_SENDING`，登录用 `purpose=LOGIN`），再按需请求邮箱验证码或直接登录。
2. 注册或登录成功后保存响应中的 `token`，后续请求带 `Authorization: Bearer <token>`。
3. 接口字段、验证码有效期/限流与完整失败情况见 [账号与用户](01-auth.md)。

### 4.2 出题与测试数据

1. 从 `GET /meta/tags` 取已有标签 id，调用 `POST /problems` 创建题目；请求体必须提交 `problemType`（`STANDARD` / `INTERACTIVE`）。无论身份和 `ioj.problem.auto-publish` 配置如何，新题一律创建为 `DRAFT`（仅作者和管理员可见，不进入统一题库）。
2. 草稿状态下配置内容、测试数据和判题器/交互器（只有 `DRAFT` 可写；非草稿写接口返回 `409 + 3006`）：
   - 小数据可用 JSON 的 `PUT /problems/{problemId}/testcases` 一次性上传或替换隐藏测试点（空数组会清空）；批量大测试数据用 `PUT`（替换）或 `POST`（追加）`/problems/{problemId}/testcases/archive` 上传只含根目录 `testcases.json` 的 ZIP 包（`multipart/form-data` 的 `file` 部分；`POST` 空数组是无操作）。
   - 自定义判题器使用独立接口 `PUT /problems/{id}/checker` 维护，交互器使用 `PUT /problems/{id}/interactor` 维护，不要塞进题目整体更新；`GET /problems/{id}/checker` 和 `GET /problems/{id}/interactor` 任意状态可读（仅作者/管理员）。`STANDARD` 题只能配置非空 checker，`INTERACTIVE` 题只能配置非空 interactor；错误类型上传返回 `409 + 1005`，清空不受限；通过 `PUT /problems/{id}` 切换类型时若另一类源码非空也会返回 `409 + 1005`，需先清空源码。
   - 提交代码或提交审核前题目至少需要一个测试点，否则 `400 + 3003`；提交审核/管理员发布交互题还要求交互器源码非空白，否则 `400 + 3007`（测试点校验优先）。
3. 配置完测试点后，作者调用 `PATCH /problems/{id}/status`（`{"status":"PENDING_REVIEW"}`）提交审核：`ioj.problem.auto-publish=true` 时实际直接变为 `PUBLISHED`，否则进入 `PENDING_REVIEW` 等待管理员审核；提交成功与否以响应中的 `status` 为准。管理员通过 `PATCH /admin/problems/{id}/status` 在 `DRAFT` / `PENDING_REVIEW` / `PUBLISHED` 间设置任意保留状态（设为 `PUBLISHED` 同样要求至少 1 条测试点和交互题非空交互器）。
4. 非 `DRAFT` 状态禁止修改题目、删除题目、写测试点、写判题器和写交互器（返回 `409 + 3006`）；作者可随时调用 `PATCH /problems/{id}/status` 将自己的题目转回 `DRAFT` 后再修改，管理员也可通过管理端点转回 `DRAFT`。完整字段与失败情况见 [题目与测试数据](03-problems.md) 与 [管理后台](05-admin.md)。

### 4.3 提交与轮询

1. `POST /submissions` 创建提交，响应状态为 `PENDING`。
2. 在提交未完成时轮询 `GET /submissions/progress?ids=...`（可批量传多个 id，最多 100 个）；终态后调用 `GET /submissions/{id}` 获取代码、编译信息和完整逐点结果。
3. progress 只读内存，completed 条目有保留期限；字段可见性、状态含义、轮询示例和保留期说明见 [提交与评测](04-submissions.md) 与 [参考与排障](06-reference.md)。

## 5. 容易踩的契约点

易错点的权威说明统一维护在对应领域文档中，本文不重复复制：

- 旧接口废弃/删除及替代路径、整体响应/认证/限流约定见 [API 通用约定](../README.md) 与 [本文 §3 页面与接口对照](#3-页面与接口对照)。
- 新题恒为草稿、仅 `DRAFT` 可编辑/删除/写测试点/改判题器/改交互器（非草稿 `409 + 3006`）、提交审核是否直接发布取决于 `ioj.problem.auto-publish` 等见 [题目与测试数据](03-problems.md) 与 [管理后台](05-admin.md)。
- `POST/PUT /problems` 必填 `problemType`（`STANDARD` / `INTERACTIVE`）；checker 与 interactor 严格互斥，错误类型上传或切换类型时另一类源码非空返回 `409 + 1005`；交互题提交审核/发布缺交互器返回 `400 + 3007`，详见 [题目与测试数据](03-problems.md)。
- `PUT /problems/{id}` 整体替换、`rating=-1`、统一题库不返回 `kind` 等见 [题目与测试数据](03-problems.md)、[统一题库与参考数据](02-catalog.md)。
- 提交详情/progress 的公开字段、交互题结果消息与 stderr 隔离规则、轮询保留时间、管理员用户列表字段限制等见 [提交与评测](04-submissions.md)、[管理后台](05-admin.md) 与 [参考与排障](06-reference.md)。

## 6. 相关文档

- [API 通用约定](../README.md)
- [内部判题 API](../judge/README.md)
- [后端总览](../../server/README.md)
- [自定义判题器](../../server/08-special-judge.md)
