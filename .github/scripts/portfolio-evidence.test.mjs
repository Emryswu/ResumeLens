#!/usr/bin/env node
// 作品集页面上的实验数字必须从已提交的报告和当前生产默认值解析出来。
// 本测试不读取 holdout 数据集，也不运行实验。
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import path from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");

function read(relativePath) {
  return readFileSync(path.join(root, relativePath), "utf8");
}

function cells(line) {
  return line.split("|").slice(1, -1).map((cell) => cell.trim().replaceAll("*", ""));
}

function findRow(text, predicate) {
  const line = text.split("\n").find((candidate) => candidate.startsWith("|") && predicate(cells(candidate)));
  assert.ok(line, "没有找到匹配的表格行");
  return cells(line);
}

function propDefault(properties, key) {
  const match = properties.match(new RegExp(`^app\\.rag\\.${key}=\\$\\{[^:]+:([^}]+)\\}`, "m"));
  assert.ok(match, `application.properties 缺少 ${key}`);
  return match[1];
}

function metricsIn(html) {
  const found = {};
  for (const match of html.matchAll(/data-metric="([^"]+)">([^<]*)</g)) {
    found[match[1]] = match[2].trim();
  }
  return found;
}

test("作品集页面的实验数字与已提交报告一致", () => {
  const html = read("docs/index.html");
  const ablation = read("experiments/rag-ablation/RESULTS.md");
  const sweep = read("experiments/threshold-sweep/RESULTS.md");
  const holdout = read("experiments/holdout/RESULTS.md");
  const protocol = read("experiments/holdout/PROTOCOL.md");
  const readme = read("README.md");
  const properties = read("jd-rag-resume-backend/src/main/resources/application.properties");

  const full = findRow(ablation, (row) => row[0] === "全文 baseline");
  const rag = findRow(ablation, (row) => row[0] === "RAG（900 / Top-5 / 0.72）");
  const f1At = (threshold) => findRow(sweep, (row) => row[0] === threshold)[3];
  const seen = findRow(holdout, (row) => row[0] === "domain_relation" && row[1] === "seen_domain" && row[2] === "rag");
  const shifted = findRow(holdout, (row) => row[0] === "domain_relation" && row[1] === "new_domain" && row[2] === "rag");
  const hard = findRow(holdout, (row) => row[0] === "pair_type" && row[1] === "hard_negative" && row[2] === "rag");
  const sample = (dimension, stratum) => findRow(
    holdout,
    (row) => row[0] === dimension && row[1] === stratum && row.length === 3,
  )[2];
  const devPairs = ablation.match(/(\d+) 组配对/);
  const retrieves = sweep.match(/合计 \*\*(\d+)\*\* 条/);
  const sweepParts = sweep.match(/十档网格 (\d+) 条，加上补测 0\.72 的 (\d+) 条/);
  const config = holdout.match(/chunk (\d+) \/ overlap (\d+) \/ Top-(\d+) \/ minSimilarity ([\d.]+)/);
  const commit = holdout.match(/被测 commit：`([0-9a-f]{40})`/);
  const runDate = holdout.match(/运行时间：(\d{4}-\d{2}-\d{2})/);
  const gated = holdout.match(/触发证据门的配对数：(\d+) \/ (\d+)/);

  assert.ok(devPairs && retrieves && sweepParts && config && commit && runDate && gated);

  const sweepF1 = f1At("0.70");
  assert.equal(f1At("0.72"), sweepF1);
  assert.equal(f1At("0.75"), sweepF1);
  assert.equal(seen[3], sample("domain_relation", "seen_domain"));
  assert.equal(shifted[3], sample("domain_relation", "new_domain"));

  const expected = {
    "rag-chunk-size": propDefault(properties, "chunk-size"),
    "rag-chunk-overlap": propDefault(properties, "chunk-overlap"),
    "rag-top-k": propDefault(properties, "top-k"),
    "rag-min-similarity": propDefault(properties, "min-similarity"),
    "dev-pairs": devPairs[1],
    "sweep-grid": sweepParts[1],
    "sweep-extra": sweepParts[2],
    "sweep-retrieves": retrieves[1],
    "sweep-f1": sweepF1,
    "ablation-full-f1": full[3],
    "ablation-rag-f1": rag[3],
    "ablation-full-llm": full[8],
    "ablation-rag-llm": rag[8],
    "holdout-positive-n": sample("pair_type", "positive"),
    "holdout-negative-n": sample("pair_type", "negative"),
    "holdout-hard-negative-n": sample("pair_type", "hard_negative"),
    "holdout-seen-n": sample("domain_relation", "seen_domain"),
    "holdout-new-n": sample("domain_relation", "new_domain"),
    "holdout-seen-p": seen[4],
    "holdout-seen-f1": seen[6],
    "holdout-seen-gate": seen[10],
    "holdout-new-p": shifted[4],
    "holdout-new-f1": shifted[6],
    "holdout-new-gate": shifted[10],
    "holdout-hard-p": hard[4],
    "holdout-hard-f1": hard[6],
    "holdout-hard-gate": hard[10],
    "holdout-gated": gated[1],
    "holdout-total": gated[2],
    "holdout-date": runDate[1],
    "holdout-commit": commit[1],
  };

  assert.equal(expected["rag-chunk-size"], config[1]);
  assert.equal(expected["rag-chunk-overlap"], config[2]);
  assert.equal(expected["rag-top-k"], config[3]);
  assert.equal(expected["rag-min-similarity"], config[4]);
  assert.deepEqual(metricsIn(html), expected);

  for (const phrase of [
    [holdout, "该格实际只有 6 个正样本"],
    [protocol, "块级金标由人工挑定的 goldPhrases 按字面命中派生"],
    [ablation, "本实验没有调用付费 LLM"],
    [sweep, "按块级边界校准"],
    [holdout, "过门并贡献 1 个"],
    [holdout, "未过 0.72 门槛"],
    [readme, "raw=0.8573 · status=kept"],
  ]) {
    assert.equal(phrase[0].includes(phrase[1]), true, phrase[1]);
    assert.equal(html.includes(phrase[1]), true, `页面缺少原文：${phrase[1]}`);
  }

  assert.equal(html.includes("screenshots/20-workbench.png"), true);
  assert.equal(html.includes("screenshots/09-workspace-report-full.png"), true);
  assert.equal(html.includes("screenshots/05-rag-evidence.png"), true);
  assert.equal(html.includes("screenshots/06-assistant-timeline.png"), true);
  assert.equal(html.includes("mock"), true);
  assert.equal(html.includes("evals/agent-v3/snapshots"), false);
  assert.equal(html.includes("ACCEPTANCE_DIGEST"), false);
});

test("Pages workflow 在站点未开启时会启用 GitHub Pages", () => {
  const workflow = read(".github/workflows/pages.yml");
  assert.match(workflow, /enablement:\s*true/);
});
