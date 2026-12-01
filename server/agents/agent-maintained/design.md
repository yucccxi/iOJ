# Testcase 磁盘存储设计

本文明确 testcase 从数据库迁移到 server 本地目录后的存储模型、并发规则、判题协议和迁移方案。读者为后端开发与判题 Agent 开发。

## 1. 需求理解

### 1.1 已明确的要求

- testcase 内容不再存放在数据库。
- testcase 文件放在 server 本地目录。
- 不做版本控制，不保留历史版本。
- 每个 testcase 单独打包成一个 bundle（ZIP）。
- bundle 文件名不能使用 ordinal。
- bundle 内包含两个文件：

  ```text
  <random-hash>.in
  <random-hash>.out
  ```

- 每个 bundle 单独计算 SHA-256。
- server 只有一个实例。
- 修改测试用例、删除题目等操作需要按题目加锁，保证并发安全。

### 1.2 本文采用的解释

- “不持久化”按“不保留历史版本”理解；当前 testcase 仍然必须落盘，否则 server 重启后会丢失测试数据。
- bundle 内的 `<random-hash>` 是随机生成的文件名，不是 ordinal，也不是内容 SHA-256。
- 每个 testcase 有自己的 bundle hash；不再有“整题一个 bundle”的 hash。
- testcase 对前端的 API 字段保持不变，仍然使用 `id`、`ordinal`、`inputBytes`、`outputBytes`、`createdAt`。
- `id` 继续使用 `Long`，但不再来自数据库自增，而是由 testcase repository 随机生成。

## 2. 包结构

不新增 Maven 模块，直接在 server 内增加包：

```text
server/src/main/java/me/iynotuo/judge/testcase/
├── TestcaseRepository.java
├── FileSystemTestcaseRepository.java
├── TestcaseManifest.java
├── TestcaseInfo.java
├── TestcaseContent.java
├── TestcaseInput.java
├── TestcaseRef.java
├── TestcaseBundle.java
├── TestcaseZipWriter.java
├── TestcaseRepositoryProperties.java
├── TestcaseRepositoryException.java
├── TestcaseNotFoundException.java
└── TestcaseLimitExceededException.java
```

职责：

- `TestcaseRepository`：testcase 存储接口
- `FileSystemTestcaseRepository`：本地文件系统实现
- `TestcaseManifest`：单题 manifest 的读写模型
- `TestcaseInfo`：列表/详情元数据
- `TestcaseContent`：input/output 内容
- `TestcaseRef`：判题任务下发的单测试用例引用
- `TestcaseRepositoryProperties`：根目录等配置

## 3. 磁盘布局

根目录通过配置指定：

```yaml
ioj:
  testcase:
    root: ${IOJ_TESTCASE_ROOT:./data/testcases}
```

生产环境建议使用绝对路径，例如 `/var/lib/ioj/testcases`。

每个题目一个目录：

```text
${IOJ_TESTCASE_ROOT}/{problemId}/
├── manifest.json
├── 7f3c1a9e5b2d4c6f8a0e1d2c3b4a5968.zip
└── c4e2b1a09f8d7c6b5a4938271605f4e3.zip
```

- bundle 文件名是随机 32 位十六进制字符串，不是 ordinal。
- 每个 ZIP 内只有两个条目：

  ```text
  7f3c1a9e5b2d4c6f8a0e1d2c3b4a5968.in
  7f3c1a9e5b2d4c6f8a0e1d2c3b4a5968.out
  ```

  条目名使用该 bundle 的随机 key，不使用 `1.in`、`1.out`。

### 3.1 manifest.json

```json
{
  "problemId": 9,
  "testcases": [
    {
      "id": 482910375621,
      "ordinal": 1,
      "bundle": "7f3c1a9e5b2d4c6f8a0e1d2c3b4a5968.zip",
      "sha256": "a1b2c3...",
      "bundleSize": 12345,
      "inputBytes": 4,
      "outputBytes": 2,
      "createdAt": "2026-12-01T10:00:00"
    }
  ]
}
```

字段说明：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | integer | 随机正 `Long`，API 使用的 testcase id；仅在题目内唯一 |
| `ordinal` | integer | 展示/排序序号，从 1 开始；不参与文件名 |
| `bundle` | string | 随机 bundle 文件名 |
| `sha256` | string | 整个 ZIP 的 SHA-256 |
| `bundleSize` | integer | ZIP 字节数 |
| `inputBytes` | integer | 输入内容的 UTF-8 字节数 |
| `outputBytes` | integer | 输出内容的 UTF-8 字节数 |
| `createdAt` | string | 创建/替换时间 |

`inputBytes` / `outputBytes` 用于保持前端 testcase 列表 API 现有字段不变。

### 3.2 ordinal 与缓存

删除中间某个 testcase 时，**后面的 ordinal 不前移**：

```text
删除 ordinal=2
ordinal=1  保留
ordinal=2  删除，留下空位
ordinal=3  仍然是 3
ordinal=4  仍然是 4
```

新增 testcase 使用 `max(ordinal) + 1`，不复用空位。

缓存规则：

- Agent 使用 `problemId + testcaseId` 定位缓存，用 bundle SHA-256 判断是否失效
- ordinal 只用于展示和判题结果中的 Case 编号，不是缓存 key
- 删除中间 testcase 只删除该 testcase 的 bundle，其他 testcase 的 hash 和缓存不变
- 单个 testcase 替换只改变该 testcase 的 bundle hash，只失效该 testcase 的缓存
- `PUT /testcases` 整体替换会把 ordinal 重置为 `1..N`，并为所有 testcase 生成新 bundle，因此全部缓存失效

即使未来决定压缩 ordinal，只要 Agent 仍按 `problemId + testcaseId` 缓存，其他 testcase 的缓存也不会因为 ordinal 移动而失效；但本设计默认不做压缩。

manifest 是当前 testcase 集合的唯一事实来源，不保留历史记录。

## 4. 操作模型

所有操作按 `problemId` 使用一把 `ReentrantReadWriteLock`。

### 4.1 写操作

以下操作获取写锁：

- 新增 testcase
- 替换 testcase
- 删除 testcase
- 删除题目时清理目录
- 迁移导入

### 4.2 读操作

以下操作获取读锁：

- testcase 列表
- testcase 详情
- 判题任务构建时读取 manifest
- Agent 下载单个 testcase 时打开 bundle

### 4.3 文件写入规则

- 先写临时文件，再 `ATOMIC_MOVE` 到目标文件。
- 新 bundle 写成功后再更新 `manifest.json`。
- `manifest.json` 使用临时文件 + `ATOMIC_MOVE` 整体替换。
- 替换单个 testcase 时：

  1. 生成新的随机 bundle key 和 ZIP
  2. 写入新的 `{bundleKey}.zip`
  3. 更新 manifest 指向新 bundle、新 hash
  4. 删除旧 bundle

- 删除单个 testcase 时：

  1. 从 manifest 移除条目
  2. 原子更新 manifest
  3. 删除对应 bundle

- 任何一步失败都不能让 manifest 指向不存在的 bundle。
- 删除/替换后留下的孤儿 bundle 允许存在，由后台清理任务处理。

## 5. 并发规则

### 5.1 锁结构

```java
ConcurrentHashMap<Long, ReentrantReadWriteLock> locks;
```

- 每道题一把读写锁。
- 一次只获取一个 `problemId` 的锁，不允许嵌套多道题的锁。
- 锁对象在题目删除后可以保留，不做即时移除；题目数量有限，避免等待者引用问题。

### 5.2 读写的互斥关系

```text
add/replace/delete/deleteProblem  --写锁-->  阻塞所有读和写
list/get/buildRefs/openBundle     --读锁-->  可并发，但阻塞写
```

### 5.3 与数据库的锁顺序

必须遵守：

> 不要在持有数据库事务锁的情况下等待 testcase 锁。

具体规则：

- `TestcaseService` 的写操作先获取 testcase 写锁，再检查题目是否存在、是否有权限，然后写文件。
- `ProblemService.delete` **先完成数据库删除并提交**，再获取 testcase 写锁删除目录。
- `JudgeTaskService.buildTask` 在 claim 事务中读取 manifest 时只获取读锁；不等待写锁。
- 如果删除题目时清理目录失败，保留 orphan 目录，由清理任务处理；不能为了删除文件把数据库事务拖长。

### 5.4 题目删除与测试用例更新的竞争

- 测试用例更新在写锁内重新检查题目是否存在；题目已删除则返回 `404`。
- 测试用例写入完成后再检查一次题目是否存在；如果题目已被删除，删除刚写入的文件并返回 `404`。
- 如果测试用例更新先完成，随后题目删除成功，目录会被删除；这是正常的删除竞争。
- 如果题目删除先提交，测试用例更新后检查题目不存在，不写入磁盘。

## 6. 判题协议

协议版本升到 `5`。

### 6.1 JudgeTask

每个任务不再下发整题 bundle，而是下发测试用例引用：

```json
{
  "testcaseRefs": [
    {
      "id": 482910375621,
      "ordinal": 1,
      "sha256": "a1b2c3...",
      "size": 12345
    }
  ]
}
```

删除字段：

- `bundleSha256`
- `testcaseBundleUrl`

新增字段：

- `testcaseRefs`，元素类型是 `judge-protocol` 中的 `JudgeTestcaseRef`

`JudgeTestcaseRef` 不包含 input/output 内容，只引用单测试用例 bundle；内容通过 6.2 的接口下载。

### 6.2 单测试用例下载

```text
GET /internal/judge/tasks/{submissionId}/testcases/{testcaseId}
    ?claimToken=...
    &sha256=...
```

行为：

- 校验 submission 是否仍为 `JUDGING`、claimToken 是否匹配。
- 获取题目读锁，读取 manifest。
- 如果 `testcaseId` 不存在：返回 `404` 或 `409`。
- 如果当前 bundle hash 与请求的 `sha256` 不一致：返回 `409`。
- 一致则返回：

  ```text
  Content-Type: application/zip
  Content-Disposition: attachment; filename="testcase-{testcaseId}.zip"
  ```

要求带 `sha256` 的原因：不做版本控制时，claim 后测试用例可能被替换；hash 不一致时不能把新内容交给旧任务，Agent 应重新 claim。

### 6.3 Agent 缓存

Agent 按测试用例缓存：

```text
cache/testcases/{problemId}/{testcaseId}.zip
cache/testcases/{problemId}/{testcaseId}.sha256
```

流程：

1. 从 claim 响应拿到 `testcaseRefs`
2. 对每个引用比较本地 hash
3. 只下载缺失或 hash 变化的测试用例
4. 下载后校验 bundle SHA-256
5. hash 不一致或收到 `409` 时放弃当前任务并重新 claim
6. 未再出现的 testcase 可以由 LRU 淘汰

不再使用整题 `bundle.zip` 缓存。

## 7. Server 接入点

### 7.1 替换的实现

| 当前实现 | 新实现 |
| --- | --- |
| `TestcaseService` + `ProblemTestcaseMapper` | `TestcaseRepository` |
| `SubmissionService.countByProblemId` | `TestcaseRepository.count(problemId)` |
| `ProblemService` 发布校验 | `TestcaseRepository.count(problemId)` |
| `ProblemService.delete` | DB 删除后调用 `TestcaseRepository.deleteProblem(problemId)` |
| `JudgeTaskService.buildTask` | `TestcaseRepository.listRefs(problemId)` |
| `InternalJudgeController` | 新增单测试用例下载接口 |
| `TestcaseBundleHashService` | 删除 |
| `JudgeTestcaseBundleWriter` | 替换为单用例 ZIP 写入逻辑 |
| `problem_testcases` | 删除 |
| `problem_testcase_bundles` | 删除 |

### 7.2 前端 API 保持不变

以下接口的 URL、请求和响应字段保持不变：

- `GET /api/v1/problems/{problemId}/testcases`
- `GET /api/v1/problems/{problemId}/testcases/{testcaseId}`
- `POST /api/v1/problems/{problemId}/testcases`
- `PUT /api/v1/problems/{problemId}/testcases`
- `DELETE /api/v1/problems/{problemId}/testcases/{testcaseId}`

内部改为从磁盘读取/写入。

## 8. 数据库变化

删除以下表：

```sql
problem_testcases
problem_testcase_bundles
```

删除相关实体、Mapper、XML 和 hash 缓存服务。

`problems`、`submissions`、`submission_cases` 保留不变。

## 9. 迁移

现有 `problem_testcases` 中已有测试数据，需要一次性迁移。迁移期间不保留历史版本，只保留迁移时的当前数据。

### 9.1 前置条件

1. 停止 server 和所有写入入口。
2. 备份数据库。
3. 如果目标 testcase 根目录已有内容，先备份或清空。
4. 确认新 server 还没有开始写入 testcase 文件。

### 9.2 迁移算法

对每个 `problem_id`：

1. 从旧表读取按 `ordinal` 排序的数据：

   ```sql
   SELECT id, ordinal, input_data, output_data, created_at
   FROM problem_testcases
   WHERE problem_id = ?
   ORDER BY ordinal;
   ```

2. 在 `${IOJ_TESTCASE_ROOT}/{problemId}/` 下创建 manifest 和 bundle：

   - 为每条记录生成随机 `bundleKey`
   - 写 `{bundleKey}.zip`
   - ZIP 内写 `{bundleKey}.in` 和 `{bundleKey}.out`
   - 计算 ZIP 的 SHA-256、文件大小、input/output 字节数
   - manifest 条目保留旧 `id`、`ordinal`、`created_at`
   - 最后原子写入 `manifest.json`

3. 每个题目迁移完成后立即校验：

   - manifest 条目数等于旧表该题目的行数
   - 每个 entry 的 `id`、`ordinal` 能对应旧表
   - 每个 bundle 文件存在
   - 重新计算 bundle SHA-256，与 manifest 一致
   - `inputBytes`、`outputBytes` 与旧数据一致

4. 所有题目迁移完成后，按题目逐个检查：

   ```sql
   SELECT problem_id, COUNT(*)
   FROM problem_testcases
   GROUP BY problem_id;
   ```

   与 repository 的 `count(problemId)` 对比。

### 9.3 迁移方式

建议实现一个一次性的迁移命令，需显式开启：

```text
IOJ_TESTCASE_MIGRATION=true
```

该命令只在维护窗口执行一次，正常 server 启动时不得自动执行。

迁移命令可以是一个独立的 Java main，也可以是一个受环境变量控制的 Spring Boot `ApplicationRunner`。它不能修改请求处理链路，也不能在新 server 正常运行时触发。

### 9.4 切换顺序

```text
停止 server
-> 备份数据库和 testcase 根目录
-> 执行迁移
-> 校验数量和哈希
-> 启动新 server
-> 验证 testcase API 和判题 claim
-> 确认无误后删除旧表
```

删除旧表：

```sql
DROP TABLE problem_testcases;
DROP TABLE problem_testcase_bundles;
```

删除旧表后不能依赖数据库回滚恢复测试数据，必须使用迁移前的备份。

### 9.5 失败处理

- 迁移过程中失败：停止新 server，恢复数据库和 testcase 根目录备份。
- 单个题目校验失败：删除该题目的 testcase 目录，重新迁移该题目。
- 删除旧表前必须完成所有题目的校验。
- 如果只删除了部分题目文件，旧表仍然保留，可以重新执行迁移；不要先删旧表。

## 10. 测试范围

### 10.1 Repository 测试

- 新增 testcase 后 manifest、bundle、hash 正确
- bundle 文件名不是 ordinal
- ZIP 条目名为 `<random-hash>.in/.out`
- 替换 testcase 后 hash 变化、旧 bundle 被删除
- 删除 testcase 后 manifest 和文件正确
- 并发 add/replace/delete 与 list/get 不出现半更新状态
- 删除题目后目录被清理

### 10.2 Server 集成测试

- 前端 testcase CRUD 接口行为不变
- 提交代码时能判断题目是否有测试用例
- claim 响应包含正确的 `testcaseRefs`
- 单测试用例下载返回正确 ZIP 和 hash
- 替换 testcase 后旧任务下载收到 `409`
- 删除题目后测试用例目录被清理

### 10.3 Agent 测试

- 按测试用例缓存和校验
- 只下载新增/变化的 testcase
- hash 不一致时重新 claim
- LRU 按单测试用例淘汰

## 11. 非目标

- 不保留 testcase 历史版本
- 不支持回滚到旧测试用例
- 不实现多 server 实例共享磁盘
- 不改变前端测试用例 API 的字段和 URL

## 12. 需要确认的假设

1. `id` 继续使用随机正 `Long`，保证前端 API 不变。
2. `PUT /testcases` 整体替换时允许生成新的 testcase id，和当前数据库 `delete + insert` 行为一致。
3. 单测试用例替换后，旧任务下载返回 `409`，由 Agent 重新 claim。
4. 题目删除采用“DB 先提交，磁盘后清理，失败留 orphan”的顺序。
5. 生产环境只运行一个 server 实例，testcase 根目录是本地磁盘。

## 13. 类型归属

原则：

- `judge-protocol`：只放 server 和 agent 必须共同遵守的 wire contract、协议常量和协议版本；不做文件 IO，不依赖 Spring、数据库或本地缓存。
- `server`：testcase 存储、manifest、业务校验、前端 DTO。
- `judge-agent`：单测试用例下载、缓存、ZIP 读取和 Agent 本地内容模型。
- `judge-core`：判题执行模型，不感知存储和传输。

### 13.1 judge-protocol

放在 `judge-protocol`：

| 类型 | 说明 |
| --- | --- |
| `JudgeTask` | 新增 `List<JudgeTestcaseRef> testcaseRefs`，删除整题 bundle 字段 |
| `JudgeTestcaseRef` | `long id`、`int ordinal`、`String sha256`、`long size` |
| `ProtocolVersion` | 升到 `5` |
| `TestcaseBundleFormat` | bundle 内 `.in` / `.out` 后缀常量，以及生成/识别条目名的纯函数 |
| 现有其他 wire 类型 | `JudgeResult`、`JudgeLanguageConfig`、心跳、bootstrap 等 |

不放在 `judge-protocol`：

- `JudgeTestCase`：当前是整题 JSON bundle 的内容模型；新方案不再传输 JSON bundle，应删除，避免和 server/agent 的本地内容模型重复。
- `TestcaseManifest`、`TestcaseRepository`：server 本地存储实现，Agent 不感知。
- `TestcaseCache`、`TestcaseZipReader`：Agent 本地实现。

### 13.2 server

放在 `server`：

```text
me.iynotuo.judge.testcase
├── TestcaseRepository
├── FileSystemTestcaseRepository
├── TestcaseManifest
├── TestcaseInfo
├── TestcaseContent
├── TestcaseInput
├── TestcaseRef
├── TestcaseBundle
├── TestcaseZipWriter
├── TestcaseRepositoryProperties
├── TestcaseRepositoryException
├── TestcaseNotFoundException
└── TestcaseLimitExceededException
```

以及：

- `me.iynotuo.judge.problem.service.TestcaseService`：权限、校验、业务编排
- `me.iynotuo.judge.problem.dto.TestcaseRequest`
- `me.iynotuo.judge.problem.dto.TestcaseSummaryVO`
- `me.iynotuo.judge.problem.dto.TestcaseDetailVO`
- `JudgeTaskService`：把 `TestcaseInfo`/`TestcaseRef` 映射成 `JudgeTestcaseRef`
- `InternalJudgeController`：校验 claim，流式返回单测试用例 ZIP

删除：

- `ProblemTestcase`
- `ProblemTestcaseMapper` 及 XML
- `ProblemTestcaseBundle`
- `ProblemTestcaseBundleMapper` 及 XML
- `TestcaseBundleHashService`
- `JudgeTestcaseBundleWriter`

### 13.3 judge-agent

放在 `judge-agent`：

| 类型 | 说明 |
| --- | --- |
| `TestcaseCache` | 改为按 `problemId + testcaseId` 缓存单测试用例 ZIP 和 hash |
| `TestcaseZipReader` | 从单测试用例 ZIP 中读取随机命名的 `.in` / `.out` |
| `AgentTestcase` | Agent 本地内容模型：`id`、`ordinal`、`input`、`output`、`sha256` |
| `HttpJudgeAgentClient` | 新增单测试用例下载方法 |
| `AgentRunner` | 按 `testcaseRefs` 逐个加载/下载测试用例 |
| `AgentTaskMapper` | 把 `AgentTestcase` 转成 `judge-core` 的 `JudgeTestcase` |

`judge-agent` 不依赖 server 的 `TestcaseRepository`、manifest 或数据库实体。

### 13.4 judge-core

保持不变：

- `JudgeTestcase`
- `JudgeContext`
- `JudgeOutcome`
- 判题引擎和比较器

`judge-core` 不感知 testcase 来自数据库、磁盘、ZIP 还是 HTTP。

