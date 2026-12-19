# 题目与测试数据

本文说明题目详情、出题 CRUD、判题器、交互器和隐藏测试点接口，读者为前端与出题者。统一题库搜索见 [统一题库与参考数据](02-catalog.md)，提交与评测见 [提交与评测](04-submissions.md)，交互题编写与判题协议见 [交互题](../../server/11-interactive.md)。

> 返回目录：[前端 API 索引](README.md)

> 测试数据是判题用的隐藏数据，和题面里的“样例”是两套内容。所有测试数据接口（包括查看）只有题目作者和管理员可以调用：未登录返回 `401`；题目存在但不是作者/管理员返回 `403`；题目不存在返回 `404`。

## 1. 我的题目

`GET /api/v1/problems/mine` ｜ 需要登录

返回当前用户上传的全部题目，包括 `DRAFT`、`PENDING_REVIEW`、`PUBLISHED`，按 id 倒序。

**查询参数**

| 参数 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `keyword` | string | 否 | — | 按标题模糊搜索 |
| `status` | string | 否 | — | 可选状态筛选：`DRAFT` / `PENDING_REVIEW` / `PUBLISHED`；与 `keyword` 条件取交集，不传表示全部；`HIDDEN` 或其他非法值返回 `400 + 1000` |
| `page` / `size` | integer | 否 | `1` / `20` | 分页；`size` 最大 100，越界会被纠正 |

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

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `data.items[].id` | integer | 题目 id |
| `data.items[].title` | string | 标题 |
| `data.items[].difficulty` | string | `EASY` / `MEDIUM` / `HARD` |
| `data.items[].rating` | integer | 数值难度分；未评分返回 `-1` |
| `data.items[].status` | string | `DRAFT` / `PENDING_REVIEW` / `PUBLISHED` |
| `data.items[].submitCount` / `acceptedCount` | integer | 提交数 / 通过数 |
| `data.items[].authorId` / `authorNickname` | integer / string | 作者 id / 当前昵称 |
| `data.items[].tags` | array | 标签 `{ id, name }`；可能为 `[]` |
| `data.items[].createdAt` | string | 创建时间 |

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 400 | `1000` | `page` / `size` 不是整数，或 `status` 不是合法枚举（含已删除的 `HIDDEN`） |
| 401 | `1002` | 未登录或 token 失效 |

> 新题一律创建为 `DRAFT`，仅作者和管理员可见；作者在草稿配置好至少 1 条测试点后调用 `PATCH /problems/{id}/status` 提交审核（`{"status":"PENDING_REVIEW"}`），`ioj.problem.auto-publish=true` 时直接变为 `PUBLISHED`，否则进入 `PENDING_REVIEW` 等待管理员审核。交互题（`problemType=INTERACTIVE`）提交审核/管理员发布时还必须配置非空交互器（否则 `400 + 3007`）。非 `DRAFT` 不可修改、删除或写测试点/判题器/交互器（`409 + 3006`）；作者可随时调用该接口把自己的题目转回 `DRAFT`。

## 2. 题目详情

`GET /api/v1/problems/{id}` ｜ 公开（未发布题目仅作者/管理员可见）

| 路径参数 | 类型 | 说明 |
| --- | --- | --- |
| `id` | integer | 题目 id |

**可见性**

- `PUBLISHED`：所有人可看。
- `DRAFT` / `PENDING_REVIEW`：只有作者和管理员可看，其他人返回 `403` / `3002`。
- 作者或管理员可查看自己的/任意未发布题面；需要修改非草稿题时，作者先调用 `PATCH /problems/{id}/status` 转回 `DRAFT`（管理员可用管理端点转回）。

**成功响应**

```json
{
  "code": 0,
  "message": "ok",
  "data": {
    "id": 12,
    "title": "A+B Problem",
    "difficulty": "EASY",
    "rating": 800,
    "description": "输入两个整数 a、b，输出它们的和。",
    "inputFormat": "一行两个整数",
    "outputFormat": "一个整数",
    "hint": "注意使用 64 位整数",
    "scopeId": 16,
    "scopeName": "LOCAL",
    "timeLimitMs": 1000,
    "memoryLimitMb": 256,
    "status": "PUBLISHED",
    "problemType": "STANDARD",
    "authorId": 1,
    "authorNickname": "Alice",
    "tags": [{ "id": 3, "name": "数学" }],
    "samples": [
      { "ordinal": 1, "input": "1 2\n", "output": "3\n", "explanation": "1+2=3" }
    ],
    "submitCount": 30,
    "acceptedCount": 18,
    "solved": true,
    "createdAt": "2026-10-30T11:18:05",
    "updatedAt": "2026-10-30T11:18:32",
    "hasChecker": false,
    "hasInteractor": false
  }
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `data.id` | integer | 题目 id |
| `data.title` | string | 标题 |
| `data.difficulty` | string | 档位难度 `EASY` / `MEDIUM` / `HARD` |
| `data.rating` | integer | 数值难度分 0-5000；未评分返回 `-1` |
| `data.description` | string | 题面正文，Markdown 或纯文本；渲染前请做 XSS 清洗 |
| `data.inputFormat` / `outputFormat` | string / null | 输入/输出格式说明，可能为 `null` |
| `data.hint` | string / null | 提示，可能为 `null` |
| `data.scopeId` / `scopeName` | integer / string | 本地题固定为 `LOCAL`，两者都不为 `null` |
| `data.timeLimitMs` / `memoryLimitMb` | integer | 时间限制（毫秒）/ 内存限制（MB） |
| `data.status` | string | 题目状态 |
| `data.problemType` | string | 题目类型：`STANDARD`（普通题，可配置判题器）或 `INTERACTIVE`（交互题，可配置交互器） |
| `data.authorId` / `authorNickname` | integer / string | 作者 id / 当前昵称；当前没有用户注销接口 |
| `data.tags` | array | 标签 `{ id, name }`；可能为 `[]` |
| `data.samples` | array | 题面样例；可能为 `[]`，`ordinal` 从 1 开始 |
| `data.samples[].input` / `output` | string | 样例输入/输出，可为空字符串 |
| `data.samples[].explanation` | string / null | 样例解释 |
| `data.submitCount` / `acceptedCount` | integer | 累计提交次数 / 通过次数；通过率 = 通过数 / 提交数 |
| `data.solved` | boolean | 当前查看者是否已通过；未登录恒为 `false` |
| `data.createdAt` / `updatedAt` | string | 创建 / 最后更新时间 |
| `data.hasChecker` | boolean | 是否配置了自定义判题器；源码不在此响应中 |
| `data.hasInteractor` | boolean | 是否配置了非空交互器；源码不在此响应中 |

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 400 | `1000` | 路径参数 `id` 不是整数 |
| 404 | `3001` | 题目不存在 |
| 403 | `3002` | 题目仍为 `DRAFT` / `PENDING_REVIEW`（未发布），且当前用户不是作者或管理员 |

**行为说明**

- `solved=false` 可能是未登录，也可能确实没通过；不得用它判断“没做过”。
- 测试点内容、判题器源码、交互器源码不会出现在详情响应里；`hasChecker`/`hasInteractor` 只是布尔值。
- 题面/样例是公开内容，隐藏测试数据请用第 8 节接口。

空值/边界示例（可选字段为 `null`、无标签/样例时）：

```json
{
  "code": 0,
  "message": "ok",
  "data": {
    "id": 12,
    "title": "A+B Problem",
    "difficulty": "EASY",
    "rating": -1,
    "description": "题面",
    "inputFormat": null,
    "outputFormat": null,
    "hint": null,
    "scopeId": 16,
    "scopeName": "LOCAL",
    "timeLimitMs": 1000,
    "memoryLimitMb": 256,
    "status": "PUBLISHED",
    "problemType": "STANDARD",
    "authorId": 1,
    "authorNickname": "Alice",
    "tags": [],
    "samples": [],
    "submitCount": 0,
    "acceptedCount": 0,
    "solved": false,
    "createdAt": "2026-10-30T11:18:05",
    "updatedAt": "2026-10-30T11:18:32",
    "hasChecker": false,
    "hasInteractor": false
  }
}
```

## 3. 创建题目

`POST /api/v1/problems` ｜ 需要登录

任何登录用户都可以上传题目。`POST /api/v1/problems` 对所有调用者（包括管理员）一律创建为 `DRAFT`，与身份和 `ioj.problem.auto-publish` 无关；是否直接发布只在作者通过 `PATCH /problems/{id}/status` 提交审核时决定，以响应里的 `status` 为准。

**请求体**

| 字段 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `title` | string | 是 | — | 标题，≤128 字（按 trim 前原始值校验），保存时去除首尾空格；不得为空或纯空白 |
| `difficulty` | string | 是 | — | `EASY` / `MEDIUM` / `HARD`；本地题不接受 `UNKNOWN` |
| `problemType` | string | 是 | — | 题目类型：`STANDARD`（普通题，可配置判题器）或 `INTERACTIVE`（交互题，可配置交互器）；缺失或 `null` 返回 `400 + 1001`，非法枚举返回 `400 + 1000`；`PUT` 同样必填 |
| `rating` | integer | 否 | `null` | 数值难度分 0-5000；不传则不设置，不会从 `difficulty` 推算 |
| `description` | string | 是 | — | 题面，不得为空或纯空白，≤200000 字，支持 Markdown |
| `inputFormat` | string | 否 | `null` | 输入格式说明，≤20000 字 |
| `outputFormat` | string | 否 | `null` | 输出格式说明，≤20000 字 |
| `hint` | string | 否 | `null` | 提示，≤20000 字 |
| `timeLimitMs` | integer | 否 | `1000` | 100-30000 毫秒 |
| `memoryLimitMb` | integer | 否 | `256` | 16-1024 MB |
| `tagIds` | integer[] | 否 | `[]` | 最多 10 个已存在标签 id；重复 id 去重；不存在的 id 返回 `1000` |
| `samples` | object[] | 否 | `[]` | 最多 10 个题面样例 |

`tagIds` 只能选已有标签，服务端不会自动创建；标签由管理员维护。`scopeId` 不是请求字段：本地题一律使用保留 scope `LOCAL`，即使传了也会被忽略。

`samples` 每一项：

| 字段 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `input` | string | 是 | — | 样例输入，≤10240 字，可为空字符串 |
| `output` | string | 是 | — | 样例输出，≤10240 字，可为空字符串 |
| `explanation` | string | 否 | `null` | 样例解释，≤10240 字 |

```json
{
  "title": "A+B Problem",
  "difficulty": "EASY",
  "problemType": "STANDARD",
  "rating": 800,
  "description": "输入两个整数 a、b，输出它们的和。",
  "inputFormat": "一行两个整数",
  "outputFormat": "一个整数",
  "timeLimitMs": 1000,
  "memoryLimitMb": 256,
  "tagIds": [1, 3],
  "samples": [
    { "input": "1 2\n", "output": "3\n", "explanation": "1+2=3" }
  ]
}
```

**成功响应**

结构同 2 的题目详情；`id` 是新题目 id，`status` 恒为 `DRAFT`。

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 400 | `1000` | 非法 JSON、字段类型错误、非法枚举值（含非法 `problemType`）、本地题使用 `UNKNOWN` 难度；标签 id 不存在 |
| 400 | `1001` | 必填字段缺失/空白、长度或数值范围超出（含 `problemType` 缺失或为 `null`） |
| 401 | `1002` | 未登录或 token 失效 |

**行为说明**

- 本接口不接收测试数据；创建后为 `DRAFT`，不进入统一题库，公开访问详情返回 `403 + 3002`，仅作者和管理员可通过 `GET /problems/{id}` 查看题面。
- 需先通过测试点接口配置至少 1 条测试点（见第 8 节），再调用 3.1 的作者状态接口提交审核；没有测试点时提交代码或提交审核都返回 `400 + 3003`。`problemType=INTERACTIVE` 的草稿可以先不配置交互器，但提交审核/管理员发布前必须配置非空交互器，否则 `400 + 3007`；切换类型需先清空另一类源码，见第 4 节。
- 创建成功后返回完整详情，包含 `scopeId`、`status`（恒为 `DRAFT`）、`problemType`、`hasChecker`、`hasInteractor`、时间等只读字段。
- 题目作者记录为当前登录用户。
- 本接口不幂等：标题不要求唯一，重复 `POST` 会创建多道题目；`tagIds` 只能选择已有标签。

### 3.1 作者状态接口：提交审核 / 转回草稿

`PATCH /api/v1/problems/{id}/status` ｜ 仅题目作者本人

**请求体**

| 字段 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `status` | string | 是 | — | 目标状态，仅接受 `DRAFT` 或 `PENDING_REVIEW` |

```json
{
  "status": "PENDING_REVIEW"
}
```

**成功响应**

`200` + 统一信封；`data` 为更新后的完整 `ProblemDetailVO`（结构同第 2 节，不是 `null`）。`data.status` 是实际生效状态：请求 `PENDING_REVIEW` 且 `ioj.problem.auto-publish=true` 时返回 `PUBLISHED`；前端必须以响应中的 `status` 为准。

**行为说明**

- 权限：只有题目作者本人可以调用；管理员非作者也返回 `403 + 1003`（管理员非作者修改状态请使用 `PATCH /api/v1/admin/problems/{id}/status`）。未登录或 token 失效返回 `401 + 1002`。
- 目标 `DRAFT`：任意当前状态（`DRAFT` / `PENDING_REVIEW` / `PUBLISHED`）都可转回，已是 `DRAFT` 时幂等成功；转回后题目立即从统一题库和公开详情消失（作者/管理员仍可查看），解锁题目、测试点、判题器和交互器的全部写接口，不恢复已删除的数据。
- 目标 `PENDING_REVIEW`：仅当前为 `DRAFT` 时允许。先校验至少 1 条测试点（否则 `400 + 3003`），再校验 `INTERACTIVE` 题交互器源码去空白后非空（否则 `400 + 3007`）；校验通过后 `ioj.problem.auto-publish=true` 时实际转为 `PUBLISHED`，否则转为 `PENDING_REVIEW`。对所有作者统一生效，管理员作为作者时同样没有直接发布豁免。
- 当前非 `DRAFT`（如已 `PENDING_REVIEW` / `PUBLISHED`）时再次提交 `PENDING_REVIEW` 返回 `409 + 3006`，消息为“只有草稿状态的题目可以提交审核”。
- 目标 `PUBLISHED`（作者直接发布）、`HIDDEN` 或其他非法值、非法 JSON 返回 `400 + 1000`；`status` 缺失或为 `null` 返回 `400 + 1001`。
- 重复调用目标 `DRAFT` 幂等成功；重复提交审核在已非 `DRAFT` 时返回 `409 + 3006`，前端应根据响应状态与错误码提示，不要自动重试提交审核。
- 状态变更只更新 `status` 和 `updatedAt`，不修改题面、标签、样例、测试数据、判题器、交互器、作者或已有提交记录；状态变化会影响 `GET /catalog?sort=DEFAULT` 的排序。

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 400 | `1000` | 非法 JSON、`status` 不是合法枚举或传了 `PUBLISHED` / `HIDDEN` 等不允许作者设置的值；路径参数 `id` 不是整数 |
| 400 | `1001` | `status` 缺失或为 `null` |
| 400 | `3003` | 提交 `PENDING_REVIEW` 时题目没有测试数据 |
| 400 | `3007` | 提交 `PENDING_REVIEW` 时为交互题且未配置非空交互器（测试点为 0 时优先返回 `3003`） |
| 401 | `1002` | 未登录或 token 失效 |
| 403 | `1003` | 当前用户不是题目作者（包括管理员非作者） |
| 404 | `3001` | 题目不存在 |
| 409 | `3006` | 当前状态不是 `DRAFT`，却请求提交 `PENDING_REVIEW` |

## 4. 全量更新题目

`PUT /api/v1/problems/{id}` ｜ 仅题目作者或管理员，且仅 `DRAFT`

**这是整体替换**：请求体按第 3 节的完整结构提交，未传的可选字段会被清空或恢复默认值。

| 字段 | 不传的后果 |
| --- | --- |
| `title` / `difficulty` / `problemType` / `description` | 必填，缺失或 `null` 返回 `1001`；`problemType` 非法值返回 `1000`，不提供省略默认值 |
| `rating` | 清空为 `NULL`（响应返回 `-1`），不会用 `difficulty` 反推 |
| `inputFormat` / `outputFormat` / `hint` | 清空为 `null` |
| `timeLimitMs` / `memoryLimitMb` | 恢复默认值 `1000` / `256` |
| `tagIds` | 传 `[]` 或不传会清空标签 |
| `samples` | 传 `[]` 或不传会清空样例 |

该接口不会改变：

- 发布状态（状态变更使用作者的 `PATCH /problems/{id}/status` 或管理员的 `PATCH /admin/problems/{id}/status`）。
- 自定义判题器源码（使用 `PUT /problems/{id}/checker`）。
- 交互器源码（使用 `PUT /problems/{id}/interactor`）。
- 题目作者、提交数、通过数、创建时间。
- scope（本地题固定为 `LOCAL`）。

**响应**：更新后的题目详情。

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 404 | `3001` | 题目不存在 |
| 403 | `1003` | 不是题目作者，也不是管理员 |
| 409 | `3006` | 题目当前不是 `DRAFT`（作者和管理员均受限，需先转回 `DRAFT`） |
| 409 | `1005` | 切换 `problemType` 时被切走类型对应的源码非空（标准题有非空 checker，或交互题有非空 interactor）；需先清空另一类源码，服务端不会自动删除 |
| 400 | `1000` | 非法 JSON、字段类型错误、非法枚举值（含非法 `problemType`）、`UNKNOWN` 难度、标签 id 不存在；路径参数 `id` 不是整数 |
| 400 | `1001` | 必填字段缺失/空白、长度或数值范围超出（含 `problemType` 缺失或为 `null`） |
| 401 | `1002` | 未登录或 token 失效 |

**行为说明**

- 仅 `DRAFT` 状态可调用；非 `DRAFT` 先由作者调用 `PATCH /problems/{id}/status`（或管理员通过管理端点）转回 `DRAFT`，否则返回 `409 + 3006`。非作者/非管理员优先返回 `403 + 1003`。
- `problemType` 是本接口必填字段：缺失/`null` 返回 `400 + 1001`，非法值返回 `400 + 1000`；`PUT` 必须显式传，不能依赖默认值。保持类型不变时保留现有 checker/interactor 源码；切换类型时若被切走类型对应的源码非空（`STANDARD` 有非空 `checker_code` 切到 `INTERACTIVE`，或 `INTERACTIVE` 有非空 `interactor_code` 切到 `STANDARD`）返回 `409 + 1005`，需先清空另一类源码；本接口不会修改两类源码。
- 本接口无版本号或乐观锁冲突检测，重复 `PUT` 会以最后一次请求为准，整体替换会更新时间及可空字段。
- 整体替换不会改变题目作者、发布状态、提交/通过计数、判题器/交互器源码或 scope；`problemType` 本身按请求更新（受上述互斥校验约束）。

## 5. 删除题目

`DELETE /api/v1/problems/{id}` ｜ 仅题目作者或管理员，且仅 `DRAFT`

删除后不可恢复，并会一并删除该题的样例、标签关联、测试数据、提交记录和逐测试点结果。前端必须二次确认。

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
| 400 | `1000` | 路径参数 `id` 不是整数 |
| 404 | `3001` | 题目不存在 |
| 403 | `1003` | 不是作者或管理员 |
| 409 | `3006` | 题目当前不是 `DRAFT`（作者和管理员均受限，需先转回 `DRAFT`） |
| 401 | `1002` | 未登录或 token 失效 |

**行为说明**

- 仅 `DRAFT` 可删除；非 `DRAFT` 返回 `409 + 3006`，需作者或管理员先将题目转回 `DRAFT`。
- 删除会清理题目及其关联数据（样例外键级联、标签关联、测试数据目录、提交记录与逐测试点结果）；testcase 目录清理失败时可能保留 orphan 目录。

## 6. 判题器（Special Judge）

有些题目的答案不唯一，由出题者上传一段 C++ 判题器源码判断输出是否可接受；没有判题器的题目按逐行 token 比较：统一换行格式，按行、按单个空格拆分 token 后逐行比较；只忽略行尾空格和文末空行，行首/行中空格、Tab 和行数都敏感。判题器仅适用于 `STANDARD` 题；交互题不能配置非空判题器，标准题也不能配置非空交互器（严格互斥，详见第 7 节）。题目详情只给 `hasChecker`/`hasInteractor`，源码只对作者与管理员可见。

判题器的编写约定、退出码和本地测试见 [自定义判题器](../../server/08-special-judge.md)。

### 6.1 查看判题器源码

`GET /api/v1/problems/{id}/checker` ｜ 作者/管理员（任意题目状态可读）

**成功响应**

```json
{
  "code": 0,
  "message": "ok",
  "data": {
    "code": "#include <cstdio>\n\nint main() {\n    return 0;\n}\n"
  }
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `data.code` | string | 判题器源码；题目未配置时为**空字符串**，不是 `null` |

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 400 | `1000` | 路径参数 `id` 不是整数 |
| 404 | `3001` | 题目不存在 |
| 403 | `1003` | 不是作者或管理员 |
| 401 | `1002` | 未登录或 token 失效 |

### 6.2 上传 / 清空判题器

`PUT /api/v1/problems/{id}/checker` ｜ 仅题目作者或管理员，且仅 `DRAFT`

**请求体**

| 字段 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `code` | string | 否 | `null` | C++ 源码，≤65536 字符；`""`、纯空白、`null` 或不传都表示清空，恢复内置比对 |

```json
{
  "code": "#include <cstdio>\nint main() { return 0; }\n"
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
| 404 | `3001` | 题目不存在 |
| 403 | `1003` | 不是作者或管理员 |
| 409 | `3006` | 题目当前不是 `DRAFT`（作者和管理员均受限） |
| 409 | `1005` | 题目为 `INTERACTIVE` 且上传非空 `code`（交互题不能配置判题器；清空不受此限制） |
| 400 | `1000` | 请求体非法 JSON、字段类型错误或路径参数不是整数 |
| 400 | `1001` | 源码超过 65536 字符 |
| 401 | `1002` | 未登录或 token 失效 |

**行为说明**

- 仅 `DRAFT` 状态可修改或清空判题器；非 `DRAFT` 返回 `409 + 3006`，需先由作者（或管理员通过管理端点）转回 `DRAFT`。`GET /problems/{id}/checker` 不受状态限制，作者/管理员任意状态可读。
- 判题器仅适用于 `STANDARD` 题：对 `INTERACTIVE` 题上传非空 `code` 返回 `409 + 1005`；传空/空白/`null` 或省略（清空）在任意 `problemType` 下允许，但题目须处于 `DRAFT`。通过 `PUT /problems/{id}` 切换类型前必须先清空另一类源码。
- 保存后题目详情 `hasChecker=true`；清空后变回 `false`。
- 只影响之后的评测，已出结果的提交不会改变。
- 本接口只改判题器，不动题面、标签、样例和发布状态；`PUT /problems/{id}` 也不会改判题器或交互器源码，所以两类源码都要有独立表单与提交按钮。
- 判题器不可用时，该题之后的提交会得到 `CHECKER_ERROR`，这是评测侧问题，不是选手代码问题。

## 7. 交互器（Interactor）

`INTERACTIVE` 题使用作者上传的 C++17 交互器源码，与选手程序通过标准输入/输出实时通信并判定结果。交互器与自定义判题器严格互斥：`STANDARD` 题只能配置非空判题器，`INTERACTIVE` 题只能配置非空交互器；错误类型上传非空另一类源码返回 `409 + 1005`，切换 `problemType` 时另一类源码非空也返回 `409 + 1005`（需先清空，不自动删除）。题目详情只返回 `hasInteractor`，源码只对作者与管理员可见。

交互器的文件协议、FIFO 通信、退出码、消息规则和运行限制见 [交互题](../../server/11-interactive.md)。

### 7.1 查看交互器源码

`GET /api/v1/problems/{id}/interactor` ｜ 作者/管理员（任意题目状态可读）

**成功响应**

```json
{
  "code": 0,
  "message": "ok",
  "data": {
    "code": "#include <cstdio>\n\nint main() {\n    return 0;\n}\n"
  }
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `data.code` | string | 交互器源码；题目未配置或已清空时为**空字符串**，不是 `null` |

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 400 | `1000` | 路径参数 `id` 不是整数 |
| 404 | `3001` | 题目不存在 |
| 403 | `1003` | 不是作者或管理员 |
| 401 | `1002` | 未登录或 token 失效 |

### 7.2 上传 / 清空交互器

`PUT /api/v1/problems/{id}/interactor` ｜ 仅题目作者或管理员，且仅 `DRAFT`

**请求体**

| 字段 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `code` | string | 否 | `null` | 交互器 C++ 源码，≤65536 字符；`""`、纯空白、`null` 或不传都表示清空 |

```json
{
  "code": "#include <cstdio>\nint main() { return 0; }\n"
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
| 404 | `3001` | 题目不存在 |
| 403 | `1003` | 不是作者或管理员 |
| 409 | `3006` | 题目当前不是 `DRAFT`（作者和管理员均受限，清空操作同样受限） |
| 409 | `1005` | 题目为 `STANDARD` 且上传非空 `code`（标准题不能配置交互器；清空不受此限制） |
| 400 | `1000` | 请求体非法 JSON、字段类型错误或路径参数不是整数 |
| 400 | `1001` | 源码超过 65536 字符 |
| 401 | `1002` | 未登录或 token 失效 |

**行为说明**

- 仅 `DRAFT` 状态可修改或清空交互器；非 `DRAFT` 返回 `409 + 3006`。`GET /problems/{id}/interactor` 不受状态限制，作者/管理员任意状态可读。
- 非空源码仅允许 `problemType=INTERACTIVE`；对 `STANDARD` 题上传非空 `code` 返回 `409 + 1005`；清空操作在任意 `problemType` 下都允许，但仍要求题目为 `DRAFT`。
- 保存后题目详情 `hasInteractor=true`；清空后变回 `false`。
- 只影响之后的评测，已出结果的提交不会改变。
- 本接口只改交互器，不动题面、标签、样例和发布状态；`PUT /problems/{id}` 也不会改判题器或交互器源码，所以两类源码都要有独立表单与提交按钮。
- 交互题提交审核或管理员设为 `PUBLISHED` 前必须配置非空交互器，否则返回 `400 + 3007`（测试点校验 `3003` 先于交互器校验 `3007`，详见 §3.1 与 §8.4/§8.6）。
- 交互器编译/运行故障统一返回 `CHECKER_ERROR`（评测侧问题，不是选手代码问题）；交互题选手 stderr 不会进入公开消息。

## 8. 测试数据

本节接口（包括查看）都只有题目作者和管理员可以调用。8.1、8.2 只读接口在任意题目状态都可调用；8.3～8.7 所有写接口仅题目为 `DRAFT` 时可调用，非草稿返回 `409 + 3006`（权限校验先于状态校验：非作者/管理员返回 `403 + 1003`）。公共路径参数与共用失败情况：

| 参数 | 类型 | 说明 |
| --- | --- | --- |
| `problemId` | integer | 题目 id |

本章共用的失败情况：

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 401 | `1002` | 未登录 |
| 403 | `1003` | 已登录但不是该题作者，也不是管理员 |
| 404 | `3001` | `problemId` 对应的题目不存在 |
| 404 | `3004` | `testcaseId` 解析为 `long` 后不存在或不属于该 `problemId` |
| 400 | `3005` | 单题测试数据数量超过上限（默认 100 条，由 `ioj.problem.max-testcases` 配置） |
| 400 | `1000` | 单条 `input`/`output` 的 UTF-8 字节数超过上限（默认 32 MiB，由 `ioj.problem.max-testcase-bytes` 配置）；`problemId` 不是整数；`testcaseId` 无法解析为 `long`（非十进制数字串或超出 `long` 范围） |
| 400 | `1001` | 元素缺少 `input` / `output` 或值为 `null` |
| 409 | `3006` | 写接口（8.3～8.7）调用时题目不是 `DRAFT`；需先由作者或管理员将题目转回 `DRAFT` |

> JSON 接口与 ZIP 导入接口的额外失败情况分别见 8.3、8.4 和 8.5、8.6；ZIP 导入的默认大小、数量和并发限制见 [部署与运维 §3.1](../../server/04-deployment.md#31-主服务器环境变量)。

> 测试点响应中的 `id` 统一为 JSON 字符串（标准十进制表示，内部仍是随机正 `Long`，可能超过 JS 安全整数 `2^53 - 1`）；`testcaseId` 路径参数也使用十进制字符串，服务端解析为 `long`。前端必须按字符串原样保存、比较和拼接 URL，不要做 `Number(...)`、`parseInt` 或 `parseFloat` 转换；题目 id 等其他实体 id 仍为 JSON 数字。

### 8.1 测试数据列表

`GET /api/v1/problems/{problemId}/testcases` ｜ 作者/管理员

只返回基本信息和字节数，不返回内容。

```json
{
  "code": 0,
  "message": "ok",
  "data": [
    { "id": "482910375621", "ordinal": 1, "inputBytes": 4, "outputBytes": 2, "createdAt": "2026-10-30T11:18:05" },
    { "id": "730192846554", "ordinal": 2, "inputBytes": 8, "outputBytes": 3, "createdAt": "2026-10-30T11:18:05" }
  ]
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `data[].id` | string | 测试数据 id 的十进制字符串；内部由 server 本地 testcase 文件仓库生成随机正 `Long`，不是数据库自增，仅在题目内唯一；值可能超过 `2^53 - 1` |
| `data[].ordinal` | integer | 展示/排序编号，从 1 开始；与提交结果 `cases[].ordinal` 对应，删除中间数据后允许出现空位 |
| `data[].inputBytes` / `outputBytes` | integer | 输入/输出的 UTF-8 字节数，不是字符数 |
| `data[].createdAt` | string | 创建时间 |

列表按 `ordinal` 升序。`id` 与 `ordinal` 解耦：删除中间数据不会重排或复用其他数据的 `id`；`PUT /testcases` 全量替换会重新生成所有 testcase 的 `id`（仍为十进制字符串），并把 `ordinal` 重置为 `1..N`。

### 8.2 查看单条测试数据

`GET /api/v1/problems/{problemId}/testcases/{testcaseId}` ｜ 作者/管理员

| 路径参数 | 类型 | 说明 |
| --- | --- | --- |
| `testcaseId` | string | 测试数据 id 的十进制字符串，必须属于 `problemId` |

`testcaseId` 按十进制整数解析为 `long`（可选正负号、允许前导零）：非数字或超出 `long` 范围返回 `400` + `1000`；解析成功但不存在返回 `404` + `3004`（负数同样按不存在处理）。

```json
{
  "code": 0,
  "message": "ok",
  "data": {
    "id": "482910375621",
    "ordinal": 1,
    "input": "1 2\n",
    "output": "3\n"
  }
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `data.id` | string | 测试数据 id（十进制字符串；可能超过 `2^53 - 1`） |
| `data.ordinal` | integer | 测试数据编号，从 1 开始 |
| `data.input` | string | 标准输入原文，保留换行 |
| `data.output` | string | 期望输出原文 |

### 8.3 追加一条测试数据

`POST /api/v1/problems/{problemId}/testcases` ｜ 作者/管理员

**请求体**

| 字段 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `input` | string | 是 | — | 标准输入，UTF-8 字节数 ≤ 上限；可为空字符串，不得为 `null` |
| `output` | string | 是 | — | 期望输出，限制同上；可为空字符串 |

```json
{
  "input": "1 2\n",
  "output": "3\n"
}
```

**成功响应**

```json
{
  "code": 0,
  "message": "ok",
  "data": {
    "id": "846201937552",
    "ordinal": 3,
    "inputBytes": 4,
    "outputBytes": 2,
    "createdAt": "2026-10-30T11:20:00"
  }
}
```

编号自动取“当前最大编号 + 1”；单题最多 100 条（默认），超出返回 `3005`。仅 `DRAFT` 可追加，非草稿返回 `409 + 3006`。

### 8.4 覆盖全部测试数据

`PUT /api/v1/problems/{problemId}/testcases` ｜ 作者/管理员

请求体是数组，**数组顺序就是编号顺序**：

```json
[
  { "input": "1 2\n", "output": "3\n" },
  { "input": "100 -50\n", "output": "50\n" }
]
```

- 会替换该题原来的全部测试数据，为每条数据生成新的 `id`（响应中为十进制字符串）和 bundle，`ordinal` 从 1 重新排。
- 传 `[]` 表示清空；清空后该题提交代码、作者提交审核或管理员设为 `PUBLISHED` 均会校验至少 1 条测试点并按原逻辑返回 `3003`；交互题在提交审核或管理员设为 `PUBLISHED` 时通过测试点校验后还会校验交互器非空，否则返回 `400 + 3007`（`3003` 优先）。
- 单次请求默认最多 100 条（由 `ioj.problem.max-testcases` 配置）；每个元素的 `input`/`output` 都不得为 `null`。
- 单个 `input`/`output` 的 UTF-8 字节数不得超过 `ioj.problem.max-testcase-bytes`（默认值见部署文档 §3.1）。
- 仅 `DRAFT` 可调用，非草稿返回 `409 + 3006`。

**成功响应**（`200`，`code=0`，`data` 为替换后的列表；无数据时为 `[]`）：

```json
{
  "code": 0,
  "message": "ok",
  "data": [
    { "id": "846201937552", "ordinal": 1, "inputBytes": 4, "outputBytes": 2, "createdAt": "2026-10-30T11:20:00" }
  ]
}
```

字段含义同 8.1。

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 400 | `1001` | 数组元素缺少必填字段或类型不符合 |
| 400 | `1000` | 单条 `input`/`output` 字节数超限、非法 JSON、字段类型错误或路径参数不是整数 |
| 400 | `3005` | 数量超过 `ioj.problem.max-testcases` 上限 |
| 409 | `3006` | 题目当前不是 `DRAFT` |
| 401 / 403 / 404 | `1002` / `1003` / `3001` | 未登录 / 非作者或管理员 / 题目不存在 |

### 8.5 追加测试数据（ZIP 包）

`POST /api/v1/problems/{problemId}/testcases/archive` ｜ 作者/管理员

用 ZIP 压缩包批量追加测试数据，保留题目原有测试数据及其 `id`/`ordinal`。同步解析并提交，成功与否都以统一信封返回。

**请求**

`Content-Type: multipart/form-data`，文件部分名为 `file`，请求体不是 JSON。建议 `file` 部分的 `Content-Type` 为 `application/zip`；服务端按字节解析 ZIP，不依赖该部分声明的类型。

| 请求部分 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `file` | binary | 是 | ZIP 压缩包，必须符合下方的 ZIP 与 `testcases.json` 约束 |

```http
POST /api/v1/problems/123/testcases/archive
Content-Type: multipart/form-data; boundary=----ioj-boundary
Authorization: Bearer <token>

------ioj-boundary
Content-Disposition: form-data; name="file"; filename="testcases.zip"
Content-Type: application/zip

<ZIP 二进制数据>
------ioj-boundary--
```

**ZIP 与 `testcases.json` 约束**

- ZIP 根目录必须且只能有一个名为 `testcases.json` 的文件条目；拒绝额外条目、目录项、`./testcases.json`、子目录中的 `testcases.json`、重名或重复条目（包括 `.DS_Store`、`__MACOSX/`）。
- 拒绝空 ZIP、非 ZIP、损坏/截断/CRC 不匹配/加密条目以及缺少有效 EOCD 的文件。
- ZIP 压缩包实际字节数不得超过 `ioj.problem.max-testcase-archive-bytes`（默认 1 GiB，`1073741824` 字节）；`testcases.json` 解压后的实际字节数不得超过 `ioj.problem.max-testcase-json-bytes`（默认 1 GiB，`1073741824` 字节），不能只信任 ZIP 头声明的大小。
- `testcases.json` 必须是 UTF-8 编码，允许文件开头带 UTF-8 BOM，拒绝非法 UTF-8 序列。
- 顶层必须是 JSON 数组，空数组 `[]` 合法；每个元素必须是 JSON 对象。
- 每个元素的 `input` 和 `output` 都必须存在且为非 `null` 的 JSON 字符串，可为空字符串；字段顺序任意（`output` 可在 `input` 前），未知字段忽略；同一元素内重复出现 `input` 或 `output` 字段返回 `1001`。
- 单条 `input`/`output` 按解码后的 UTF-8 字节数分别检查，不得超过 `ioj.problem.max-testcase-bytes`（默认 32 MiB，`33554432` 字节）。
- `testcases.json` 为空、非法 UTF-8、JSON 语法错误（如尾随逗号、注释、数组后多余内容）、顶层不是数组、元素不是对象、字段类型不是字符串等返回 `400` + `1000`。
- 追加后的测试点总数不得超过 `ioj.problem.max-testcases`（默认 100 条），超过返回 `400` + `3005`。

**成功响应**

```json
{
  "code": 0,
  "message": "ok",
  "data": [
    {
      "id": "482910375621",
      "ordinal": 1,
      "inputBytes": 4,
      "outputBytes": 2,
      "createdAt": "2026-10-30T11:18:05"
    },
    {
      "id": "730192846554",
      "ordinal": 2,
      "inputBytes": 8,
      "outputBytes": 3,
      "createdAt": "2026-10-30T11:20:00"
    }
  ]
}
```

`data` 为提交后该题全部测试点的完整摘要快照，按 `ordinal` 升序，字段含义同 8.1（不返回测试点内容）。`POST` 追加保留已有条目的 `id`/`ordinal`/`createdAt`，新条目从当前最大 `ordinal + 1` 开始分配（保留删除造成的空位）；上传空数组 `[]` 是无操作，返回当前摘要列表。

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 400 | `1000` | 缺少或空的 `file` 部分；ZIP 为空/损坏/加密/截断/CRC 错误/包含额外条目或目录/重复条目；ZIP、`testcases.json` 解压后或单条 `input`/`output` 超过大小上限；`testcases.json` 为空或不是合法 UTF-8；JSON 语法错误、尾随逗号、注释、数组后多余内容、顶层不是数组、元素不是对象、字段类型不是字符串；路径参数非整数；multipart 解析失败或上传超过 Spring multipart 限制 |
| 400 | `1001` | 元素缺少 `input` 或 `output`、值为 `null`、`input`/`output` 字段重复 |
| 400 | `3005` | 追加后的测试点总数超过 `ioj.problem.max-testcases` |
| 409 | `3006` | 题目当前不是 `DRAFT` |
| 401 | `1002` | 未登录或 token 失效 |
| 403 | `1003` | 已登录但不是题目作者，也不是管理员 |
| 404 | `3001` | 题目不存在 |
| 415 | `1000` | `Content-Type` 不是 `multipart/form-data` |
| 405 | `1000` | 请求方法不支持 |

**行为说明**

- 同步解析并提交，不产生异步任务；全部校验成功后才会写入测试点。任一校验或提交失败都不会改变原有测试点，失败/完成后 staging 文件会被清理。
- 解析阶段不持有题目写锁；提交阶段在题目写锁内重新检查数量上限、分配 `ordinal` 和去重后的随机正 `Long` `id`（响应中为十进制字符串）、移动 bundle 并原子替换 `manifest.json`。同一题目的导入提交由写锁串行化：并发 `POST` 追加不丢数据，并发 `PUT` 后提交者覆盖先提交者（最后写入生效）。
- 并发导入由 `ioj.problem.max-testcase-import-concurrency`（默认 2）限制；超出同时解析上限的请求等待许可，不返回 `429`。
- 不幂等：重复 `POST` 会重复追加测试点；网络超时后重试前应先通过 `GET /testcases` 确认。
- 原有 JSON 的 `POST` / `PUT /testcases` 接口行为不变。
- 若部署在反向代理之后，代理请求体上限或超时不足时可能先返回没有统一信封的 `413` 或代理错误，见 [部署与运维 §5](../../server/04-deployment.md#5-nginx-反向代理)。

### 8.6 覆盖全部测试数据（ZIP 包）

`PUT /api/v1/problems/{problemId}/testcases/archive` ｜ 作者/管理员

用 ZIP 压缩包全量替换该题测试数据。请求格式、ZIP 与 `testcases.json` 校验规则、大小限制和同步/原子提交行为与 8.5 相同（`Content-Type: multipart/form-data`，文件部分名为 `file`），区别在于替换语义。

**请求**

```http
PUT /api/v1/problems/123/testcases/archive
Content-Type: multipart/form-data; boundary=----ioj-boundary
Authorization: Bearer <token>

------ioj-boundary
Content-Disposition: form-data; name="file"; filename="testcases.zip"
Content-Type: application/zip

<ZIP 二进制数据>
------ioj-boundary--
```

**成功响应**

`200` + 统一信封，`data` 为替换后该题全部测试点摘要列表，按 `ordinal` 升序，字段含义同 8.1；示例同 8.5。替换会删除原有测试点及其旧 bundle，为每条新数据重新生成 `id`（响应中为十进制字符串）、bundle 和 `createdAt`，`ordinal` 重置为 `1..N`。

**空数组语义**

- 上传 `[]` 会清空该题全部测试点，返回 `data: []`；之后提交代码、作者提交审核或管理员设为 `PUBLISHED` 均会校验至少 1 条测试点并按原逻辑返回 `400 + 3003`；交互题提交审核/管理员发布在通过测试点校验后还需非空交互器，否则返回 `400 + 3007`（测试点校验优先）。
- 替换后的数量同样受 `ioj.problem.max-testcases`（默认 100 条）限制，超过返回 `400` + `3005`。

**失败情况**

与 8.5 相同；包括 `400` + `1000`（ZIP/JSON/大小/格式错误）、`400` + `1001`（字段缺失、`null` 或重复）、`400` + `3005`（替换后数量超过 `ioj.problem.max-testcases`）、`409` + `3006`（题目不是 `DRAFT`）、`401` + `1002`、`403` + `1003`、`404` + `3001`、`415` + `1000`（非 multipart）和 `405` + `1000`（方法不支持）。

**行为说明**

- 同步解析并原子提交：解析阶段不持有题目写锁，全部校验通过后在题目写锁内移动新 bundle 并原子替换 `manifest.json`，再删除旧 bundle；失败时原测试数据保持不变并清理 staging。
- 并发 `PUT` 后提交者覆盖先提交者（最后写入生效）；导入并发限制、staging 清理、代理 `413` 提示和不修改原有 JSON 接口的说明同 8.5。
- 每次 `PUT` 都会替换全部测试点并重新生成 `id`（仍为十进制字符串）、bundle 和 `createdAt`，不能把“内容相同”作为幂等重试依据；网络超时后重试前应先查询确认。

### 8.7 删除一条测试数据

`DELETE /api/v1/problems/{problemId}/testcases/{testcaseId}` ｜ 作者/管理员

| 路径参数 | 类型 | 说明 |
| --- | --- | --- |
| `testcaseId` | string | 测试数据 id 的十进制字符串；解析与失败规则同 8.2 |

**成功响应**

```json
{
  "code": 0,
  "message": "ok",
  "data": null
}
```

删除后其他数据的编号保持不变；不会自动重排。

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 400 | `1000` | 路径参数 `testcaseId` 无法解析为 `long`（非十进制数字串或超出 `long` 范围） |
| 404 | `3004` | 测试数据不存在或不属于该题 |
| 409 | `3006` | 题目当前不是 `DRAFT` |

## 相关文档

- [前端 API 索引](README.md)
- [统一题库与参考数据](02-catalog.md)
- [提交与评测](04-submissions.md)
- [自定义判题器](../../server/08-special-judge.md)
