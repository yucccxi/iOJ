# 提交与评测

本文说明提交代码、提交列表、提交详情、实时评测进度接口，以及评测状态与逐测试点结果的可见性，读者为前端与外部调用方。判题机的调度与沙箱细节见 [判题设计](../../server/03-judge.md)。

> 返回目录：[前端 API 索引](README.md)

## 1. 提交代码

`POST /api/v1/submissions` ｜ 需要登录

题目可见性与提交权限：`DRAFT` / `PENDING_REVIEW` 仅题目作者和管理员可提交（管理员可提交别人的草稿或待审核题）；`PUBLISHED` 所有登录用户可提交。任意状态题目没有测试点时返回 `400 + 3003`。

**请求体**

| 字段 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `problemId` | integer | 是 | — | 题目 id |
| `language` | string | 是 | — | 语言代码，必须取自 `GET /meta/languages` 的 `code` |
| `code` | string | 是 | — | 源代码，不得为空白；长度上限由 `ioj.submission.max-code-length` 配置（默认值见部署文档 §3.1），按 Java `String.length()` 统计（UTF-16 code unit） |

```json
{
  "problemId": 12,
  "language": "JAVA",
  "code": "import java.util.Scanner;\n\npublic class Main {\n    public static void main(String[] args) {\n        Scanner in = new Scanner(System.in);\n        System.out.println(in.nextLong() + in.nextLong());\n    }\n}\n"
}
```

**成功响应**

```json
{
  "code": 0,
  "message": "ok",
  "data": {
    "id": 500,
    "problemId": 12,
    "problemTitle": "A+B Problem",
    "userId": 12,
    "userNickname": "Alice",
    "language": "JAVA",
    "code": "import java.util.Scanner;\n ... \n}\n",
    "status": "PENDING",
    "timeUsedMs": null,
    "memoryUsedKb": null,
    "compileMessage": null,
    "judgeMessage": null,
    "createdAt": "2026-10-30T11:18:05",
    "judgedAt": null,
    "cases": []
  }
}
```

字段含义同第 3 节。提交成功后，仅当提交时题目状态为 `PUBLISHED` 才使题目的 `submit_count` 立即 +1（`DRAFT` / `PENDING_REVIEW` 期间的测试提交仍创建提交并异步评测，但不增加 `submitCount`）；校验失败或被限流拒绝的请求不会创建提交，也不会增加 `submitCount`。评测异步进行。

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 404 | `3001` | 题目不存在 |
| 403 | `3002` | 题目为 `DRAFT` / `PENDING_REVIEW`（未发布），且当前用户不是作者或管理员 |
| 400 | `3003` | 题目还没有测试数据（任意状态，通过题目权限校验后校验） |
| 400 | `4002` | 语言枚举合法但服务端未启用 |
| 400 | `4003` | 代码长度超过配置上限 |
| 400 | `1001` | `problemId` / `language` 缺失，或 `code` 为空白 |
| 400 | `1000` | `language` 不是合法枚举，请求体不是合法 JSON，或 `problemId` / `code` 等字段类型错误 |
| 401 | `1002` | 未登录或 token 失效 |
| 429 | `1006` | 同一登录用户距上次成功提交未满最小间隔（管理员不受限；默认值见部署文档 §3.1） |

**行为说明**

- 评测是异步的：接口返回只代表“已提交成功”。实时逐点进度请轮询 `GET /submissions/progress`；终态后再调用详情接口获取完整详情。
- 主服务器只负责任务调度：没有在线 Agent 时，提交会保持 `PENDING`，不会在 server 上本地执行。
- 统计计数只在题目为 `PUBLISHED` 时更新：
  - `submit_count`：提交时按题目当前状态判断，仅题目当前为 `PUBLISHED` 才 +1；`DRAFT` / `PENDING_REVIEW` 的测试提交不增加 `submit_count`；校验失败或被限流拒绝也不增加。
  - `accepted_count`：判题结果回传并落库后，仅当题目当前存在且状态为 `PUBLISHED` 才 +1（服务端条件更新 `WHERE id = ? AND status = 'PUBLISHED'`），否则跳过；结果与逐测试点数据仍正常保存，提交详情照常返回。
  - 异步边界：`DRAFT` / `PENDING_REVIEW` 期间的提交在题目后来变为 `PUBLISHED` 后才判完 AC 时会计入 `accepted_count`；`PUBLISHED` 期间的提交在题目转回非 `PUBLISHED` 后才判完 AC 时不会计入。移动题目状态不修改历史提交记录和已有计数。
- 普通登录用户按 `userId` 限制最小提交间隔，由 `ioj.submission.rate-limit.enabled` 和 `ioj.submission.rate-limit.min-interval-seconds` 控制（默认值见部署文档 §3.1）；`enabled=false` 或间隔 `<= 0` 时不限制。管理员不受限，也不写入限流状态。
- 业务校验失败的请求不占限流配额也不刷新冷却时间；业务校验通过、进入创建流程的请求会记录限流时间（即使后续数据库写入失败也可能占用冷却）。被限流拒绝的请求不写数据库、不增加 `submitCount`，也不延长冷却时间。超限返回 `429` + `1006`，`message` 为“提交过于频繁，请 X 秒后再试”，当前不返回 `Retry-After` 响应头；前端应按等待秒数提示，避免自动重试。
- 提交接口不幂等：成功放行的重复提交仍会创建多条记录（例如间隔结束后的重复提交或管理员重复提交），前端必须做提交按钮防重复。
- 限流状态只保存在主服务器内存中，重启后清零；配置见 [部署与运维 §3](../../server/04-deployment.md#3-配置项)。
- 详情接口对所有调用方返回代码和判题信息，见第 3 节；progress 接口同样公开逐点结果，见第 4 节。

## 2. 提交列表

`GET /api/v1/submissions` ｜ 公开

用于题目页“最近提交”、个人主页提交记录和评测排队查询。列表不返回代码和逐点结果。

**查询参数**（都可选，条件之间是“且”关系；按提交 id 倒序）

| 参数 | 类型 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `problemId` | integer | 否 | — | 只看某道题 |
| `userId` | integer | 否 | — | 只看某个用户 |
| `status` | string | 否 | — | 只看某个状态，例如 `ACCEPTED`、`PENDING`；非法值返回 `1000` |
| `page` / `size` | integer | 否 | `1` / `20` | 分页 |

**成功响应**

```json
{
  "code": 0,
  "message": "ok",
  "data": {
    "items": [
      {
        "id": 500,
        "problemId": 12,
        "problemTitle": "A+B Problem",
        "userId": 12,
        "userNickname": "Alice",
        "language": "JAVA",
        "status": "ACCEPTED",
        "timeUsedMs": 46,
        "memoryUsedKb": 33116,
        "createdAt": "2026-10-30T11:18:05"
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
| `data.items[].id` | integer | 提交 id，用于查询详情 |
| `data.items[].problemId` / `problemTitle` | integer / string | 题目 id / 标题 |
| `data.items[].userId` / `userNickname` | integer / string | 提交者 id / 当前昵称 |
| `data.items[].language` | string | 提交语言 |
| `data.items[].status` | string | 结果状态 |
| `data.items[].timeUsedMs` / `memoryUsedKb` | integer / null | 最大耗时（毫秒）/ 内存峰值（KB） |
| `data.items[].createdAt` | string | 提交时间 |

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 400 | `1000` | `status` 不是合法枚举；分页/筛选参数类型错误 |

**行为说明**

- 该接口不校验题目是否已发布：用 `?problemId={id}` 查询 `DRAFT` / `PENDING_REVIEW` 等非 `PUBLISHED` 题目的提交，也可能返回提交摘要和 `problemTitle`。未发布题目的“不可见”只约束题面详情。
- 题目被删除时，其提交会级联删除，列表里不会出现“题目已删除”的记录。
- 列表永远不返回 `code`、`compileMessage`、`judgeMessage` 或 `cases`。

## 3. 提交详情

`GET /api/v1/submissions/{id}` ｜ 公开，返回代码与判题信息

| 路径参数 | 类型 | 说明 |
| --- | --- | --- |
| `id` | integer | 提交 id |

**可见性**

该接口不按身份隐藏任何字段：匿名用户、其他登录用户、提交者、题目作者和管理员看到相同响应。

**成功响应**

```json
{
  "code": 0,
  "message": "ok",
  "data": {
    "id": 500,
    "problemId": 12,
    "problemTitle": "A+B Problem",
    "userId": 12,
    "userNickname": "Alice",
    "language": "JAVA",
    "code": "import java.util.Scanner;\n ... \n}\n",
    "status": "ACCEPTED",
    "timeUsedMs": 46,
    "memoryUsedKb": 33116,
    "compileMessage": null,
    "judgeMessage": "congratulations!",
    "createdAt": "2026-10-30T11:18:05",
    "judgedAt": "2026-10-30T11:18:06",
    "cases": [
      {
        "ordinal": 1,
        "status": "ACCEPTED",
        "timeUsedMs": 44,
        "memoryUsedKb": 33116,
        "message": "congratulations!"
      },
      {
        "ordinal": 2,
        "status": "ACCEPTED",
        "timeUsedMs": 46,
        "memoryUsedKb": 31060,
        "message": "congratulations!"
      }
    ]
  }
}
```

**字段含义**

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `data.id` | integer | 提交 id |
| `data.problemId` / `problemTitle` | integer / string | 题目 id / 标题；题目删除时提交记录按外键级联删除 |
| `data.userId` / `userNickname` | integer / string | 提交者 id / 当前昵称；当前没有用户注销接口 |
| `data.language` | string | 提交语言 |
| `data.code` | string / null | 源代码；当前总是返回。保留 `null` 以兼容将来的用户代码隐私设置 |
| `data.status` | string | 总状态，见第 5 节 |
| `data.timeUsedMs` | integer / null | 已执行测试点的最大耗时（毫秒）；未开始、编译错误、CHECKER/SYSTEM 错误时可能为 `null`；交互题只统计选手进程 meta，不统计交互器 |
| `data.memoryUsedKb` | integer / null | 内存峰值（KB）；引擎无法统计时为 `null`；交互题只统计选手进程 meta |
| `data.compileMessage` | string / null | 编译器输出，只有 `COMPILATION_ERROR` 时有值；编译超时为 `Compile Time Exceeded` |
| `data.judgeMessage` | string / null | 整体结果说明：正常终态为最后一条 `cases[].message`（可能为 `null`，AC 也可能有值；交互题可能来自交互器 stdout 或选手异常固定文案）；`SYSTEM_ERROR` 和判题器/交互器编译或准备失败为顶层错误说明；编译错误为 `null` |
| `data.createdAt` / `judgedAt` | string / null | 提交时间 / 评测完成时间；未完成时 `judgedAt=null` |
| `data.cases` | array | 逐测试点结果；编译错误、系统错误或判题器/交互器准备失败时为 `[]` |

`cases` 每一项：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `ordinal` | integer | 对应测试数据编号，从 1 开始 |
| `status` | string | 该测试点结果 |
| `timeUsedMs` | integer / null | 该测试点耗时 |
| `memoryUsedKb` | integer / null | 该测试点内存峰值（KB） |
| `message` | string / null | 该测试点结果说明，最多 1024 字符；AC 也可能有值；交互题选手 RE 使用固定文案且不返回 stderr |

内置比较器：AC 为 `congratulations!`；WA 为 `Wrong answer at token N: contestant output: <实际>, expected: <期望>`，空 token 显示 `<empty>`，缺失 token 显示 `<missing>`，可能包含首个不一致的期望 token（单个 token 超过 200 字符会截断并加 `...`）。运行阶段异常：TLE/MLE/OLE 为固定英文文案；RE 为 stderr 或信号说明，无 stderr 且无信号时为 `Non-zero exit code`。自定义 checker：取 exit 0/1/2 的 stdout（stdout 会去除首尾空白并按 1024 字符截断）；exit 2 无输出时为 `Presentation Error`，exit 0/1 无输出时为 `null`；其他退出码或运行错误使用 stderr 或固定说明。

交互题：交互器退出码 `0/1/2` 的 stdout 处理与自定义 checker 一致（含 `Presentation Error` 和 `null` 回退，并按 `ioj.judge.interactor.message-limit-bytes` 截断，默认 1024 字符）；交互器故障（编译/准备失败、超时、OOM、崩溃/信号、非法退出码、交互器向选手输出超限）统一返回 `CHECKER_ERROR`，诊断取交互器 stderr 或固定说明；交互器编译/准备失败时 `cases=[]`，只有顶层 `judgeMessage`。交互器退出 `1`/`2` 判 `WRONG_ANSWER`，且优先于选手后续崩溃、TLE、MLE、OLE，后续异常不得覆盖；交互器退出 `0` 后还要求选手正常退出 `0` 且无异常才 `ACCEPTED`，否则按选手异常状态报告（AC 后宽限期满被终止按 TLE），此时消息为选手异常固定文案而非交互器 stdout。交互器尚未判定前选手先异常，则按选手状态报告并终止交互器。交互题选手 TLE/MLE/OLE 使用固定英文文案，RE 固定为 `Killed by signal`（有终止信号）或 `Non-zero exit code`（非零退出），**不会返回选手 stderr**（stderr 仅内部诊断，不进入公开消息）；选手 stdout 输出超限为 `OUTPUT_LIMIT_EXCEEDED`，交互器向选手输出超限为 `CHECKER_ERROR`；耗时/内存只统计选手进程 meta，不统计交互器。

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 400 | `1000` | 路径参数 `id` 不是整数 |
| 404 | `4001` | 提交记录不存在 |

**行为说明**

- 评测遇到第一个未通过的测试点就停止，所以 `cases` 可能少于测试点总数；答案错误时通常只有一条 `WRONG_ANSWER`。
- 不同引擎的 `message` 文案可能不同（英文固定文案、token 错误说明、checker 或交互器输出/诊断），前端只做展示/折叠，不得解析。
- `judgeMessage` 非 `null` 不代表提交失败，AC 也可能有值；判断结果以 `status` 为准。
- 详情接口不按身份、不按题目可见性隐藏任何字段；代码、编译信息、判题信息和逐点结果对所有调用方公开，包括匿名用户和 `DRAFT` / `PENDING_REVIEW` 题目的提交。题目不可见只约束 `GET /problems/{id}` 的题面详情。

## 4. 实时评测进度

`GET /api/v1/submissions/progress?ids=500,501` ｜ 公开

批量读取内存中的评测进度，用于在判题过程中实时显示已完成的测试点。接口**只读内存，不访问数据库**；不在 active / completed / pending 内存结构中的 id 不会出现在 `items` 中。

**查询参数**

| 参数 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `ids` | integer[] | 否 | 提交 id，逗号分隔或重复 query 参数；去重后最多 100 个。缺失或空值返回 `items=[]` |

**成功响应**

```json
{
  "code": 0,
  "message": "ok",
  "data": {
    "items": [
      {
        "submissionId": 500,
        "status": "JUDGING",
        "executedCases": 2,
        "totalCases": 10,
        "timeUsedMs": 12,
        "memoryUsedKb": 2048,
        "cases": [
          {
            "ordinal": 1,
            "status": "ACCEPTED",
            "timeUsedMs": 3,
            "memoryUsedKb": 2048,
            "message": "congratulations!"
          },
          {
            "ordinal": 2,
            "status": "ACCEPTED",
            "timeUsedMs": 12,
            "memoryUsedKb": 2048,
            "message": "congratulations!"
          }
        ],
        "updatedAt": "2026-12-11T21:00:02"
      }
    ]
  }
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `data.items[].submissionId` | integer | 提交 id |
| `data.items[].status` | string | `PENDING` / `JUDGING` / 终态 |
| `data.items[].executedCases` | integer | 已完成的测试点数 |
| `data.items[].totalCases` | integer / null | 本次任务测试点总数；active 和 completed 有值，PENDING 为 `null` |
| `data.items[].timeUsedMs` / `memoryUsedKb` | integer / null | 当前进度；active 取已完成测试点的最大值，completed 取终态结果；未知时为 `null` |
| `data.items[].cases` | array | 已完成的逐点结果，按 `ordinal` 升序；PENDING 为 `[]`；每项含 `ordinal/status/timeUsedMs/memoryUsedKb/message`，消息规则与详情 §3 相同（交互题不公开选手 stderr）；对所有调用方公开 |
| `data.items[].updatedAt` | string / null | active 为任务下发/最近一次进度时间；completed 为 `completedAt`；PENDING 为 `null` |

**失败情况**

| HTTP | 错误码 | 触发条件 |
| --- | --- | --- |
| 400 | `1000` | 去重后 id 超过 100 个；参数类型错误 |

**行为说明**：

- 公开接口，无需登录；携带无效 token 也按匿名处理，不返回 `401`。
- 只读内存，零数据库查询；不要用该接口判断提交是否存在。
- 不在 active/completed/pending 内存中的 id 不返回，不会让整批失败。
- 已完成提交在内存保留 60 秒（配置键 `ioj.judge.dispatch.completed-progress-retention-ms`，默认值见部署文档 §3.1），由 `progress-cleanup-interval-ms`（默认 10 秒）周期清理，最长约 70 秒后从 `items` 消失；前端应停止 progress 轮询并改用详情接口。
- 任务被重排后，active 进度删除，id 回到 pending queue；下一次轮询可能看到 `PENDING`，若已重新领取则可能直接变为 `JUDGING`，短暂不在 `items` 中也属正常。
- 响应带 `Cache-Control: no-store`。
- 详情接口和 progress 都公开 `cases`。区别是：progress 只读内存，不返回代码、`compileMessage` 和顶层 `judgeMessage`；completed 条目保留期约 1 分钟（最长约 70 秒）。交互题的逐点消息同样公开，但交互题选手 stderr 永不进入公开消息。

## 5. 评测状态

| `status` | 含义 | 是否终态 |
| --- | --- | --- |
| `PENDING` | 已提交，等待在线 Agent；Agent 不在线时保持此状态 | 否 |
| `JUDGING` | 已通过 WebSocket 下发给 Agent，主服务器内存中持有租约 | 否 |
| `ACCEPTED` | 全部测试点通过；交互题还要求交互器退出 `0` 且选手正常退出 `0`（无 TLE/MLE/OLE/RE） | 是 |
| `WRONG_ANSWER` | 输出与期望不一致、判题器返回 1/2，或交互器返回 1/2；交互器判决优先于选手后续异常，不被覆盖 | 是 |
| `TIME_LIMIT_EXCEEDED` | 超过 CPU/墙钟限制；交互题选手侧异常使用固定文案 | 是 |
| `MEMORY_LIMIT_EXCEEDED` | cgroup OOM 或内存超限；交互题选手侧异常使用固定文案 | 是 |
| `OUTPUT_LIMIT_EXCEEDED` | 输出内容过大；交互题仅指选手 stdout 向交互器转发超限（交互器输出超限为 `CHECKER_ERROR`） | 是 |
| `RUNTIME_ERROR` | 非零退出码或被信号终止；交互题选手固定文案 `Killed by signal` / `Non-zero exit code`，不返回选手 stderr | 是 |
| `COMPILATION_ERROR` | 编译失败或编译超时 | 是 |
| `CHECKER_ERROR` | 题目自带判题器或交互器编译/准备失败、超时、OOM、崩溃/信号、非法退出码或交互器输出超限；系统侧问题 | 是 |
| `SYSTEM_ERROR` | 题目/测试点/语言/沙箱/租约异常；交互题双 box/沙箱基础设施失败也归入此状态；断线重排达到最大尝试次数、启动恢复超次数也归入此状态 | 是 |

交互题特殊规则：交互器退出 `1`/`2` 为 `WRONG_ANSWER` 且不会被选手后续崩溃/TLE/MLE/OLE 覆盖；交互器退出 `0` 后仍需选手正常退出 `0` 才 `ACCEPTED`；交互器故障统一 `CHECKER_ERROR`；交互题选手 stderr 只用于内部诊断，不进入提交详情、progress 或任何公开消息。

> progress 的 `PENDING/JUDGING` 来自内存队列/active registry，终态来自 completed cache（默认保留 60 秒，周期清理最长约 70 秒）；提交详情、列表和按状态筛选始终以数据库为准。

服务端不再返回 `statusText`；状态中文文案由前端按 `status` 自行映射。

建议配色：`ACCEPTED` 绿色；`WRONG_ANSWER` / `TIME_LIMIT_EXCEEDED` / `MEMORY_LIMIT_EXCEEDED` / `OUTPUT_LIMIT_EXCEEDED` / `RUNTIME_ERROR` / `COMPILATION_ERROR` 红色；`PENDING` / `JUDGING` 灰色；`CHECKER_ERROR` / `SYSTEM_ERROR` 橙色并提示稍后重试。

## 6. 轮询评测结果

```js
const BASE = "http://localhost:8080/api/v1";

async function waitForJudge(id, token, onUpdate) {
  for (let i = 0; i < 120; i += 1) {
    const body = await fetch(`${BASE}/submissions/progress?ids=${id}`).then((r) => r.json());
    const item = body.data.items.find((entry) => entry.submissionId === id);

    if (item) {
      onUpdate?.(item);
      if (!["PENDING", "JUDGING"].includes(item.status)) {
        return fetch(`${BASE}/submissions/${id}`, {
          headers: token ? { Authorization: `Bearer ${token}` } : {},
        }).then((r) => r.json()).then((r) => r.data);
      }
    }

    await new Promise((resolve) => setTimeout(resolve, 800));
  }
  throw new Error("评测时间较长，请稍后到“我的提交”查看");
}
```

轮询建议：

- 每 500-1000 ms 调 `GET /submissions/progress?ids=...`；可一次传多个 id（去重后最多 100 个），不要逐条轮询。
- 只轮询仍处于 `PENDING` / `JUDGING` 的 id；item 进入终态后停止该 id 的 progress 轮询，再调详情接口拿代码、编译信息和最终 `cases`。
- id 暂时不在 `items` 中不代表提交不存在或失败：新提交可能尚未入队，已完成且超过保留期（默认约 1 分钟、最长约 70 秒）的 id 也会消失。不要立即报错；超时后查详情接口确认。
- 不得并发轮询同一批 id；页面隐藏时暂停。
- 收到 `CHECKER_ERROR` / `SYSTEM_ERROR` 不得提示“代码错误”，必须提示评测侧问题并建议稍后重试。

## 相关文档

- [前端 API 索引](README.md)
- [题目与测试数据](03-problems.md)
- [判题设计](../../server/03-judge.md)
- [API 通用约定](../README.md)
