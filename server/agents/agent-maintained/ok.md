# 任务完成记录

- 任务：修复并发 claim 在 REPEATABLE READ 下的死锁，并用内存待判队列作为 claim 的唯一候选来源。
- 完成日期：2026-12-08
- 范围：`server`；`judge-agent` / `judge-protocol` 未改协议。
- 结论：已实现并通过 H2 全量测试、真实 MySQL 8.4.11 并发验证。

## 实现摘要

- 新增 `PendingSubmissionQueue`（`ConcurrentSkipListSet<Long>` + `ready` 门禁）。
- 新增 `SubmissionPendingEvent` / `PendingSubmissionListener`，使用 `BEFORE_COMMIT` 入队。
- 提交、Agent release、租约回收三条路径在事务 commit 前入队。
- `JudgeTaskService#claim` 只从内存队列取候选，不再查询 DB 候选。
- 新增 `JudgeTaskClaimer#claimOne`：单任务事务，使用 `markClaimed ... WHERE id=? AND status='PENDING'` CAS，移除 PENDING 范围 `SELECT ... FOR UPDATE`。
- 新增 `JudgeTaskRequeuer`：reaper 每行独立事务，requeue 成功后在 commit 前入队；超过 `maxAttempts` 标记 `SYSTEM_ERROR`。
- 新增 `PendingSubmissionRecovery`：启动时只恢复租约已过期的 `JUDGING`；未过期任务交给 reaper；恢复完成后 `markReady()`。
- claim 入口校验 `request.languages()` 覆盖服务器全部语言，缺失返回 409。
- `buildTask` 移到事务外；`failClaim`、`touch` 改为 best-effort。
- 对 `PessimisticLockingFailureException` 做有限退避重试，耗尽后重新入队并返回部分/空结果，不返回 500。
- 新增 `recovery-batch-size`（`IOJ_JUDGE_RECOVERY_BATCH_SIZE`，默认 500）。

## 验证

- `./mvnw test`：`judge-protocol` 5、`judge-core` 20、`judge-agent` 18、`server` 50，全部通过。
- `MySqlClaimConcurrencyIntegrationTest` 使用 Testcontainers；无 Docker 时自动跳过，有 Docker 时执行 8 节点 / 2000 PENDING 回归。
- 真实 MySQL 8.4.11（默认 REPEATABLE READ）手工验证：
  - 启动恢复入队 2000；
  - 8 节点、`maxTasks=10`、4 种语言；
  - 6.23 秒领取 2000 条，0 错误，0 `DeadlockLoserDataAccessException`；
  - 2000 条均为 `JUDGING` 且 `attempt_count=1`。
- 启动恢复边界验证：过期 + `attempt_count=1` → PENDING 并入队；过期 + `attempt_count=3` → SYSTEM_ERROR；未过期 JUDGING 保持不动。
- 真实 MySQL 上通过 API 提交后能立即 claim，验证 `BEFORE_COMMIT` 事件路径。

## 文档更新建议

### `docs/server/02-database.md`

- 更新“判题领取 SQL”章节：
  - 删除 `SELECT ... FOR UPDATE` 和“多主服务器改用 SKIP LOCKED”的旧描述；
  - 说明 claim 候选来自 `PendingSubmissionQueue`；
  - 说明实际领取是 `markClaimed ... WHERE id=? AND status='PENDING'` 的条件更新（CAS）。
- 更新“事务与一致性”：
  - claim 为单任务短事务，`buildTask` 在事务外；
  - 提交、release、租约回收在 commit 前入队；
  - 启动恢复只处理租约已过期的 `JUDGING`，未过期交给 reaper；
  - 超过 `maxAttempts` 的过期任务标记 `SYSTEM_ERROR`。
- 补充边界：
  - 单主服务器前提；
  - 运行时直接 SQL 写入 PENDING 不会被自动发现，需要重启恢复；
  - 不做定期对账；
  - 队列可能含陈旧 id，由 CAS 丢弃。
- 索引说明可保留 `idx_submissions_status` / `idx_submissions_lease`；不再需要 claim 范围锁定读。

### `docs/server/05-development.md`

- 更新第 5 节“数据库脚本规则”中“判题抢占用了 FOR UPDATE，不得写 SKIP LOCKED”的说明：
  - claim 已改为内存队列 + CAS，不再使用 PENDING 范围 `FOR UPDATE`；
  - H2 仍可运行现有测试；
  - MySQL 并发回归通过 Testcontainers。
- 更新第 6 节测试：
  - 增加 `MySqlClaimConcurrencyIntegrationTest` 的运行方式和“无 Docker 自动跳过”说明；
  - 增加 `PendingSubmissionQueueTest`、`PendingSubmissionRecoveryTest`。
- 补充单主服务器、启动恢复和直接 SQL 限制。

### `docs/server/README.md`

- 测试覆盖表新增：
  - `MySqlClaimConcurrencyIntegrationTest`；
  - `PendingSubmissionQueueTest`；
  - `PendingSubmissionRecoveryTest`。
- 调度说明更新为“内存待判队列 + CAS 领取”，并注明单主服务器前提。

### `docs/server/01-architecture.md`

- 更新 claim 时序图：
  - Agent claim → 内存队列取候选 → `markClaimed` CAS → 返回任务；
  - 不再画 DB 范围 `SELECT ... FOR UPDATE`。
- 补充启动恢复和单实例约束。

### `docs/server/03-judge.md`

- 更新 claim/lease 说明：
  - 候选来源为内存队列；
  - 启动只恢复过期租约；
  - 所有 Agent 必须声明服务器全部语言，否则 claim 返回 409。
- 保持协议版本 5 不变；请求/响应字段未变。

### `docs/server/04-deployment.md`

- 明确主服务器必须单实例运行：不能同时启动多个 claim/reaper/启动恢复实例。
- 增加 `IOJ_JUDGE_RECOVERY_BATCH_SIZE`（默认 500）。
- 说明重启恢复只处理过期租约，未过期任务最多等待一个租约周期。
- 说明运行时直接 SQL 插入 PENDING 不受队列保证，需要重启触发恢复。

### `docs/api/judge/README.md`

- 补充 claim 的 409 行为：`languages` 未覆盖服务器当前配置的全部语言时拒绝领取，并提示缺失语言。
- 说明该行为不改变 claim 请求/响应字段，OpenAPI schema 无需变更。

## Commit Message

```text
fix(server): 用内存待判队列和 CAS 修复并发 claim 死锁

- 新增 PendingSubmissionQueue，提交/释放/租约回收在 commit 前入队
- claim 改为单任务 CAS，移除 PENDING 范围 FOR UPDATE
- 启动恢复只处理过期租约，超过 maxAttempts 标记 SYSTEM_ERROR
- claim 校验 Agent 支持服务器全部语言
- 增加 8 节点 MySQL 并发 claim 回归测试
```
