import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import vm from "node:vm";
import test from "node:test";
import React, { act } from "react";
import { createRoot } from "react-dom/client";
import { JSDOM } from "jsdom";
import ts from "typescript";
import { ConversationSession } from "../app/conversation-session.ts";
import * as wire from "../app/agent-stream.ts";
import * as modelDisplay from "../app/agent-model-display.ts";
import * as collectorModes from "../app/collector-mode.ts";
import * as fullAccessModule from "../app/full-access.ts";
import * as safeStorage from "../app/safe-storage.ts";
import * as analysisPoll from "../app/analysis-poll.ts";
import * as sampleData from "../app/sample-data.ts";
import * as workspaceNav from "../app/workspace-nav.ts";

const require = createRequire(import.meta.url);
const TASK = {
  toolCallId: "b1", tool: "collect_boss_jobs", taskId: "bt_test", executor: "browser-extension",
  action: "collectBossJobs", command: { keyword: "Java", city: "深圳", maxPages: 1 },
  expiresAt: Date.now() + 180_000, timeoutSeconds: 180,
};
const source = readFileSync(new URL("../app/page.tsx", import.meta.url), "utf8");
const code = ts.transpileModule(source, {
  compilerOptions: { module: ts.ModuleKind.CommonJS, jsx: ts.JsxEmit.ReactJSX, target: ts.ScriptTarget.ES2022 },
}).outputText;

/** Mount the real page and reducer; replace network and extension I/O with controlled promises. */
async function mount(t, { interrupted = false, savedEffort, savedModes, autoAsk = true, autoCollect = true, fullAccess = false, localChatGpt = false, extraConversations = [], localStorageThrows = false, resumeCount = 1, onApiRequest } = {}) {
  const dom = new JSDOM('<div id="root"></div>', { url: "http://localhost:3000" });
  if (savedEffort != null) dom.window.localStorage.setItem("resumelens-agent-reasoning-effort", savedEffort);
  if (savedModes != null) dom.window.localStorage.setItem(collectorModes.collectorStorageKey(1), JSON.stringify(savedModes));
  if (localStorageThrows) {
    Object.defineProperty(dom.window, "localStorage", {
      configurable: true,
      get() { throw new Error("SecurityError: storage disabled"); },
    });
  }
  const previous = { window: globalThis.window, document: globalThis.document, act: globalThis.IS_REACT_ACT_ENVIRONMENT };
  globalThis.window = dom.window;
  globalThis.document = dom.window.document;
  globalThis.IS_REACT_ACT_ENVIRONMENT = true;
  dom.window.HTMLElement.prototype.scrollIntoView = function () {};
  const requests = [];
  const modelUpdates = [];
  const process = { env: { NEXT_PUBLIC_LOCAL_CHATGPT_SETTINGS: localChatGpt ? "true" : "false" } };
  let collections = 0;
  let collectionSignal;
  let finishCollection;
  const frame = (event, data) => `event: ${event}\ndata: ${JSON.stringify(data)}\n\n`;
  let stored = wire.initialAgentChatState;
  let header = { id: 1, title: "新对话", state: "READY", activeRun: null, eventSequence: 0, fullAccess };
  // The server marks the task the way FullAccessPolicy would for this conversation.
  const task = () => ({ ...TASK, autoStart: header.fullAccess });
  const detail = () => ({ conversation: header, turns: stored.turns, events: [] });
  const extras = new Map(extraConversations.map((item) => [item.conversation.id, item]));
  const api = {
    ApiError: class ApiError extends Error {},
    apiRequest: async (url, options) => {
      if (onApiRequest) {
        const custom = await onApiRequest(url, options);
        if (custom !== undefined) return custom;
      }
      if (url === "/api/ai/chatgpt/models") return {
        enabled: localChatGpt, connected: localChatGpt,
        models: localChatGpt ? [{ slug: "gpt-6.2-sol", name: "GPT-6.2 Sol" }] : [],
      };
      if (url === "/api/ai/chatgpt/model" && options?.method === "PUT") {
        modelUpdates.push(JSON.parse(options.body));
        return;
      }
      if (url === "/api/agent/conversations") {
        if (options?.method === "POST") { stored = wire.initialAgentChatState; header = { ...header, id: header.id + 1 }; return detail(); }
        return [header, ...extraConversations.map((item) => item.conversation)];
      }
      if (url.startsWith("/api/agent/conversations/") && options?.method === "PATCH") {
        requests.push({ path: url, body: JSON.parse(options.body) });
        header = { ...header, fullAccess: JSON.parse(options.body).fullAccess };
        return header;
      }
      if (url.startsWith("/api/agent/conversations/")) {
        const id = Number(url.slice("/api/agent/conversations/".length).split("?")[0]);
        if (extras.has(id)) return extras.get(id);
        return detail();
      }
      return url.startsWith("/api/resumes") ? { totalElements: resumeCount } : { mockEnabled: true, model: "deepseek-flash", pendingTimeoutMinutes: 1 };
    },
    getAuthSessionId: () => 1,
    isAuthSessionCurrent: () => true,
    visibleApiErrorMessage: (error) => error.message,
    async apiStream(path, body, signal) {
      requests.push({ path, body, signal });
      let events;
      if (body.question) stored = wire.agentChatReducer(stored, { type: "ask", question: body.question });
      else if (body.browserResult) stored = wire.agentChatReducer(stored, { type: "browser_report", outcome: body.browserResult.outcome });
      if (requests.length === 1) {
        const transcript = [{ role: "user", content: body.question }, {
          role: "assistant", tool_calls: [{ id: TASK.toolCallId, type: "function", function: { name: TASK.tool, arguments: "{}" } }],
        }];
        events = frame("browser_task_required", task());
        stored = wire.agentChatReducer(stored, { type: "event", event: { type: "browser_task_required", data: task() } });
        stored = wire.agentChatReducer(stored, { type: "event", event: { type: "done", data: { state: "AWAITING_BROWSER", steps: 1, transcript } } });
        header = { ...header, state: "AWAITING_BROWSER", eventSequence: 3 };
        if (!interrupted) events += frame("done", { state: "AWAITING_BROWSER", steps: 1, transcript });
      } else {
        events = frame("done", { state: "COMPLETED", steps: 1, transcript: [] });
        stored = wire.agentChatReducer(stored, { type: "event", event: { type: "done", data: { state: "COMPLETED", steps: 1, transcript: [] } } });
        header = { ...header, state: "COMPLETED", eventSequence: 5 };
      }
      return new ReadableStream({ start(controller) { controller.enqueue(new TextEncoder().encode(events)); controller.close(); } });
    },
  };
  const session = new ConversationSession({ request: api.apiRequest, stream: api.apiStream, current: () => true });
  const empty = () => null;
  const components = {
    AppShell: ({ children }) => React.createElement("div", null, children),
    RetryButton: empty, AgentMarkdown: empty, AnalysisCard: empty, RecommendationCards: empty, ConfirmationCard: empty,
    ProcessDrawer: empty, StepTimeline: empty, LoginPage: empty,
    CompletedCollectionCards: empty, RunningCollectorCards: empty,
    BrowserTaskCard: ({ active, running, onCancel, onContinue }) => active ? React.createElement("button", { onClick: running ? onCancel : onContinue }, running ? "取消采集" : "继续采集") : null,
  };
  const exports = {};
  const choiceExports = {};
  const choiceCode = ts.transpileModule(readFileSync(new URL("../app/components/ChoiceMenu.tsx", import.meta.url), "utf8"), {
    compilerOptions: { module: ts.ModuleKind.CommonJS, jsx: ts.JsxEmit.ReactJSX, target: ts.ScriptTarget.ES2022 },
  }).outputText;
  vm.runInNewContext(choiceCode, {
    exports: choiceExports, document: dom.window.document,
    require(id) {
      if (id === "lucide-react") return new Proxy({}, { get: () => empty });
      return require(id);
    },
  });
  const localModelExports = {};
  const localModelCode = ts.transpileModule(readFileSync(new URL("../app/components/assistant/use-local-chatgpt-models.ts", import.meta.url), "utf8"), {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText;
  vm.runInNewContext(localModelCode, {
    exports: localModelExports, window: dom.window, process,
    require(id) {
      if (id === "react") return require(id);
      if (id === "../../lib/api") return api;
      if (id === "../../safe-storage") return safeStorage;
      throw new Error(`Unexpected model hook import: ${id}`);
    },
  });
  vm.runInNewContext(code, {
    exports, window: dom.window, AbortController, process,
    require(id) {
      if (id === "react" || id === "react/jsx-runtime") return require(id);
      if (id === "lucide-react") return new Proxy({}, { get: () => empty });
      if (id === "next/link") return { default: empty };
      if (id === "next/navigation") return { useRouter: () => ({ replace() {} }) };
      if (id.endsWith("/use-session-user")) return { useSessionUser: () => ({ user: { id: 1 }, status: "signedIn", logout() {} }) };
      if (id.endsWith("/agent-stream")) return wire;
      if (id.endsWith("/conversation-client")) return { CONVERSATIONS: "/api/agent/conversations" };
      if (id.endsWith("/agent-model-display")) return modelDisplay;
      if (id.endsWith("/collector-mode")) return collectorModes;
      if (id.endsWith("/full-access")) return fullAccessModule;
      if (id.endsWith("/safe-storage")) return safeStorage;
      if (id.endsWith("/components/ChoiceMenu")) return choiceExports;
      if (id.endsWith("/components/assistant/use-local-chatgpt-models")) return localModelExports;
      if (id.endsWith("/lib/api")) return api;
      if (id.endsWith("/extension-collect")) return {
        runExtensionCollect({ signal }) {
          collections++;
          collectionSignal = signal;
          return new Promise((resolve) => {
            finishCollection = resolve;
            signal.addEventListener("abort", () => resolve({ outcome: "cancelled" }), { once: true });
          });
        },
      };
      if (id.endsWith("/components/ConversationProvider")) return { useConversation() {
        const snapshot = React.useSyncExternalStore(session.subscribe, session.getSnapshot, session.getSnapshot);
        React.useEffect(() => { void session.open(1, 1); }, []);
        return { session, snapshot };
      } };
      if (id.includes("/components/")) return components;
      if (id.endsWith("/analysis-poll")) return analysisPoll;
      if (id.endsWith("/runtime-mode")) return { runtimeModeLabel: () => "mock" };
      if (id.endsWith("/sample-data")) return sampleData;
      if (id.endsWith("/sign-in")) return {};
      if (id.endsWith("/workspace-nav")) return workspaceNav;
      throw new Error(`Unexpected import: ${id}`);
    },
  });
  let root = createRoot(dom.window.document.getElementById("root"));
  let mounted = true;
  const unmount = async () => {
    await act(async () => { root.unmount(); });
    mounted = false;
  };
  t.after(async () => {
    try {
      if (mounted) await unmount();
      session.clear();
    } finally {
      dom.window.close();
      globalThis.window = previous.window;
      globalThis.document = previous.document;
      globalThis.IS_REACT_ACT_ENVIRONMENT = previous.act;
    }
  });
  await act(async () => { root.render(React.createElement(exports.default)); });
  const click = async (text) => {
    const button = [...dom.window.document.querySelectorAll("button")].find((item) => item.textContent.includes(text));
    assert.ok(button, `Missing button: ${text}`);
    await act(async () => { button.click(); });
  };
  if (autoAsk) await click("我最新那份简历");
  if (autoAsk && autoCollect && !interrupted && !fullAccess) await click("继续采集");
  const returnFromWorkspace = async () => {
    await unmount();
    session.clear();
    root = createRoot(dom.window.document.getElementById("root"));
    mounted = true;
    await act(async () => { root.render(React.createElement(exports.default)); });
  };
  return { dom, requests, modelUpdates, click, unmount, returnFromWorkspace, get collections() { return collections; }, get collectionSignal() { return collectionSignal; }, finish: (outcome) => act(async () => { finishCollection(outcome); }) };
}


test("thinking defaults to high and stays fixed through browser-task continuation", async (t) => {
  const page = await mount(t);
  const trigger = page.dom.window.document.querySelector('button[aria-label^="模型与思考档位"]');
  assert.ok(trigger);
  assert.match(trigger.textContent, /DeepSeek Flash/);
  assert.match(trigger.textContent, /高/);
  assert.equal(trigger.disabled, true);
  assert.equal(page.requests[0].body.reasoningEffort, "high");
  await page.finish({ outcome: "completed", report: { type: "result" } });
  assert.equal(page.requests[1].body.reasoningEffort, "high");
  assert.equal(trigger.disabled, false);
});

test("the plus menu uses custom options, restores this conversation's choice and submits it outside model arguments", async (t) => {
  const page = await mount(t, { autoAsk: false, savedModes: { 1: "chrome", 2: "patchright" } });
  const doc = page.dom.window.document;
  const trigger = doc.querySelector('button[aria-label="采集方式：我的 Chrome"]');
  assert.ok(trigger);
  assert.equal(doc.querySelector("select"), null);
  await act(async () => { trigger.click(); });
  const options = [...doc.querySelectorAll('[role="option"]')];
  assert.deepEqual(options.map((option) => option.querySelector(".choice-menu-option-label").textContent),
    ["采集方式：自动", "采集方式：我的 Chrome", "采集方式：独立浏览器"]);
  await act(async () => { options[2].click(); });
  assert.equal(JSON.parse(page.dom.window.localStorage.getItem(collectorModes.collectorStorageKey(1)))[1], "patchright");
  await page.click("我最新那份简历");
  assert.equal(page.requests[0].body.collectorMode, "patchright");
});

test("switching conversations restores each one's collector choice", async (t) => {
  const page = await mount(t, { autoAsk: false, savedModes: { 1: "chrome", 2: "patchright" } });
  assert.ok(page.dom.window.document.querySelector('button[aria-label="采集方式：我的 Chrome"]'));
  await page.click("新对话");
  assert.ok(page.dom.window.document.querySelector('button[aria-label="采集方式：独立浏览器"]'));
  await page.returnFromWorkspace();
  assert.ok(page.dom.window.document.querySelector('button[aria-label="采集方式：独立浏览器"]'));
});

test("thinking restores the previous selection and persists a change for the next question", async (t) => {
  const page = await mount(t, { savedEffort: "low", autoAsk: false });
  const trigger = page.dom.window.document.querySelector('button[aria-label^="模型与思考档位"]');
  assert.ok(trigger);
  assert.match(trigger.textContent, /低/);
  await act(async () => { trigger.click(); });
  const slider = page.dom.window.document.querySelector('input[type="range"]');
  assert.equal(slider.value, "0");
  assert.equal(slider.max, "2");
  await act(async () => {
    slider.value = "2";
    slider.dispatchEvent(new page.dom.window.Event("input", { bubbles: true }));
  });
  await act(async () => { trigger.click(); });
  assert.equal(page.dom.window.localStorage.getItem("resumelens-agent-reasoning-effort"), "max");
  await page.click("我最新那份简历");
  assert.equal(page.requests[0].body.reasoningEffort, "max");
});

test("the subscription model menu uses the real hook and forwards the selected model", async (t) => {
  const page = await mount(t, { autoAsk: false, localChatGpt: true });
  const doc = page.dom.window.document;
  const trigger = doc.querySelector('button[aria-label^="模型与思考档位"]');
  await act(async () => { trigger.click(); });
  const options = [...doc.querySelectorAll('[role="option"]')];
  assert.deepEqual(options.map((option) => option.querySelector(".choice-menu-option-label").textContent),
    ["DeepSeek Flash", "GPT-6.2 Sol"]);
  await act(async () => { options[1].click(); });
  assert.deepEqual(page.modelUpdates, [{ slug: "gpt-6.2-sol" }]);
  assert.equal(page.dom.window.localStorage.getItem("resumelens-chatgpt-model:1"), "gpt-6.2-sol");
  assert.match(trigger.textContent, /GPT-6.2 Sol/);
  await act(async () => { trigger.click(); });
  const slider = doc.querySelector('input[type="range"]');
  assert.equal(slider.max, "4");
  assert.equal(slider.getAttribute("aria-valuetext"), "默认（由模型决定）");
  await act(async () => {
    slider.value = "4";
    slider.dispatchEvent(new page.dom.window.Event("input", { bubbles: true }));
  });
  assert.equal(slider.getAttribute("aria-valuetext"), "最高 Max");
  await act(async () => { trigger.click(); });
  await page.click("我最新那份简历");
  assert.equal(page.requests[0].body.chatGptModel, "gpt-6.2-sol");
  assert.equal(page.requests[0].body.reasoningEffort, "max");
});

test("Escape and outside pointer presses close the menu without changing the effort", async (t) => {
  const page = await mount(t, { autoAsk: false });
  const doc = page.dom.window.document;
  const trigger = doc.querySelector('button[aria-label^="模型与思考档位"]');
  assert.ok(trigger);
  await act(async () => { trigger.click(); });
  assert.equal(trigger.getAttribute("aria-expanded"), "true");
  await act(async () => {
    doc.activeElement.dispatchEvent(new page.dom.window.KeyboardEvent("keydown", { key: "Escape", bubbles: true }));
  });
  assert.equal(doc.querySelector('[role="listbox"]'), null);
  assert.equal(doc.activeElement, trigger);
  await act(async () => { trigger.click(); });
  await act(async () => { doc.body.dispatchEvent(new page.dom.window.Event("pointerdown", { bubbles: true })); });
  assert.equal(trigger.getAttribute("aria-expanded"), "false");
  assert.equal(doc.querySelector('[role="listbox"]'), null);
  assert.equal(page.requests.length, 0);
});

test("Tab focuses the slider and Escape closes without submitting the form", async (t) => {
  const page = await mount(t, { autoAsk: false });
  const doc = page.dom.window.document;
  const trigger = doc.querySelector('button[aria-label^="模型与思考档位"]');
  await act(async () => { trigger.click(); });
  const slider = doc.querySelector('input[type="range"]');
  await act(async () => {
    doc.activeElement.dispatchEvent(new page.dom.window.KeyboardEvent("keydown", { key: "Tab", bubbles: true, cancelable: true }));
  });
  assert.equal(doc.activeElement, slider);
  await act(async () => {
    slider.value = "2";
    slider.dispatchEvent(new page.dom.window.Event("input", { bubbles: true }));
    slider.dispatchEvent(new page.dom.window.KeyboardEvent("keydown", { key: "Escape", bubbles: true, cancelable: true }));
  });
  assert.equal(doc.querySelector('[role="listbox"]'), null);
  assert.equal(doc.activeElement, trigger);
  assert.equal(page.requests.length, 0);
  await page.click("我最新那份简历");
  assert.equal(page.requests[0].body.reasoningEffort, "max");
});

test("a previous off preference migrates to high", async (t) => {
  const page = await mount(t, { savedEffort: "off" });
  assert.equal(page.requests[0].body.reasoningEffort, "high");
});

test("a stream interrupted before done never starts browser collection", async (t) => {
  const page = await mount(t, { interrupted: true });
  assert.equal(page.collections, 0);
  assert.equal(page.requests.length, 1);
});

test("unmount cancels the extension without starting a new assistant request", async (t) => {
  const page = await mount(t);
  assert.equal(page.collections, 1);
  await page.unmount();
  assert.equal(page.collectionSignal.aborted, true);
  assert.equal(page.requests.length, 1);
});

test("the cancel button still reports cancellation to the assistant while mounted", async (t) => {
  const page = await mount(t);
  await page.click("取消采集");
  assert.equal(page.collectionSignal.aborted, true);
  assert.equal(page.requests.length, 2);
  assert.equal(page.requests[1].body.browserResult.outcome, "cancelled");
  assert.equal(page.requests[1].body.browserResult.toolCallId, TASK.toolCallId);
  assert.equal("messages" in page.requests[1].body, false);
});

test("a new conversation cancels collection without resuming the old turn", async (t) => {
  const page = await mount(t);
  await page.click("新对话");
  assert.equal(page.collectionSignal.aborted, true);
  assert.equal(page.requests.length, 1);
});

test("a completed collection reports against the transcript received in done", async (t) => {
  const page = await mount(t);
  await page.finish({ outcome: "completed", report: { type: "result" } });
  assert.equal(page.requests.length, 2);
  assert.equal(page.requests[1].body.browserResult.taskId, TASK.taskId);
  assert.equal(page.requests[1].body.browserResult.toolCallId, TASK.toolCallId);
  assert.equal("messages" in page.requests[1].body, false);
});
test("leaving for the job library and returning preserves the question", async (t) => {
  const page = await mount(t, { autoCollect: false });
  assert.match(page.dom.window.document.body.textContent, /我最新那份简历最适合投哪几个职位/);
  await page.returnFromWorkspace();
  assert.ok(page.dom.window.document.querySelector(".assistant-question"), "the persisted turn must be restored after routing back");
});

test("with full access a live browser task starts without a click and the text box stays open", async (t) => {
  const page = await mount(t, { fullAccess: true });
  const doc = page.dom.window.document;
  assert.equal(page.collections, 1, "nothing waited for 继续采集");
  assert.ok([...doc.querySelectorAll("button")].some((button) => button.textContent === "取消采集"));
  const textarea = doc.querySelector("textarea");
  assert.equal(textarea.disabled, false);
  assert.match(textarea.placeholder, /自动执行/);
  assert.equal(doc.querySelector('button[aria-label="发送"]').disabled, true, "a question waits for the browser result");
  await page.finish({ outcome: "completed", report: { type: "result" } });
  assert.equal(page.requests.length, 2);
  assert.equal(page.requests[1].body.browserResult.taskId, TASK.taskId);
  assert.equal(page.collections, 1, "the task ran once");
});

test("without full access the browser task still waits for the click", async (t) => {
  const page = await mount(t, { autoCollect: false });
  assert.equal(page.collections, 0);
  assert.equal(page.dom.window.document.querySelector("textarea").disabled, true);
  await page.click("继续采集");
  assert.equal(page.collections, 1);
});

test("a restored task with autoStart still waits for the click", async (t) => {
  const page = await mount(t, { fullAccess: true, interrupted: true });
  assert.equal(page.collections, 0, "the stream never reached done");
  await page.returnFromWorkspace();
  assert.equal(page.collections, 0, "coming back to the page does not start it");
  await page.click("继续采集");
  assert.equal(page.collections, 1);
});

test("the plus menu switches full access on the server next to the collector choice", async (t) => {
  const page = await mount(t, { autoAsk: false });
  const doc = page.dom.window.document;
  await act(async () => { doc.querySelector('button[aria-label="采集方式：自动"]').click(); });
  const toggle = doc.querySelector('[role="switch"]');
  assert.ok(toggle, "the switch is in the same menu as the collector choice");
  assert.equal(toggle.getAttribute("aria-checked"), "false");
  await act(async () => { toggle.click(); });
  assert.deepEqual(page.requests.at(-1), { path: "/api/agent/conversations/1", body: { fullAccess: true } });
  assert.equal(doc.querySelector('[role="switch"]').getAttribute("aria-checked"), "true");
  assert.ok(doc.querySelector('button[aria-label="采集方式：自动，完全访问已开启"]'));
  await page.returnFromWorkspace();
  assert.ok(doc.querySelector('button[aria-label="采集方式：自动，完全访问已开启"]'), "it comes back from the server");
});

test("Tab moves from the options into the switch and Escape closes the menu", async (t) => {
  const page = await mount(t, { autoAsk: false });
  const doc = page.dom.window.document;
  const trigger = doc.querySelector('button[aria-label="采集方式：自动"]');
  await act(async () => { trigger.click(); });
  const key = async (value, shiftKey = false) => act(async () => {
    doc.activeElement.dispatchEvent(new page.dom.window.KeyboardEvent("keydown", { key: value, shiftKey, bubbles: true, cancelable: true }));
  });
  await key("Tab");
  assert.equal(doc.activeElement.getAttribute("role"), "switch");
  await key("Tab", true);
  assert.equal(doc.activeElement.getAttribute("role"), "option");
  await key("Tab");
  await key("Escape");
  assert.equal(doc.querySelector('[role="listbox"]'), null);
  assert.equal(doc.activeElement, trigger);
  assert.equal(page.requests.length, 0);
});

test("switching conversations while collection runs resets running state so returning shows 继续采集", async (t) => {
  const page = await mount(t, {
    extraConversations: [{
      conversation: { id: 2, title: "另一个会话", state: "COMPLETED", activeRun: null, eventSequence: 1, fullAccess: false },
      turns: [],
      events: [],
    }],
  });
  const doc = page.dom.window.document;
  assert.ok([...doc.querySelectorAll("button")].some((button) => button.textContent === "取消采集"));
  await page.click("另一个会话");
  assert.equal(page.collectionSignal.aborted, true);
  assert.equal(page.requests.length, 1);
  // Switch back to the first conversation whose task is still AWAITING_BROWSER on the server.
  const firstHistoryButton = [...doc.querySelectorAll(".conversation-history button")].find((button) => button.textContent.includes("新对话"));
  assert.ok(firstHistoryButton);
  await act(async () => { firstHistoryButton.click(); });
  await act(async () => { await new Promise((resolve) => setTimeout(resolve, 10)); });
  assert.equal([...doc.querySelectorAll("button")].some((button) => button.textContent === "取消采集"), false,
    "returning to the conversation must not stay stuck in running state");
  assert.ok([...doc.querySelectorAll("button")].some((button) => button.textContent === "继续采集"));
  await page.click("继续采集");
  assert.equal(page.collections, 2, "the user can restart collection cleanly after switching back");
});

test("private mode localStorage errors do not crash assistant initialization or preference updates", async (t) => {
  const page = await mount(t, { autoAsk: false, localStorageThrows: true });
  const doc = page.dom.window.document;
  const modeTrigger = doc.querySelector('button[aria-label="采集方式：自动"]');
  assert.ok(modeTrigger);
  await act(async () => { modeTrigger.click(); });
  const options = [...doc.querySelectorAll('[role="option"]')];
  await act(async () => { options[1].click(); });
  assert.ok(doc.querySelector('button[aria-label="采集方式：我的 Chrome"]'));

  const effortTrigger = doc.querySelector('button[aria-label^="模型与思考档位"]');
  await act(async () => { effortTrigger.click(); });
  const slider = doc.querySelector('input[type="range"]');
  await act(async () => {
    slider.value = "0";
    slider.dispatchEvent(new page.dom.window.Event("input", { bubbles: true }));
  });
  await act(async () => { effortTrigger.click(); });
  await page.click("我最新那份简历");
  assert.equal(page.requests[0].body.reasoningEffort, "low");
  assert.equal(page.requests[0].body.collectorMode, "chrome");
});

test("assistant analysis polling stops immediately on unmount with no further requests", async (t) => {
  let unmounted = false;
  let pollCallsAfterUnmount = 0;
  let totalHistoryReads = 0;
  const pendingAnalysis = {
    id: 505, resumeId: 1, resumeTitle: "r", jobDescriptionId: 2, jobTitle: "j",
    matchScore: null, status: "PENDING", createdAt: "2026-12-05T00:00:00",
  };
  const page = await mount(t, {
    autoAsk: false,
    resumeCount: 0,
    onApiRequest: async (url, options) => {
      if (url === "/api/resumes" && options?.method === "POST") return { id: 1, title: "示例简历", candidateName: "Arthur" };
      if (url === "/api/job-descriptions" && options?.method === "POST") return { id: 2, title: "示例职位", companyName: "示例公司" };
      if (url === "/api/analysis-histories/ai" && options?.method === "POST") return pendingAnalysis;
      if (url === "/api/analysis-histories/505") {
        totalHistoryReads += 1;
        if (unmounted) pollCallsAfterUnmount += 1;
        return pendingAnalysis;
      }
      return undefined;
    },
  });
  await page.click("试试示例数据");
  await new Promise((resolve) => setTimeout(resolve, 50));
  assert.ok(totalHistoryReads >= 1);
  unmounted = true;
  await page.unmount();
  await new Promise((resolve) => setTimeout(resolve, 1_200));
  assert.equal(pollCallsAfterUnmount, 0, "analysis polling on assistant page must stop after unmount");
});
