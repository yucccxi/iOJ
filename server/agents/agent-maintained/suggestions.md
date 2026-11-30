# 后端任务：文档更新建议与 Commit Message

本文件由后端代理追加，供维护者更新文档和提交代码时使用。

## 2026-11-30 修复并发提交同一题目的 problems 行锁死锁

### 文档更新建议

- 本次没有 API、配置或表结构变化，文档不是必须修改
- 可选：在排障文档或 `docs/server/03-judge.md` 中记录提交锁顺序
  - 并发提交同一题目时，必须先更新 `problems`，再插入 `submissions`
  - 避免 `submissions` 外键校验持有的 `problems` 共享锁升级为排他锁

### Commit message

```text
fix(server): 修复并发提交同一题目的 problems 行锁死锁

- 提交时先更新 problems.submit_count，再插入 submissions，避免外键共享锁升级为排他锁
- 题目在提交过程中被删除时返回 404，不再继续插入
- 增加提交锁顺序和 submitCount 的测试
```

## 2026-11-30 修复过期租约回收与心跳/结果的 submissions 死锁

### 文档更新建议

- 本次没有 API、配置或表结构变化，文档不是必须修改
- 可选：在排障文档或 `docs/server/03-judge.md` 中记录租约回收的锁顺序
  - 回收过期租约时必须先查询过期 submission id，再按主键逐行更新
  - 避免按 `status`/`lease_expires_at` 范围更新时先锁二级索引、再锁主键，与心跳和结果回报形成死锁

### Commit message

```text
fix(server): 修复过期租约回收与心跳/结果的 submissions 死锁

- JudgeLeaseReaper 改为先查询过期租约，再按主键逐行回收或失败
- 回收/失败更新重新校验 status、lease_expires_at 和 attempt_count
- 新增租约回收单元测试和失败路径集成测试
```
