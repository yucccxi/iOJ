# 后端任务：文档更新建议与 Commit Message

## 2026-12-08 scopeId / scopeName 非空对齐

### 文档更新建议

- `docs/api/frontend/02-catalog.md`
  - 在字段说明中明确 `scopeId` / `scopeName` 两者都不为 `null`，与题目详情一致
- `docs/api/frontend/03-problems.md`
  - 已说明两者不为 `null`，无需修改
- `openapi/ioj-api-v1.json`
  - 已同步：`CatalogItemVO`、`ProblemDetailVO` 的 `scopeId`/`scopeName` 不再包含 `null` 类型

### Commit message

```text
fix(server): scopeId/scopeName 统一为非空并同步 OpenAPI

- 移除 CatalogItemVO、ProblemDetailVO 中 scopeId/scopeName 的 nullable 标记
- 重新生成 openapi/ioj-api-v1.json，类型不再包含 null
- 保持本地题 scope 固定为 LOCAL 的现有行为
```
