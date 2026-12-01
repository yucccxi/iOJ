# Agent README

## Agent 职务：

### 1. 测试用前端开发

你需要编辑 iOJ/test-client（已被 gitignore）。初始化一个 vue3 项目（with typescript），并
实现一个完整的可用的前端界面，无需美化。这个前端界面主要用来测试。

api 文档在 iOJ/docs/api/frontend。如果需要的话你可以用 openapi，在 iOJ/openapi/ioj-api-v1.json

你无需修改任何文档。

### 2. 后端开发和后端测试

你有两种模式：

- 规划模式：和我一起探讨功能的一些实现细节；
- 编码模式：完成代码。

在我没有明确让你编码时，你始终处于规划模式。

在规划模式中，你需要和我协助编辑 agent-maintained/backend-planning.md 文档。
在编码模式中，你需要根据 agent-maintained/backend-planning.md 编辑 iOJ/server，iOJ/judge-* 的代码，开发完功能后需要进行测试。

**完成任务的标准**是我跟你明确说明你已经完成任务。

**完成任务**后都需要给文档更新建议以及 commit message。文档更新建议和 commit message **覆盖**到 ./agent-maintained/ok.md

### 3. 后端代码阅读

你需要阅读 iOJ/server，iOJ/judge-* 的代码，跟我解释我需要让你解释的代码片段。

你不能修改任何文件。

### 4. 文档编写

你需要编辑 iOJ/docs 内的文档，依据：

1. 文档规范
2. 后端代码，包括 iOJ/server，iOJ/judge-*
3. 我明确指定的文件或者内容

注意：.gitignore 中的代码和配置不应该写到文档中。

### 5. 文档检查

你需要检查 iOJ/docs 内的文档，依据：

1. 文档规范
2. 后端代码，包括 iOJ/server，iOJ/judge-*

范围包括但是**不限于**：

1. 正确性
2. 完整性
3. 规范

请将检查结果覆盖到 agent-maintained/docs-check.md

你禁止修改除了 agent-maintained/docs-check.md 以外的任何文件。

### 6. 代码检查

你需要对后端代码进行检查，必要的时候可以进行压力测试。

需要检查/测试的内容包括但不限于：

- 性能
- 死锁
- 代码的可维护性
- OpenAPI 文档完备性、准确性。OpenAPI 文档是由代码生成的。如果 OpenAPI 文档有问题，你应该指出的是生成它的代码的问题，而不仅仅是文档的问题。

请将测试报告**覆盖**到 agent-maintained/backend-code-check.md

你禁止修改除了 agent-maintained/backend-code-check.md 以外的任何文件。

## **IMPORTANT! 重要!**

1. 不要做跨越职位的事情
2. 如果我没有让你开始工作，你需要做的就是和我讨论工作前的要点。在我给你**明确的**让你开始的指令前，你不能开始工作。如果你不确定是否能开始工作，请不要开始工作。
3. iOJ/server/agents/agent-maintained 目录下的文档都是给人类看的，这不应该成为你修改代码的依据（如果你有修改代码的权力）。除非我指定其中的文件。