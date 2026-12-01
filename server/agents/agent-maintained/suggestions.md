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

## 2026-12-01 testcase 迁移到 server 本地文件仓库

### 文档更新建议

- `docs/server/02-database.md`
  - 删除 `problem_testcases`、`problem_testcase_bundles` 表说明
  - 增加 server 本地 testcase 仓库：manifest、随机命名 bundle、每个 bundle 单独 SHA-256
- `docs/server/03-judge.md`
  - 协议版本改为 `5`
  - `JudgeTask` 改为 `testcaseRefs`，删除整题 bundle 字段
  - 增加单测试用例下载接口和 `sha256` 校验、`409` 重新 claim 行为
- `docs/server/07-judge-agent.md`
  - 缓存路径改为 `cache/testcases/{problemId}/{testcaseId}.zip`
  - Agent 按 testcase 引用逐个下载和校验
- `docs/server/04-deployment.md`
  - 增加 `IOJ_TESTCASE_ROOT` 配置
  - 增加 testcase 目录备份、权限、磁盘容量和迁移说明
- `docs/server/README.md`
  - 更新 testcase 存储架构和配置入口
- `docs/api/judge/01-internal-api.md` 与 `docs/api/judge/README.md`
  - 协议版本 `5`
  - 删除整题 bundle 字段和接口说明
  - 增加 `testcaseRefs` 和单测试用例下载接口
- `docs/api/frontend/03-problems.md`
  - 说明 testcase `id` 由文件仓库生成，`ordinal` 允许因删除出现空位
- 迁移方法见 `server/agents/agent-maintained/design.md` 第 9 节

### Commit message

```text
feat(server)!: 将 testcase 迁移到本地文件仓库并按用例下发

- 新增 me.iynotuo.judge.testcase 文件仓库，manifest + 每测试用例独立随机命名 ZIP
- 每个 bundle 单独计算 SHA-256，ZIP 内使用随机命名的 .in/.out
- 删除数据库 problem_testcases 和 problem_testcase_bundles 表及相关 Mapper
- 判题协议升至 v5，JudgeTask 下发 testcaseRefs，Agent 按用例缓存和下载
- 单用例下载校验 sha256，测试用例变化时返回 409 并重新领取任务
- 增加 testcase 根目录配置、repository 测试和集成测试
```

## 2026-12-01 通过 URL 提供 OpenAPI JSON

### 文档更新建议

- `docs/server/README.md` 或 `docs/server/05-development.md`
  - 增加 `GET /openapi/ioj-api-v1.json` 的说明
  - 说明内容来自仓库根目录 `openapi/ioj-api-v1.json`，构建时复制到 classpath
  - 说明该 URL 允许匿名 GET，可用于 `openapi-typescript` 等工具直接读取
- `docs/api/README.md`
  - 可在“版本策略”或文档入口附近补充 OpenAPI schema 的稳定 URL
- 不需要新增配置项；`springdoc.api-docs.enabled` 可以继续保持关闭

### Commit message

```text
feat(server): 通过 /openapi/ioj-api-v1.json 提供 OpenAPI 文档

- 构建时把 openapi/ioj-api-v1.json 复制到 classpath static 目录
- 允许匿名 GET /openapi/**
- OpenAPI 测试验证 URL 返回的 JSON 与生成结果一致
```
