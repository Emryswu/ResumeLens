import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";
import path from "node:path";
import vm from "node:vm";
import test from "node:test";
import React, { act } from "react";
import { createRoot } from "react-dom/client";
import { JSDOM } from "jsdom";
import ts from "typescript";
import * as runtimeMode from "../app/runtime-mode.ts";

const require = createRequire(import.meta.url);
const workspaceFile = fileURLToPath(new URL("../app/workspace/page.tsx", import.meta.url));
const workspaceSource = readFileSync(workspaceFile, "utf8");
const sessionHookFile = fileURLToPath(new URL("../app/components/use-session-user.ts", import.meta.url));
const sessionHookSource = readFileSync(sessionHookFile, "utf8");

function walk(node, visitor) {
  visitor(node);
  ts.forEachChild(node, (child) => walk(child, visitor));
}

test("no AI status request anywhere in frontend app disables authentication", () => {
  const folder = fileURLToPath(new URL("../app/", import.meta.url));
  const pending = [folder];
  let checked = 0;
  while (pending.length) {
    const directory = pending.pop();
    for (const entry of readdirSync(directory, { withFileTypes: true })) {
      const filename = path.join(directory, entry.name);
      if (entry.isDirectory()) {
        pending.push(filename);
      } else if (/\.tsx?$/.test(entry.name)) {
        const source = readFileSync(filename, "utf8");
        const ast = ts.createSourceFile(filename, source, ts.ScriptTarget.Latest, true,
          entry.name.endsWith(".tsx") ? ts.ScriptKind.TSX : ts.ScriptKind.TS);
        walk(ast, (node) => {
          if (!ts.isCallExpression(node)) return;
          if (!node.arguments.some((arg) => arg.getText(ast).includes("/api/ai/status"))) return;
          checked++;
          assert.doesNotMatch(node.getText(ast), /\bauth\s*:\s*false\b/,
            filename + " must use the logged-in session for /api/ai/status");
        });
      }
    }
  }
  assert.ok(checked >= 2, "expected status requests in home and workspace");
});

test("workspace reuses useSessionUser instead of duplicating refreshSession", () => {
  assert.match(workspaceSource, /\buseSessionUser\b/);
  assert.equal(workspaceSource.includes("refreshSession("), false);
});

async function mountWorkspace(t) {
  const dom = new JSDOM('<div id="root"></div>', { url: "http://localhost:3000/workspace" });
  const previous = { window: globalThis.window, document: globalThis.document, act: globalThis.IS_REACT_ACT_ENVIRONMENT };
  globalThis.window = dom.window;
  globalThis.document = dom.window.document;
  globalThis.IS_REACT_ACT_ENVIRONMENT = true;

  let authorized = false;
  let resolveRefresh;
  let capturedSubmit;
  let latestAiStatus = null;
  let runner;
  const calls = [];
  const expected = {
    mockEnabled: false,
    model: "test-model",
    pendingTimeoutMinutes: 37,
  };
  const empty = () => null;

  const api = {
    AUTH_EXPIRED_EVENT: "jd-rag-auth-expired",
    apiRequest: async (url, _request, options) => {
      if (url === "/api/ai/status") {
        calls.push({ url, auth: options?.auth });
        if (!authorized || options?.auth === false) throw new Error("401");
        return expected;
      }
      if (url.startsWith("/api/resumes") || url.startsWith("/api/job-descriptions") || url.startsWith("/api/analysis-histories")) {
        return { content: [], totalElements: 0 };
      }
      throw new Error("unexpected request: " + url);
    },
    getAuthSessionId: () => 4,
    isAuthSessionCurrent: (session) => session === 4,
    logoutSession: async () => {},
    refreshSession: () => new Promise((resolve) => { resolveRefresh = resolve; }),
    setAccessToken: () => { authorized = true; },
    visibleApiErrorMessage: (error) => (error instanceof Error ? error.message : "err"),
  };

  const sessionHookExports = {};
  const sessionHookCode = ts.transpileModule(sessionHookSource, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText;
  vm.runInNewContext(sessionHookCode, {
    exports: sessionHookExports,
    window: dom.window,
    require(id) {
      if (id === "react") return require(id);
      if (id === "next/navigation") return { useRouter: () => ({ replace() {} }) };
      if (id.endsWith("/lib/api")) return api;
      if (id.endsWith("/workspace-nav")) return { HOME_PATH: "/" };
      throw new Error("unexpected session hook import: " + id);
    },
  });

  const workspaceExports = {};
  const workspaceCode = ts.transpileModule(workspaceSource, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, jsx: ts.JsxEmit.ReactJSX, target: ts.ScriptTarget.ES2022 },
  }).outputText;
  vm.runInNewContext(workspaceCode, {
    exports: workspaceExports,
    window: dom.window,
    URLSearchParams,
    require(id) {
      if (id === "react" || id === "react/jsx-runtime") return require(id);
      if (id === "lucide-react") return new Proxy({}, { get: () => empty });
      if (id === "../components/use-session-user") return sessionHookExports;
      if (id === "../components/LoginPage") {
        return {
          LoginPage: ({ onSubmit, runtimeLabel }) => {
            capturedSubmit = onSubmit;
            return React.createElement("div", { "data-runtime": runtimeLabel }, "login");
          },
        };
      }
      if (id === "../components/AppShell") return { AppShell: ({ actions, children }) => React.createElement("div", null, actions, children) };
      if (id === "../components/workspace/MatchReportSection") {
        return {
          MatchReportSection: ({ aiStatus }) => {
            latestAiStatus = aiStatus;
            return null;
          },
        };
      }
      if (id.startsWith("../components/")) return new Proxy({}, { get: () => empty });
      if (id === "../lib/api") return api;
      if (id === "../runtime-mode") return runtimeMode;
      if (id === "../sign-in") return { signInRequest: async () => ({ accessToken: "valid-token", user: { id: 7, displayName: "Arthur" } }) };
      if (id === "../view-states") return { reportPanelState: () => "empty" };
      if (id === "../workbench") return { EMPTY_PASTE_JOB: {}, workbenchAction: () => ({ kind: "analyze" }) };
      if (id === "../workspace-nav") return { hashForView: () => "#match", navLabel: () => "匹配", viewFromHash: () => "match" };
      if (id === "./use-saved-jobs") return { useSavedJobs: () => ({ savedJobs: [], clearSavedJobs() {}, toggleBookmark() {} }) };
      if (id === "./use-history-library") {
        return {
          useHistoryLibrary: () => ({
            history: [], setHistory() {}, historyRange: "all", setHistoryRange() {},
            historySavedOnly: false, setHistorySavedOnly() {}, historyLoadingMore: false,
            effectiveHistoryTotal: 0, visibleHistory: [], hasMoreHistory: false,
            applyInitialHistory() {}, resetHistory() {}, loadMoreHistory: async () => {},
          }),
        };
      }
      if (id === "./use-job-ranking") {
        return {
          useJobRanking: () => ({
            jobsLoadingMore: false, jobSort: "recent", setJobSort() {}, jobFilter: "all", setJobFilter() {},
            jobLatestAnalyses: [], setJobLatestAnalyses() {}, jobAnalysesStatus: "idle", setJobAnalysesStatus() {},
            jobAnalysesResumeId: null, setJobAnalysesResumeId() {}, jobAnalysesError: "",
            jobSemanticMatches: [], jobSemanticStatus: "idle", jobSemanticError: "",
            topMatchCount: 5, setTopMatchCount() {},
            loadJobAnalyses: async () => {}, loadSemanticMatches: async () => null,
            loadMoreJobs: async () => {}, loadAllJobsForRanking: async () => {},
            invalidateSemanticMatches() {}, resetForResumeChange() {}, resetAllRanking() {},
            jobAnalysesLoading: false, jobAnalysisDataReady: false, jobSemanticDataReady: false,
            jobAnalysisDataRequired: false, jobSemanticDataRequired: false,
            latestAnalysisByJob: new Map(), semanticSimilarityByJob: new Map(),
            visibleJobs: [], libraryRankingReady: true, libraryJobs: [],
          }),
        };
      }
      if (id === "./use-library-editors") {
        return {
          useLibraryEditors: () => ({
            file: null, editingResumeId: null, resumeForm: {}, showResumeEditor: false, resumeDragging: false,
            setResumeDragging() {}, pickResumeFile() {}, chooseFile() {}, openPasteResume() {}, fillSampleForms() {},
            resetResumeEditor() {}, saveResume: async () => {}, setResumeForm() {}, beginEditResume: async () => {},
            deleteResume: async () => {}, showJobEditor: false, editingJobId: null, jobForm: {},
            showBulkImport: false, bulkImportText: "", resetJobEditor() {}, setShowJobEditor() {},
            setShowBulkImport() {}, saveJob: async () => {}, setJobForm() {}, setBulkImportText() {},
            bulkImportJobs: async () => {}, beginEditJob: async () => {}, deleteJob: async () => {},
            applySampleDrafts() {}, resetAllEditors() {},
          }),
        };
      }
      if (id === "./use-workspace-selection") {
        return {
          emptySlotDefaults: () => ({}),
          useWorkspaceSelection: () => ({
            selectedResumeId: "", selectedJobId: "",
            selectResume() {}, selectJob() {}, currentSelection: () => ({ resumeId: "", jobId: "" }),
          }),
        };
      }
      if (id === "./use-analysis-runner") {
        return {
          useAnalysisRunner: (params) => {
            runner = params;
            latestAiStatus = params.aiStatus;
            return {
              reportFetchError: null, retryReportFetch() {}, clearReportFetchError() {},
              runAnalysis: async () => {}, startFromWorkbench: async () => {},
              saveSampleAndAnalyze: async () => {}, runTopMatchesAnalysis: async () => {},
              openHistoryReport() {}, exportMarkdown() {}, exportPdf() {},
            };
          },
        };
      }
      if (id === "./workspace-helpers") return { HISTORY_PAGE_SIZE: 20, JOB_PAGE_SIZE: 50, VIEW_SUBTITLES: { match: "" } };
      throw new Error("unexpected workspace import: " + id);
    },
  });

  const root = createRoot(dom.window.document.getElementById("root"));
  t.after(async () => {
    await act(async () => { root.unmount(); });
    dom.window.close();
    globalThis.window = previous.window;
    globalThis.document = previous.document;
    globalThis.IS_REACT_ACT_ENVIRONMENT = previous.act;
  });

  await act(async () => { root.render(React.createElement(workspaceExports.default)); });
  return {
    calls,
    expected,
    api,
    get runner() { return runner; },
    refresh() {
      const button = [...dom.window.document.querySelectorAll("button")].find((item) => item.textContent === "刷新数据");
      assert.ok(button && !button.disabled);
      button.click();
    },
    get latestAiStatus() { return latestAiStatus; },
    async restore(session) {
      assert.ok(resolveRefresh, "useSessionUser must call refreshSession()");
      if (session) authorized = true;
      await act(async () => {
        resolveRefresh(session);
      });
      await act(async () => {
        await new Promise((resolve) => setTimeout(resolve, 20));
      });
    },
    async submitLogin() {
      assert.ok(capturedSubmit, "LoginPage must receive onSubmit");
      await act(async () => {
        await capturedSubmit({ preventDefault() {} });
      });
      await act(async () => {
        await new Promise((resolve) => setTimeout(resolve, 20));
      });
    },
  };
}

test("workspace restores login before reading AI status and receives runtime/timeout settings", async (t) => {
  const app = await mountWorkspace(t);
  assert.equal(app.calls.length, 0, "do not request auth-only status before refresh succeeds");
  await app.restore({ accessToken: "valid-token", user: { id: 7, displayName: "Arthur" } });
  assert.equal(app.calls.length, 1);
  assert.equal(app.calls[0].auth, undefined);
  assert.deepEqual(JSON.parse(JSON.stringify(app.latestAiStatus)), app.expected);
});

test("workspace direct sign-in also receives AI status with its access token", async (t) => {
  const app = await mountWorkspace(t);
  await app.restore(null);
  assert.equal(app.calls.length, 0);
  await app.submitLogin();
  assert.equal(app.calls.length, 1);
  assert.equal(app.calls[0].auth, undefined);
  assert.deepEqual(JSON.parse(JSON.stringify(app.latestAiStatus)), app.expected);
});

test("刷新数据更新分析状态，保留详情里的 JD 和刷新期间新选的报告", async (t) => {
  const app = await mountWorkspace(t);
  await app.restore({ accessToken: "valid-token", user: { id: 7, displayName: "Arthur" } });
  const first = { id: 3, status: "PENDING", jobSnapshot: { description: "分析时的 JD" } };
  await act(async () => app.runner.setAnalysis(first));

  const row = { id: 3, status: "COMPLETED", jobSnapshot: null, jobInputChanged: true };
  const request = app.api.apiRequest;
  app.api.apiRequest = async (url) => url.startsWith("/api/analysis-histories?")
    ? { content: [row], totalElements: 1 } : request(url);
  await act(async () => app.refresh());
  assert.equal(app.runner.analysis.status, "COMPLETED");
  assert.equal(app.runner.analysis.jobInputChanged, true);
  assert.deepEqual(app.runner.analysis.jobSnapshot, first.jobSnapshot);

  const pending = Promise.withResolvers();
  app.api.apiRequest = async (url) => url.startsWith("/api/analysis-histories?") ? pending.promise : request(url);
  await act(async () => app.refresh());
  const second = { id: 9, status: "COMPLETED", jobSnapshot: { description: "另一份 JD" } };
  await act(async () => app.runner.setAnalysis(second));
  await act(async () => pending.resolve({ content: [row], totalElements: 1 }));
  assert.equal(app.runner.analysis, second);

  app.api.apiRequest = async () => { throw new Error("连接失败"); };
  await act(async () => app.refresh());
  assert.equal(app.runner.analysis, second);
});
