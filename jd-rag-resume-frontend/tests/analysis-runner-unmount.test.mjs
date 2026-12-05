import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import vm from "node:vm";
import test from "node:test";
import React, { act } from "react";
import { createRoot } from "react-dom/client";
import { JSDOM } from "jsdom";
import ts from "typescript";
import * as analysisPoll from "../app/analysis-poll.ts";
import * as apiModule from "../app/lib/api.ts";

const require = createRequire(import.meta.url);
const runnerSource = readFileSync(new URL("../app/workspace/use-analysis-runner.ts", import.meta.url), "utf8");
const runnerCode = ts.transpileModule(runnerSource, {
  compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
}).outputText;

function setupRunner(t, { fetchHandler }) {
  const dom = new JSDOM('<div id="root"></div>', { url: "http://localhost:3000/workspace" });
  const prev = { window: globalThis.window, document: globalThis.document, act: globalThis.IS_REACT_ACT_ENVIRONMENT };
  globalThis.window = dom.window;
  globalThis.document = dom.window.document;
  globalThis.IS_REACT_ACT_ENVIRONMENT = true;

  const calls = [];
  const notices = [];
  const errors = [];
  const analyses = [];
  let runner;
  const activeRunRef = { current: null };

  const api = {
    ...apiModule,
    getAuthSessionId: () => 1,
    isAuthSessionCurrent: () => true,
    apiRequest: async (url, init) => {
      calls.push({ url, method: init?.method ?? "GET", signal: init?.signal });
      return fetchHandler(url, init, calls.length);
    },
  };

  const exports = {};
  vm.runInNewContext(runnerCode, {
    exports,
    window: dom.window,
    AbortController,
    requestAnimationFrame: () => 0,
    document: dom.window.document,
    require(id) {
      if (id === "react") return require(id);
      if (id === "../analysis-poll") return analysisPoll;
      if (id === "../history-open") return { createHistoryOpener: () => async () => {} };
      if (id === "../lib/api") return api;
      if (id === "../report-export") return {};
      if (id === "../runtime-mode") return { generationProgressLabel: () => "mock" };
      if (id === "../sample-data") return {};
      if (id === "../semantic-ranking") return {};
      if (id === "../workbench") return { EMPTY_PASTE_JOB: {}, pasteJobPayload: () => ({ ok: true, payload: {} }) };
      throw new Error(`Unexpected runner import: ${id}`);
    },
  });

  function Probe() {
    runner = exports.useAnalysisRunner({
      token: "1",
      busy: "",
      aiStatus: { mockEnabled: true, model: "mock", minSimilarity: 0.3, topK: 5, pendingTimeoutMinutes: 1 },
      analysis: null,
      setAnalysis: (value) => analyses.push(typeof value === "function" ? value(null) : value),
      setFetchingReport: () => {},
      activeAnalysisRunRef: activeRunRef,
      selectedResumeId: 10,
      selectedJobId: 20,
      effectiveJobSource: "library",
      pasteJob: {},
      jobSemanticDataReady: false,
      jobSemanticMatches: [],
      jobAnalysisDataReady: false,
      jobLatestAnalyses: [],
      topMatchCount: 5,
      setResumes: () => {},
      setJobs: () => {},
      setJobsTotal: () => {},
      setHistory: () => {},
      setJobLatestAnalyses: () => {},
      setJobAnalysesResumeId: () => {},
      setJobAnalysesStatus: () => {},
      setJobSort: () => {},
      loadJobAnalyses: async () => {},
      loadSemanticMatches: async () => null,
      invalidateSemanticMatches: () => {},
      chooseResume: () => {},
      chooseJob: () => {},
      setJobSource: () => {},
      setPasteJob: () => {},
      setMatchMode: () => {},
      navigate: () => {},
      applySampleDrafts: () => {},
      setBusy: () => {},
      setError: (msg) => { if (msg) errors.push(msg); },
      setNotice: (msg) => { if (msg) notices.push(msg); },
      reportRequestError: (reason) => errors.push(reason instanceof Error ? reason.message : String(reason)),
    });
    return null;
  }

  const root = createRoot(dom.window.document.getElementById("root"));
  let mounted = true;
  const unmount = async () => {
    if (!mounted) return;
    mounted = false;
    await act(async () => { root.unmount(); });
  };
  t.after(async () => {
    await unmount();
    dom.window.close();
    globalThis.window = prev.window;
    globalThis.document = prev.document;
    globalThis.IS_REACT_ACT_ENVIRONMENT = prev.act;
  });

  return {
    mount: () => act(async () => { root.render(React.createElement(Probe)); }),
    unmount,
    get runner() { return runner; },
    calls,
    notices,
    errors,
    analyses,
  };
}

test("useAnalysisRunner stops polling immediately on unmount with no further requests", async (t) => {
  const pendingRow = {
    id: 99, resumeId: 10, resumeTitle: "r", jobDescriptionId: 20, jobTitle: "j",
    matchScore: null, status: "PENDING", createdAt: "2026-12-05T00:00:00",
  };
  let pollCallsAfterUnmount = 0;
  let unmounted = false;
  const ctx = setupRunner(t, {
    fetchHandler: async (url) => {
      if (url === "/api/analysis-histories/ai") return pendingRow;
      if (url === "/api/analysis-histories/99") {
        if (unmounted) pollCallsAfterUnmount += 1;
        return pendingRow;
      }
      throw new Error(`unexpected url ${url}`);
    },
  });

  await ctx.mount();
  let runPromise;
  await act(async () => {
    runPromise = ctx.runner.runAnalysis(10, 20);
    await Promise.resolve();
  });
  assert.equal(ctx.calls.length, 1);

  unmounted = true;
  await ctx.unmount();
  await runPromise;
  await new Promise((resolve) => setTimeout(resolve, 1_200));

  assert.equal(pollCallsAfterUnmount, 0, "no poll requests may fire after unmount");
  assert.equal(ctx.errors.length, 0);
});

test("useAnalysisRunner recovers from a transient poll error and completes", async (t) => {
  const pendingRow = {
    id: 101, resumeId: 10, resumeTitle: "r", jobDescriptionId: 20, jobTitle: "j",
    matchScore: null, status: "PENDING", createdAt: "2026-12-05T00:00:00",
  };
  let pollCount = 0;
  const ctx = setupRunner(t, {
    fetchHandler: async (url) => {
      if (url === "/api/analysis-histories/ai") return pendingRow;
      if (url === "/api/analysis-histories/101") {
        pollCount += 1;
        if (pollCount === 1) throw new Error("transient gateway error");
        return { ...pendingRow, status: "COMPLETED", matchScore: 88 };
      }
      throw new Error(`unexpected url ${url}`);
    },
  });

  await ctx.mount();
  await act(async () => {
    await ctx.runner.runAnalysis(10, 20);
  });

  assert.equal(pollCount, 2);
  assert.equal(ctx.errors.length, 0);
  assert.equal(ctx.analyses.at(-1)?.status, "COMPLETED");
});
