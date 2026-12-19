# 参考与排障

本文汇总前端最容易踩的字段、空值、状态和现象，读者为前端与外部调用方。完整枚举与错误码见 [API 通用约定](../README.md)，页面与接口对照见 [前端 API 索引](README.md#3-页面与接口对照)。

> 返回目录：[前端 API 索引](README.md)

## 1. 可能为 null 的字段

| 位置 | 字段 | 说明 |
| --- | --- | --- |
| 题目详情 | `inputFormat`、`outputFormat`、`hint` | 可能未填写，返回 `null` |
| 题目详情 | `samples[].explanation` | 可能未填写，返回 `null` |
| 题目详情 / 统一题库 / 我的题目 / 管理员审核列表 | `rating` | 未评分时返回 `-1`，不是 `null` |
| 题目详情 / 统一题库 / 我的题目 / 管理员审核列表 | `tags`、`samples`（详情） | 空数组 `[]`，不会是 `null` |
| 统一题库 | `code` | 本地题恒为 `null`；外部题无法推导题号时也可能为 `null` |
| 统一题库 | `time` | 本地题恒为 `null`；外部题 clist 未提供时间时也可能为 `null` |
| 统一题库 | `url` | 本地题恒为 `null`；外部题非空 |
| 统一题库 | `authorId` / `authorNickname` | 外部题恒为 `null`；本地题非空 |
| 提交详情 | `code` | 接口仍标记为 nullable；当前总是返回，保留 `null` 以兼容将来的用户代码隐私设置 |
| 提交列表 | `timeUsedMs` / `memoryUsedKb` | 该次评测未提供统计时可能为 `null` |
| 提交详情 | `compileMessage` | 只有编译错误时有值 |
| 提交详情 | `judgeMessage` | 正常终态为最后一条 `cases[].message`（AC 也可能为 `congratulations!`；自定义 checker 的 AC 无输出时为 `null`；交互题可能为交互器 stdout 或选手异常固定文案）；任务级 `SYSTEM_ERROR`、判题器/交互器编译或准备失败时为系统/`CHECKER_ERROR` 说明；单测试点 `SYSTEM_ERROR` 时可能取到该点 `message`（可能为 `null`）；编译错误为 `null`。非 `null` 不代表失败 |
| 提交详情 | `timeUsedMs` | 尚未开始评测、编译错误、系统错误、判题器/交互器准备失败时可能为 `null`；交互题只统计选手进程 meta，不包含交互器 |
| 提交详情 | `memoryUsedKb` | 该次评测未提供内存统计时为 `null`；交互题只统计选手进程 meta |
| 提交详情 | `judgedAt` | 尚未评测完成时为 `null` |
| 提交详情 | `cases` | 编译错误、任务级系统错误、判题器/交互器准备失败时为 `[]`；逐测试点执行阶段 `SYSTEM_ERROR` 时 `cases` 仍包含该测试点 |
| 提交详情 | `cases[].memoryUsedKb` | 该测试点没有内存统计时为 `null`；交互题只统计选手进程 |
| 提交详情 | `cases[].message` | 内置比较器 AC 为 `congratulations!`，WA 为首个 token 错误说明（可能包含首个期望 token）；自定义 checker 取 0/1/2 的 stdout，exit 2 空输出为 `Presentation Error`，exit 0/1 空输出为 `null`；交互题交互器 0/1/2 规则相同，交互器故障为 `CHECKER_ERROR`；交互题选手 TLE/MLE/OLE 为固定英文文案，RE 固定 `Killed by signal`/`Non-zero exit code`，不返回选手 stderr |
| 提交进度 | `totalCases` | PENDING 时为 `null`；active/completed 有值 |
| 提交进度 | `timeUsedMs` / `memoryUsedKb` | 尚无已完成测试点或结果未提供时为 `null` |
| 提交进度 | `updatedAt` | PENDING 时为 `null`；active 为最近进度时间，completed 为完成时间 |
| 提交进度 / 提交进度逐点 `cases[]` | `cases` / `cases[].timeUsedMs`、`memoryUsedKb`、`message` | `cases` PENDING 时为 `[]`，不会为 `null`；逐点耗时/内存/说明未提供时为 `null` |
| 提交进度 | `items` 中的条目 | 不在 active/completed/pending 内存中的 id 直接不出现，不会返回 `null` 项 |
| 列表 | `items` | 无数据或页码超出范围时为 `[]`，此时 `total` 可能不为 0 |
| 管理后台判题 Key | `expiresAt`、`lastUsedAt` | 不过期或尚未使用时为 `null` |
| 管理后台判题节点 | `hostname`、`version`、`isolateVersion` | Agent 未上报时可能为 `null` |
| 管理后台判题节点 | `lastHeartbeatAt` | 正常 `hello` 注册时写入；仅历史数据或直接写库异常数据可能为 `null` |

> 数值字段为 `null` 时建议统一显示为 `-`，不得直接渲染 `null`。`rating` 是例外：接口已经归一化为 `-1`，前端可以直接展示“未评分”。

## 2. 状态与可见性补充

- `solved` 为 `false` 可能是未登录，也可能确实没通过；先判断登录态。
- 提交列表/详情、progress 的公开字段与未发布题目的可见性规则见 [API 通用约定 §7](../README.md#7-可见性与权限)；`GET /problems/{id}` 对 `DRAFT` / `PENDING_REVIEW` 题目仅作者/管理员可见，其他调用方返回 `403 + 3002`，这是题目不可见（尚未发布），不是账号无权限。
- `CHECKER_ERROR` 是题目自带判题器或交互器的问题（编译/准备失败、超时、崩溃、非法退出码、交互器输出超限等），不是选手代码错误；`SYSTEM_ERROR` 是评测环境问题，两者都应提示稍后重试或联系出题者。交互题选手 stderr 不会进入公开消息。
- 管理员用户列表不返回邮箱和封禁状态；不得用 `role` 推断封禁状态。

## 3. 常见现象与处理

| 现象 | 原因 | 前端处理 |
| --- | --- | --- |
| 打开题目返回 `403` + `3002` | 题目仍为 `DRAFT` / `PENDING_REVIEW`，且当前用户不是作者或管理员 | 提示“题目尚未发布或不可见”，不得显示“无权限” |
| 提交返回 `400` + `3003` | 题目还没有测试数据（提交代码或提交审核都校验） | 提交按钮置灰，提示等待作者补充测试点 |
| 创建/上传题目后在题库看不到 | 新题一律创建为 `DRAFT`，仅作者和管理员可见，不进入统一题库 | 配置至少 1 条测试点后由作者调用 `PATCH /problems/{id}/status` 提交审核；`ioj.problem.auto-publish=false` 时还需管理员审核设为 `PUBLISHED`；以响应 `status` 为准 |
| 提交审核后立刻出现在题库/没有待审核 | `ioj.problem.auto-publish=true` 时提交审核直接变为 `PUBLISHED` | 正常行为，以 `PATCH /problems/{id}/status` 响应中的 `status` 为准，不得写死“提交审核→待审核” |
| 编辑/删除题目、写测试点、判题器或交互器返回 `409` + `3006` | 题目当前不是 `DRAFT` | 作者先调用 `PATCH /problems/{id}/status` 转回 `DRAFT`（管理员也可通过管理端点设置）再编辑；题目、测试点和源码只读查看仍按作者/管理员权限可用 |
| 创建/更新题目返回 `400` + `1001` / `400` + `1000` | `problemType` 缺失/为 `null`，或不是 `STANDARD` / `INTERACTIVE`；`PUT` 同样必须显式传 `problemType` | 表单始终带上 `problemType`；按响应 `message` 修正字段 |
| 上传 checker/interactor 或切换 `problemType` 返回 `409` + `1005` | 标准题上传非空交互器、交互题上传非空 checker，或切换类型时被切走类型的源码非空 | 先通过 `PUT /problems/{id}/interactor` 或 `PUT /problems/{id}/checker` 清空另一类源码，再切换或保存；清空操作不受互斥限制但需 `DRAFT` |
| 作者状态接口返回 `400` + `1000` / `400` + `1001` / `400` + `3003` / `400` + `3007` / `409` + `3006` | 目标状态非法（如 `PUBLISHED` / `HIDDEN`）、缺失/`null`；非 `DRAFT` 再次提交；测试点为 0；交互题缺非空交互器 | 作者只能传 `DRAFT` / `PENDING_REVIEW`；提交审核仅 `DRAFT` 且先校验至少 1 条测试点（`3003`），交互题再校验交互器（`3007`）；按响应中的实际 `status` 更新页面 |
| 管理员设置状态返回 `400` + `3003` / `400` + `3007` | 设为 `PUBLISHED` 时题目没有测试点，或 `INTERACTIVE` 题未配置非空交互器 | 先补充至少 1 条测试点；交互题再通过 `PUT /problems/{id}/interactor` 配置交互器后再发布（需 `DRAFT`） |
| 编辑题目后部分内容变空 | `PUT /problems/{id}` 是整体替换 | 表单提交时带上所有字段（含 `tagIds`、样例） |
| 上传题目返回 `1000` 且提示“标签不存在” | 标签是管理员维护的字典 | 先拉 `GET /meta/tags`，用返回的 `id` 组成 `tagIds` |
| 提交后一直 `PENDING` / `JUDGING` | 评测较慢、排队或 Agent 离线 | 用 progress 轮询 30-60 秒；id 从 progress 消失后改用详情接口确认；必要时检查管理后台节点 |
| 测试数据编号不连续 | 删除中间数据后不重排 | 正常现象，按编号展示 |
| 查看/删除测试点返回 `404` + `3004`（列表/详情中能看到该 id），或路径含无法解析的 id 时返回 `400` + `1000` | 客户端把测试点 `id` 当作 JSON 数字，或经 `Number()` / `parseInt` / `parseFloat` 转换，超过 JS 安全整数 `2^53 - 1` 的值丢失精度（或拼出非法数字串） | 把 `id` 当字符串原样保存、比较并拼接 URL，不做数值转换；重新生成 OpenAPI 类型；类型约定见 [题目与测试数据](03-problems.md#8-测试数据) |
| 提交显示 `CHECKER_ERROR` | 判题器或交互器编译/准备失败、超时、崩溃、非法退出码、交互器输出超限等 | 提示“评测机处理中，请稍后重试”，并通知出题者；交互题需检查交互器源码与故障诊断 |
| 怀疑编辑题目把判题器/交互器弄丢了 | `PUT /problems/{id}` 不会改判题器或交互器源码 | 分别用 `GET /problems/{id}/checker` / `GET /problems/{id}/interactor` 复核；两类源码均使用独立表单 |
| 注册返回 `400` + `2007` | 验证码错误/过期/已使用/输错超限 | 提示 `message`，恢复“重新获取验证码”按钮 |
| 注册返回 `429` + `2008` | 同邮箱冷却中或超出小时上限 | 冷却中按 `message` 提示（或使用上次成功响应缓存的 `resendAfterSeconds`）；小时上限超限时提示稍后再试，不能仅按 60 秒倒计时 |
| 点“获取验证码”返回 `503` + `2009` | SMTP 发送失败 | 提示稍后重试并通知维护者，不得提示“邮箱错误” |
| 找回密码返回 `404` + `2001` | 该邮箱没有账号 | 提示“该邮箱尚未注册”，给注册入口 |
| 重置密码返回 `400` + `2007` | 验证码错误/过期/已使用/用了注册码 | 提示 `message`，重新获取找回密码验证码 |
| 登录/发码返回 `400` + `2010` | 图形验证码错误、过期、已使用、超限或 purpose 不匹配 | 重新获取图形验证码 |
| 获取图形验证码返回 `429` + `1006` | 同一 IP 距上次成功签发未满最小间隔（`LOGIN` / `EMAIL_SENDING` 共用） | 按 `message` 中的等待秒数提示后再重试；规则见 [API 通用约定 §8.2](../README.md#82-限流) |
| 重置成功后刷新页面仍显示登录 | 浏览器还带着旧 token | 清除本地 token，用新密码重新登录 |
| token 过期后页面像“未登录” | 公开接口不会因 token 失效报错 | 请求 `/auth/me` 判断登录态，失败则引导登录 |
| 管理页看不到谁被封禁 | 用户列表不含封禁状态 | 与后端约定扩展字段后再实现 |
| 上传测试数据返回 `400` + `1000` | 单条 `input`/`output`（默认 32 MiB）、ZIP 包（默认 1 GiB）或解压后的 `testcases.json`（默认 1 GiB）超限；ZIP 为空/损坏/截断/CRC 错误/加密/含额外条目或目录；`testcases.json` 非合法 UTF-8、JSON 语法或类型错误；缺少/空 `file` 部分或 multipart 解析失败 | 按 `message` 区分具体原因；分别核对 `IOJ_PROBLEM_MAX_TESTCASE_BYTES`、`IOJ_PROBLEM_MAX_TESTCASE_ARCHIVE_BYTES`、`IOJ_PROBLEM_MAX_TESTCASE_JSON_BYTES`（默认值见 [部署与运维 §3.1](../../server/04-deployment.md#31-主服务器环境变量)）；检查 ZIP 只含根目录 `testcases.json` 且为合法 UTF-8 JSON；完整校验规则见 [题目与测试数据](03-problems.md#8-测试数据) |
| 上传测试数据返回 `400` + `1001` | `input`/`output` 缺失、为 `null`，或 ZIP 接口中 `input`/`output` 字段重复 | 修正 `testcases.json` 数组元素字段后重试 |
| 上传测试数据返回 `400` + `3005` | 测试点数量超过 `ioj.problem.max-testcases`（默认 100） | 调大 `IOJ_PROBLEM_MAX_TESTCASES` 或精简测试点 |
| 上传测试数据返回 `415` + `1000` | `Content-Type` 与接口不匹配 | ZIP 接口使用 `multipart/form-data`（文件部分名为 `file`）；JSON 接口使用 `application/json` |
| 上传测试数据返回 `413` | Nginx `client_max_body_size` 小于测试数据 ZIP 上限加 multipart 开销 | 调大 Nginx `client_max_body_size`（默认 1 GiB ZIP 至少按 1100m 配置）；该 413 由代理返回，没有服务统一信封 |
| 上传较大的测试数据超时或返回 `500` | 磁盘空间不足、JVM 堆不足或导入并发配置过高 | 检查上传临时目录、`${IOJ_TESTCASE_ROOT}` 及 `.staging` 空间；检查 `IOJ_PROBLEM_MAX_TESTCASE_IMPORT_CONCURRENCY`（默认 2）与 JVM 堆大小，必要时降低并发或增大 `-Xmx`；`500` 时同时检查服务端 testcase 目录和磁盘空间；详见 [部署与运维 §7](../../server/04-deployment.md#7-备份与恢复) |

## 4. 枚举补充

题目状态与评测状态的权威枚举见 [API 通用约定 §6](../README.md#6-枚举速查)。题目状态为 `DRAFT` / `PENDING_REVIEW` / `PUBLISHED`：新题创建为 `DRAFT`，`DRAFT` 与 `PENDING_REVIEW` 不公开可见，仅作者和管理员可访问；仅 `DRAFT` 可执行写操作（包括写判题器和交互器）。题目类型为 `STANDARD` / `INTERACTIVE`，创建/全量更新必填；详情只返回 `hasChecker` / `hasInteractor` 布尔值，源码不公开。

## 相关文档

- [API 通用约定](../README.md)
- [前端 API 索引](README.md)
- [提交与评测](04-submissions.md)
