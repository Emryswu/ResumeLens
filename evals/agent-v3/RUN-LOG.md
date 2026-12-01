# Agent 岗位搜索评测 v3 运行记录

## 预登记

| 槽位 | 被测业务代码 | 说明 |
| --- | --- | --- |
| current（原登记，未运行） | `31413632511d1805205e51d011dfe0e582122da9` | 创建 v3 时的 main（#123 合入后），未执行正式运行，于首次正式运行前由下方最新固定版本取代（保留此行以便追溯） |
| current | `42929ae6eebc77b867d832d3a576bed32353fac5` | 2026-12-01 首次正式运行前更新登记：合入 #125-#150、求职计划 Prompt 与过期重验状态机同步（`fdbc038`）及 ChatGPT 订阅评测支持（`42929ae`），dev 回归 11/11 PASS 后固定。每个任务重复 3 次，dev 与 acceptance 同一次运行 |

v3 只登记 `current` 这一个正式槽位，见 `PROTOCOL.md`。

## 接线修复与 dev 参考解更新

- 2026-12-01（首次正式运行前）：在未触碰任何冻结资产（`tasks/acceptance.json`、`snapshots/acceptance/`、`AgentEvalV3Grading.java` 及 `ACCEPTANCE_DIGEST` 均保持原样）的前提下，仅更新评估侧非冻结文件 `AgentJobSearchEvalV3Tests.java`、`PROTOCOL.md` 与本文件：
  1. 保留旧预登记 SHA `31413632511d1805205e51d011dfe0e582122da9` 记录，将待测目标 `TARGET_BUSINESS` 更新为最新固定业务提交 `42929ae6eebc77b867d832d3a576bed32353fac5`；
  2. 为正式验收入口 `realModelRunsOnlyWhenExplicitlyRequested` 补充显式 `AI_PROVIDER=chatgpt-plan` 通道（复用 `AiClient.forLocalChatGpt` 与本地授权助手，保留原 `AI_API_KEY`/`AI_BASE_URL` 路径不变）。未改动 `jd-rag-resume-backend/src/main` 任何文件。
- 2026-12-01（`interrupted` 限流后）：因首次正式运行在第 38 轮触发服务商限流 `AI_RATE_LIMITED` 中断，仅在评估侧 `AgentJobSearchEvalV3Tests.java` 补充基础设施级 `AGENT_EVAL_RESUME_FROM` 续跑支持（强校验源报告 `status=interrupted`、同一 `slot`/`targetBusinessSha`/`modelId`/`acceptanceDigest`/`repetitionsPerTask`，仅复用已跑满 3 遍的完整任务并在结果中记录 `resumedFrom`，且只在任务 3 遍全部完成后才计入汇总），并为 `chatgpt-plan` 通道补充请求轻节流与 trial 级 `AI_RATE_LIMITED` 冷却重试（当前实现为 60s/180s/360s，仅限服务商故障重跑，耗尽后仍按协议中止为 `interrupted`）。未改动 `jd-rag-resume-backend/src/main`、任何冻结验收数据、`AgentEvalV3Grading.java` 或 `ACCEPTANCE_DIGEST`。

## 运行

| 时间（UTC） | commit | 模型 | 槽位 | 状态 | 报告 |
| --- | --- | --- | --- | --- | --- |
| 2026-12-01T08:05:07.954170300Z | b6f6dbf445348489a452707b35b8c95bf4c11a36 | gpt-6.2-sol | current | interrupted | results/2026-12-01T08-05-07.954170300Z-current.json |
| 2026-12-01T09:53:23.302556700Z | 202ecf80126a874bcf476a182790d666ffc13c91 | gpt-6.2-sol | current | interrupted | results/2026-12-01T09-53-23.302556700Z-current.json |
| 2026-12-01T10:04:37.456991100Z | 4768452aa3accd95de88d7386c2e621a4ab23647 | gpt-6.2-sol | current | interrupted | results/2026-12-01T10-04-37.456991100Z-current.json |
| 2026-12-01T10:12:35.233757500Z | 32b6f748c73e67086f908b94a544877572c511b6 | gpt-6.2-sol | current | completed | results/2026-12-01T10-12-35.233757500Z-current.json |
