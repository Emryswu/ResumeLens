# AGENTS.md

给接手本仓库的 AI 编码助手（Claude Code、Codex 等）看的约定。命令以 `.github/workflows/ci.yml` 和各 `package.json` 为准；两边不一致时，以它们为准并顺手修正本文件。

## 仓库结构

| 目录 | 内容 |
| --- | --- |
| `jd-rag-resume-backend/` | 后端：Spring Boot 3.5、Java 21、Maven（自带 `mvnw`） |
| `jd-rag-resume-frontend/` | 前端：Next.js 16，由 vinext 构建运行；React 19、TypeScript；Node `>=22.13.0` |
| `browser-extension/` | Chrome 扩展，无第三方依赖 |
| `experiments/` | 检索实验：`threshold-sweep`（阈值扫描，dev 集）、`rag-ablation`（全文 vs RAG 消融）、`holdout`（独立测试集） |

## 命令

CI（`ci.yml`）对每个指向 main 的 PR 跑以下全部检查。
汇报 CI 状态以 PR 页面全部检查为准，包括 CodeQL，不只看 `ci.yml`。

**后端**（在 `jd-rag-resume-backend/` 下）

- 构建与测试：`./mvnw -B --no-transfer-progress verify`（Windows 用 `mvnw.cmd`）
- 没有单独的 lint 步骤。
- Testcontainers 用例需要 Docker，本机没有 docker 命令时会被跳过，只在 CI 上真正执行。
- 改动 RAG 相关代码（`rag/` 包、`pom.xml`、`application.properties`）时，PR 还会触发 `embedding-regression.yml`，用真实 ONNX 模型跑 `RealEmbeddingRegressionTests`。

**前端**（在 `jd-rag-resume-frontend/` 下）

- 安装：`npm ci`
- lint：`npm run lint`
- 类型检查：`npm run typecheck`
- 测试：`npm test`，包含 `npm run build` 生产构建和构建后的渲染测试。
- 测试文件在 `package.json` 的 `test` 脚本里逐个列出，新增测试文件必须加进去，否则不会运行。
- 本地开发：`npm run dev`

**浏览器扩展**（在 `browser-extension/` 下）

- 测试：`npm test`（`node --check` 各脚本 + `node --test tests/*.test.cjs`）
- 打包：`npm run pack`，产物为 `dist/resumelens-browser-extension-v*.zip`
- 没有依赖要装，也没有 lint 步骤。

**提交信息检查**（在仓库根目录下）

- 测试：`node --test .github/scripts/check-commit-messages.test.mjs`
- 自查本分支的提交：`node .github/scripts/check-commit-messages.mjs origin/main HEAD`

**作品集页面**（在仓库根目录下）

- 测试：`node --test .github/scripts/portfolio-evidence.test.mjs`
- 静态页在 `docs/index.html`。合并到 main 后，`.github/workflows/pages.yml` 把 `docs/` 发布到 GitHub Pages。页面上的实验数字必须与已提交报告和 `application.properties` 的默认值一致，这个测试负责对照。

**检索实验 Python 打分**（在仓库根目录下）

- 单元测试：`python -m unittest discover -s experiments/scoring -p "test_*.py" -v`
- Java 基准零误差对分：`python experiments/scoring/compare_java_scores.py --abs-tol 0`

## 提交与 PR

- commit 和 PR 只署作者本人。不加 `Co-Authored-By`、会话链接（`claude.ai/code/session…`）、`Generated with ...` 之类的署名行。CI 的「提交信息署名检查」会拦下带这些字样的提交。
- PR 描述用中文。
- 有界面改动时，截图放在 `pr-assets/<prN>` 分支（如 `pr-assets/pr5`），不合入 main。PR 描述里用「改动前 / 改动后」两列表格嵌图。
- 改完必须先在本地跑通所改部分的 lint 和测试（见上方命令），全部通过再提交。

## 修 bug 与 review

- 修 bug 必须补回归测试：修复前测试失败，修复后通过。
- review 发现问题时，不只修这一处，还要防止同类问题再出现。优先改代码结构，让错误写不出来；其次补测试或 CI 检查，让错误被自动发现。两者都拦不住时，才写进文档。

- 反向代理必须覆盖入站 X-Forwarded-For，或把实际 TCP 对端正确追加到链尾。BFF 和后端分别用 TRUSTED_PROXIES 配置本跳信任的代理 IP，禁止把整个内网默认视为可信。
- 新增限流必须同时有 IP 维度；带用户名等可变主体的接口先过 IP 总桶，再过主体小桶。

## Agent 工具

- 凡是发给模型的内容都必须经过 `PromptRedactor`，不得在别处另写打码规则；只处理外发副本，存储、索引、证据链和展示保留原文。异常日志统一用 `LogSafe.describe(ex)`（类型、错误码、自家代码出错位置、cause 类型），禁止打印异常 message 或把异常对象直接传给 log；`LogSafeTests` 会扫描模型链路上的类拦下这类写法。

- 模型从用户数据里引用的原文，凡是展示给用户当事实的，必须经程序校验，不能只靠提示词要求。

- 会打开 BOSS 页面的工具（采集、核实详情等）必须加进 `JobSearchWorkflow.BOSS_TOOLS`，统一走一个预算入口（每轮采集次数、页数、核实次数、插件每日页数）。类名请带 `Boss`，`JobSearchWorkflowTests.everyBossToolInTheRegistryIsGovernedByTheBudget` 会扫描并拦下漏登记的工具。
- 新增工具默认需要用户确认或点击才执行。「完全访问」只能跳过 `FullAccessPolicy.SKIPS_USER_START` 白名单里的操作，判断只在 `FullAccessPolicy` 里做。只有只读、并且已受 `JobSearchWorkflow.BOSS_TOOLS` 预算约束的浏览器操作才能加进白名单。`requiresConfirmation` 的工具（如 `relax_job_search_condition`，它的确认本身就是授权）不能加进去。有副作用的操作（打开沟通、发消息等）也不能加进去。完全访问只跳过点击，每日页数、单次页数上限和随机等待都照常生效。`FullAccessTests` 会扫描工具，拦下违反这些规则的白名单。
- 职位的 `location` 由插件按 `城市·区·商圈` 拼接（见 `browser-extension/src/boss-api-extractor.js`），老数据可能是 `深圳市龙岗区` 这种纯文本。比对地点时去掉分隔符再比，测试要用真实格式的样本。
- AgentLoop 里新增的拒绝码（工具还没执行就拒绝的情况）必须走统一出口 `rejectBeforeExecution`，不得直接返回 `ToolEnvelope.error`：只有带 `executed=false` 的结果才不计入找岗预算、允许重试。工具自己在打开浏览器前拒绝时抛 `ToolNotStartedException`。工具执行前的校验（前置条件、会话条件、重复搜索、预算等）必须放在 `beginDeferred` 里执行前那段 try 中，异常会自动按未执行处理；和 `tool.begin(...)` 同一个 try 的只能是工具本身的执行。`UnexecutedCallBudgetTests` 会扫描 AgentLoop 源码拦下绕过出口的写法。
- 会跨暂停/续跑（确认卡片、浏览器任务）存在的运行状态，必须能从服务端 transcript 重建，禁止只存在 AgentLoop 的局部变量里。计划、游标、是否待重规划、已用重规划次数统一由 `PlanProgress.of` 从 transcript 推出；已用工具步数、模型调用次数、协议修正次数统一由 `TurnUsage.of` 推出。首次运行和续跑走同一个函数，不另写续跑分支，也不读客户端传来的计数；`AgentPlanResumeTests`、`AgentStepBudgetResumeTests` 用"暂停续跑 vs 不暂停"对照守着，新增这类状态时照此补对照用例。续跑请求不得往 transcript 写 user 消息（`TurnTranscript` 会直接拒绝），否则当前轮会被截断。
- 搜索条件分层（高到低）：用户在确认卡片上同意的值 > 用户求职条件里的硬条件 > 会话已存条件 > 模型参数。模型可以收紧条件、填未设置的字段、换关键词，但不能放宽更高层的硬条件；规则集中在 `SearchConditionPolicy`，`collect_boss_jobs` 和 `update_job_search_context` 必须共用它。放宽只能走需要确认的 `relax_job_search_condition`，同意后才记入 `JobSearchContext.userConfirmed`；不得从用户消息文字或工具参数推断用户授权，`patch` 只能删除授权不能添加。放宽搜索筛选不改用户的在校状态，也不跳过推荐前的岗位资格检查。
- 工具拒绝时给模型的"下一步"，在当前状态下必须真的走得通：被指去的工具要能接住同样的参数，不能互相推回去。补测试时从空会话开始走一遍这条路径（例：`SearchConditionLayeringTests` 首轮就要放宽的用例）。
- 核实名额只给没有已知硬冲突的候选：现有数据（城市、学历/经验门槛、BOSS 列表标签等）已能判定 BLOCKED 的岗位，排序时排到最后、不进 `suggestedVerify`，模型仍要核实时在 `beginDeferred` 执行前按未执行拒绝（`VerifyPriority.CONFLICT`，不占核实名额、不扣每日页数、不计步），并给出确实能核实的下一个 jobId。UNKNOWN 不算冲突，照常核实。排序、核实、推荐验收的冲突判断统一走 `VerifyPriority.hardConflict`（含会话城市），不得自己读 `hardBlock()`；这类"未执行、改参数重试同一步"的拒绝码登记在 `TurnUsage.RETRY_SAME_STEP`，计步和计划进度共用。
- JD 核实时效阈值只有一个来源：`app.agent.verified-jd-max-age-days`（`AgentProperties` 与 `application.properties` 同步，`AgentPropertiesDefaultsTests` 守着），判断只在 `JdFreshness` 里做，排序、核实预算（`VerifyBossJobTool.beforeBudget`）、推荐验收共用；业务代码取时间用注入的 `Clock`，不直接调 `now()`。`VerifyPriorityFreshnessTests` 会扫描源码，拦下在别处读 `fullVerifiedAt` 自行比较的写法。
- 浏览器插件里每次打开 BOSS 页面都要先扣每日页数；连续打开详情页之间要有随机间隔，不能一口气秒开多个页面。
- 跨进程比较日期必须使用同一时区（BOSS 每日额度统一为 `Asia/Shanghai`），后端是日期的唯一来源，插件和采集服务按该时区校验后端下发的 `budgetDate`。
- 助手的指标只在 `AgentMetrics` 里从两个既有边界推出：模型接口的包装（计时、成败）和事件流的包装（`step` / `done` / `error` 事件）。不要在 `AgentLoop` 或工具里另外埋点，新指标先问「事件流里有没有」，没有就先把它变成事件。标签必须是有界集合：工具名只经 `AgentMetrics.toolTag` 取注册表里的名字，不在注册表里的一律折叠成 `unknown`（模型会编造工具名，被拒绝的调用也有 step 事件）；错误码是常量；状态是枚举；不得带用户数据。`AgentMetricsTests.toolTagValuesNeverLeaveTheRegistryNamesPlusUnknown` 守着这条。`/actuator/prometheus` 只对带 `METRICS_TOKEN` 的抓取放行（`MetricsScrapeMatcher`），用户 JWT 打不开它；不要为了方便把它加进 `permitAll`。`/actuator/health` 留在 API 端口上，前端状态徽标和 compose 健康检查都从那里读。

## JD 技能规则

- `HardSkillRequirements` 解析 JD 时，测试样本要同时覆盖全角和半角标点（逗号、斜杠、冒号），BOSS 上粘贴来的 JD 经常混用。半角逗号挨着中文时按分句处理；斜杠只有和「任选/至少一种/二选一」这类标记一起出现时才算「或」，单独的斜杠按并列列举。

## 前端约定

- 跨页面要保留的状态不得只放组件 state。
- Agent transcript 以服务端为准，不接收客户端提交的历史。
- 模型或服务端控制的字符串不得直接当普通对象的键查表；使用 Map、无原型字典（Object.create(null)），或通过 Object.hasOwn 校验自有属性后再取值。
- setState 的 updater 必须是纯函数，不在里面写 localStorage、发请求或调用别的 setState；StrictMode 下 updater 会执行两次。先算出新值、做完副作用，再 setState(新值)。

- 前端禁止直接使用浏览器原生 select 等表单控件样式，统一使用项目自定义组件；选择菜单复用 `ChoiceMenu`，保持主题样式与键盘交互一致。
- 样式沿用 `app/workspace.css` 里的变量，图标用 `lucide-react`，不另起一套风格。`tests/icon-glyphs.test.ts` 禁止用 Unicode 字符充当图标。
- 图片统一通过 `app/components/BrandArt.tsx` 的 `BrandImage` 输出。`tests/brand-assets.test.ts` 会检查其他地方不能直接写 `<img>`。

## 编辑方式

- 大文件用局部编辑，不要整文件重写。

## 实验

- 改动 `experiments/holdout` 相关内容之前，先读 `experiments/holdout/PROTOCOL.md`。每个 holdout 版本只有一次用于报数的正式运行；根据它的结果调过参数，这份 holdout 就不能再当最终测试集。
- Agent 评测以 `evals/agent-v3/` 为当前版本，改动前先读它的 `PROTOCOL.md`。改业务代码的 PR 不得读取 `evals/agent-v3/` 的 acceptance 任务、快照和结果，也不得为了让评测通过去改 `ACCEPTANCE_DIGEST`；评测因接线编译失败时，只按协议改 `AgentEvalV3.java`。
