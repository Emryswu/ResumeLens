import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { copyFileSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import path from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

test("fast runner discovers nested tests and skips only the root rendered HTML test", (t) => {
  const frontendDir = fileURLToPath(new URL("../", import.meta.url));
  const fixture = mkdtempSync(path.join(frontendDir, ".run-tests-"));
  t.after(() => rmSync(fixture, { recursive: true, force: true }));

  mkdirSync(path.join(fixture, "scripts"));
  const runner = path.join(fixture, "scripts", "run-tests.mjs");
  copyFileSync(path.join(frontendDir, "scripts", "run-tests.mjs"), runner);

  mkdirSync(path.join(fixture, "tests", "nested", "deeper"), { recursive: true });
  const passingTest = (name) => `import { test } from "node:test"; test("${name}", () => {});`;
  writeFileSync(path.join(fixture, "tests", "nested", "deeper", "a.test.ts"), passingTest("included TypeScript"));
  writeFileSync(path.join(fixture, "tests", "nested", "rendered-html.test.mjs"), passingTest("included nested HTML"));
  writeFileSync(path.join(fixture, "tests", "rendered-html.test.mjs"), "throw new Error(\"root HTML test must be skipped\");");
  writeFileSync(path.join(fixture, "tests", "nested", "ignored.mjs"), "throw new Error(\"not a test file\");");
  writeFileSync(path.join(fixture, "tests", "nested", "filtered.test.mjs"),
    "import { test } from \"node:test\"; test(\"filtered test\", () => { throw new Error(\"filter was not forwarded\"); });");

  const env = { ...process.env };
  delete env.NODE_TEST_CONTEXT;
  const result = spawnSync(process.execPath, [runner, "--test-name-pattern=^included", "--test-concurrency=1"], {
    encoding: "utf8",
    env,
  });
  assert.ifError(result.error);
  assert.equal(result.status, 0, result.stderr || result.stdout);
  const typescript = result.stdout.indexOf("included TypeScript");
  const nestedHtml = result.stdout.indexOf("included nested HTML");
  assert.ok(typescript >= 0 && nestedHtml > typescript, result.stdout);
});
