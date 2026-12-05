import assert from "node:assert/strict";
import { mkdir, mkdtemp, readFile, rm, rmdir, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import runnerModule from "../../browser-extension/src/collect-runner.js";
import { createCollectorService, formatListeningMessage } from "../src/server.mjs";

const { KEY_PREFIX } = runnerModule;
const SHANGHAI_DATE = new Intl.DateTimeFormat("en-CA", {
  timeZone: "Asia/Shanghai",
  year: "numeric",
  month: "2-digit",
  day: "2-digit",
});

function shanghaiToday() {
  return SHANGHAI_DATE.format(Date.now());
}

async function setup(t, { launch = () => {}, close = () => {} } = {}) {
  const dataDir = await mkdtemp(join(tmpdir(), "resumelens-collector-test-"));
  const tabs = new Map();
  const opened = [];
  const delays = [];
  let launches = 0;
  const service = await createCollectorService({ token: "test-token", dataDir,
    sleep: async (ms) => delays.push(ms),
    browserFactory: async ({ profileDir }) => {
      const browserId = ++launches;
      await launch(profileDir);
      return {
        async hasBossPermission() { return true; },
        async armApiCapture() {}, async disarmApiCapture() {},
        async close() { await close(profileDir, browserId); },
        async openTab(url, conversationId) { if (!tabs.has(conversationId)) tabs.set(conversationId, tabs.size + 1); opened.push({ url, id: tabs.get(conversationId) }); return tabs.get(conversationId); },
        async waitForLoad() { return { url: "https://www.zhipin.com/web/geek/job" }; },
        async readPage() { return { state: { kind: "ready", cardCount: 1 }, jobs: [{ sourceJobId: "one", captureSource: "dom" }], skippedWithoutId: 0 }; },
        async showProgress() {},
      };
    },
  });
  await new Promise((resolve) => service.server.listen(0, "127.0.0.1", resolve));
  const base = `http://127.0.0.1:${service.server.address().port}`;
  const request = async (path, body, token = "test-token") => fetch(base + path, {
    method: body ? "POST" : "GET", headers: { Authorization: `Bearer ${token}`, "Content-Type": "application/json" },
    ...(body ? { body: JSON.stringify(body) } : {}),
  });
  t.after(async () => { await service.close(); await rm(dataDir, { recursive: true, force: true }); });
  const command = (id, conversationId = "42") => ({
    taskId: `test_${id}`,
    userId: 1,
    conversationId,
    keyword: "Java",
    city: "深圳",
    maxPages: 1,
    pageAllowance: 1,
    budgetDate: shanghaiToday(),
  });
  async function run(id, conversationId = "42") {
    const started = await (await request("/tasks", command(id, conversationId))).json();
    if (started.type === "rejected") return started;
    for (let attempt = 0; attempt < 100; attempt++) {
      const result = await (await request(`/tasks/test_${id}`)).json();
      if (result.task.status !== "running") return result;
      await new Promise((resolve) => setImmediate(resolve));
    }
    assert.fail("task did not finish");
  }
  return { request, run, command, opened, delays, dataDir, close: service.close,
    get launches() { return launches; } };
}

test("HTTP service authenticates and validates the budget before opening a browser", async (t) => {
  const service = await setup(t);
  assert.equal((await service.request("/tasks", service.command(1), "wrong")).status, 401);

  for (const invalidPayload of [
    { ...service.command(1), pageAllowance: 0 },
    { ...service.command(1), pageAllowance: undefined },
    { ...service.command(1), budgetDate: undefined },
    { ...service.command(1), budgetDate: "not-a-date" },
    { ...service.command(1), budgetDate: "2026-02-29" },
    { taskId: "detail_missing_budget", userId: 1, conversationId: "42", mode: "detail", jobId: 1, sourceJobId: "abc123", sourceUrl: "https://www.zhipin.com/job_detail/abc123.html", pageAllowance: 1 },
    { taskId: "detail_missing_allowance", userId: 1, conversationId: "42", mode: "detail", jobId: 1, sourceJobId: "abc123", sourceUrl: "https://www.zhipin.com/job_detail/abc123.html", budgetDate: shanghaiToday() },
  ]) {
    const response = await service.request("/tasks", invalidPayload);
    assert.equal(response.status, 400);
    const body = await response.json();
    assert.equal(body.code, "INVALID_COMMAND");
  }
  assert.equal(service.launches, 0);
});

test("HTTP accepts the backend's Shanghai budget date in a UTC runtime and rejects yesterday", async (t) => {
  const previousZone = process.env.TZ;
  process.env.TZ = "UTC";
  t.after(() => { if (previousZone === undefined) delete process.env.TZ; else process.env.TZ = previousZone; });
  t.mock.timers.enable({ apis: ["Date"], now: new Date("2026-10-24T17:30:00Z") });
  assert.equal(new Date().getDate(), 24);
  const service = await setup(t);
  const stale = await (await service.request("/tasks", { ...service.command("stale"), budgetDate: "2026-10-24" })).json();
  assert.equal(stale.type, "rejected");
  assert.equal(stale.code, "DAILY_LIMIT");
  assert.equal(service.opened.length, 0);
  const started = await (await service.request("/tasks", { ...service.command("today"), budgetDate: "2026-10-25" })).json();
  assert.equal(started.type, "accepted");
  let result;
  for (let attempt = 0; attempt < 100; attempt++) {
    result = await (await service.request("/tasks/test_today")).json();
    if (result.task.status !== "running") break;
    await new Promise((resolve) => setImmediate(resolve));
  }
  assert.equal(result.task.status, "completed");
  assert.equal(result.task.pagesLoaded, 1);
  assert.equal(service.opened.length, 1);
});

test("HTTP tasks reuse one conversation tab across rounds and keep the shared runner's logs and pacing", async (t) => {
  const service = await setup(t);
  const first = await service.run(1);
  assert.equal(first.task.finishReason, "MAX_PAGES");
  assert.deepEqual(first.task.pageLog, [{ page: 1, api: 0, dom: 1 }]);
  assert.equal(first.task.pagesLoaded, 1);
  await service.run(2);
  await service.run(3, "43");
  assert.deepEqual(service.opened.map((tab) => tab.id), [1, 1, 2]);
  assert.ok(service.delays.length >= 2);
  assert.ok(service.delays.every((ms) => ms >= 3000 && ms <= 7000));
});

test("the independent browser also enforces the daily page cap across tasks", async (t) => {
  const service = await setup(t);
  for (let page = 0; page < 30; page++) assert.equal((await service.run(page)).type, "result");
  assert.equal((await service.run(31)).code, "DAILY_LIMIT");
  assert.equal(service.opened.length, 30);
});

test("clears cached runner promise on browserFactory failure so subsequent requests can retry", async (t) => {
  const dataDir = await mkdtemp(join(tmpdir(), "resumelens-collector-retry-"));
  let attempts = 0;
  const service = await createCollectorService({
    token: "test-token",
    dataDir,
    sleep: async () => {},
    browserFactory: async () => {
      attempts++;
      if (attempts === 1) throw new Error("transient launch failure");
      return {
        async hasBossPermission() { return true; },
        async armApiCapture() {}, async disarmApiCapture() {}, async close() {},
        async openTab() { return 1; },
        async waitForLoad() { return { url: "https://www.zhipin.com/web/geek/job" }; },
        async readPage() { return { state: { kind: "ready", cardCount: 1 }, jobs: [{ sourceJobId: "retry-1", captureSource: "dom" }], skippedWithoutId: 0 }; },
        async showProgress() {},
      };
    },
  });
  await new Promise((resolve) => service.server.listen(0, "127.0.0.1", resolve));
  const base = `http://127.0.0.1:${service.server.address().port}`;
  t.after(async () => { await service.close(); await rm(dataDir, { recursive: true, force: true }); });

  const payload = { taskId: "retry_1", userId: 1, conversationId: "42", keyword: "Java", city: "深圳", maxPages: 1, pageAllowance: 1, budgetDate: shanghaiToday() };
  const first = await fetch(`${base}/tasks`, {
    method: "POST",
    headers: { Authorization: "Bearer test-token", "Content-Type": "application/json" },
    body: JSON.stringify(payload),
  });
  assert.equal(first.status, 500);
  assert.equal(attempts, 1);

  const second = await fetch(`${base}/tasks`, {
    method: "POST",
    headers: { Authorization: "Bearer test-token", "Content-Type": "application/json" },
    body: JSON.stringify({ ...payload, taskId: "retry_2" }),
  });
  assert.equal(second.status, 200);
  assert.equal((await second.json()).type, "accepted");
  let status;
  for (let attempt = 0; attempt < 100; attempt++) {
    status = await (await fetch(`${base}/tasks/retry_2`, {
      headers: { Authorization: "Bearer test-token" },
    })).json();
    if (status.task.status !== "running") break;
    await new Promise((resolve) => setImmediate(resolve));
  }
  assert.equal(status.task.status, "completed");
  assert.equal(attempts, 2);
});

test("releases the browser profile on stale-task recovery failure and retries with a new browser", async (t) => {
  const occupiedProfiles = new Set();
  const closed = [];
  const service = await setup(t, {
    launch(profileDir) {
      assert.equal(occupiedProfiles.has(profileDir), false, "the profile is still in use");
      occupiedProfiles.add(profileDir);
    },
    close(profileDir, browserId) {
      assert.equal(occupiedProfiles.delete(profileDir), true, "the browser was closed twice");
      closed.push(browserId);
    },
  });
  const stateFile = join(service.dataDir, "state", "1.json");
  await mkdir(stateFile + ".tmp", { recursive: true });
  await writeFile(stateFile, JSON.stringify({
    [KEY_PREFIX + "stale"]: { taskId: "stale", status: "running", epoch: "previous" },
  }));

  const failed = await service.request("/tasks", service.command("recover"));
  assert.equal(failed.status, 500);
  assert.equal(service.launches, 1);
  assert.deepEqual(closed, [1]);

  await rmdir(stateFile + ".tmp");
  const retried = await service.run("recover");
  assert.equal(retried.task.status, "completed");
  assert.equal(service.launches, 2);

  await service.close();
  assert.deepEqual(closed, [1, 2]);
});

test("shutdown closes browsers whose launch was already in flight", async (t) => {
  const launching = Promise.withResolvers();
  const finishLaunch = Promise.withResolvers();
  const closed = [];
  const service = await setup(t, {
    launch() {
      launching.resolve();
      return finishLaunch.promise;
    },
    close(profileDir, browserId) { closed.push(browserId); },
  });

  const pending = service.request("/tasks", { ...service.command("shutdown"), budgetDate: "2000-01-01" });
  await launching.promise;
  const shutdown = service.close();
  finishLaunch.resolve();

  assert.equal((await (await pending).json()).type, "rejected");
  await shutdown;
  assert.deepEqual(closed, [1]);
});

test("rejects multi-byte UTF-8 bodies exceeding 8192 bytes with 413 even when character length is under 8192", async (t) => {
  const service = await setup(t);
  const keyword = "中".repeat(3000); // 3000 chars (< 8192) -> 9000 UTF-8 bytes (> 8192)
  assert.ok(keyword.length < 8192);
  assert.ok(Buffer.byteLength(keyword, "utf8") > 8192);
  const response = await service.request("/tasks", {
    taskId: "utf8_big",
    userId: 1,
    conversationId: "42",
    keyword,
    city: "深圳",
    maxPages: 1,
    pageAllowance: 1,
    budgetDate: shanghaiToday(),
  });
  assert.equal(response.status, 413);
  assert.equal((await response.json()).error, "request too large");
  assert.equal(service.launches, 0);
});

test("status and cancel without an active runner read and update fileStore without launching a browser", async (t) => {
  const dataDir = await mkdtemp(join(tmpdir(), "resumelens-collector-cold-read-"));
  t.after(async () => { await rm(dataDir, { recursive: true, force: true }); });
  await mkdir(join(dataDir, "state"), { recursive: true });
  await writeFile(join(dataDir, "task-owners.json"), JSON.stringify({
    done_task: 7,
    stale_status_task: 7,
    stale_cancel_task: 7,
    expired_task: 7,
  }));
  await writeFile(join(dataDir, "state", "7.json"), JSON.stringify({
    [KEY_PREFIX + "done_task"]: {
      taskId: "done_task", status: "completed", finishReason: "MAX_PAGES",
      jobs: [], pagesRead: 1, epoch: "old-epoch", tabId: 3, returnUrl: "http://localhost:3000/assistant",
    },
    [KEY_PREFIX + "stale_status_task"]: {
      taskId: "stale_status_task", status: "running",
      jobs: [], pagesRead: 0, epoch: "old-epoch", tabId: 4, returnUrl: "http://localhost:3000/assistant",
    },
    [KEY_PREFIX + "stale_cancel_task"]: {
      taskId: "stale_cancel_task", status: "running",
      jobs: [], pagesRead: 0, epoch: "old-epoch", tabId: 5, returnUrl: "http://localhost:3000/assistant",
    },
  }));

  let launches = 0;
  const service = await createCollectorService({
    token: "test-token",
    dataDir,
    browserFactory: async () => {
      launches += 1;
      throw new Error("browserFactory must not be called for status/cancel without an active runner");
    },
  });
  await new Promise((resolve) => service.server.listen(0, "127.0.0.1", resolve));
  const base = `http://127.0.0.1:${service.server.address().port}`;
  t.after(async () => { await service.close(); });

  const request = (path, method = "GET") => fetch(base + path, {
    method,
    headers: { Authorization: "Bearer test-token", "Content-Type": "application/json" },
    ...(method === "POST" ? { body: "{}" } : {}),
  });

  const doneRes = await request("/tasks/done_task");
  assert.equal(doneRes.status, 200);
  const doneBody = await doneRes.json();
  assert.equal(doneBody.type, "result");
  assert.equal(doneBody.task.status, "completed");
  assert.equal("epoch" in doneBody.task, false);
  assert.equal("tabId" in doneBody.task, false);
  assert.equal("returnUrl" in doneBody.task, false);

  const staleStatusRes = await request("/tasks/stale_status_task");
  assert.equal(staleStatusRes.status, 200);
  const staleStatusBody = await staleStatusRes.json();
  assert.equal(staleStatusBody.type, "result");
  assert.equal(staleStatusBody.task.status, "stopped");
  assert.equal(staleStatusBody.task.stopReason, "WORKER_RESTARTED");
  assert.equal("epoch" in staleStatusBody.task, false);

  const staleCancelRes = await request("/tasks/stale_cancel_task/cancel", "POST");
  assert.equal(staleCancelRes.status, 200);
  const staleCancelBody = await staleCancelRes.json();
  assert.equal(staleCancelBody.task.status, "stopped");
  assert.equal(staleCancelBody.task.stopReason, "WORKER_RESTARTED");
  assert.equal("epoch" in staleCancelBody.task, false);

  const expiredStatusRes = await request("/tasks/expired_task");
  assert.equal(expiredStatusRes.status, 404);
  assert.deepEqual(await expiredStatusRes.json(), { error: "unknown task" });

  const expiredCancelRes = await request("/tasks/expired_task/cancel", "POST");
  assert.equal(expiredCancelRes.status, 404);
  assert.deepEqual(await expiredCancelRes.json(), { error: "unknown task" });

  assert.equal(launches, 0);

  const persisted = JSON.parse(await readFile(join(dataDir, "state", "7.json"), "utf8"));
  assert.equal(persisted[KEY_PREFIX + "stale_status_task"].status, "stopped");
  assert.equal(persisted[KEY_PREFIX + "stale_status_task"].stopReason, "WORKER_RESTARTED");
  assert.equal(persisted[KEY_PREFIX + "stale_cancel_task"].status, "stopped");
  assert.equal(persisted[KEY_PREFIX + "stale_cancel_task"].stopReason, "WORKER_RESTARTED");
});

test("querying a task that expired from runner storage returns 404 instead of 500 even when a runner is active", async (t) => {
  const service = await setup(t);
  await mkdir(join(service.dataDir, "state"), { recursive: true });
  await writeFile(join(service.dataDir, "task-owners.json"), JSON.stringify({ test_expired: 1 }));
  await writeFile(join(service.dataDir, "state", "1.json"), JSON.stringify({
    [KEY_PREFIX + "test_expired"]: {
      taskId: "test_expired", status: "completed", finishReason: "MAX_PAGES",
      jobs: [], pagesRead: 1, updatedAt: Date.now() - 3 * 60 * 60 * 1000, epoch: "old",
    },
  }));

  // Starting a new task launches the runner for user 1 and runs recoverStaleTasks(),
  // pruning test_expired from state/1.json while task-owners.json still maps it to user 1.
  const fresh = await service.run("fresh");
  assert.equal(fresh.task.status, "completed");

  const expired = await service.request("/tasks/test_expired");
  assert.equal(expired.status, 404);
  assert.deepEqual(await expired.json(), { error: "unknown task" });
});

test("listening log message uses the actual bound port instead of hardcoded 3108", async (t) => {
  const dataDir = await mkdtemp(join(tmpdir(), "resumelens-collector-port-"));
  const service = await createCollectorService({ token: "test-token", dataDir });
  await new Promise((resolve) => service.server.listen(0, "127.0.0.1", resolve));
  t.after(async () => { await service.close(); await rm(dataDir, { recursive: true, force: true }); });
  const actualPort = service.server.address().port;
  assert.notEqual(actualPort, 3108);
  assert.equal(
    formatListeningMessage(service.server.address(), 3108),
    `ResumeLens collector listening on 127.0.0.1:${actualPort}`,
  );
  assert.equal(
    formatListeningMessage(null, 3200),
    "ResumeLens collector listening on 127.0.0.1:3200",
  );
});
