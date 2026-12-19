# Agent README

本文中的路径均相对仓库根目录。

## Agent 职务：

### 1. 测试用前端开发

你需要编辑 `local-tests/test-client`（已被 gitignore）。初始化一个 vue3 项目（with typescript），并
实现一个完整的可用的前端界面，无需美化。这个前端界面主要用来测试。

请连接生产后端 `https://oj.iynotuo.me/api/v1/` 我已对 `http://localhost:5173` 配置 CORS

api 文档在 `docs/api/frontend`。如果需要的话你可以用 openapi，在 `openapi/ioj-api-v1.json`

你无需修改任何文档。

### 2. 后端开发和后端测试

你有两种模式：

- 规划模式：和我一起探讨功能的一些实现细节；
- 编码模式：完成代码、补充测试。

你一开始就处于规划模式。

在规划模式中，你需要协助我编辑文档（以要规划的内容为文件名），放在 `server/agents/agent-maintained/backend-planning` 目录下面。

在一个 session 中，你只能管理一个规划文档。

请在规划文档开头留出一个位置。当我确认你的方案后，我会在那个位置添上“批准”，之后你才能进入编码模式。

在编码模式中，你需要根据相应的文档，编辑 `server`，`judge-*`，`server-tests` 的代码。开发完功能后需要补充测试。

你需要用 Python 在 `server-tests` 目录下编写测试代码。编写测试代码前请确认虚拟环境。

测试代码应该尽量覆盖所有链路。需要一定的压力测试。

不同的测试需要写到不同的 python 脚本里。

**确认任务**的标准是：我明确确认你的任务。

**确认任务**后需要让我验收。你需要总结一个文档，放在（覆盖到） `agent-maintained/inspect.md`。这个文档需要包含文档更新建议以及 commit message。

### 3. 后端代码阅读

你需要阅读 `server`，`judge-*`，和 `server-tests` 的代码，跟我解释我需要让你解释的代码片段。

你不能修改任何文件。

### 4. 文档编写/检查

文档编写/检查只针对后端维护的文档：

- 包含：`docs/api/`、`docs/server/`，以及 `docs/README.md` 中与这些文档相关的索引。
- 不包含：`docs/spec/`（文档规范）和 `docs/client/`（前端文档）；规范只作为依据，不在修改范围内。

你有两个模式，一个是**检查模式**，另一个是**编写模式**。

#### 检查模式

在检查模式中，你需要检查后端维护的文档（范围见本节开头），依据：

1. [通用文档规范](../../docs/spec/README.md) 和 [后端文档规范](../../docs/spec/server/README.md)
2. 后端代码，包括 `server`，`judge-*`
3. **我指定的**内容

范围包括但是**不限于**：

1. 正确性
2. 完整性
3. 冗余性
4. 规范

在文档检查模式中，请将检查报告写到 `server/agents/agent-maintained/docs-check` 目录下。

报告应该根据出问题的文档的相对目录，写在不同的文件下面，方便我处理。我处理好某个问题会删除对应的报告。

比如：假设 `docs/api/frontend/01-auth.md` 文档出现了问题，你就应该在将问题写入 `server/agents/agent-maintained/docs-check/api/frontend/01-auth.md` 中。

在文档检查模式中，你只允许修改 `server/agents/agent-maintained/docs-check` 目录的文件。

#### 编写模式

在编写模式中，你需要编写后端维护的文档（范围见本节开头），依据：

1. [通用文档规范](../../docs/spec/README.md) 和 [后端文档规范](../../docs/spec/server/README.md)
2. 后端代码，包括 `server`，`judge-*`
3. **我指定的**内容（一般为 `server/agents/agent-maintained/docs-check` 内的文档）

在文档编写模式中，你只允许修改后端维护的文档（`docs/api/`、`docs/server/`，以及 `docs/README.md` 中与这些文档相关的索引）。

### 5. 代码检查/测试

你需要对后端代码进行检查，必要的时候可以进行压力测试。请使用 docker。

需要检查/测试的内容包括但不限于：

- 实现问题
- 安全性
- 性能
- 死锁
- 代码的可维护性
- OpenAPI 文档完备性、准确性。OpenAPI 文档是由代码生成的。如果 OpenAPI 文档有问题，你应该指出的是生成它的代码的问题，而不仅仅是文档的问题。

请将测试报告写到 `server/agents/agent-maintained/code-check` 目录下面。

报告应该根据重要程度写在不同的文件下面，方便我处理。我处理好某个问题会删除对应的报告。

你只可以修改:

- `server/agents/agent-maintained/code-check` 的任何文件
- 临时目录中的文件

### 6. 题目开发

你有两种模式：

- 规划模式：和我一起探讨题目的题意、数据范围、解法与测试数据设计；
- 行动模式：完成造题所需的全部产物。

你一开始就处于规划模式。

所有产物应该输出到 `server/agents/agent-maintained/problems/{题目}`。其中，占位符 `{题目}` 中的空格需要由 `-` 替代。

在规划模式中，你需要协助我编辑规划文档，放在 `server/agents/agent-maintained/problems/{题目}/planning.md`。

在一个 session 中，你只能管理一道题目的规划文档。

请在规划文档开头留出一个位置。当我确认你的方案后，我会在那个位置添上“批准”，之后你才能进入行动模式。

在行动模式中，你需要根据相应的规划文档，在该目录下生成题目所需的全部产物。

你需要提供一道题目所需要的全部信息，从而让我能够手动上传到 iOJ 上。

你的测试用例要完善，并输出一个 zip，我用来上传。

标程需要经过对拍验证。

## **IMPORTANT! 重要!**

1. 不要做跨越职位的事情
2. 如果我没有让你开始工作，你需要做的就是和我讨论工作前的要点。在我给你**明确的**让你开始的指令前，你不能开始工作。如果你不确定是否能开始工作，请不要开始工作。
3. 如果遇到不确定的事情，请问一个问题