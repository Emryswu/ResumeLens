const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");
const test = require("node:test");

function loadBackground({ fetchImpl, startRunner } = {}) {
  let capturedDeps;
  let connectListener;
  const fetchCalls = [];

  vm.runInNewContext(fs.readFileSync(require.resolve("../src/background.js"), "utf8"), {
    importScripts() {},
    crypto: { randomUUID: () => "test-worker" },
    URL,
    fetch: async (url, init) => {
      fetchCalls.push({ url, init });
      return fetchImpl(url, init);
    },
    ResumeLensCollectRunner: {
      CollectStop: Error,
      create(deps) {
        capturedDeps = deps;
        return {
          recoverStaleTasks() {},
          subscribe() { return () => {}; },
          start: startRunner || (async (cmd) => ({ ok: true, task: { taskId: cmd.taskId, status: "running" } })),
          status: async () => null,
          cancel: async () => null,
        };
      },
    },
    ResumeLensCommandRelay: { PORT_NAME: "resumelens-collect" },
    ResumeLensBossListExtractor: require("../src/boss-list-extractor.js"),
    ResumeLensBossApiExtractor: require("../src/boss-api-extractor.js"),
    ResumeLensBossSearch: require("../src/boss-search.js"),
    chrome: {
      runtime: {
        id: "ext-123",
        onConnect: {
          addListener(listener) {
            connectListener = listener;
          },
        },
      },
      storage: {
        session: { async get() { return {}; }, async set() {}, async remove() {} },
        local: { async get() { return {}; }, async set() {}, async remove() {} },
      },
      permissions: { async contains() { return true; } },
      tabs: { query: async () => [] },
      scripting: { getRegisteredContentScripts: async () => [] },
    },
  });

  return { verifyTicket: capturedDeps.verifyTicket, connectListener, fetchCalls };
}

test("background verifyTicket posts to /api/backend/api/browser-extension/collect-tickets/verify with credentials omitted", async () => {
  const { verifyTicket, fetchCalls } = loadBackground({
    fetchImpl: async () => new Response(
      JSON.stringify({ success: true, data: { valid: true, taskId: "t1", action: "collectBossJobs" } }),
      { status: 200, headers: { "content-type": "application/json" } },
    ),
  });

  const ok = await verifyTicket({
    taskId: "t1",
    action: "collectBossJobs",
    ticket: "ticket-abc",
    origin: "http://127.0.0.1:3000",
  });

  assert.equal(ok, true);
  assert.equal(fetchCalls.length, 1);
  assert.equal(fetchCalls[0].url, "http://127.0.0.1:3000/api/backend/api/browser-extension/collect-tickets/verify");
  assert.equal(fetchCalls[0].init.method, "POST");
  assert.equal(fetchCalls[0].init.credentials, "omit");
  assert.deepEqual(JSON.parse(fetchCalls[0].init.body), {
    taskId: "t1",
    action: "collectBossJobs",
    ticket: "ticket-abc",
  });
});

test("background verifyTicket rejects untrusted origins, non-ok responses, and mismatched payloads", async () => {
  const responses = [
    new Response(JSON.stringify({ success: false, code: "COLLECT_TICKET_INVALID" }), { status: 403 }),
    new Response(JSON.stringify({ success: true, data: { valid: false, taskId: "t1", action: "collectBossJobs" } }), { status: 200 }),
    new Response(JSON.stringify({ success: true, data: { valid: true, taskId: "other", action: "collectBossJobs" } }), { status: 200 }),
    new Response(JSON.stringify({ success: true, data: { valid: true, taskId: "t1", action: "verifyBossJob" } }), { status: 200 }),
  ];

  const { verifyTicket, fetchCalls } = loadBackground({
    fetchImpl: async () => responses.shift(),
  });

  // Untrusted origin is rejected without calling fetch
  assert.equal(await verifyTicket({
    taskId: "t1", action: "collectBossJobs", ticket: "t", origin: "https://evil.example",
  }), false);
  assert.equal(fetchCalls.length, 0);

  for (let i = 0; i < 4; i += 1) {
    assert.equal(await verifyTicket({
      taskId: "t1", action: "collectBossJobs", ticket: "t", origin: "http://localhost:3000",
    }), false);
  }
  assert.equal(fetchCalls.length, 4);
});

test("background port handler derives sender origin and overrides any command.origin on start", async () => {
  const receivedCommands = [];
  const { connectListener } = loadBackground({
    fetchImpl: async () => new Response("{}", { status: 200 }),
    startRunner: async (cmd) => {
      receivedCommands.push(cmd);
      return { ok: true, task: { taskId: cmd.taskId, status: "running" } };
    },
  });

  const messageListeners = [];
  const postedEvents = [];
  connectListener({
    name: "resumelens-collect",
    sender: { id: "ext-123", url: "http://127.0.0.1:3000/assistant" },
    onMessage: { addListener: (fn) => messageListeners.push(fn) },
    onDisconnect: { addListener() {} },
    postMessage: (event) => postedEvents.push(event),
    disconnect() {},
  });

  await messageListeners[0]({
    type: "start",
    taskId: "task-99",
    command: {
      keyword: "Java",
      city: "深圳",
      maxPages: 1,
      collectTicket: "ticket-99",
      origin: "https://spoofed.example",
      returnUrl: "https://spoofed.example/phish",
    },
  });
  await new Promise((resolve) => setTimeout(resolve, 10));

  assert.equal(receivedCommands.length, 1);
  assert.equal(receivedCommands[0].origin, "http://127.0.0.1:3000");
  assert.equal(receivedCommands[0].returnUrl, "http://127.0.0.1:3000/assistant");
  assert.equal(receivedCommands[0].collectTicket, "ticket-99");
  assert.equal(postedEvents[0].type, "accepted");
});
