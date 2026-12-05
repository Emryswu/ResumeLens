import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import vm from "node:vm";
import test from "node:test";
import React, { act } from "react";
import { createRoot } from "react-dom/client";
import { renderToStaticMarkup } from "react-dom/server";
import ts from "typescript";
import { JSDOM } from "jsdom";
import * as activity from "../app/collection-log.ts";

const require = createRequire(import.meta.url);
const exports = {};
const code = ts.transpileModule(readFileSync(new URL("../app/components/assistant/BrowserTaskCard.tsx", import.meta.url), "utf8"), {
  compilerOptions: { module: ts.ModuleKind.CommonJS, jsx: ts.JsxEmit.ReactJSX, target: ts.ScriptTarget.ES2022 },
}).outputText;
const sandboxTimers = {
  setInterval: (...args) => globalThis.setInterval(...args),
  clearInterval: (...args) => globalThis.clearInterval(...args),
};
vm.runInNewContext(code, {
  exports,
  setInterval: (...args) => sandboxTimers.setInterval(...args),
  clearInterval: (...args) => sandboxTimers.clearInterval(...args),
  require: (id) => id === "../../collection-log" ? activity : require(id),
});

test("the real collection card renders persisted page logs after the task is finished", () => {
  const html = renderToStaticMarkup(React.createElement(exports.BrowserTaskCard, {
    task: { command: { keyword: "Java", city: "深圳", maxPages: 3 }, action: "collectBossJobs", expiresAt: 0 },
    facts: { pagesRead: 1, pageLog: [{ page: 1, api: 2, dom: 1 }], finishReason: "NO_MORE_RESULTS" },
    active: false, running: false, outcome: "completed",
  }));
  assert.match(html, /采集操作日志/);
  assert.match(html, /第 1 页读到 3 条（接口 2 条 \/ 页面 1 条）/);
  assert.match(html, /可能未登录 BOSS，只能看到第一页/);
});

test("all completed batches remain visible after a later detail verification in the same turn", () => {
  const html = renderToStaticMarkup(React.createElement(exports.CompletedCollectionCards, { turn: {
    steps: [1, 2, 3].map((id) => ({ tool: "collect_boss_jobs", ok: true, toolCallId: String(id),
      arguments: JSON.stringify({ keyword: `Java${id}`, maxPages: 1 }),
      facts: { pagesRead: 1, pageLog: [{ page: 1, api: id, dom: 0 }], finishReason: "MAX_PAGES" } })),
    browserTask: { toolCallId: "detail" },
  } }));
  assert.equal((html.match(/采集操作日志/g) ?? []).length, 3);
});

test("the BOSS banner keeps a Chinese summary and return button after completion without stacking banners", () => {
  const dom = new JSDOM("<html><body></body></html>", { runScripts: "outside-only" });
  const context = dom.getInternalVMContext();
  for (const file of ["collect-status.js", "content-collect-progress.js"]) {
    vm.runInContext(readFileSync(new URL(`../../browser-extension/src/${file}`, import.meta.url), "utf8"), context);
  }
  const task = { status: "running", phase: "reading", pagesRead: 1, jobs: [{}], pageLog: [{ page: 1, api: 1, dom: 0 }] };
  dom.window.ResumeLensCollectProgress.render(task, "http://127.0.0.1:3000/assistant");
  dom.window.ResumeLensCollectProgress.render({ ...task, status: "completed", finishReason: "NO_MORE_RESULTS" }, "http://127.0.0.1:3000/assistant");
  assert.equal(dom.window.document.querySelectorAll("#resumelens-collect-progress").length, 1);
  const banner = dom.window.document.querySelector("#resumelens-collect-progress").shadowRoot;
  assert.match(banner.textContent, /可能未登录 BOSS，只能看到第一页/);
  assert.equal(banner.querySelector("a").textContent, "返回 ResumeLens");
  assert.equal(banner.querySelector("a").href, "http://127.0.0.1:3000/assistant");
  dom.window.close();
});

test("unexpected server browser phases cannot render inherited Object methods", () => {
  for (const phase of ["constructor", "__proto__", "toString", "hasOwnProperty", "valueOf"]) {
    const html = renderToStaticMarkup(React.createElement(exports.BrowserTaskCard, {
      task: { action: "collectBossJobs", command: { keyword: "Java" }, expiresAt: 0 },
      progress: { phase }, active: true, running: true,
      onCancel: () => {}, onContinue: () => {},
    }));
    assert.match(html, /正在联系浏览器/, phase);
  }
});

test("completed collection cards tolerate malformed or non-object step arguments", () => {
  for (const rawArgs of ["{broken", "null", "[]", "\"plain\""]) {
    const html = renderToStaticMarkup(React.createElement(exports.CompletedCollectionCards, {
      turn: {
        steps: [{
          tool: "collect_boss_jobs", ok: true, toolCallId: "bad-1",
          arguments: rawArgs,
          facts: { pagesRead: 1, pageLog: [{ page: 1, api: 1, dom: 0 }], finishReason: "MAX_PAGES" },
        }],
      },
    }));
    assert.match(html, /采集操作日志/, rawArgs);
  }
});

test("completed, cancelled, expired, and inactive cards never start 1s intervals", async (t) => {
  const dom = new JSDOM('<div id="root"></div>', { url: "http://localhost:3000" });
  const prev = {
    window: globalThis.window,
    document: globalThis.document,
    act: globalThis.IS_REACT_ACT_ENVIRONMENT,
    setInterval: globalThis.setInterval,
    clearInterval: globalThis.clearInterval,
    sandboxSetInterval: sandboxTimers.setInterval,
    sandboxClearInterval: sandboxTimers.clearInterval,
  };
  let created = 0;
  let cleared = 0;
  let nextId = 1;
  const activeTimers = new Set();
  globalThis.window = dom.window;
  globalThis.document = dom.window.document;
  globalThis.IS_REACT_ACT_ENVIRONMENT = true;
  const spySetInterval = () => {
    created += 1;
    const id = nextId++;
    activeTimers.add(id);
    return id;
  };
  const spyClearInterval = (id) => {
    if (activeTimers.delete(id)) cleared += 1;
  };
  sandboxTimers.setInterval = spySetInterval;
  sandboxTimers.clearInterval = spyClearInterval;
  globalThis.setInterval = spySetInterval;
  globalThis.clearInterval = spyClearInterval;
  const root = createRoot(dom.window.document.getElementById("root"));
  t.after(async () => {
    await act(async () => { root.unmount(); });
    dom.window.close();
    globalThis.window = prev.window;
    globalThis.document = prev.document;
    globalThis.IS_REACT_ACT_ENVIRONMENT = prev.act;
    globalThis.setInterval = prev.setInterval;
    globalThis.clearInterval = prev.clearInterval;
    sandboxTimers.setInterval = prev.sandboxSetInterval;
    sandboxTimers.clearInterval = prev.sandboxClearInterval;
  });

  const baseTask = { toolCallId: "t1", tool: "collect_boss_jobs", taskId: "bt_1", executor: "browser-extension", action: "collectBossJobs", command: { keyword: "Java", city: "深圳", maxPages: 1 }, expiresAt: Date.now() + 60_000, timeoutSeconds: 60 };
  for (const props of [
    { task: baseTask, active: false, running: false, outcome: "completed" },
    { task: baseTask, active: false, running: false, outcome: "cancelled" },
    { task: baseTask, active: false, running: false, outcome: "expired" },
    { task: { ...baseTask, expiresAt: 0 }, active: true, running: false },
  ]) {
    await act(async () => {
      root.render(React.createElement(exports.BrowserTaskCard, { ...props, onCancel: () => {}, onContinue: () => {} }));
    });
  }
  assert.equal(created, 0, "inactive or settled cards must not create intervals");
  assert.equal(activeTimers.size, 0);

  // An active waiting task with an expiry starts its interval, and settling clears it.
  await act(async () => {
    root.render(React.createElement(exports.BrowserTaskCard, { task: baseTask, active: true, running: false, onCancel: () => {}, onContinue: () => {} }));
  });
  assert.equal(created, 1);
  assert.equal(activeTimers.size, 1);

  await act(async () => {
    root.render(React.createElement(exports.BrowserTaskCard, { task: baseTask, active: false, running: false, outcome: "completed", onCancel: () => {}, onContinue: () => {} }));
  });
  assert.equal(cleared, 1);
  assert.equal(activeTimers.size, 0);
});
