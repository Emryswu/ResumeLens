import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { dirname, join } from "node:path";
import vm from "node:vm";
import test from "node:test";
import { fileURLToPath } from "node:url";
import type { FormEvent } from "react";
import React, { act } from "react";
import { createRoot } from "react-dom/client";
import { JSDOM } from "jsdom";
import ts from "typescript";

import type { useEntityDetail as UseEntityDetail } from "../app/components/use-entity-detail.ts";
import * as apiModule from "../app/lib/api.ts";
import { ApiError, AUTH_SESSION_CHANGED_CODE, visibleApiErrorMessage } from "../app/lib/api.ts";
import * as viewStates from "../app/view-states.ts";

const require = createRequire(import.meta.url);

const testsDir = dirname(fileURLToPath(import.meta.url));

const DETAIL_PAGES = [
  "../app/jobs/[id]/page.tsx",
  "../app/resumes/[id]/page.tsx",
] as const;

const DETAIL_HOOK = "../app/components/use-entity-detail.ts";

/**
 * Same try/catch/finally as useEntityDetail's remove() handler.
 * Source tests below fail if the shared hook drifts from this shape.
 */
async function runDetailDelete(input: {
  request: () => Promise<void>;
  setBusy: (busy: string) => void;
  setError: (error: string) => void;
  onDeleted: () => void;
}): Promise<void> {
  input.setBusy("delete");
  input.setError("");
  try {
    await input.request();
    input.onDeleted();
  } catch (reason) {
    const message = visibleApiErrorMessage(reason, "删除失败");
    if (message == null) return;
    input.setError(message);
  } finally {
    input.setBusy("");
  }
}

function trackDelete() {
  const busy: string[] = [];
  const errors: string[] = [];
  let deleted = false;
  return {
    busy,
    errors,
    wasDeleted: () => deleted,
    run: (request: () => Promise<void>) => runDetailDelete({
      request,
      setBusy: (value) => busy.push(value),
      setError: (value) => errors.push(value),
      onDeleted: () => {
        deleted = true;
      },
    }),
  };
}

function extractFunction(source: string, name: string): string {
  const start = source.indexOf(`async function ${name}(`);
  assert.ok(start >= 0, `missing async function ${name}()`);
  const brace = source.indexOf("{", start);
  assert.ok(brace >= 0, `missing body for ${name}()`);
  let depth = 0;
  for (let index = brace; index < source.length; index++) {
    const char = source[index];
    if (char === "{") depth += 1;
    else if (char === "}") {
      depth -= 1;
      if (depth === 0) return source.slice(start, index + 1);
    }
  }
  throw new Error(`unclosed ${name}()`);
}

function assertRemoveClearsBusyInFinally(source: string, file: string) {
  assert.equal(source.includes("runDetailDelete"), false, `${file} must not use runDetailDelete`);
  const remove = extractFunction(source, "remove");
  assert.match(
    remove,
    /visibleApiErrorMessage\(reason, "删除失败"\)/,
    `${file} remove() must silent-filter AUTH_SESSION_CHANGED`,
  );
  assert.match(
    remove,
    /finally \{\s*setBusy\(""\);\s*\}/,
    `${file} remove() must clear busy in finally`,
  );
  const catchBlock = remove.match(/catch \(reason\) \{[\s\S]*?\n    \}/);
  assert.ok(catchBlock, `${file} remove() must have a catch`);
  assert.equal(
    /setBusy\(/.test(catchBlock[0]),
    false,
    `${file} remove() must not clear busy inside catch`,
  );
}

test("job and resume detail pages share useEntityDetail whose remove() clears busy in finally", () => {
  const hookSource = readFileSync(join(testsDir, DETAIL_HOOK), "utf8");
  assertRemoveClearsBusyInFinally(hookSource, DETAIL_HOOK);
  for (const relative of DETAIL_PAGES) {
    const source = readFileSync(join(testsDir, relative), "utf8");
    assert.match(source, /\buseEntityDetail\b/, `${relative} must reuse useEntityDetail`);
    assert.equal(source.includes("async function remove("), false, `${relative} must not duplicate remove()`);
  }
});

test("AUTH_SESSION_CHANGED delete stays silent and still clears busy", async () => {
  const tracked = trackDelete();
  await tracked.run(async () => {
    throw new ApiError(AUTH_SESSION_CHANGED_CODE, "登录状态已变更，原请求已作废", 401);
  });

  assert.equal(tracked.wasDeleted(), false);
  assert.deepEqual(tracked.errors, [""]);
  assert.equal(tracked.errors.includes("登录状态已变更，原请求已作废"), false);
  assert.deepEqual(tracked.busy, ["delete", ""]);
});

test("ordinary delete failure still shows the original error and clears busy", async () => {
  const tracked = trackDelete();
  await tracked.run(async () => {
    throw new ApiError("CONFLICT", "职位仍被分析记录引用", 409);
  });

  assert.equal(tracked.wasDeleted(), false);
  assert.deepEqual(tracked.errors, ["", "职位仍被分析记录引用"]);
  assert.deepEqual(tracked.busy, ["delete", ""]);
});

test("successful delete navigates after busy is armed and then cleared", async () => {
  const tracked = trackDelete();
  await tracked.run(async () => undefined);

  assert.equal(tracked.wasDeleted(), true);
  assert.deepEqual(tracked.errors, [""]);
  assert.deepEqual(tracked.busy, ["delete", ""]);
});

test("useEntityDetail loads, saves, cancels edits, and clears busy after failed or cancelled delete", async (t) => {
  const dom = new JSDOM('<div id="root"></div>', { url: "http://localhost:3000/jobs/42" });
  const env = globalThis as unknown as {
    window: unknown;
    document: Document;
    IS_REACT_ACT_ENVIRONMENT: boolean;
  };
  const prev = { window: env.window, document: env.document, act: env.IS_REACT_ACT_ENVIRONMENT };
  env.window = dom.window;
  env.document = dom.window.document;
  env.IS_REACT_ACT_ENVIRONMENT = true;
  dom.window.confirm = () => true;

  type JobEntity = { id: number; title: string; companyName: string; description: string };
  type JobForm = { title: string; companyName: string; description: string };

  const replaced: string[] = [];
  let deleteAttempt = 0;
  let detailHook!: ReturnType<typeof UseEntityDetail<JobEntity, JobForm>>;
  const hookSource = readFileSync(join(testsDir, DETAIL_HOOK), "utf8");
  const hookCode = ts.transpileModule(hookSource, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText;

  const mockedApi = {
    ...apiModule,
    apiRequest: async (url: string, init?: RequestInit) => {
      if (url === "/api/job-descriptions/42" && !init?.method) {
        return { id: 42, title: "后端工程师", companyName: "Acme", description: "Go" };
      }
      if (url === "/api/job-descriptions/42" && init?.method === "PUT") {
        return { id: 42, ...JSON.parse(String(init.body)) };
      }
      if (url === "/api/job-descriptions/42" && init?.method === "DELETE") {
        deleteAttempt += 1;
        if (deleteAttempt === 1) throw new ApiError("CONFLICT", "被分析记录引用", 409);
        return undefined;
      }
      throw new Error(`Unexpected request: ${url}`);
    },
  };

  const exports: { useEntityDetail?: typeof UseEntityDetail } = {};
  vm.runInNewContext(hookCode, {
    exports,
    window: dom.window,
    require(id: string) {
      if (id === "react") return require(id);
      if (id === "next/navigation") return { useParams: () => ({ id: "42" }), useRouter: () => ({ replace: (href: string) => replaced.push(href) }) };
      if (id === "../lib/api") return mockedApi;
      if (id === "../view-states") return viewStates;
      throw new Error(`Unexpected import: ${id}`);
    },
  });

  const useEntityDetailHook = exports.useEntityDetail!;
  assert.ok(useEntityDetailHook);

  function Probe() {
    detailHook = useEntityDetailHook<JobEntity, JobForm>({
      endpoint: "/api/job-descriptions",
      invalidIdMessage: "无效 ID",
      loadErrorMessage: "加载失败",
      savedNotice: "已保存",
      confirmDeleteMessage: (id: number) => `删除 #${id}`,
      listHref: "/workspace#jobs",
      emptyForm: { title: "", companyName: "", description: "" },
      toForm: (item: JobEntity) => ({ title: item.title, companyName: item.companyName, description: item.description }),
    });
    return null;
  }

  const root = createRoot(dom.window.document.getElementById("root")!);
  t.after(async () => {
    await act(async () => { root.unmount(); });
    dom.window.close();
    env.window = prev.window;
    env.document = prev.document;
    env.IS_REACT_ACT_ENVIRONMENT = prev.act;
  });

  await act(async () => { root.render(React.createElement(Probe)); });
  await act(async () => { await new Promise((resolve) => setTimeout(resolve, 15)); });
  assert.equal(detailHook.entity?.title, "后端工程师");
  assert.equal(detailHook.form.title, "后端工程师");

  await act(async () => {
    detailHook.setEditing(true);
    detailHook.setForm({ title: "修改中", companyName: "Acme", description: "Go" });
  });
  await act(async () => { detailHook.cancelEdit(); });
  assert.equal(detailHook.editing, false);
  assert.equal(detailHook.form.title, "后端工程师");

  await act(async () => {
    detailHook.setEditing(true);
    detailHook.setForm({ title: "高级后端", companyName: "Acme", description: "Rust" });
  });
  await act(async () => {
    await detailHook.save({ preventDefault() {} } as FormEvent);
  });
  assert.equal(detailHook.editing, false);
  assert.equal(detailHook.entity?.title, "高级后端");
  assert.equal(detailHook.notice, "已保存");

  await act(async () => { await detailHook.remove(); });
  assert.equal(detailHook.busy, "");
  assert.equal(detailHook.toastError, "被分析记录引用");

  await act(async () => { await detailHook.remove(); });
  assert.equal(detailHook.busy, "");
  assert.deepEqual(replaced, ["/workspace#jobs"]);
});
