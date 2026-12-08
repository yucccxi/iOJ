# 任务完成记录

- 任务：修复 ACCEPTED 结果回报与删除题目之间的 ABBA 行锁死锁。
- 完成日期：2026-12-08
- 方案：把 `problems.accepted_count` 从结果事务中移出，改为结果提交后由 `AFTER_COMMIT` 监听器单独更新。
- 结论：已实现并通过全量测试、真实 MySQL 8.4.11 20 轮并发验证。

## 根因回顾

结果回报事务的加锁顺序：

```text
submission（findByIdForUpdate）
→ submission_cases（replace）
→ problem（accepted_count + 1）
```

删除题目事务的加锁顺序：

```text
problem（DELETE FROM problems）
→ submissions（ON DELETE CASCADE）
→ submission_cases（ON DELETE CASCADE）
```

两个事务分别是 `submission → problem` 和 `problem → submissions`，形成 ABBA 死锁。  
只有 ACCEPTED 结果会更新 `accepted_count`，所以 WRONG_ANSWER 对照不会触发该死锁。

## 实现摘要

- `JudgeResultService`
  - 移除 `ProblemMapper` 依赖；
  - ACCEPTED 结果不再在结果事务内更新 `accepted_count`；
  - 发布 `SubmissionAcceptedEvent(submissionId, problemId)`；
  - 事件只在结果实际写入、状态为 ACCEPTED、非重复回报时发布。
- 新增 `SubmissionAcceptedEvent`。
- 新增 `AcceptedCountUpdater`
  - `@Transactional(propagation = REQUIRES_NEW)`；
  - 单条 `UPDATE problems SET accepted_count = accepted_count + 1 WHERE id = ?`；
  - 题目已删除时影响 0 行。
- 新增 `SubmissionAcceptedListener`
  - `@TransactionalEventListener(phase = AFTER_COMMIT)`；
  - 此时结果事务已提交，submission/cases 锁已释放；
  - 捕获计数更新异常，避免把已提交成功的结果回报变成 500。
- 新增 `MySqlResultDeleteIntegrationTest`
  - 20 轮并发 ACCEPTED 结果回报 + 删除题目；
  - 结果回报允许 200/404/409，不允许 500；
  - 删除题目要求 200；
  - 无 Docker 时自动跳过。
- `ProblemService.delete` 未改动；同步级联删除的长事务问题仍留作后续软删除/异步清理优化。

## 验证

### 全量测试

```bash
./mvnw test
```

- `judge-protocol`：5
- `judge-core`：20
- `judge-agent`：18
- `server`：51
- 0 失败；两个需要 Docker 的 MySQL Testcontainers 用例在本机跳过。

### 真实 MySQL 8.4.11 手工验证

20 轮 ACCEPTED 结果回报与删除题目并发：

```text
result: 18 × 200, 2 × 404, 0 × 500
delete: 20 × 200
DeadlockLoserDataAccessException: 0
```

不删除题目的计数验证：

```text
result 200
acceptedCount = 1
submitCount = 1
```

说明 `AFTER_COMMIT` 计数更新正常。

## 行为与边界

- `accepted_count` 是冗余展示字段，现在为最终一致：
  - 结果提交后、监听器执行前可能暂时少 1；
  - 进程在 commit 后崩溃可能少加一次；
  - 计数更新失败只记日志，不影响判题结果回报。
- `AcceptedCountUpdater` 使用 `REQUIRES_NEW`，避免 AFTER_COMMIT 阶段加入已经提交的事务；高并发下可能短暂多占一个连接，但异常已被监听器捕获。
- `ProblemService.delete` 仍会同步级联删除 submissions/submission_cases；大量 submission 时仍有长事务和锁范围问题，建议后续改为软删除/异步清理。
- 本方案只修复 ACCEPTED 结果 vs 删除题目，不改变 claim、租约和结果幂等协议。

## 文档更新建议

### `docs/server/02-database.md`

- 更新“事务与一致性”中判题落库的描述：
  - 原：“条件更新 submission → upsert cases → 通过时 accepted_count + 1，同一事务”；
  - 新：结果事务只负责 submission + submission_cases；`accepted_count` 在结果提交后由 AFTER_COMMIT 监听器单独更新。
- 说明 `accepted_count` 是冗余展示计数，允许最终一致：
  - 提交后短暂少 1 可接受；
  - 进程崩溃或计数更新失败可能少加；
  - 题目已删除时更新 0 行。
- 说明该设计用于避免“结果持有 submission 锁等待 problem 锁”与“删除题目持有 problem 锁级联删除 submission”形成的 ABBA 死锁。
- 保留“提交时 submit_count + 1 与插入 submission 同事务”的原有说明（该路径锁顺序为 problem → submission，与删除题目一致）。

### `docs/server/01-architecture.md`

- 更新结果回报流程图：
  - 结果事务：锁 submission → 更新结果 → upsert cases → commit；
  - commit 后：AFTER_COMMIT 监听器更新 problem.accepted_count；
  - 不再把 accepted_count 画进结果事务。
- 补充删除题目与结果回报的锁顺序说明，明确 accepted_count 已移出结果事务。

### `docs/server/03-judge.md`

- 在“结果回报 / 判题落库”部分说明：
  - 结果幂等、claimToken 校验不变；
  - ACCEPTED 计数改为提交后更新；
  - 计数失败不影响结果回报；
  - 删除题目与结果回报并发时，结果可能返回 200/404/409，但不应返回 500。

### `docs/server/README.md`

- 测试覆盖表新增：
  - `MySqlResultDeleteIntegrationTest`：ACCEPTED 结果回报 vs 删除题目，20 轮并发回归。
- 可在 MySQL 测试说明中注明：无 Docker 时 Testcontainers 用例自动跳过，真实 MySQL 手工验证结果记录在 `agent-maintained/backend-code-check.md` 或本文件。

### `docs/server/05-development.md`

- 增加 MySQL 回归测试命令：
  ```bash
  ./mvnw -pl server -am test -Dtest=MySqlResultDeleteIntegrationTest \
    -Dsurefire.failIfNoSpecifiedTests=false
  ```
- 说明该测试需要 Docker；H2 无法复现 InnoDB ABBA 行锁死锁。
- 补充“结果回报 vs 删除题目”属于锁顺序问题，RC 隔离级别不能解决。

### `docs/api/judge/README.md`

- 本次不改变 claim/result 请求与响应字段，也无需修改 OpenAPI schema。
- 如需说明错误语义，可补充：ACCEPTED 结果在题目被并发删除时可能返回 200/404/409，不应返回 500；计数更新失败不影响结果成功。

## Commit Message

```text
fix(server): 修复 ACCEPTED 结果回报与删除题目死锁

- 将 problems.accepted_count 移出结果事务，改为 AFTER_COMMIT 独立事务更新
- 避免结果事务持有 submission/cases 锁时等待 problem 锁
- 计数更新失败只记录日志，不影响已提交的判题结果
- 新增 MySQL 20 轮 ACCEPTED 结果 vs 删除题目并发回归测试
```
