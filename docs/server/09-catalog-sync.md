# 外部题库数据维护

本文说明外部题库相关数据表的结构、读取接口和当前维护方式，读者为运维与后端开发人员。外部题只保存链接和展示元数据，不保存题面、测试数据，也不参与本站判题。

> 返回目录：[后端文档索引](README.md)

## 1. 当前边界

- 当前受版本控制的仓库中**没有自动同步脚本或写入外部题的 HTTP 接口**；`external_problems`、`external_problem_tags` 的数据需要由运维通过受控的 SQL 或外部工具导入。
- 如需恢复自动同步，应先把脚本及依赖纳入版本控制，再补充对应操作文档；不要依赖不存在的脚本或本地未跟踪文件。
- 外部题仅存元数据：`url`、`scope`、`title`、`code`、`rating`、`difficulty`、`time` 和来源站统计；`submit_count` / `accepted_count` 不会随本站提交增加。
- 表结构以 `server/src/main/resources/db/schema.sql` 为准，完整说明见 [数据库设计 §4.9、§4.10](02-database.md#4-表结构)。

## 2. 字段与约束

| 项 | 说明 |
| --- | --- |
| `scope_id` | `NOT NULL`，外键指向 `scopes.id`；外部平台/比赛使用与本地题相同的 `scopes` 表 |
| `url` | `NOT NULL` 且唯一（`uk_external_problems_url`），用于防重复导入 |
| `code` | 可为 `NULL` 且唯一（`uk_external_problems_code`）；`NULL` 不参与唯一性冲突，新导入行应尽量提供原站短题号 |
| `title` | `NOT NULL` |
| `rating` | 可为 `NULL`；为空时 `GET /catalog` 返回 `-1` |
| `difficulty` | `VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN'`，取值 `EASY` / `MEDIUM` / `HARD` / `UNKNOWN` |
| `time` | 可为 `NULL`，表示比赛/题目的中国时区时间（UTC+8）；本地题始终为 `null` |
| `submit_count` / `accepted_count` | 来源站或人工导入的统计，不随本站提交更新 |
| `external_problem_tags` | 联合主键 `(external_problem_id, tag_id)`，两个外键均 `ON DELETE CASCADE` |

外部题没有发布状态；`GET /api/v1/catalog` 会合并所有外部题和本地已发布题目。按 `rating` 排序时必须且只能指定一个 `scopeId`。

## 3. 维护步骤

以下是手工维护外部题时的建议步骤（执行前先备份数据库，破坏性操作见 [部署与运维 §7](04-deployment.md#7-备份与恢复)）：

1. 确认目标 `scope` 已存在；可在管理后台通过 `POST /api/v1/admin/scopes` 创建外部平台 scope，或由运维通过 SQL 写入 `scopes`。保留 scope `LOCAL` 不得用于外部题。
2. 向 `external_problems` 插入或更新元数据，确保 `url` 唯一且 `scope_id` 有效；`code` 可空但非空时需唯一。
3. 如需标签，先在 `tags` 中存在对应标签，再写入 `external_problem_tags`；管理员删除仍被引用的标签时需要显式 `force=true`，详见 [管理后台](../api/frontend/05-admin.md#32-重命名标签)。
4. 通过 `GET /api/v1/catalog` 和 `GET /api/v1/meta/scopes` 验证数据已可见；接口字段与筛选规则见 [统一题库 API](../api/frontend/02-catalog.md)。

> **注意**：直接在数据库中删除 `external_problems` 行会因外键级联删除其 `external_problem_tags` 关联；删除前确认影响范围并做好备份。

## 4. 排障

| 现象 | 原因 | 处理 | 验证 |
| --- | --- | --- | --- |
| 外部题不出现在统一题库 | 未写入 `external_problems`、`scope_id` 无效或查询条件过滤掉了该题 | 检查表中的行与 scope 外键，使用 `GET /api/v1/catalog` 不带筛选查询 | 响应 `items` 含该题，且 `url` 非空、`authorId` 为 `null` |
| 插入报 `uk_external_problems_url` / `uk_external_problems_code` 冲突 | `url` 或非空 `code` 与已有行重复 | 查询重复行并修正数据，不要插入重复链接 | 唯一约束不再报错，`GET /api/v1/catalog` 只出现一条对应记录 |
| 难度显示 `UNKNOWN` | `rating` 为空或导入时未设置 `difficulty` | 补充 `rating`/`difficulty`；难度应与平台阈值一致 | `GET /api/v1/catalog` 返回预期 `difficulty` |
| 标签不显示 | `external_problem_tags` 缺少关联，或 `tag_id` 不存在 | 补充关联前确认 `tags` 中存在该标签 | `GET /api/v1/catalog` 的 `tags` 包含该标签 |

## 相关文档

- [数据库设计](02-database.md)
- [统一题库与参考数据](../api/frontend/02-catalog.md)
- [管理后台](../api/frontend/05-admin.md)
- [部署与运维](04-deployment.md)
