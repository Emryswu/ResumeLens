import assert from "node:assert/strict";
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import test from "node:test";
import { fileURLToPath, pathToFileURL } from "node:url";
import { JSDOM } from "jsdom";
import ts from "typescript";

// useSavedJobs mounted under StrictMode, which runs state updaters twice: a write inside one would show up twice.
const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const dom = new JSDOM("<!doctype html><html><body></body></html>");
const writes = [];
let storageFails = false;
// null: every key reads "[1]" and writes are only recorded. A Map: a real per-account store.
let stored = null;
const storage = {
  getItem: (key) => (stored ? stored.get(key) ?? null : "[1]"),
  setItem: (key, value) => {
    if (storageFails) throw new Error("quota");
    writes.push(value);
    stored?.set(key, value);
  },
};
Object.assign(globalThis, { window: dom.window, document: dom.window.document, IS_REACT_ACT_ENVIRONMENT: true });
Object.defineProperty(globalThis, "localStorage", { value: storage, configurable: true });

const { act, createElement, StrictMode } = await import("react");
const { createRoot } = await import("react-dom/client");

async function loadHook() {
  const dir = join(root, "node_modules/.cache/use-saved-jobs-test");
  mkdirSync(dir, { recursive: true });
  const storageSource = readFileSync(join(root, "app/safe-storage.ts"), "utf8");
  const storageJs = ts.transpileModule(storageSource, { compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 } }).outputText;
  const storageFile = join(dir, `safe-storage-${process.pid}.mjs`);
  writeFileSync(storageFile, storageJs);
  const source = readFileSync(join(root, "app/workspace/use-saved-jobs.ts"), "utf8")
    .replace('"../safe-storage"', JSON.stringify(pathToFileURL(storageFile).href))
    .replace('"../workspace-bookmarks"', JSON.stringify(pathToFileURL(join(root, "app/workspace-bookmarks.ts")).href));
  const { outputText } = ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 } });
  const file = join(dir, `use-saved-jobs-${process.pid}.mjs`);
  writeFileSync(file, outputText);
  return (await import(pathToFileURL(file).href)).useSavedJobs;
}
const useSavedJobs = await loadHook();

// The hook reads storage in a setTimeout(0). On a loaded CI runner that timer can fire before the next assertion, so
// these tests hold it explicitly instead of racing it: one test runs the bookmark before the read lands, the other after.
function holdTimers() {
  const realSet = dom.window.setTimeout;
  const realClear = dom.window.clearTimeout;
  const pending = new Map();
  let nextId = 1;
  dom.window.setTimeout = (fn, _ms, ...args) => {
    const id = nextId++;
    pending.set(id, () => fn(...args));
    return id;
  };
  dom.window.clearTimeout = (id) => { pending.delete(id); };
  return {
    flush() {
      const due = [...pending.values()];
      pending.clear();
      for (const run of due) run();
    },
    restore() {
      dom.window.setTimeout = realSet;
      dom.window.clearTimeout = realClear;
    },
  };
}

// Mount, then release the initial storage read by hand rather than sleeping and hoping it has run.
async function mountAndLoad(render) {
  const timers = holdTimers();
  try {
    await act(async () => { render(); });
    await act(async () => { timers.flush(); });
  } finally {
    timers.restore();
  }
}

test("toggling a bookmark writes storage once and reports a storage failure once", async () => {
  const errors = [];
  const user = { id: 7 }; // stable, like the signed-in user object: the hook reloads storage when it changes
  let hook;
  function Probe() {
    hook = useSavedJobs(user, (message) => { errors.push(message); });
    return null;
  }
  const reactRoot = createRoot(document.createElement("div"));
  await mountAndLoad(() => reactRoot.render(createElement(StrictMode, null, createElement(Probe))));
  assert.deepEqual(hook.savedJobs, [1]);

  await act(async () => { hook.toggleBookmark(2); });
  assert.deepEqual(writes, ["[1,2]"]);
  assert.deepEqual(hook.savedJobs, [1, 2]);

  await act(async () => { hook.toggleBookmark(1); });
  assert.deepEqual(writes, ["[1,2]", "[2]"]);
  assert.deepEqual(hook.savedJobs, [2]);

  await act(async () => { hook.toggleBookmark(4); hook.toggleBookmark(5); });
  assert.deepEqual(writes.slice(-2), ["[2,4]", "[2,4,5]"]);
  assert.deepEqual(hook.savedJobs, [2, 4, 5]);

  storageFails = true;
  await act(async () => { hook.toggleBookmark(3); });
  assert.deepEqual(errors, ["浏览器无法保存收藏，请检查存储权限后重试"]);
  assert.deepEqual(hook.savedJobs, [2, 4, 5], "a failed write leaves the bookmarks as they were");
  await act(async () => reactRoot.unmount());
});

async function mountAsAccount7(errors) {
  stored = new Map([["resumelens:bookmarks:7", "[1]"], ["resumelens:bookmarks:8", "[9]"]]);
  storageFails = false;
  const probe = { user: { id: 7 }, hook: null };
  function Probe() {
    probe.hook = useSavedJobs(probe.user, (message) => { errors.push(message); });
    return null;
  }
  const reactRoot = createRoot(document.createElement("div"));
  probe.render = () => reactRoot.render(createElement(StrictMode, null, createElement(Probe)));
  probe.unmount = () => reactRoot.unmount();
  await mountAndLoad(probe.render);
  assert.deepEqual(probe.hook.savedJobs, [1]);
  return probe;
}

test("right after an account switch a bookmark goes to the new account's saved list, not the previous one's", async () => {
  const errors = [];
  const probe = await mountAsAccount7(errors);
  const timers = holdTimers();
  try {
    // Switch accounts and bookmark before the new account's list has been read back from storage.
    probe.user = { id: 8 };
    await act(async () => { probe.render(); });
    assert.deepEqual(probe.hook.savedJobs, [], "the previous account's bookmarks are not shown as the new account's");
    await act(async () => { probe.hook.toggleBookmark(3); });
    assert.equal(stored.get("resumelens:bookmarks:8"), "[9,3]");
    assert.equal(stored.get("resumelens:bookmarks:7"), "[1]");
    assert.deepEqual(probe.hook.savedJobs, [9, 3]);

    // The delayed read lands afterwards and agrees with what was just written.
    await act(async () => { timers.flush(); });
    assert.deepEqual(probe.hook.savedJobs, [9, 3]);
  } finally {
    timers.restore();
  }
  assert.deepEqual(errors, []);
  await act(async () => probe.unmount());
  stored = null;
});

test("after an account switch whose read has landed, a bookmark adds to that account's list", async () => {
  const errors = [];
  const probe = await mountAsAccount7(errors);
  const timers = holdTimers();
  try {
    probe.user = { id: 8 };
    await act(async () => { probe.render(); });
    await act(async () => { timers.flush(); });
    assert.deepEqual(probe.hook.savedJobs, [9], "the new account's own list is shown once read");
    await act(async () => { probe.hook.toggleBookmark(3); });
    assert.equal(stored.get("resumelens:bookmarks:8"), "[9,3]");
    assert.equal(stored.get("resumelens:bookmarks:7"), "[1]");
    assert.deepEqual(probe.hook.savedJobs, [9, 3]);
  } finally {
    timers.restore();
  }
  assert.deepEqual(errors, []);
  await act(async () => probe.unmount());
  stored = null;
});
