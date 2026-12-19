# 管理后台

本文说明题目审核、用户管理、标签/scope 字典和判题机管理的 HTTP 接口，读者为管理员与前端开发人员。所有 `/api/v1/admin/**` 接口都要求 `role=ADMIN`：未登录返回 `401` + `1002`，普通用户返回 `403` + `1003`；请求体非法 JSON、路径/查询参数类型错误返回 `400` + `1000`。各接口失败表只列特有错误。

> 返回目录：[前端 API 索引](README.md)

> 管理员不得修改自己的角色，也不得修改自己的状态（含封禁/解封）；这两条限制用于避免误锁最后一个管理员。管理员可以查看 `DRAFT` / `PENDING_REVIEW` 等未发布题目和隐藏测试数据；题目作者可查看自己的未发布题目、隐藏测试数据、判题器源码和交互器源码，其他普通用户不得查看。

## 1. 题目审核

### 1.1 审核列表

`GET /api/v1/admin/problems` ｜ 管理员

**查询参数**

| 参数 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `keyword` | string | 否 | — | 标题模糊搜索 |
| `status` | string | 否 | — | 只接受 `DRAFT` / `PENDING_REVIEW` / `PUBLISHED`；不传表示全部；`HIDDEN` 或其他非法值返回 `400 + 1000` |
| `page` / `size` | integer | 否 | `1` / `20` | 分页；`size` 最大 100，越界会被纠正 |

列表按 `id` 倒序；`keyword` 与 `status` 同时传入时取交集（AND）。无数据时 `data.items` 为 `[]`、`total` 为 `0`。

**成功响应**

```json
{
  "code": 0,
  "message": "ok",
  "data": {
    "items": [
      {
        "id": 13,
        "title": "待审核的题",
        "difficulty": "EASY",
        "rating": 800,
        "status": "PENDING_REVIEW",
        "submitCount": 0,
        "acceptedCount": 0,
        "authorId": 12,
        "authorNickname": "Alice",
        "tags": [{ "id": 1, "name": "入门" }],
        "createdAt": "2026-10-30T11:21:21"
      }
    ],
    "total": 1,
    "page": 1,
    "size": 20
  }
}
```

字段与 [我的题目](03-problems.md#1-我的题目) 的摘要相同：`status` 是审核页面的核心字段。审核时用 `GET /problems/{id}` 查看题面，管理员可以读取未发布题目。

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 400 | `1000` | `status` 不是合法枚举（含已删除的 `HIDDEN`） |
| 401 / 403 | `1002` / `1003` | 未登录 / 非管理员 |

### 1.2 设置题目状态（审核 / 上下架）

`PATCH /api/v1/admin/problems/{id}/status` ｜ 管理员

可从任意当前状态切换为任意保留状态（`DRAFT` / `PENDING_REVIEW` / `PUBLISHED`）；设为 `PUBLISHED` 时要求题目至少已有 1 条测试点，若题目为 `INTERACTIVE` 还要求已配置非空交互器（校验先检查测试点 `3003`，再检查交互器 `3007`）。设为 `DRAFT` 可用于下架/驳回并使题目重新可编辑，设为 `PENDING_REVIEW` 可把题目放回待审核队列。

**请求体**

| 字段 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `status` | string | 是 | — | 目标状态：`DRAFT` / `PENDING_REVIEW` / `PUBLISHED` |

```json
{
  "status": "PUBLISHED"
}
```

**成功响应**

```json
{
  "code": 0,
  "message": "ok",
  "data": null
}
```

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 400 | `1000` | 传了 `HIDDEN` 或其他非法状态值；非法 JSON 或参数类型错误；路径参数 `id` 不是整数 |
| 400 | `1001` | `status` 缺失或为 `null` |
| 404 | `3001` | 题目不存在 |
| 400 | `3003` | 将题目设为 `PUBLISHED` 时题目还没有测试数据 |
| 400 | `3007` | 将 `INTERACTIVE` 题目设为 `PUBLISHED` 时未配置非空交互器（测试点为 0 时优先返回 `3003`） |
| 401 / 403 | `1002` / `1003` | 未登录 / 非管理员 |

**行为说明**

- 允许从任意当前状态设为任意保留状态；重复设置相同状态仍返回成功（幂等）。
- 设为 `PUBLISHED`：题目出现在公开题库，所有人可见、所有登录用户可提交；要求至少 1 条测试点；`INTERACTIVE` 题还要求已配置非空交互器（先校验测试点 `3003`，再校验交互器 `3007`）。
- 设为 `DRAFT` 或 `PENDING_REVIEW`：题目从公开题库消失；未登录用户和非作者普通用户访问题目详情返回 `403 + 3002`（作者与管理员仍可查看）；已有提交记录仍可查询，且提交详情/列表/progress 继续对所有调用方公开代码、编译信息和判题信息。设置非 `PUBLISHED` 不会撤回已公开的提交内容。
- 设为 `DRAFT` 后解除写限制，作者和管理员可修改题目、删除题目、写测试点、写判题器和写交互器；题目为 `PENDING_REVIEW` 或 `PUBLISHED` 时这些写接口对作者和管理员均返回 `409 + 3006`。作者可通过 `PATCH /api/v1/problems/{id}/status` 提交自己的草稿审核或转回草稿，管理员用本接口设置任意保留状态。
- 管理员可通过设为 `DRAFT` 实现下架/驳回，之后作者可编辑并重新提交审核；管理员作为作者创建题目同样从 `DRAFT` 开始，提交审核也按 `ioj.problem.auto-publish` 处理，没有管理员直接发布豁免。
- 该接口不会修改题目内容、作者、测试数据、判题器或交互器。
- 状态更新会刷新题目的 `updatedAt`，可能影响题目详情及 `GET /catalog?sort=DEFAULT` 的排序。

## 2. 用户管理

### 2.1 用户列表

`GET /api/v1/admin/users` ｜ 管理员

**查询参数**

| 参数 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `keyword` | string | 否 | — | 用户名、昵称、邮箱任一模糊匹配；为空不筛选 |
| `page` / `size` | integer | 否 | `1` / `20` | 分页；`size` 最大 100，越界会被纠正 |

列表按 `id` 倒序；无数据时 `data.items` 为 `[]`、`total` 为 `0`。

**成功响应**

```json
{
  "code": 0,
  "message": "ok",
  "data": {
    "items": [
      {
        "id": 13,
        "username": "bob",
        "nickname": "Bob",
        "role": "USER",
        "createdAt": "2026-10-30T11:20:05"
      },
      {
        "id": 12,
        "username": "alice",
        "nickname": "Alice",
        "role": "USER",
        "createdAt": "2026-10-30T11:18:04"
      }
    ],
    "total": 2,
    "page": 1,
    "size": 20
  }
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `data.items[].id` | integer | 用户 id，用于改角色/封禁 |
| `data.items[].username` / `nickname` | string | 登录名 / 展示名 |
| `data.items[].role` | string | `USER` / `ADMIN` |
| `data.items[].createdAt` | string | 注册时间 |

> 当前列表**不返回邮箱和封禁状态**。管理页如果需要展示“谁被封禁”，先与后端约定新增字段；不得用角色或昵称推断状态。

### 2.2 修改用户角色

`PATCH /api/v1/admin/users/{id}/role` ｜ 管理员

**请求体**

| 字段 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `role` | string | 是 | — | `USER` / `ADMIN` |

```json
{
  "role": "ADMIN"
}
```

**成功响应**

```json
{
  "code": 0,
  "message": "ok",
  "data": null
}
```

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 400 | `1000` | 修改自己的角色；`role` 取值非法；非法 JSON 或参数类型错误 |
| 400 | `1001` | `role` 缺失或为 `null` |
| 404 | `2001` | 目标用户不存在 |
| 401 / 403 | `1002` / `1003` | 未登录 / 非管理员 |

**行为说明**

- 角色变更在对方下一次请求时生效，因为每次请求都从数据库重新加载角色；不会使已签发的 token 立即失效。
- 管理员不得修改自己的角色，避免误锁；重复设置相同角色仍返回成功（幂等）。

### 2.3 封禁 / 解封用户

`PATCH /api/v1/admin/users/{id}/status` ｜ 管理员

**请求体**

| 字段 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `status` | string | 是 | — | `ACTIVE`（正常）/ `BANNED`（封禁） |

```json
{
  "status": "BANNED"
}
```

**成功响应**

```json
{
  "code": 0,
  "message": "ok",
  "data": null
}
```

**封禁后的表现**

| 场景 | 结果 |
| --- | --- |
| 被封禁用户尝试登录 | `403` + `2004` |
| 被封禁用户已有 token | 下一次请求被拒绝；需要登录的接口返回 `401` / `1002` |
| 被封禁用户浏览公开页面 | 按未登录处理，公开内容仍可浏览 |
| 解封后 | 可用原密码正常登录；封禁期间被拒的旧 token 若未过期且 `token_version` 未变化，会重新通过认证（如需强制重新登录应先修改密码/重置 token 版本） |

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 400 | `1000` | 修改自己的状态（含封禁/解封）；`status` 取值非法；非法 JSON 或参数类型错误 |
| 400 | `1001` | `status` 缺失或为 `null` |
| 404 | `2001` | 目标用户不存在 |
| 401 / 403 | `1002` / `1003` | 未登录 / 非管理员 |

**行为说明**

- 重复设置相同状态仍返回成功（幂等）；封禁/解封不会递增 `token_version`。

## 3. 标签管理

标签是共享字典：本地题与外部题都用它，出题时只能选已有 id，不得通过题目接口创建。列表（含使用量）走公开的 [`GET /meta/tags`](02-catalog.md#22-标签列表)，本节只负责写操作。

### 3.1 新建标签

`POST /api/v1/admin/tags` ｜ 管理员

**请求体**

| 字段 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `name` | string | 是 | — | 1-32 位字母、数字、中文或 `_+#.-`；不允许空格（包括首尾空格） |

```json
{
  "name": "动态规划进阶"
}
```

**成功响应**

```json
{
  "code": 0,
  "message": "ok",
  "data": {
    "id": 11,
    "name": "动态规划进阶",
    "problemCount": 0
  }
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `data.id` | integer | 标签 id，出题时作为 `tagIds` 元素 |
| `data.name` | string | 标签名 |
| `data.problemCount` | integer | 使用该标签的本地题（所有状态）+ 外部题数量；新建时为 0 |

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 400 | `1001` | 名称为空、超过 32 字符或含非法字符 |
| 409 | `1005` | 标签已存在 |
| 401 / 403 | `1002` / `1003` | 未登录 / 非管理员 |

### 3.2 重命名标签

`PUT /api/v1/admin/tags/{id}` ｜ 管理员

| 路径参数 | 类型 | 说明 |
| --- | --- | --- |
| `id` | integer | 标签 id |

请求体同 3.1；成功响应也同 3.1，`problemCount` 为改名后的当前使用量（统计所有状态的本地题 + 外部题）。

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 400 | `1001` | 名称为空、超过 32 字符或含非法字符 |
| 404 | `1004` | 标签不存在 |
| 409 | `1005` | 新名称与另一个标签重名 |
| 401 / 403 | `1002` / `1003` | 未登录 / 非管理员 |

**行为说明**

- 改名后所有引用该标签的本地题和外部题，其 `tags[].name` 立即变化。
- 改名为自身当前名称不冲突，返回成功（幂等）。

### 3.3 删除标签

`DELETE /api/v1/admin/tags/{id}` ｜ 管理员

| 参数 | 位置 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- | --- |
| `id` | path | integer | 是 | — | 标签 id |
| `force` | query | boolean | 否 | `false` | 为 `true` 时先解除所有关联再删除；为 `false` 时在用标签返回冲突 |

**成功响应**

```json
{
  "code": 0,
  "message": "ok",
  "data": null
}
```

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 404 | `1004` | 标签不存在 |
| 409 | `1005` | 标签仍在使用且 `force=false` |
| 401 / 403 | `1002` / `1003` | 未登录 / 非管理员 |

**行为说明**

- `force=true` 会先解除该标签与本地题、外部题的全部关联，再删除标签。
- 公开 `GET /meta/tags` 的 `problemCount` 统计已发布本地题 + 全部外部题；管理写操作返回的 `problemCount` 统计所有状态本地题 + 全部外部题。

## 4. Scope 管理

scope 是 OJ 平台/比赛的共享字典，外部题用它分类；所有本地题固定引用系统保留 scope `LOCAL`。列表走公开的 [`GET /meta/scopes`](02-catalog.md#23-scope-列表)，本节只负责写操作。

### 4.1 新建 Scope

`POST /api/v1/admin/scopes` ｜ 管理员

**请求体**

| 字段 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `name` | string | 是 | — | 1-128 字符；首尾空格会去掉 |

```json
{
  "name": "Codeforces"
}
```

**成功响应**

```json
{
  "code": 0,
  "message": "ok",
  "data": {
    "id": 7,
    "name": "Codeforces",
    "createdAt": "2026-11-01T09:00:00",
    "problemCount": 0
  }
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `data.id` | integer | scope id |
| `data.name` | string | scope 名 |
| `data.createdAt` | string | 创建时间 |
| `data.problemCount` | integer | 引用该 scope 的本地题（所有状态）+ 外部题数量；新建时为 0 |

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 400 | `1001` | 名称为空或超过 128 字符 |
| 409 | `1005` | scope 已存在 |
| 401 / 403 | `1002` / `1003` | 未登录 / 非管理员 |

### 4.2 重命名 Scope

`PUT /api/v1/admin/scopes/{id}` ｜ 管理员

| 路径参数 | 类型 | 说明 |
| --- | --- | --- |
| `id` | integer | scope id |

请求体同 4.1；成功响应同 4.1，`problemCount` 为改名后的当前使用量（统计所有状态的本地题 + 外部题）。

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 400 | `1001` | 名称为空或超过 128 字符 |
| 404 | `1004` | scope 不存在 |
| 409 | `1005` | 新名称与另一个 scope 重名；试图改名 `LOCAL` |
| 401 / 403 | `1002` / `1003` | 未登录 / 非管理员 |

**行为说明**

- 外部题 scope 改名后，统一题库的 `scopeName` 立即变化；本地题仍显示 `LOCAL`。
- 改名为自身当前名称不冲突，返回成功（幂等）；`LOCAL` 不得改名。

### 4.3 删除 Scope

`DELETE /api/v1/admin/scopes/{id}` ｜ 管理员

| 路径参数 | 类型 | 说明 |
| --- | --- | --- |
| `id` | integer | scope id |

**成功响应**

```json
{
  "code": 0,
  "message": "ok",
  "data": null
}
```

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 404 | `1004` | scope 不存在 |
| 409 | `1005` | scope 仍被使用；试图删除 `LOCAL` |
| 401 / 403 | `1002` / `1003` | 未登录 / 非管理员 |

**行为说明**

- `LOCAL` 是系统保留 scope，不得改名、不得删除。
- 删除仍被引用的 scope 会返回 `1005`；引用包括所有状态的本地题和外部题，**不支持** `force`。需要先把相关题目迁移到其他 scope 或删除。

## 5. 判题机 Key 管理

`/api/v1/admin/judge-keys` ｜ 管理员

判题 Agent 使用 key 访问 `/internal/judge/**`。**明文 key 只在创建响应中出现一次**，之后只能看到前缀。

| 接口 | 说明 |
| --- | --- |
| `POST /api/v1/admin/judge-keys` | 创建，请求体 `{ "name": "judge-1", "expiresAt": null }` |
| `GET /api/v1/admin/judge-keys` | 列表，不返回明文 key |
| `PATCH /api/v1/admin/judge-keys/{id}` | 启用/禁用，请求体 `{ "enabled": false }` |
| `DELETE /api/v1/admin/judge-keys/{id}` | 删除 |

### 5.1 创建 Key

`POST /api/v1/admin/judge-keys` ｜ 管理员

**请求体**

| 字段 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `name` | string | 是 | — | 备注/节点名，≤128 字符 |
| `expiresAt` | string / null | 否 | `null` | 过期时间，格式 `yyyy-MM-ddTHH:mm:ss`；`null` 表示不过期 |

```json
{
  "name": "judge-1",
  "expiresAt": null
}
```

**成功响应**

```json
{
  "code": 0,
  "message": "ok",
  "data": {
    "id": 3,
    "name": "judge-1",
    "prefix": "jsk_3f9a2c7e",
    "key": "jsk_<judge-key>",
    "expiresAt": null,
    "createdAt": "2026-11-11T10:00:00"
  }
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `data.id` | integer | key id |
| `data.name` | string | 备注/节点名 |
| `data.prefix` | string | 展示用前缀，后续列表用它识别 key |
| `data.key` | string | 完整 key，**只返回一次**；保存到判题机的 `IOJ_JUDGE_KEY` |
| `data.expiresAt` | string / null | 过期时间 |
| `data.createdAt` | string | 创建时间 |

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 400 | `1000` | `expiresAt` 格式非法、非法 JSON 或字段类型错误 |
| 400 | `1001` | `name` 为空或超过 128 字符 |
| 401 / 403 | `1002` / `1003` | 未登录 / 非管理员 |

**行为说明**

- `name` 是普通备注名，允许重复；重复 `POST` 会创建多个独立 key，接口不幂等，需保存本次响应中的明文 key。
- `name` 首尾空格会被去掉。
- `expiresAt` 不校验必须晚于当前时间：设为过去时间时创建仍成功，但该 key 会立即失效；非法时间格式返回 `400` + `1000`。

### 5.2 Key 列表

`GET /api/v1/admin/judge-keys` ｜ 管理员

```json
{
  "code": 0,
  "message": "ok",
  "data": [
    {
      "id": 3,
      "name": "judge-1",
      "prefix": "jsk_3f9a2c7e",
      "enabled": true,
      "expiresAt": null,
      "lastUsedAt": "2026-11-11T10:05:00",
      "createdAt": "2026-11-11T10:00:00"
    }
  ]
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `data[].id` | integer | key id |
| `data[].name` | string | 备注/节点名 |
| `data[].prefix` | string | 展示用前缀 |
| `data[].enabled` | boolean | 禁用后现有 WS 连接会关闭，且无法再建立新连接或下发任务 |
| `data[].expiresAt` | string / null | 过期时间 |
| `data[].lastUsedAt` | string / null | 最近一次成功下发任务的时间；没有任务下发不会刷新 |
| `data[].createdAt` | string | 创建时间 |

列表按 `id` 倒序，不返回明文 key 或哈希；无数据时 `data` 为 `[]`。

### 5.3 启用 / 禁用 Key

`PATCH /api/v1/admin/judge-keys/{id}` ｜ 管理员

**请求体**

| 字段 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `enabled` | boolean | 是 | — | `true` 启用，`false` 禁用 |

```json
{
  "enabled": false
}
```

**成功响应**：`{ "code": 0, "message": "ok", "data": null }`。

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 404 | `1004` | key 不存在 |
| 400 | `1000` | 非法 JSON 或 `enabled` 类型错误 |
| 400 | `1001` | `enabled` 缺失或为 `null` |
| 401 / 403 | `1002` / `1003` | 未登录 / 非管理员 |

**行为说明**

- 重复启用/禁用同一状态仍返回成功（幂等）。

### 5.4 删除 Key

`DELETE /api/v1/admin/judge-keys/{id}` ｜ 管理员

**成功响应**：`{ "code": 0, "message": "ok", "data": null }`。

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 404 | `1004` | key 不存在 |
| 401 / 403 | `1002` / `1003` | 未登录 / 非管理员 |

**行为说明**

- 禁用/删除 key 会立即关闭该 key 的所有 WS 连接，并立即重排该连接上的任务：未达到最大尝试次数回到 `PENDING`，达到上限改判 `SYSTEM_ERROR`；不需要等内存租约到期。
- key 过期不是事件触发，而是在连接层 WS 心跳（`ping`/`pong`）检查时关闭连接（默认每 15 秒检查一次），最迟约一个检查周期生效。
- 删除 key 会同时删除对应判题节点记录；历史提交仍保留，只是不再关联该 key。
- key 丢失时直接删除并重新创建，不得尝试找回明文。
- 一个判题节点建议使用一个独立 key。

## 6. 判题节点列表

`GET /api/v1/admin/judge-nodes` ｜ 管理员

查看当前判题机是否在线、支持哪些语言、正在跑多少任务。返回列表按 `nodeId` 升序，无节点时 `data` 为 `[]`。

```json
{
  "code": 0,
  "message": "ok",
  "data": [
    {
      "nodeId": "judge-1",
      "hostname": "judge-1.campus",
      "version": "0.0.1",
      "languages": ["JAVA", "CPP", "PYTHON3"],
      "maxConcurrency": 2,
      "runningTasks": 1,
      "isolateVersion": "2.7",
      "status": "ONLINE",
      "lastHeartbeatAt": "2026-11-11T10:00:00"
    }
  ]
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `data[].nodeId` | string | Agent 配置的节点 id |
| `data[].hostname` | string / null | 主机名 |
| `data[].version` | string / null | Agent 版本 |
| `data[].languages` | array | Agent 上报的语言代码数组（`JAVA` / `CPP` / `C` / `PYTHON3`），说明见 [统一题库](02-catalog.md#21-可选语言) |
| `data[].maxConcurrency` | integer | Agent 在 `hello` 上报的并发上限（服务端按 `max(1, 值)` 使用） |
| `data[].runningTasks` | integer | 服务端 WS session 内存中的实时在途任务数，不读取数据库 `judge_nodes.running_tasks` |
| `data[].isolateVersion` | string / null | Agent 上报的 Isolate 版本；当前 Agent 固定上报 `null` |
| `data[].status` | string | `ONLINE` / `OFFLINE`；在线由 WS 连接驱动 |
| `data[].lastHeartbeatAt` | string / null | 在线时由管理接口显示查询时刻；离线时为最后连接建立/断开时间 |

**行为说明**

- 节点在 WS `hello` 成功后注册为 `ONLINE`；连接关闭或超过 `node-offline-seconds` 没有任何入站 WS 消息（包括 `pong`、`task_heartbeat` 等）后变 `OFFLINE`。
- 节点断开/连接层心跳超时会立即重排该节点的任务；未达到最大尝试次数回到 `PENDING`，达到上限改判 `SYSTEM_ERROR`。
- `runningTasks` 为服务端当前实时统计的在途任务数，断开连接归零。
- 节点由 Agent WS `hello` 自动注册；一个 key 只能绑定一个 `nodeId`。
- 节点列表只读，没有手动上下线接口；需要让节点下线时，禁用/删除对应 key 或停止 Agent。

## 相关文档

- [前端 API 索引](README.md)
- [题目与测试数据](03-problems.md)
- [内部判题 API](../judge/README.md)
- [API 通用约定](../README.md)
