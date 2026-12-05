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

test("toggling a bookmark writes storage once and reports a storage failure once", async () => {
  const errors = [];
  const user = { id: 7 }; // stable, like the signed-in user object: the hook reloads storage when it changes
  let hook;
  function Probe() {
    hook = useSavedJobs(user, (message) => { errors.push(message); });
    return null;
  }
  const reactRoot = createRoot(document.createElement("div"));
  await act(async () => { reactRoot.render(createElement(StrictMode, null, createElement(Probe))); });
  await act(async () => { await new Promise((resolve) => setTimeout(resolve, 5)); });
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

test("right after an account switch a bookmark goes to the new account's saved list, not the previous one's", async () => {
  stored = new Map([["resumelens:bookmarks:7", "[1]"], ["resumelens:bookmarks:8", "[9]"]]);
  storageFails = false;
  const errors = [];
  let user = { id: 7 };
  let hook;
  function Probe() {
    hook = useSavedJobs(user, (message) => { errors.push(message); });
    return null;
  }
  const reactRoot = createRoot(document.createElement("div"));
  const render = () => reactRoot.render(createElement(StrictMode, null, createElement(Probe)));
  await act(async () => { render(); });
  await act(async () => { await new Promise((resolve) => setTimeout(resolve, 5)); });
  assert.deepEqual(hook.savedJobs, [1]);

  // Switch accounts and bookmark before the new account's list has been read back from storage.
  user = { id: 8 };
  await act(async () => { render(); });
  assert.deepEqual(hook.savedJobs, [], "the previous account's bookmarks are not shown as the new account's");
  await act(async () => { hook.toggleBookmark(3); });
  assert.equal(stored.get("resumelens:bookmarks:8"), "[9,3]");
  assert.equal(stored.get("resumelens:bookmarks:7"), "[1]");
  assert.deepEqual(hook.savedJobs, [9, 3]);

  await act(async () => { await new Promise((resolve) => setTimeout(resolve, 5)); });
  assert.deepEqual(hook.savedJobs, [9, 3]);
  assert.deepEqual(errors, []);
  await act(async () => reactRoot.unmount());
  stored = null;
});
