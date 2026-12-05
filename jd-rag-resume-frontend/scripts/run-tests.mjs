import { spawnSync } from "node:child_process";
import { readdirSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const frontendDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const testsDir = path.join(frontendDir, "tests");
const files = readdirSync(testsDir, { recursive: true, withFileTypes: true })
  .filter((entry) => entry.isFile() && /\.test\.(ts|mjs)$/.test(entry.name))
  .map((entry) => path.relative(frontendDir, path.join(entry.parentPath, entry.name)))
  .filter((file) => file !== path.join("tests", "rendered-html.test.mjs"))
  .sort();

if (files.length === 0) {
  throw new Error(`No test files discovered under ${testsDir}`);
}

const extraArgs = process.argv.slice(2);
const result = spawnSync(process.execPath, ["--experimental-strip-types", "--test", ...extraArgs, ...files], {
  cwd: frontendDir,
  stdio: "inherit",
});

if (result.error) {
  throw result.error;
}
process.exit(result.status ?? (result.signal ? 1 : 0));
