import http from "node:http";
import { timingSafeEqual, randomUUID } from "node:crypto";
import { resolve, join } from "node:path";
import { pathToFileURL } from "node:url";
import { createRequire } from "node:module";
import { fileStore } from "./file-store.mjs";
import { createPatchrightBrowser, userProfileDir } from "./patchright-browser.mjs";
const require = createRequire(import.meta.url);
const runnerModule = require("../../browser-extension/src/collect-runner.js");
const search = require("../../browser-extension/src/boss-search.js");

function isValidBudgetDate(value) {
  if (typeof value !== "string" || !/^\d{4}-\d{2}-\d{2}$/.test(value)) return false;
  const parsed = new Date(`${value}T00:00:00Z`);
  return !Number.isNaN(parsed.getTime()) && parsed.toISOString().startsWith(value);
}

function publicTaskView(state) {
  if (!state) return null;
  const { epoch: _epoch, tabId: _tabId, returnUrl: _returnUrl, ...view } = state;
  return structuredClone(view);
}

export function formatListeningMessage(address, fallbackPort = 3108) {
  const port = typeof address === "object" && address && Number.isInteger(address.port) ? address.port : fallbackPort;
  return `ResumeLens collector listening on 127.0.0.1:${port}`;
}

export async function createCollectorService({ token, dataDir, chromium, browserFactory = createPatchrightBrowser,
  sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms)) }) {
  if (!token) throw new Error("COLLECTOR_TOKEN is required");
  const owners = await fileStore(join(dataDir, "task-owners.json"));
  const stores = new Map();
  const runners = new Map();
  const browsers = [];
  let closing;
  function storeFor(userId) {
    if (!stores.has(userId)) {
      let pending;
      pending = fileStore(join(dataDir, "state", `${userId}.json`)).catch((error) => {
        if (stores.get(userId) === pending) stores.delete(userId);
        throw error;
      });
      stores.set(userId, pending);
    }
    return stores.get(userId);
  }
  async function storedTask(userId, taskId) {
    const storage = await storeFor(userId);
    const key = runnerModule.KEY_PREFIX + taskId;
    const state = await storage.get(key);
    if (!state) return null;
    if (state.status === "running") {
      state.status = "stopped";
      state.stopReason = "WORKER_RESTARTED";
      state.stopMessage = runnerModule.STOP_MESSAGES.WORKER_RESTARTED;
      state.updatedAt = Date.now();
      await storage.set(key, state);
    }
    return publicTaskView(state);
  }
  async function runnerFor(userId) {
    if (!runners.has(userId)) {
      let pending;
      pending = (async () => {
        const storage = await storeFor(userId);
        const browser = await browserFactory({ chromium, profileDir: userProfileDir(dataDir, userId) });
        try {
          const runner = runnerModule.create({ browser, storage, daily: storage,
            random: Math.random, now: Date.now, epoch: randomUUID(), sleep,
          });
          await runner.recoverStaleTasks();
          browsers.push(browser);
          return runner;
        } catch (error) {
          try { await browser.close(); }
          catch (closeError) {
            throw new AggregateError([error, closeError], `${error.message}; browser cleanup failed: ${closeError.message}`);
          }
          throw error;
        }
      })().catch((error) => {
        if (runners.get(userId) === pending) runners.delete(userId);
        throw error;
      });
      runners.set(userId, pending);
    }
    return runners.get(userId);
  }
  const server = http.createServer(async (req, res) => {
    const send = (status, value) => { res.writeHead(status, { "Content-Type": "application/json" }); res.end(JSON.stringify(value)); };
    try {
      const provided = Buffer.from(req.headers.authorization || "");
      const expected = Buffer.from(`Bearer ${token}`);
      if (provided.length !== expected.length || !timingSafeEqual(provided, expected)) return send(401, { error: "unauthorized" });
      if (req.method === "POST" && req.url === "/tasks") {
        if (!req.headers["content-type"]?.startsWith("application/json")) return send(415, { error: "JSON required" });
        const chunks = [];
        let totalBytes = 0;
        let tooLarge = false;
        for await (const chunk of req.iterator({ destroyOnReturn: false })) {
          const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
          totalBytes += Buffer.byteLength(buf);
          if (totalBytes > 8192) {
            tooLarge = true;
            break;
          }
          chunks.push(buf);
        }
        if (tooLarge) {
          res.writeHead(413, { "Content-Type": "application/json", Connection: "close" });
          res.end(JSON.stringify({ error: "request too large" }), () => req.destroy());
          return;
        }
        const body = Buffer.concat(chunks, totalBytes).toString("utf8");
        let command;
        try { command = JSON.parse(body); } catch { return send(400, { error: "invalid JSON" }); }
        if (!command || typeof command !== "object" || Array.isArray(command)) return send(400, { code: "INVALID_COMMAND", error: "command object required" });
        if (!Number.isSafeInteger(command.userId) || command.userId < 1 || typeof command.conversationId !== "string") return send(400, { code: "INVALID_COMMAND", error: "invalid owner" });
        if (!Number.isInteger(command.pageAllowance) || command.pageAllowance < 1 || command.pageAllowance > 3) return send(400, { code: "INVALID_COMMAND", error: "page allowance required" });
        if (!isValidBudgetDate(command.budgetDate)) return send(400, { code: "INVALID_COMMAND", error: "budget date required" });
        const validation = command.mode === "detail" ? search.validateDetailCommand(command) : search.validateCommand(command);
        if (!validation.ok) return send(400, { code: "INVALID_COMMAND", error: validation.error });
        const owner = await owners.get(command.taskId);
        if (owner != null && owner !== command.userId) return send(409, { error: "task already owned" });
        const runner = await runnerFor(command.userId);
        await owners.set(command.taskId, command.userId);
        const result = await runner.start(command);
        return send(200, result.ok ? { type: "accepted", task: result.task } : { type: "rejected", code: result.code, error: result.error });
      }
      const match = req.url.match(/^\/tasks\/([A-Za-z0-9_-]{1,100})(\/cancel)?$/);
      if (!match) return send(404, { error: "unknown route" });
      if (match[2] ? req.method !== "POST" : req.method !== "GET") {
        return send(405, { error: "method not allowed" });
      }
      const taskId = match[1];
      const owner = await owners.get(taskId);
      if (owner == null) return send(404, { error: "unknown task" });
      const activeRunner = runners.has(owner) ? await runnerFor(owner) : null;
      if (match[2]) {
        const task = activeRunner ? await activeRunner.cancel(taskId) : await storedTask(owner, taskId);
        if (!task) return send(404, { error: "unknown task" });
        return send(200, { task });
      }
      const task = activeRunner ? await activeRunner.status(taskId) : await storedTask(owner, taskId);
      if (!task) return send(404, { error: "unknown task" });
      return send(200, { type: task.status === "running" ? "progress" : "result", task });
    } catch (error) {
      console.error("Collector request failed:", error.message);
      return send(500, { error: "collector request failed" });
    }
  });
  return {
    server,
    close() {
      closing ??= new Promise((resolve, reject) => server.close((error) => error ? reject(error) : resolve()))
        .finally(() => Promise.all(browsers.map((browser) => browser.close())));
      return closing;
    },
  };
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  const { chromium } = await import("patchright");
  const service = await createCollectorService({ chromium, token: process.env.COLLECTOR_TOKEN,
    dataDir: resolve(process.env.COLLECTOR_DATA_DIR || "data") });
  const port = Number(process.env.COLLECTOR_PORT || 3108);
  service.server.listen(port, "127.0.0.1", () => {
    console.log(formatListeningMessage(service.server.address(), port));
  });
  for (const signal of ["SIGINT", "SIGTERM"]) process.once(signal, async () => { await service.close(); process.exit(0); });
}
