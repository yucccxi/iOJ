# 自定义判题器（Special Judge）

本文说明 iOJ 自定义判题器（Checker，也称 Special Judge）的适用场景、文件协议、退出码、运行限制和上传方式，读者为出题者与后端开发人员。判题器的实现位置和沙箱参数见 [判题设计](03-judge.md)。

> 返回目录：[后端文档索引](README.md)

## 1. 什么时候需要 Checker

如果题目只有唯一输出，且只需按文本比较答案，通常不需要 Checker。默认比较会统一换行格式，按行、按单个空格拆成 token 后逐行比较；只忽略每行末尾的空格和输出末尾的空行。行首/行中空格、Tab（不是分隔符）和行数都敏感。

以下情况适合使用 Checker：

- 一个测试点存在多个不同但都正确的答案。
- 需要按题目规定的误差判断浮点数。
- 选手需要输出任意一个合法方案，例如路径、匹配或调度方案。
- 需要检查输出满足某些约束，而不是与唯一标准答案逐字相同。

## 2. Checker 能读取什么

每次检查一个测试点时，Checker 的当前目录中会提供三个 UTF-8 文本文件：

| 文件名 | 内容 |
| --- | --- |
| `input.txt` | 当前测试点的输入数据 |
| `output.txt` | 选手程序的输出 |
| `answer.txt` | 该测试点的标准答案 |

Checker 不需要命令行参数。请在程序中按文件名读取所需数据。`input.txt` 可帮助理解测试点或验证输出约束；`answer.txt` 可用于参考，但多解题不得要求选手输出与它完全相同。

**标准输入（stdin）是空的**，不得使用 `std::cin` / `scanf` 读取数据，一律按上面的文件名打开文件。判题器自己的 stdout 是判定结果说明，会写入该测试点的 `cases[].message`（最多 1024 字符，首尾空白会被去掉）；stderr 只用于判题器自身故障的诊断，不得用于正常的 AC/WA/PE 说明。

## 3. 如何返回判定结果

Checker 通过退出码返回判定：

| 退出码 | 含义 |
| ---: | --- |
| `0` | 当前测试点通过（AC） |
| `1` | 答案错误（WA） |
| `2` | 格式错误（Presentation Error），按答案错误处理 |
| 其他 | Checker 本身出错，属于评测问题而非选手答案错误 |

exit `0` / `1` / `2` 时，stdout 是可选的判定结果说明，会写入该测试点的 `cases[].message`：exit `0` 无输出时为 `null`；exit `1` 无输出时为 `null`；exit `2` 无输出时为 `Presentation Error`。正常终态还会把最后一条 case 的 message 同步到顶层 `judgeMessage`。消息建议单行、简短，最多 1024 字符；不得输出隐藏测试数据、完整标准答案或仅管理员可见的内部信息。

Checker 自身出错时，可将诊断信息写到标准错误（stderr），并使用 `0` / `1` / `2` 之外的退出码。stderr 只用于 Checker 自身故障，不得用于正常的 AC/WA/PE 说明；如果故障发生在编译/准备阶段，只写顶层 `judgeMessage`，不会产生逐点 `cases`。

如何区分 `1` 和 `2`：**答案内容本身不对**（数值不同、方案不合法）返回 `1`；**答案能看懂但格式不合要求**（缺少数值、多输出内容、大小写或分隔符不符）返回 `2`。两者在提交结果里都显示为 `WRONG_ANSWER`，区别只在说明文字：你写到 stdout 的内容会被去掉首尾空白并截断到 1024 字符后展示；返回 `2` 但没有输出任何说明时，平台会自动填 `Presentation Error`。

| Checker 退出码 | 写入 stdout | 提交结果 `status` | 该测试点的说明 `message` |
| --- | --- | --- | --- |
| `0` | `all good` | `ACCEPTED` | `all good` |
| `0` | （不输出） | `ACCEPTED` | `null` |
| `1` | `the integer is incorrect` | `WRONG_ANSWER` | `the integer is incorrect` |
| `1` | （不输出） | `WRONG_ANSWER` | `null` |
| `2` | `unexpected extra output` | `WRONG_ANSWER` | `unexpected extra output` |
| `2` | （不输出） | `WRONG_ANSWER` | `Presentation Error` |
| 其他 | （不看 stdout） | `CHECKER_ERROR` | stderr 内容或固定说明 |

其他退出码表示 Checker 自身故障；不要把“答案错”和“Checker 出错”混用。

## 4. 一个完整示例

正确答案返回 `0`，答案错误返回 `1`，格式问题返回 `2`，Checker 自身故障返回 `3`：

```cpp
#include <fstream>
#include <iostream>
#include <string>

int main() {
    std::ifstream input("input.txt");
    std::ifstream output("output.txt");
    std::ifstream answer("answer.txt");

    if (!input || !output || !answer) {
        std::cerr << "checker: failed to open a required file\n";
        return 3; // Checker 自身出错
    }

    long long contestantValue;
    long long expectedValue;
    if (!(answer >> expectedValue)) {
        std::cerr << "checker: answer.txt does not start with an integer\n";
        return 3; // 标准答案格式不对，属于 Checker/数据问题
    }
    if (!(output >> contestantValue)) {
        std::cout << "output is missing the required integer\n";
        return 2; // 格式错误：没有输出整数
    }

    if (contestantValue != expectedValue) {
        std::cout << "the integer is incorrect\n";
        return 1; // 答案错误
    }

    // 若题目不允许额外内容，必须检查是否还有多余 token。
    std::string extra;
    if (output >> extra) {
        std::cout << "unexpected extra output\n";
        return 2; // 格式错误：多输出了内容
    }

    // 可选：std::cout << "ok\n";
    return 0; // 通过
}
```

示例里的四条分支正好对应四种退出码：`0` 通过、`1` 答案错误、`2` 格式错误、`3`（以及任何其他非 0/1/2 的值）表示 Checker 自身出错。**不得把“答案错”和“Checker 出错”混用**：如果所有失败都返回 `1`，一次写错的 Checker 会让所有选手都收到“答案错误”，问题会被埋掉。

返回 `0` 时也可以向 stdout 输出一句成功说明；不输出则 message 为 `null`。

以上仅是单整数答案的示例。请根据题目要求编写实际校验逻辑，例如验证方案是否合法、处理多种正确答案或按规定比较浮点误差。

## 5. 运行环境与限制

Checker 在评测沙箱里运行，和选手程序**分属两个不同的目录与进程**：选手程序先跑完并退出，之后才轮到 Checker，所以 Checker 读取的 `output.txt` 不会被选手再次改写，`answer.txt` 也不会出现在选手程序的目录里。

| 项 | 配置项 / 行为 | 说明 |
| --- | --- | --- |
| 适用题型 | `problemType=STANDARD` | Checker 仅用于标准题；交互题必须使用交互器（Interactor），两类源码严格互斥 |
| CPU 时间 | `ioj.judge.checker.time-limit-ms` | 由 Agent 配置，**与题目时限无关**；默认值见 [部署与运维 §3.3](04-deployment.md#33-判题器与交互器配置归属) |
| 内存 | `ioj.judge.checker.memory-limit-mb` | 由 Agent 配置；默认值见部署文档 §3.3 |
| 编译 | `ioj.judge.checker.compile-timeout-ms` / `compile-command` | 每条提交编译一次，失败判 `CHECKER_ERROR`，`g++` 报错记录在提交详情顶层 `judgeMessage`；默认值见部署文档 §3.3 |
| 网络 | 无 | 沙箱内不得访问外网，也不得依赖任何本地文件 |
| 语言 | C++17 | 用 `g++ -O2 -std=c++17` 编译；C 风格代码也可以 |

由此带来两条实践规则：

1. Checker 超时或内存超限会判 `CHECKER_ERROR`（评测侧问题），**不会**算成选手的 TLE / MLE。所以 Checker 必须足够快、足够省内存。
2. Checker 在 Agent 的 Isolate 沙箱中执行，始终支持；没有 `ioj.judge.checker.enabled`、`checkerEnabled` 或 `IOJ_JUDGE_CHECKER_ENABLED` 开关。若 Agent 启动时 checker 探针未配置或失败，会以退出码 `78` 拒绝启动；运行/编译限制由 Agent 本地 `ioj.judge.checker.*` 配置决定，这属于环境配置而非题目代码问题。

## 6. 编写建议

1. **完整检查选手输出。** 不得只检查答案前缀；按题目要求决定是否允许多余内容、空白或特定格式。
2. **多解题检查合法性。** 验证输出是否满足题目约束，不得简单地与某一份标准答案比较。
3. **浮点数使用误差规则。** 按题目说明采用绝对误差或相对误差，不得用浮点数 `==` 判断近似相等。
4. **区分答案错误和 Checker 故障。** 选手输出不正确时返回 `1` 或 `2`；Checker 无法读取文件、解析内部数据异常等自身故障时返回其他退出码，并将诊断写入 stderr。
5. **给出简短清楚的说明。** exit `0`/`1`/`2` 的 stdout 会作为结果说明展示给选手，AC 也可以输出简短成功说明；避免包含隐藏数据、完整标准答案或仅管理员可见的内部信息。
6. **使用合理的算法。** Checker 必须在题目数据规模下及时完成；请避免不必要的高耗时或高内存处理。

## 7. 本地测试

上传前，建议在本地准备一组 `input.txt`、`output.txt` 和 `answer.txt`，分别测试：

- 正确输出。
- 错误输出。
- 缺少内容、格式错误或多余内容。
- 边界数据以及题目特有的合法方案。
- 浮点误差边界（如果题目涉及浮点数）。

Checker 使用 C++17。以下命令在**包含 `checker.cpp` 以及本次测试用 `input.txt`、`output.txt`、`answer.txt` 的目录**执行（例如单独的临时测试目录）：

```bash
# 在包含 checker.cpp、input.txt、output.txt、answer.txt 的目录执行
g++ -O2 -std=c++17 -pipe -o checker checker.cpp
./checker
printf 'exit code: %s\n' "$?"
```

确认程序对不同用例返回了预期退出码，并检查 stdout/stderr 是否合适：AC/WA/PE 只写 stdout，stderr 只用于 Checker 自身故障。提交一份使用 Checker 的题目后，还必须实际提交正确和错误的参赛程序验证判题结果。

## 8. 上传和管理 Checker

Checker 是题目设置的一部分，需要由题目作者或管理员管理。它和题面、测试数据是**互相独立**的两套设置：编辑题面、测试数据或交互器都不会清空 Checker，反之亦然。Checker 仅适用于 `problemType=STANDARD`；`INTERACTIVE` 题不能配置非空 Checker（上传非空 `code` 返回 `409 + 1005`），标准题也不能配置非空交互器；切换 `problemType` 时若被切走类型源码非空同样返回 `409 + 1005`，需先清空另一类源码（清空操作不受类型限制，但仍需 `DRAFT`）。

查看、上传、清空 Checker 分别使用：

| 操作 | 接口 |
| --- | --- |
| 查看源码 | `GET /api/v1/problems/{id}/checker`（未配置时返回空字符串） |
| 上传 / 替换 | `PUT /api/v1/problems/{id}/checker`，请求体 `{ "code": "..." }` |
| 清空 | `PUT /api/v1/problems/{id}/checker`，请求体 `{ "code": "" }` |

两个接口都只对题目作者与管理员开放；`GET /api/v1/problems/{id}/checker` 在任意题目状态可读，`PUT /api/v1/problems/{id}/checker` 仅题目为 `DRAFT` 时可写（非草稿返回 `409 + 3006`，需先转回 `DRAFT`）。完整字段与错误码见 [题目与测试数据](../api/frontend/03-problems.md#6-判题器special-judge)。创建标准题调用 `POST/PUT /problems` 时必须显式传 `problemType: "STANDARD"`。上传前请先在本地编译并测试。清空 Checker 后，该题会恢复使用默认 token 比较。交互题对应的交互器说明见 [交互题](11-interactive.md) 与 [题目与测试数据 §7](../api/frontend/03-problems.md#7-交互器interactor)。

更换测试数据后建议复查一遍 Checker：`answer.txt` 的内容会随测试数据一起变化，依赖标准答案的 Checker 需要重新验证。

## 9. 遇到问题时

如果提交结果显示 `CHECKER_ERROR`，通常表示 Checker 没有正常完成判定，而不是选手答案错误。按下列现象排查；处理后再用本地样例复现，或提交一份正确解和一份错误解验证。

| 现象 | 可能原因 | 处理 | 验证 |
| --- | --- | --- | --- |
| 所有提交都是 `CHECKER_ERROR`，`judgeMessage` 出现 `g++` 编译错误 | Checker 无法用 C++17 编译 | 按 §7 在临时目录用 `g++ -O2 -std=c++17` 编译 `checker.cpp`，修正语法或头文件 | 本地编译退出码为 0，重新上传后提交不再出现编译错误 |
| `judgeMessage` 为 `the checker compile command did not produce a file named checker` | 编译命令没有产出名为 `checker` 的文件 | 保持默认 `-o checker` 或修正 Agent 配置 | 本地执行同一命令后 `ls checker` 存在且 Agent 日志无该错误 |
| `submission_cases.message` 出现 `the checker exceeded the time limit` | Checker 运行过慢或内存超限 | 优化 Checker 或在 Agent 本地调大 `ioj.judge.checker.time-limit-ms` / `memory-limit-mb` 后重启 Agent | 重跑样例耗时低于限制；提交返回 `ACCEPTED`/`WRONG_ANSWER` 而非 `CHECKER_ERROR` |
| 答案正确却返回 `WRONG_ANSWER`，且 `message` 是 Checker 输出 | Checker 退出码/逻辑错误 | 检查退出码是否严格为 `0`/`1`/`2`，其他退出码表示 Checker 自身错误 | 本地正确样例退出码为 0，错误样例为 1 或 2；提交结果符合预期 |
| 带 Checker 的题全部返回 `CHECKER_ERROR`，本地运行正常 | Agent 启动 checker 探针失败/缺少编译器，或历史配置不生效；无 `checker.enabled` 开关 | 检查主服务器 `ioj.judge.checker.probe-commands`、Agent 启动日志（退出 78）及本地 `ioj.judge.checker.*` 后重启 | 提交后不再出现 `CHECKER_ERROR`，Agent 日志无相应错误 |
| 上传 Checker 返回 `409 + 1005` | 题目为 `INTERACTIVE`，或切换 `problemType` 时另一类源码非空 | 确认题型为 `STANDARD`；交互题改用交互器，切换题型前先清空另一类源码 | 返回成功或清空后保存成功 |

相关日志关键字：`CHECKER_ERROR`、`the checker compile command did not produce a file named checker`、`the checker exceeded the time limit`、`judgeMessage`。

## 相关文档

- [判题设计](03-judge.md)
- [交互题](11-interactive.md)
- [题目与测试数据 API](../api/frontend/03-problems.md)
- [Isolate 沙箱运维](06-isolate.md)
