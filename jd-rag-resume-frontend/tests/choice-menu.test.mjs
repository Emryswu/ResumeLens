import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import vm from "node:vm";
import test from "node:test";
import React, { act } from "react";
import { createRoot } from "react-dom/client";
import { JSDOM } from "jsdom";
import ts from "typescript";

const require = createRequire(import.meta.url);
const choiceSource = readFileSync(new URL("../app/components/ChoiceMenu.tsx", import.meta.url), "utf8");
const choiceCode = ts.transpileModule(choiceSource, {
  compilerOptions: { module: ts.ModuleKind.CommonJS, jsx: ts.JsxEmit.ReactJSX, target: ts.ScriptTarget.ES2022 },
}).outputText;

function mountMenu(t, { value, options }) {
  const dom = new JSDOM('<div id="root"></div>', { url: "http://localhost:3000" });
  const prev = { window: globalThis.window, document: globalThis.document, act: globalThis.IS_REACT_ACT_ENVIRONMENT };
  globalThis.window = dom.window;
  globalThis.document = dom.window.document;
  globalThis.IS_REACT_ACT_ENVIRONMENT = true;
  const empty = () => null;
  const exports = {};
  vm.runInNewContext(choiceCode, {
    exports,
    document: dom.window.document,
    require(id) {
      if (id === "lucide-react") return new Proxy({}, { get: () => empty });
      return require(id);
    },
  });
  const selected = [];
  const root = createRoot(dom.window.document.getElementById("root"));
  t.after(async () => {
    await act(async () => { root.unmount(); });
    dom.window.close();
    globalThis.window = prev.window;
    globalThis.document = prev.document;
    globalThis.IS_REACT_ACT_ENVIRONMENT = prev.act;
  });

  const render = (nextValue = value, nextOptions = options) =>
    act(async () => {
      root.render(
        React.createElement(
          exports.ChoiceMenu,
          { label: "学历", value: nextValue, options: nextOptions, onChange: (val) => selected.push(val) },
          "当前选项",
        ),
      );
    });

  return { dom, selected, render };
}

test("pressing Enter when current value is absent from options does not crash", async (t) => {
  const { dom, selected, render } = mountMenu(t, {
    value: "stale-value",
    options: [
      { value: "bachelor", label: "本科", description: "学士" },
      { value: "master", label: "硕士", description: "研究生" },
    ],
  });
  await render();
  const doc = dom.window.document;
  const trigger = doc.querySelector("button.choice-menu-trigger");
  await act(async () => { trigger.click(); });
  const listbox = doc.querySelector('[role="listbox"]');
  assert.ok(listbox);
  assert.equal(doc.activeElement, doc.querySelectorAll('[role="option"]')[0]);

  await act(async () => {
    doc.activeElement.dispatchEvent(new dom.window.KeyboardEvent("keydown", { key: "Enter", bubbles: true, cancelable: true }));
  });
  assert.deepEqual(selected, ["bachelor"]);
  assert.equal(doc.querySelector('[role="listbox"]'), null);
});

test("pressing Enter or navigation keys with empty options never throws", async (t) => {
  const { dom, selected, render } = mountMenu(t, { value: "anything", options: [] });
  await render();
  const doc = dom.window.document;
  const trigger = doc.querySelector("button.choice-menu-trigger");
  await act(async () => { trigger.click(); });
  const listbox = doc.querySelector('[role="listbox"]');
  assert.ok(listbox);

  for (const key of ["ArrowDown", "ArrowUp", "Home", "End", "Enter"]) {
    await act(async () => {
      listbox.dispatchEvent(new dom.window.KeyboardEvent("keydown", { key, bubbles: true, cancelable: true }));
    });
  }
  assert.deepEqual(selected, []);
  assert.equal(doc.querySelector('[role="listbox"]'), null);
});
