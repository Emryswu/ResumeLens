import assert from "node:assert/strict";
import { readdirSync, readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";
import { readStorageItem, removeStorageItem, writeStorageItem } from "../app/safe-storage.ts";

const appDir = fileURLToPath(new URL("../app", import.meta.url));

function walkTsFiles(dir) {
  const results = [];
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) results.push(...walkTsFiles(full));
    else if (/\.(ts|tsx)$/.test(entry.name)) results.push(full);
  }
  return results;
}

test("all localStorage access in app/ routes through app/safe-storage.ts", () => {
  const offenders = walkTsFiles(appDir)
    .map((file) => ({ file: path.relative(appDir, file).replaceAll("\\", "/"), text: readFileSync(file, "utf8") }))
    .filter(({ file, text }) => file !== "safe-storage.ts" && /\blocalStorage\s*\./.test(text))
    .map(({ file }) => file);
  assert.deepEqual(offenders, []);
});

test("safe-storage absorbs SecurityError and QuotaExceededError without throwing", (t) => {
  const prevWindow = globalThis.window;
  t.after(() => { globalThis.window = prevWindow; });

  globalThis.window = {
    get localStorage() {
      throw new Error("SecurityError: disabled");
    },
  };
  assert.equal(readStorageItem("k"), null);
  assert.equal(writeStorageItem("k", "v"), false);
  assert.equal(removeStorageItem("k"), false);

  const map = new Map();
  globalThis.window = {
    localStorage: {
      getItem: (key) => {
        if (key === "boom") throw new Error("SecurityError");
        return map.get(key) ?? null;
      },
      setItem: (key, value) => {
        if (key === "quota") throw new Error("QuotaExceededError");
        map.set(key, value);
      },
      removeItem: (key) => {
        if (key === "boom") throw new Error("SecurityError");
        map.delete(key);
      },
    },
  };
  assert.equal(writeStorageItem("ok", "123"), true);
  assert.equal(readStorageItem("ok"), "123");
  assert.equal(removeStorageItem("ok"), true);
  assert.equal(readStorageItem("ok"), null);
  assert.equal(readStorageItem("boom"), null);
  assert.equal(writeStorageItem("quota", "x"), false);
  assert.equal(removeStorageItem("boom"), false);
});
