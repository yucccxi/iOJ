# iOJ 文档

本文档索引列出 iOJ 的全部文档、目标读者和阅读路径。项目简介与快速开始见 [根目录 README](../README.md)。

## 1. 文档结构

```text
docs/
├── README.md
├── api/       # HTTP API 契约
├── client/    # 前端文档（前端维护）
├── server/    # 后端技术文档
├── spec/      # 文档规范
└── assets/    # 图片等附件（按需）
```

本索引只展示本层目录；具体文档及其读者、内容见下方分类索引。

## 2. API 文档

### 2.1 通用约定

| 文档 | 读者 | 内容 |
| --- | --- | --- |
| [api/README.md](api/README.md) | 全部调用方 | Base URL、认证、统一响应、分页、时间格式、枚举、错误码总表、权限矩阵、CORS、限流、版本策略 |

### 2.2 前端 / 外部调用方

| 文档 | 读者 | 内容 |
| --- | --- | --- |
| [api/frontend/README.md](api/frontend/README.md) | 前端开发、外部调用方 | 阅读顺序、调用方与认证、页面与接口对照、关键流程、契约易错点 |
| [api/frontend/01-auth.md](api/frontend/01-auth.md) | 前端 | 图形验证码、邮箱验证码、注册/登录、找回密码、个人资料 |
| [api/frontend/02-catalog.md](api/frontend/02-catalog.md) | 前端 | 统一题库搜索、语言/标签/scope 参考数据 |
| [api/frontend/03-problems.md](api/frontend/03-problems.md) | 前端、出题者 | 题目详情/创建/编辑/删除、判题器、交互器、隐藏测试点 |
| [api/frontend/04-submissions.md](api/frontend/04-submissions.md) | 前端 | 提交代码、提交列表/详情、实时逐点进度、评测状态、交互题消息规则、轮询示例 |
| [api/frontend/05-admin.md](api/frontend/05-admin.md) | 前端、管理员 | 题目审核、用户角色/封禁、标签、scope、判题 key、判题节点 |
| [api/frontend/06-reference.md](api/frontend/06-reference.md) | 前端 | 可能为 `null` 的字段、状态补充、常见现象与处理 |

### 2.3 判题 Agent（内部）

| 文档 | 读者 | 内容 |
| --- | --- | --- |
| [api/judge/README.md](api/judge/README.md) | Agent 开发、后端、运维 | 内部接口索引、与前端 API 的区别、生命周期、关键约定 |
| [api/judge/01-internal-api.md](api/judge/01-internal-api.md) | Agent 开发、后端 | 认证、协议版本、config/testcase、WebSocket hello/task/setup 心跳/progress/result、数据模型、内存租约与重试 |

> **内部接口**：`/internal/judge/**` 仅供判题 Agent 使用，不得暴露到公网或写进公开调用示例。

### 2.4 前端文档（前端维护）

| 文档 | 读者 | 内容 |
| --- | --- | --- |
| [client/RULES.md](client/RULES.md) | 前端开发 | 前端开发规则、交付门禁、组件/样式与排障约定 |
| [client/TODO.md](client/TODO.md) | 前端开发、维护者 | 前端已完成事项、待办与验证记录 |

## 3. 后端技术文档

| 文档 | 读者 | 内容 |
| --- | --- | --- |
| [server/README.md](server/README.md) | 后端、运维 | 技术栈、模块结构、快速启动、测试、配置入口、常见问题 |
| [server/01-architecture.md](server/01-architecture.md) | 后端 | 目标与约束、模块边界、请求链路、分布式评测、权限模型、安全与设计取舍 |
| [server/02-database.md](server/02-database.md) | 后端、运维 | ER 图、表结构、枚举、索引、事务、容量估算、初始化与备份 |
| [server/03-judge.md](server/03-judge.md) | 后端、运维、出题者 | 状态机、执行位置、沙箱参数、语言配置、Special Judge 与交互题实现 |
| [server/04-deployment.md](server/04-deployment.md) | 运维 | 环境要求、建库、环境变量总表、systemd/Nginx、备份恢复、升级回滚、上线检查 |
| [server/05-development.md](server/05-development.md) | 开发 | 分层约定、新增接口/语言、替换沙箱或判题流程、数据库脚本规则、测试入口、框架注意事项、已知简化 |
| [server/06-isolate.md](server/06-isolate.md) | 运维 | Isolate 安装、cgroup、权限、实际命令、手工验证、容量与排障 |
| [server/07-judge-agent.md](server/07-judge-agent.md) | 运维、后端 | Agent 启动校验、构建、key、配置、systemd、多节点、排障、安全 |
| [server/08-special-judge.md](server/08-special-judge.md) | 出题者、后端 | Checker 适用场景、文件协议、退出码、限制、本地测试、上传 |
| [server/09-catalog-sync.md](server/09-catalog-sync.md) | 运维、后端 | 外部题库数据模型、读取接口与当前手工维护方式 |
| [server/10-testing.md](server/10-testing.md) | 后端、运维 | Python pytest 黑盒测试：目录、前置条件、fixture、标记、CI、排障 |
| [server/11-interactive.md](server/11-interactive.md) | 出题者、后端、运维 | 交互题通信协议、文件与退出码、双 box/FIFO、限制、安全边界、示例与本地测试 |

## 4. 文档规范

| 文档 | 读者 | 内容 |
| --- | --- | --- |
| [spec/README.md](spec/README.md) | 文档编写者、评审者 | 规范索引（通用、后端、前端）、分层规则、阅读顺序、维护要求 |
| [spec/01-directory.md](spec/01-directory.md) | 文档编写者 | 目录结构、各目录写什么、文档边界、入口与索引、文档依据 |
| [spec/02-files.md](spec/02-files.md) | 文档编写者 | 文件名、编号、拆分粒度、图片附件命名 |
| [spec/03-structure.md](spec/03-structure.md) | 文档编写者 | 标题层级、编号、返回链接、相关文档 |
| [spec/04-writing.md](spec/04-writing.md) | 文档编写者 | 语言风格、结构化表达、代码块、表格与单位、链接与安全 |
| [spec/05-maintenance.md](spec/05-maintenance.md) | 文档编写者、评审者 | 变更同步规则、提交前评审清单 |
| [spec/server/README.md](spec/server/README.md) | 后端开发、运维 | 后端规范索引、适用范围、与通用规范的关系 |
| [spec/server/01-api-docs.md](spec/server/01-api-docs.md) | 后端开发、接口评审者 | API 文档文件划分、单接口必写内容、通用约定、内部接口、接口模板 |
| [spec/server/02-technical-docs.md](spec/server/02-technical-docs.md) | 后端开发、运维 | 后端技术文档主题划分、每篇文档的要求 |
| [spec/server/03-templates.md](spec/server/03-templates.md) | 后端开发、运维 | 技术文档模板、排障条目模板 |
| [spec/client/README.md](spec/client/README.md) | 前端开发 | 前端规范入口（由前端维护，内容待补充） |

## 5. 阅读路径

| 你的角色 | 建议顺序 |
| --- | --- |
| 前端开发 | [根 README](../README.md) 了解功能 → [API 通用约定](api/README.md) → [前端 API 索引](api/frontend/README.md) → 按页面跳转领域文档 |
| 后端开发 | [后端总览](server/README.md) 跑起来 → [架构设计](server/01-architecture.md) → [数据库设计](server/02-database.md) → [判题设计](server/03-judge.md) → [开发指南](server/05-development.md) → [后端测试](server/10-testing.md) |
| 判题机运维 | [部署与运维](server/04-deployment.md) → [Isolate 沙箱运维](server/06-isolate.md) → [判题 Agent 部署与运维](server/07-judge-agent.md) → [内部判题 API](api/judge/README.md)（含 WS 控制面、setup 心跳与断线重连） |
| 出题者 | [自定义判题器](server/08-special-judge.md) → [交互题](server/11-interactive.md) → [题目与测试数据 API](api/frontend/03-problems.md) |
| 外部题库维护 | [外部题库数据维护](server/09-catalog-sync.md) → [数据库设计](server/02-database.md) |
| 文档编写与评审 | [通用文档规范](spec/README.md) → 按章节阅读；后端再读 [后端文档规范](spec/server/README.md)，前端再读 [前端文档规范](spec/client/README.md)；提交前用 [维护与评审](spec/05-maintenance.md) 的清单自查 |

## 6. 维护约定

- API 行为有变化时，先更新 `docs/api/` 下对应的领域文档，再改实现；接口字段、枚举、错误码、权限变化必须同步。
- 表结构、索引或迁移脚本变化时，同时更新 [数据库设计](server/02-database.md) 与 `server/src/main/resources/db/schema.sql`。
- 配置项、默认值或环境变量变化时，更新 [部署与运维](server/04-deployment.md) §3 的环境变量总表；测试专用环境变量（`IOJ_TEST_*`）以 [后端测试](server/10-testing.md) 为准；其他文档只链接，不复制默认值。
- 架构或模块边界变化时，更新 [架构设计](server/01-architecture.md) 和 [开发指南](server/05-development.md)。
- 部署方式、依赖或端口变化时，更新 [部署与运维](server/04-deployment.md) 和根 `README.md` 的快速开始。
- 外部题库数据模型、读取或维护流程变化时，更新 [外部题库数据维护](server/09-catalog-sync.md) 与 [数据库设计](server/02-database.md)。
- 核心流程、状态机或协议变化时，更新 [判题设计](server/03-judge.md) 与 [内部判题 API](api/judge/01-internal-api.md)；涉及交互题时同步更新 [交互题](server/11-interactive.md)。
- 测试目录、依赖、fixture、标记或 CI 测试流程变化时，更新 [后端测试](server/10-testing.md)。
- 新增、重命名或删除文档时，在同一次修改中更新本索引和所有相对链接。
- 文档规范变化时，同步更新 `docs/spec/` 各章节（含 `server/`、`client/` 子目录）、[文档规范索引](spec/README.md) 与本索引，并检查现有文档是否与新规范冲突。
- 文档中不得出现真实密码、令牌、密钥、连接凭据、用户邮箱或个人信息；示例统一使用 `<token>`、`<password>`、`<host>` 等占位符。
