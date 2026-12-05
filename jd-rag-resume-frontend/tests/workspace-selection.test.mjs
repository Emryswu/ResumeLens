import assert from "node:assert/strict";
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import test from "node:test";
import { fileURLToPath, pathToFileURL } from "node:url";
import { JSDOM } from "jsdom";
import ts from "typescript";

// A job page links to /workspace?jobId=…; the first workspace load starts from a mount effect and finishes later.
// It must not replace the linked job with the first job of the list.
const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const dom = new JSDOM("<!doctype html><html><body></body></html>");
Object.assign(globalThis, { window: dom.window, document: dom.window.document, IS_REACT_ACT_ENVIRONMENT: true });

const { act, createElement, StrictMode } = await import("react");
const { createRoot } = await import("react-dom/client");

async function loadModule() {
  const source = readFileSync(join(root, "app/workspace/use-workspace-selection.ts"), "utf8");
  const { outputText } = ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 } });
  const dir = join(root, "node_modules/.cache/workspace-selection-test");
  mkdirSync(dir, { recursive: true });
  const file = join(dir, `use-workspace-selection-${process.pid}.mjs`);
  writeFileSync(file, outputText);
  return import(pathToFileURL(file).href);
}
const { useWorkspaceSelection, emptySlotDefaults } = await loadModule();

test("a load started on the first render keeps a job chosen from the URL meanwhile", async () => {
  let hook;
  function Probe() {
    hook = useWorkspaceSelection();
    return null;
  }
  const reactRoot = createRoot(document.createElement("div"));
  await act(async () => reactRoot.render(createElement(StrictMode, null, createElement(Probe))));
  const firstRender = hook; // what the mount effect's loadWorkspace closed over

  await act(async () => firstRender.selectJob(42)); // the ?jobId=42 timer fires before the load returns

  const defaults = emptySlotDefaults(firstRender.currentSelection(), 7, 1);
  assert.deepEqual(defaults, { resumeId: 7 }, "only the still-empty resume slot gets a default");
  assert.equal(hook.selectedJobId, 42);
  await act(async () => reactRoot.unmount());
});

test("an empty workspace fills both slots, and an empty list fills nothing", () => {
  assert.deepEqual(emptySlotDefaults({ resumeId: "", jobId: "" }, 3, 9), { resumeId: 3, jobId: 9 });
  assert.deepEqual(emptySlotDefaults({ resumeId: "", jobId: "" }, undefined, undefined), {});
  assert.deepEqual(emptySlotDefaults({ resumeId: 5, jobId: 6 }, 3, 9), {});
});

test("loadWorkspace decides defaults from the latest selection, never from its closure", () => {
  const file = join(root, "app/workspace/page.tsx");
  const source = readFileSync(file, "utf8");
  const ast = ts.createSourceFile(file, source, ts.ScriptTarget.Latest, true, ts.ScriptKind.TSX);
  let body;
  (function walk(node) {
    if (ts.isVariableDeclaration(node) && node.name.getText(ast) === "loadWorkspace") body = node.initializer;
    ts.forEachChild(node, walk);
  })(ast);
  assert.ok(body, "loadWorkspace not found in app/workspace/page.tsx");
  const read = [];
  (function walk(node) {
    if (ts.isIdentifier(node) && (node.text === "selectedResumeId" || node.text === "selectedJobId")) read.push(node.text);
    ts.forEachChild(node, walk);
  })(body);
  assert.deepEqual(read, [], "use currentSelection() inside loadWorkspace: the mount effect calls a stale copy of it");
});
