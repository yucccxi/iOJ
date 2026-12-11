# iOJ 前端规则（`client/`）

> 导航：[`client/AGENTS.md`](../../client/AGENTS.md) ｜ [全局偏好](file:///Users/fallingsakura/.agents/AGENTS.md) ｜ [`TODO.md`](./TODO.md) ｜ [接口契约 `docs/api/`](../api/README.md)

怎么读：每条规则先是一句话结论，缩进的小点是原因或细节，只在需要时看。第 1 节每次交付前都要跑；遇到奇怪现象先查第 6 节。

---

## 1. 交付前门禁

在 `client/` 下执行。改了代码至少跑第一行；新增或重命名路由文件、改构建配置或依赖、准备交付时再跑第二行。

```sh
pnpm exec tsc -b && pnpm lint && pnpm format:check   # 类型 + lint + 格式
pnpm build                                           # 完整构建
```

- Vite 开发服务和 ESLint 都不检查 TS 类型，所以 `tsc -b` 不能省（增量检查，很快）。
- 新增或重命名了 `src/routes/` 下的文件，先跑一次 `pnpm exec vite build` 生成 `src/routeTree.gen.ts`，否则 `tsc -b` 会报错。
- **Pre-commit formatting**：提交时 [`.githooks/pre-commit`](../../client/.githooks/pre-commit) 调 lint-staged，对暂存的 `client/` 文件跑 `prettier --write` 并重新暂存。
  - 只处理暂存内容；同一文件里未暂存的改动会先藏起来，提交后放回。
  - 格式化改到的行和未暂存的改动挨着时，补丁放不回去，lint-staged 会还原现场并中止提交；先 `pnpm format` 再暂存即可。
  - hook 靠 `pnpm install` 的 `prepare` 脚本设置 `core.hooksPath`，新克隆的仓库装一次依赖才生效。
- **CI gate**：push 到 `main` 后 [`deploy-client.yml`](../../.github/workflows/deploy-client.yml) 依次跑 `lint`、`format:check`、`build`，任一失败就不部署。

---

## 2. 工具链与代码写法

### 包管理与依赖

- **Only `pnpm`**：只用 `pnpm`，不用 `npm` / `yarn` / `bun`。
  - 其他包管理器会改坏 [`pnpm-lock.yaml`](../../client/pnpm-lock.yaml)，也会绕过 [`pnpm-workspace.yaml`](../../client/pnpm-workspace.yaml) 里的 `allowBuilds` 原生构建拦截。
  - 非交互式 shell 找不到 `pnpm` 时用 `~/Library/pnpm/bin/pnpm`。
- **Locked versions**：`typescript` 锁在 `~6.0.3`，`katex` 锁在 `~0.18.10`。
  - TS 7 删掉了旧的 JS API，`typescript-eslint` 和 `openapi-typescript` 会崩。
  - `marked-katex-extension` 要求 `katex < 0.19`。

### TypeScript

- **No `enum` / `namespace`**：`erasableSyntaxOnly` 开着（[`tsconfig.app.json`](../../client/tsconfig.app.json)），枚举写成 `as const` 数组，类型用 `(typeof arr)[number]` 推导。
  - 构造函数参数属性（`constructor(readonly code: number)`）也不行：字段要显式声明，在构造函数里赋值。
- **`import type`**：只导入类型时写 `import type { ... }`（`verbatimModuleSyntax`）。
- **`@/` alias**：`@/` 指向 `./src/`；TS 6 弃用了 `baseUrl`，`tsconfig` 里只留 `paths`。
- **Components export components only**：`src/components/` 下的文件不能同时导出工具函数或常量，只有 `src/routes/**/*.tsx` 豁免（[`eslint.config.js`](../../client/eslint.config.js)）。
  - 工具函数放 `src/lib/`，常量放 `src/api/`，或者改成组件 prop（如 `PlatformMark` 的 `fallback`）。导出类型不受影响。
- **`ref` is a prop**：React 19 直接把 `ref` 当普通 prop 传（如 [`Popover.tsx`](../../client/src/components/ui/Popover.tsx) 的 `TriggerProps`），不用 `forwardRef`。

### Tailwind 类名

- **No arbitrary pixels**：不写 `w-[91px]` 这类任意值（`border-[1.5px]` 除外），换算成 `--spacing` 倍数或语义 token。
  - 1 单位 = 4px，可以带小数：`w-22.75`、`h-6.5`、`max-w-325`。
  - 圆角用 `rounded-control`、`rounded-layer`、`rounded-popover`、`rounded-tile`、`rounded-sm`、`rounded-md`。
- **Complete class names**：不拼接类名（如 `` `text-rating-${c}` ``），写完整字面量，见 [`rating.ts`](../../client/src/lib/rating.ts)。
- **One class per property**：同一个元素上不要同时出现两个设置同一属性的类（如两个 `px-*`、`hidden` 和 `flex`），哪个生效没有保证。
  - 要覆盖时换一个更具体的属性（`pl-*` / `pr-*` 排在 `px-*` 之后，能稳定盖过它），或用变体（`max-lg:w-full` 盖 `w-82.5`，变体类排在基础类之后）。
  - 无条件隐藏一个带 `flex` 的元素用 HTML `hidden` 属性：preflight 给 `[hidden]` 写了 `display: none !important`。

### 格式化与图标

- **Prettier**：80 列折行，插件先排序类名再折行（[`prettier.config.js`](../../client/prettier.config.js)），提交前跑 `pnpm format`。
  - 存在普通 JS 变量里的类名字符串不会被折行；`labelClassName` 属性会。
- **Lucide defaults**：[`main.tsx`](../../client/src/main.tsx) 已包了 `<LucideProvider size={16} nonScalingStroke>`，16px 图标不用再传 `size`。
  - 线宽固定 2px；不要用已废弃的 `absoluteStrokeWidth`。

---

## 3. 设计系统与界面

通用视觉规则见 [`design-tweaks`](file:///Users/fallingsakura/.claude/skills/design-tweaks/SKILL.md)，这里只写 iOJ 的实现约定。设计变量都在 [`src/index.css`](../../client/src/index.css)。

### 页面布局

- **Page width**：顶栏和页面共用一个容器（[`__root.tsx`](../../client/src/routes/__root.tsx)），默认 1300px（`max-w-325`）。
  - 阅读为主的页面在路由上设 `staticData: { narrowLayout: true }`，容器连同顶栏收到 1200px（`max-w-300`），卡片边缘和 logo 始终对齐。
  - 题目详情页：题面自适应约 850、侧栏 330、两栏间距 20。
  - 宽度切换有 0.3 秒过渡，开启「减少动态效果」时不播放。
- **Problem page scrolling**：题目详情页整页滚动，顶栏和侧栏都跟着页面滚走。
  - 右下角放 [`ScrollToTopButton`](../../client/src/components/ui/ScrollToTopButton.tsx)：滚过一屏后出现，开「减少动态效果」时直接跳回顶部。
  - 试过但放弃的做法：侧栏 `sticky`（切换视图时路由滚回顶部，侧栏跟着跳位，鼠标下的按钮就换了）；自动隐藏顶栏 + 题面顶边吸顶（用页面底色遮挡，在 Glass 半透明卡片和投影下会露出直角）；题面卡片内部滚动（鼠标在侧栏上滚动时题面不动，切换视图后的位置恢复也要分宽窄屏两套）。
- **Pending skeleton for split routes**：路由开了 `autoCodeSplitting`，首次进入时路由要等组件代码下载完才切页；点进去能感到停顿的路由设 `pendingComponent` + `pendingMs: 0`，先切页显示骨架屏。
  - 题目详情页：组件代码约 390 kB（KaTeX、marked、highlight.js）。
  - 提交记录列表：生产构建只有约 9 kB，但开发服务器首次进入要逐个编译模块，从题目页「查看全部提交记录」点进去会停顿。
  - `pendingComponent` 不在默认的拆分组里，会进首屏主包，所以骨架屏本身不用等下载，也别让它 import 大组件。
  - 骨架屏和页面自己在数据到达前的样子一致（题目详情页是同一个组件，提交记录列表是同样的筛选栏、表头和行高），所以 `pendingMinMs` 设为 0，不会闪。

### 主题

- **Semantic classes only**：组件直接用语义类（`bg-layer`、`text-fg`），不写 `dark:*`。
  - `@theme static` 定义默认浅色变量（`static` 防止没被直接引用的变量在构建时被裁掉），`:root[data-theme="dark"]` 和 `:root[data-theme="glass"]` 覆盖同名变量。
- **Theme store**：主题只经 [`theme.ts`](../../client/src/lib/theme.ts) 读写，存在 `localStorage` 的 `ioj-theme`；`default` 主题会移除 `<html>` 的 `data-theme`。
  - [`index.html`](../../client/index.html) 的内联脚本在打包脚本之前应用主题，键名和取值要和 `theme.ts` 一致；`<body>` 带 `bg-canvas`，深色主题不闪白。
- **Don't borrow state tokens as fills**：`--color-hover` 只用于 `hover:` 状态；浮层里的底色用 `--color-popover-inset`（[`InPlaceSelect`](../../client/src/components/ui/InPlaceSelect.tsx) 展开面板）。
  - hover 要叠在 layer 和 surface 两种底色上，所以深色主题里是半透明；浮层底色是半透明的话，会透出下面的行。
  - 深色主题的 `--color-popover-inset` 是把 hover 叠在 `--color-surface` 上算出的不透明色；浅色和 Glass 主题直接引用 hover（Glass 面板有毛玻璃，半透明也不会透出下面的内容）。
- **Status colors**：每种评测结果一个 `--color-status-*`（PND 和 JDG 共用灰色底）；新增或改动非灰色的状态色，要同步改 Glass 主题的覆盖值和 `.judging-flow` 的色带（按色相排）。
  - JDG 的色带在所有非灰色状态色之间流动，漏改会让 JDG 少一种颜色或留着旧颜色。
  - 图例里的徽章（如状态筛选菜单）传 `still`，JDG 只显示静止的一帧。
- **Glass-only blur**：毛玻璃只写 `glass:backdrop-blur-layer`，不写无前缀的 `backdrop-blur-layer`。
  - 哪怕是 `blur(0px)`，`backdrop-filter` 也会让 Chrome 建合成层，窗口缩窄、侧栏下移时可能不重绘，显示成空白。

### 面板与卡片

- **Use `Layer`**：卡片和页面主体面板都用 [`Layer`](../../client/src/components/ui/Layer.tsx)（`Card` 也基于它），外框是 `ring-1 ring-line-glass ring-inset`，不用 `border`。
  - `border` 占 1px 布局空间，会让表格各列偏 1px。
- **Card padding**：`Card` 左右 `px-card-x`（20px），上 `pt-card-y-text`（16px），下 `pb-card-y-edge`（20px）。
  - 按视觉留白规则 S1：上边贴着标题文字，文字行高自带留白，所以比实心边少 4px。

### 文字

- **Text tokens**：只用 `index.css` 里的 22 个 `text-*` token（自带行高和默认字重），同字号要加粗时叠加 `font-bold` / `font-medium`。
  - 等宽 token 还要加 `font-mono`。
- **Chinese ellipsis**：中文里的省略号写三个英文点 `...`，不用 `…`。
  - `Noto Sans SC` 把 `…` 画在垂直居中的位置，不贴底。
- **Center caps with `text-box-cap`**：固定高度的框里只放大写字母或数字（如状态徽章）时，标签包一层 `text-box-cap`，外框用固定高度加 `items-center`，不靠上下 padding 加行高。
  - 原因：Chrome 把字体的上伸和下伸分别取整，Linux 上还会从上伸挪 1px 给下伸；11px 的 `JetBrains Mono` 因此大写偏上约 2px，Figma 不取整所以看不出来。
  - `text-box-cap` 把行框裁到大写字母顶部和基线，居中的就是字形本身；不支持的浏览器（目前是 Firefox）保留整个行框，效果和以前一样。
  - 这一层必须是块级容器，所以放在 flex 容器里当子项；已用在 [`StatusBadge`](../../client/src/components/ui/StatusBadge.tsx) 和 [`Avatar`](../../client/src/components/ui/Avatar.tsx)。

### 弹层

- **Popover offset**：弹层距触发器 6px（`mt-1.5`，规则 S6）。
- **Left-aligned panels**：`align="start"` 的窄面板用 `-translate-x-*` 让面板里的文字或图标对齐触发按钮里的文字或图标。
  - 偏移量 = 面板内缩进 − 按钮内缩进。
- **Right-aligned panels**：`align="end"` 的面板（如 380px 的 `TagFilter`）对齐最近的定位祖先的右边缘，Popover 自己不加 `relative`。
  - 调用处要给想对齐的容器加 `relative`，例如工具栏或提交表单的语言选择区，这样宽面板不会溢出。

### 表单

- **Form fields**：表单用 [`FormField`](../../client/src/components/ui/FormField.tsx) / `PasswordField`（40px 输入框，标签行右侧可放次要操作）和 `Button size="lg"`。
  - 帮助和错误文字有内容时才占位（规则 F5）。
  - 密码有值时圆点才切到 `font-mono`，中文占位符保持无衬线字体。
- **Form spacing**：间距只用 `gap-form-*` token，数值要和 Figma 的 `space/form/*` 变量一致，改一边要同步另一边。

### 题面、代码与表格

- **Statement Markdown**：用户写的 Markdown 一律经 [`markdown.ts`](../../client/src/lib/markdown.ts) 的 `parseMarkdown` / `parseMarkdownSections`（`marked` + KaTeX `nonStandard` + DOMPurify）处理，再交给 [`Markdown`](../../client/src/components/ui/Markdown.tsx) 渲染。
  - 组件里不能对没清洗的内容用 `dangerouslySetInnerHTML`。
  - 样式写在 `index.css` 的 `.markdown` 里，不用 `prose`：它的默认间距和字号要逐项改回设计稿，不划算。
  - 顶层代码块渲染成 `CodeBlock`；嵌在列表或引用里的代码块只有 `.markdown pre` 的纯色样式。
- **Code highlighting**：[`highlight.ts`](../../client/src/lib/highlight.ts) 只注册判题机支持的 C、C++、Java、Python（别名 `python3`），新语言也在这里注册。
  - token 颜色映射到 `--color-code-*`，不引入 highlight.js 的主题 CSS。
- **Whole-row links**：表格行的标题链接用 `after:absolute after:inset-0 after:z-1` 铺满整行（[`ProblemTable.tsx`](../../client/src/components/problems/ProblemTable.tsx)）。
  - `after:z-1` 不能省：行里定位过的元素（如 `StatusBadge`）排在链接后面，会盖住它，点上去不跳转。
  - 浮在上面的悬停元素（难度 Tooltip、`RateBar`）要加 `z-10 cursor-default`，否则光标退回 `auto`，在文字上显示成 I 形。

---

## 4. 接口与状态

字段和参数以 [`docs/api/`](../api/README.md) 为准，这里只写前端调用时的约定。

### 请求与登录态

- **Success means `code === 0`**：只看 `body.code === 0` 判断成功（[`client.ts`](../../client/src/api/client.ts)），不看 HTTP 状态。
  - 同一个业务错误码可能配不同的 HTTP 状态。
  - 所有请求带 `/api/v1` 前缀；非 JSON 响应（如 502 的 HTML 页面）统一抛 `ApiError(-1, ...)`。
- **Server timestamps**：后端时间不带时区、按 UTC+8 输出，一律用 [`parseServerTime`](../../client/src/lib/format.ts) 解析，不直接 `new Date(time)`。
- **Auth token**：token 存在 `ioj-token`（[`token.ts`](../../client/src/api/token.ts)），以 `Authorization: Bearer` 发送；组件用 [`auth.ts`](../../client/src/api/auth.ts) 的 `useSession()` 读登录态。
  - 勾了「7 天内自动登录」存 `localStorage`，否则存 `sessionStorage`。
  - 注册响应直接带 token，按勾选存（`localStorage`），不再调用登录接口。
  - `setToken` / `clearToken` 会通知所有 `useToken` 订阅者重新渲染。
  - `/auth/me` 查询以 token 为键，新登录不会复用上一个用户；收到 `1002` 时清除 token。
- **Image captcha**：生产环境登录和发邮箱验证码都要带图形验证码，输入值由 [`useCaptcha`](../../client/src/api/auth.ts) 持有，换图时清空。
  - 服务端先校验验证码，每次请求都会用掉它，所以请求失败都要 `refresh()`。
  - 发邮箱验证码成功后 `lock()`：验证码保持显示但不能改，等重发倒计时结束再 `refresh()`。
  - 按 `expiresInSeconds`（默认 2 分钟）到期自动换图，锁定期间不换。
  - `POST /captcha` 返回 `1000` 表示这个部署关了验证码，隐藏这一栏。

### 查询参数与校验

- **Repeated keys for arrays**：多值参数发成 `?scopeId=1&scopeId=5`，不写逗号分隔。
  - 地址栏保持 TanStack Router 的 JSON 数组格式。
- **Normalize search at the route**：在路由入口用 `validateSearch`（Zod `.default().catch()`）加 `stripSearchParams(searchDefaults)` 统一给默认值，并把默认值从地址里去掉。
- **Validate only at boundaries**：运行期校验只放在系统边界：URL 参数（Zod）、API 响应信封、`localStorage` 里的 token 和提交语言。
  - 组件 props 和同进程内的调用信任 TypeScript，不加判空、fallback 或防御性测试。

### 题库与题目

- **Catalog identity**：本地题和外部题分表存储，`id` 可能重复，列表 `key` 要写 `` `${item.scopeId}-${item.id}` ``。
  - 判断本地题用 [`isLocal(item)`](../../client/src/lib/problem.ts)；`LOCAL` 的 scope id 从 `/meta/scopes` 按名称找，不写死。
- **Problem code display**：本站题显示 `IOJ{id}`；外部题去掉平台前缀、把 `_` 换成空格（`CF_2278G` → `2278G`），见 [`problemCode`](../../client/src/lib/problem.ts)。
- **RATING sort is single-scope**：只选了一个来源时才能按难度排序（后端约束见 [`02-catalog.md`](../api/frontend/02-catalog.md)）。
  - `scopeId.length !== 1` 时禁用难度排序；取消或多选来源时把 `sort` 重置为 `"DEFAULT"`。
- **Problem route param**：`/problems/$problemId` 在 `params.parse` 里解析成 `number | null`，非法 id 显示「题目不存在」，不落到路由默认的 404；`Link` 传数字。

### 提交

- **Submit view**：`/problems/$problemId?view=submit` 把题面换成提交表单；默认的 `statement` 不写进地址。
  - 两个视图同时挂载，各包一层带 `hidden` 属性的 `div` 切换，草稿和解析过的题面都保留。
  - 路由每次导航都会在自己的 `onRendered` 监听里滚回顶部，而且在页面的 effect 之后执行；所以题面的阅读位置由页面订阅 `onBeforeNavigate` 保存、`onRendered` 恢复（后订阅的后执行）。
- **No double submit**：后端不防重复提交，请求进行中提交按钮必须禁用（[`submissions.ts`](../../client/src/api/submissions.ts)）。
  - 成功后 invalidate `["submissions"]`，「我的提交」重新拉取并轮询新提交。
  - `3003` / `4002` / `4003` 映射成字典文案，其他错误显示接口返回的 `message`。
- **Submission filters are ids**：`GET /submissions` 只能按 `userId`、`problemId`、单个 `status` 筛选，所以 `/submissions` 的筛选框输入的是 UID 和题号（`IOJ16` 或 `16`）。
  - 地址里只存 id；用户筛选框和面包屑的昵称另取 `GET /users/by-id/{id}`（[`users.ts`](../../client/src/api/users.ts)）。
  - 列表里有 `PENDING` / `JUDGING` 时用 `pollWhileJudging` 每秒轮询，题目页「我的提交」也用它。

---

## 5. 文案与 i18n

- **Copy comes from the dictionary**：用户可见文案一律从 [`src/i18n/`](../../client/src/i18n/) 取，组件里不写中文或英文字面量，`title`、`aria-label`、`placeholder` 也一样。
  - 组件里用 `const copy = useCopy()`，组件外用 `getCopy()`，不直接 import 字典文件。
  - 枚举值的文案用以枚举为键的对象（如 `difficulty`、`sortMenu.sorts`），组件按值取，漏写的键编译期报错。
  - 后端数据里的名字不算文案：[`PlatformMark.tsx`](../../client/src/components/problems/PlatformMark.tsx) 的 `洛谷`、`力扣` 是匹配 scope 名称的键，不迁入字典。
- **Whole sentences**：需要插值的文案写成字典里的函数（如 `serviceUnavailable: (status) => ...`），组件只传参数，不拼接语序。
  - 带数量的英文名词走 `en.ts` 的 `countOf(count, one, many)`，避免 `1 problems`。
- **Storage keys**：本地存储只经对应模块读写。

  | 键                                   | 读写入口                                                |
  | ------------------------------------ | ------------------------------------------------------- |
  | `ioj-locale`                         | `useLocale` / `setLocale`                               |
  | `ioj-theme`                          | `useTheme` / `setTheme`                                 |
  | `ioj-token`                          | `useToken` / `setToken` / `clearToken`                  |
  | `ioj-hide-tags`、`ioj-code-language` | [`preferences.ts`](../../client/src/lib/preferences.ts) |

---

## 6. 排障速查

- **新增路由文件后 `pnpm build` 报类型错误**
  - 原因：`tsc -b` 先于 `vite build` 执行，`routeTree.gen.ts` 还没重新生成。
  - 解法：先跑 `pnpm exec vite build`，再跑 `pnpm build`。
- **安装依赖报 `ERR_PNPM_IGNORED_BUILDS`（`node-pty`）**
  - 原因：`code-inspector-plugin` 的可选原生依赖被 pnpm 12 拦截。
  - 解法：[`pnpm-workspace.yaml`](../../client/pnpm-workspace.yaml) 保持 `allowBuilds: { node-pty: false }`。
- **macOS 上手动 `rsync` 部署被服务器拒绝**
  - 原因：系统自带的 `/usr/bin/rsync` 是 `openrsync`，参数格式被服务端 `rrsync` 拒绝。
  - 解法：用 Homebrew 的 GNU rsync（`/opt/homebrew/bin/rsync`）。
- **窗口缩窄后侧栏卡片空白，滚动一下才出现**
  - 原因：`backdrop-filter: blur(0px)` 触发 Chrome 合成层，没有重绘。
  - 解法：只写 `glass:backdrop-blur-layer`，非 glass 主题不输出 `backdrop-filter`。
- **表格里的长标签被截掉半个词**
  - 原因：固定 `.slice(0, 2)` 加单行裁剪。
  - 解法：容器设 `flex h-6.5 flex-wrap gap-1.5 overflow-hidden`，放不下的标签换到看不见的第二行；`Tag` 加 `max-w-full truncate`。
- **为什么题目表格窄屏溢出时不用 `overflow-x-auto`**
  - 原因：`overflow-x: auto` 会把 `overflow-y` 也变成 `auto`，裁掉向上弹出的 Tooltip。
  - 解法：窄屏隐藏次要列。
- **洛谷图标在浅色悬停行上露出白底方块**
  - 原因：原始 PNG 带白底。
  - 解法：[`PlatformMark.tsx`](../../client/src/components/problems/PlatformMark.tsx) 给洛谷加 `mix-blend-multiply`；深色模式以后要换透明底图标。
- **搜索框防抖跳转后，已选的筛选条件丢了**
  - 原因：`navigate` 直接覆盖了 `search` 对象。
  - 解法：函数式更新 `search: (prev) => ({ ...prev, keyword: next, page: 1 })`。
- **用局域网地址打开开发页，`POST`（验证码、登录）返回 `403 Invalid CORS request`**
  - 原因：代理原样转发了浏览器的 `Origin`，后端 CORS 白名单只有 `localhost:5173`。
  - 解法：[`vite.config.ts`](../../client/vite.config.ts) 的代理在 `proxyReq` 里删掉 `origin` 头。
- **用 CSS mask 着色的 SVG 图标显示成实心方块**
  - 原因：Vite 把小于 4KB 的 SVG 内联成带单引号的 data URL，不加引号的 `url()` 无效，mask 被丢弃。
  - 解法：`maskImage` 写成 `` `url("${iconUrl}")` ``，同 [`Tooltip.tsx`](../../client/src/components/ui/Tooltip.tsx)。
- **用局域网地址打开开发页，「复制」按钮没反应**
  - 原因：`navigator.clipboard` 只在安全上下文（HTTPS 或 localhost）里存在。
  - 解法：复制统一走 [`copyText`](../../client/src/lib/clipboard.ts)，非安全上下文回退到 `execCommand("copy")`。
- **VS Code 每次暂存文件都弹 CSS 解析警告**
  - 原因：`phoenisx.cssvar` 扩展扫描了 `dist/` 构建产物。
  - 解法：`.vscode/settings.json` 配置 `"cssvar.ignore": ["**/node_modules/**", "**/dist/**"]`。
