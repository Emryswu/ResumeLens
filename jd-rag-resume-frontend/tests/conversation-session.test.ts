import assert from "node:assert/strict";
import test from "node:test";
import { ConversationSession } from "../app/conversation-session.ts";
import { nextRequest } from "../app/agent-stream.ts";
import type { ConversationDetail } from "../app/conversation-client.ts";

const detail = (id = 1, state = "COMPLETED"): ConversationDetail => ({
  conversation: { id, title: `会话 ${id}`, state, activeRun: state === "RUNNING" ? "run" : null, eventSequence: 5, updatedAt: "now" },
  turns: [{ question: `提问 ${id}`, steps: [], started: [], unfinished: [], notes: ["已保存的过程"], answer: "已保存的回答" }], events: [],
});

test("polling the server while collection runs preserves the live operation log for that task", async (t) => {
  const saved = detail(1, "AWAITING_BROWSER");
  saved.turns[0].browserTask = { toolCallId: "c", taskId: "bt_1", tool: "collect_boss_jobs",
    executor: "browser-extension", action: "collectBossJobs", command: {}, expiresAt: Date.now() + 10000, timeoutSeconds: 10 };
  const client = new ConversationSession({ request: async <T>(path: string) =>
    structuredClone(path.endsWith("conversations") ? [saved.conversation] : saved) as T,
    stream: async () => { throw new Error("unused"); }, current: () => true });
  t.after(client.clear);
  await client.open(1, 1);
  const progress = { phase: "read", pagesRead: 1, pageLog: [{ page: 1, api: 2, dom: 1 }] };
  client.progress({ type: "browser_progress", progress });
  await client.refresh();
  assert.deepEqual(client.getSnapshot().chat.turns[0].browserProgress, progress);
  saved.turns[0].browserTask.taskId = "bt_2";
  await client.refresh();
  assert.equal(client.getSnapshot().chat.turns[0].browserProgress, undefined);
});

test("a new browser session restores full turns and does not submit any history", async (t) => {
  const saved = detail();
  const client = new ConversationSession({ request: async <T>(path: string) =>
    (path.endsWith("conversations") ? [saved.conversation] : saved) as T,
  stream: async () => { throw new Error("must not generate while restoring"); }, current: () => true });
  t.after(client.clear);
  await client.open(1, 1);
  assert.deepEqual(client.getSnapshot().chat.turns, saved.turns);
  assert.deepEqual(nextRequest(client.getSnapshot().chat, { question: "继续" }), { question: "继续" });
});

test("a broken stream reconciles a running write and never automatically retries it", async (t) => {
  let saved = detail();
  let posts = 0;
  const client = new ConversationSession({ request: async <T>(path: string) =>
    (path.endsWith("conversations") ? [saved.conversation] : saved) as T,
  stream: async () => { posts++; saved = detail(1, "RUNNING"); throw new Error("socket closed"); }, current: () => true });
  t.after(client.clear);
  await client.open(1, 1);
  await client.send({ question: "写操作" }, "high");
  assert.equal(client.getSnapshot().chat.busy, true);
  assert.equal(posts, 1);
  saved = detail(1, "COMPLETED");
  await client.refresh();
  assert.equal(client.getSnapshot().chat.busy, false);
  assert.equal(posts, 1);
  assert.deepEqual(client.getSnapshot().chat.turns, saved.turns);
});

test("late data from the previous login cannot populate the next account", async (t) => {
  let current = 1;
  let resolveOld!: (value: unknown) => void;
  const oldRequest = new Promise((resolve) => { resolveOld = resolve; });
  const client = new ConversationSession({ request: async <T>(path: string) => {
    if (current === 1) return await oldRequest as T;
    return (path.endsWith("conversations") ? [detail(2).conversation] : detail(2)) as T;
  }, stream: async () => { throw new Error("unused"); }, current: (session) => session === current });
  t.after(client.clear);
  const old = client.open(1, 1);
  current = 2;
  await client.open(2, 2);
  resolveOld([detail(1).conversation]);
  await old;
  assert.equal(client.getSnapshot().scope, "2:2");
  assert.equal(client.getSnapshot().detail?.conversation.id, 2);
  assert.equal(client.getSnapshot().items.some((item) => item.id === 1), false);
});

test("late detail from a previous selection cannot replace the selected conversation", async (t) => {
  let delayed = false;
  let resolveOld!: (value: unknown) => void;
  const oldDetail = new Promise((resolve) => { resolveOld = resolve; });
  const client = new ConversationSession({ request: async <T>(path: string) => {
    if (path.endsWith("conversations")) return [detail(1).conversation, detail(2).conversation] as T;
    if (delayed && path.endsWith("/1")) return await oldDetail as T;
    return (path.endsWith("/2") ? detail(2) : detail(1)) as T;
  }, stream: async () => { throw new Error("unused"); }, current: () => true });
  t.after(client.clear);
  await client.open(1, 1);
  delayed = true;
  const previous = client.select(1);
  await client.select(2);
  resolveOld(detail(1));
  await previous;
  assert.equal(client.getSnapshot().detail?.conversation.id, 2);
});

test("restored confirmation submits only the recorded call id and decision", async (t) => {
  let saved = detail(1, "AWAITING_CONFIRMATION");
  saved.turns[0].confirmation = { toolCallId: "write", tool: "start_analysis", arguments: { resumeId: 1, jobId: 2 } };
  let submitted: unknown;
  const client = new ConversationSession({ request: async <T>(path: string) =>
    (path.endsWith("conversations") ? [saved.conversation] : saved) as T,
  stream: async (_path, body) => {
    submitted = body;
    saved = detail();
    return new Response('event:done\ndata:{"state":"COMPLETED","steps":1,"transcript":[]}\n\n').body!;
  }, current: () => true });
  t.after(client.clear);
  await client.open(1, 1);
  await client.send(nextRequest(client.getSnapshot().chat, { approved: true }), "high");
  assert.deepEqual(submitted, { conversationId: 1, reasoningEffort: "high", approval: { toolCallId: "write", approved: true } });
});

test("restoring a browser task never executes collection or changes its deadline", async (t) => {
  const saved = detail(1, "AWAITING_BROWSER");
  const task = { toolCallId: "browser", tool: "collect_boss_jobs", taskId: "task", executor: "browser-extension", action: "collectBossJobs", command: {}, expiresAt: 9000, timeoutSeconds: 180 };
  saved.turns[0].browserTask = task;
  const client = new ConversationSession({ request: async <T>(path: string) =>
    (path.endsWith("conversations") ? [saved.conversation] : saved) as T,
  stream: async () => { throw new Error("restoration must not execute a pending task"); }, current: () => true });
  t.after(client.clear);
  await client.open(1, 1);
  assert.deepEqual(client.getSnapshot().chat.pendingBrowser, task);
  assert.equal(client.getSnapshot().chat.pendingBrowser?.expiresAt, 9000);
});

test("creating another conversation refreshes the previous conversation title from the server", async (t) => {
  let created = false;
  const first = detail(1);
  first.conversation.title = "新对话";
  const second = detail(2, "READY");
  second.turns = [];
  const client = new ConversationSession({ request: async <T>(path: string, options?: RequestInit) => {
    if (options?.method === "POST") { created = true; return second as T; }
    if (path.endsWith("conversations")) return (created ? [second.conversation, first.conversation] : [first.conversation]) as T;
    return structuredClone(first) as T;
  }, stream: async () => { throw new Error("unused"); }, current: () => true });
  t.after(client.clear);
  await client.open(1, 1);
  first.conversation.title = "第一段的实际标题";
  await client.create();
  assert.equal(client.getSnapshot().items.find((item) => item.id === 1)?.title, "第一段的实际标题");
});

const autoTask = (autoStart: boolean) => ({ toolCallId: "browser", tool: "collect_boss_jobs", taskId: "task", executor: "browser-extension",
  action: "collectBossJobs", command: {}, expiresAt: Date.now() + 10000, timeoutSeconds: 180, autoStart });

/** A conversation whose next turn streams these frames and then reads back as {@code after}. */
function liveTurn(frames: string, after: () => ConversationDetail) {
  let saved = detail(1, "COMPLETED");
  const client = new ConversationSession({ request: async <T>(path: string) =>
    (path.endsWith("conversations") ? [saved.conversation] : saved) as T,
  stream: async () => { saved = after(); return new Response(frames).body!; }, current: () => true });
  return client;
}

function awaitingBrowser(task: ReturnType<typeof autoTask>) {
  const saved = detail(1, "AWAITING_BROWSER");
  saved.turns[0].browserTask = task;
  return saved;
}

for (const outcome of ["stale detail", "stale error"]) {
  test(`a delayed poll's ${outcome} cannot replace a reconciled browser result`, async (t) => {
    const task = autoTask(true);
    const pending = awaitingBrowser(task);
    const completed = detail();
    completed.conversation.eventSequence = 8;
    const old = Promise.withResolvers<ConversationDetail>();
    let polls = 0;
    const client = new ConversationSession({ request: async <T>(path: string) => {
      if (path.endsWith("conversations")) return [pending.conversation] as T;
      if (path.endsWith("/1")) return pending as T;
      return (polls++ === 0 ? await old.promise : completed) as T;
    }, stream: async () => new Response('event:done\ndata:{"state":"COMPLETED","steps":1,"transcript":[]}\n\n').body!,
    current: () => true });
    t.after(client.clear);
    await client.open(1, 1);
    const poll = client.refresh();
    await client.send({ browserResult: { toolCallId: task.toolCallId, taskId: task.taskId, outcome: "completed" } }, "high");
    assert.equal(client.getSnapshot().detail?.conversation.eventSequence, 8);
    if (outcome === "stale error") old.reject(new Error("old poll failed"));
    else old.resolve(pending);
    await poll;
    assert.equal(client.getSnapshot().error, "");
    assert.equal(client.getSnapshot().detail?.conversation.eventSequence, 8);
    assert.equal(client.getSnapshot().chat.pendingBrowser, null);
  });
}

test("a header-only poll keeps the saved turns, browser progress and server settings", async (t) => {
  const saved = awaitingBrowser(autoTask(true));
  let pollPath = "";
  const client = new ConversationSession({ request: async <T>(path: string) => {
    if (path.endsWith("conversations")) return [saved.conversation] as T;
    if (path.endsWith("/1")) return saved as T;
    pollPath = path;
    return { conversation: { ...saved.conversation, fullAccess: true }, turns: null, events: [] } as T;
  }, stream: async () => { throw new Error("unused"); }, current: () => true });
  t.after(client.clear);
  await client.open(1, 1);
  const progress = { phase: "read", pagesRead: 1 };
  client.progress({ type: "browser_progress", progress });
  await client.refresh();
  assert.equal(pollPath, "/api/agent/conversations/1?after=5&ifChanged=true");
  const snapshot = client.getSnapshot();
  assert.equal(snapshot.error, "");
  assert.equal(snapshot.detail?.conversation.fullAccess, true);
  assert.deepEqual(snapshot.detail?.turns, saved.turns);
  assert.equal(snapshot.chat.pendingBrowser?.taskId, "task");
  assert.deepEqual(snapshot.chat.turns[0].browserProgress, progress);
  assert.equal(snapshot.autoStartTaskId, null);
});

test("only a task received live with autoStart, in a stream that reached done, may start without a click", async (t) => {
  const task = autoTask(true);
  const frames = `event:browser_task_required\ndata:${JSON.stringify(task)}\n\nevent:done\ndata:{"state":"AWAITING_BROWSER","steps":1,"transcript":[]}\n\n`;
  const client = liveTurn(frames, () => awaitingBrowser(task));
  t.after(client.clear);
  await client.open(1, 1);
  assert.equal(client.getSnapshot().autoStartTaskId, null);
  await client.send({ question: "找岗位" }, "high");
  assert.equal(client.getSnapshot().autoStartTaskId, "task");
  client.consumeAutoStart("task");
  assert.equal(client.getSnapshot().autoStartTaskId, null, "a started task is never started again");
  await client.refresh();
  assert.equal(client.getSnapshot().autoStartTaskId, null, "polling the same task does not re-arm it");
});

test("a task without autoStart, an interrupted stream or a restored task keep waiting for the click", async (t) => {
  const manual = autoTask(false);
  const off = liveTurn(`event:browser_task_required\ndata:${JSON.stringify(manual)}\n\nevent:done\ndata:{"state":"AWAITING_BROWSER","steps":1,"transcript":[]}\n\n`,
    () => awaitingBrowser(manual));
  t.after(off.clear);
  await off.open(1, 1);
  await off.send({ question: "找岗位" }, "high");
  assert.ok(off.getSnapshot().chat.pendingBrowser);
  assert.equal(off.getSnapshot().autoStartTaskId, null);

  const task = autoTask(true);
  const cut = liveTurn(`event:browser_task_required\ndata:${JSON.stringify(task)}\n\n`, () => awaitingBrowser(task));
  t.after(cut.clear);
  await cut.open(1, 1);
  await cut.send({ question: "找岗位" }, "high");
  assert.ok(cut.getSnapshot().chat.pendingBrowser);
  assert.equal(cut.getSnapshot().autoStartTaskId, null, "without done the page cannot tell the turn really paused");

  const saved = awaitingBrowser(task);
  const restored = new ConversationSession({ request: async <T>(path: string) =>
    (path.endsWith("conversations") ? [saved.conversation] : saved) as T,
  stream: async () => { throw new Error("unused"); }, current: () => true });
  t.after(restored.clear);
  await restored.open(1, 1);
  assert.equal(restored.getSnapshot().chat.pendingBrowser?.autoStart, true);
  assert.equal(restored.getSnapshot().autoStartTaskId, null, "a reload or a second tab never starts it on its own");
});

test("full access is switched on the server and the page shows the server's answer", async (t) => {
  const saved = detail(1);
  const calls: { path: string; options?: RequestInit }[] = [];
  const client = new ConversationSession({ request: async <T>(path: string, options?: RequestInit) => {
    calls.push({ path, options });
    if (options?.method === "PATCH") {
      saved.conversation.fullAccess = JSON.parse(String(options.body)).fullAccess;
      return { ...saved.conversation } as T;
    }
    return structuredClone(path.endsWith("conversations") ? [saved.conversation] : saved) as T;
  }, stream: async () => { throw new Error("unused"); }, current: () => true });
  t.after(client.clear);
  await client.open(1, 1);
  await client.setFullAccess(true);
  const patch = calls.find((call) => call.options?.method === "PATCH")!;
  assert.equal(patch.path, "/api/agent/conversations/1");
  assert.deepEqual(JSON.parse(String(patch.options!.body)), { fullAccess: true });
  assert.equal(client.getSnapshot().detail?.conversation.fullAccess, true);
  assert.equal(client.getSnapshot().items[0].fullAccess, true);
  await client.select(1);
  assert.equal(client.getSnapshot().detail?.conversation.fullAccess, true, "reading the conversation again keeps it");
});

test("explicit ChatGPT model is sent to the backend", async (t) => {
  let saved = detail();
  let submitted: unknown;
  const client = new ConversationSession({ request: async <T>(path: string) =>
    (path.endsWith("conversations") ? [saved.conversation] : saved) as T,
  stream: async (_path, body) => {
    submitted = body;
    saved = detail();
    return new Response('event:done\ndata:{"state":"COMPLETED","steps":1,"transcript":[]}\n\n').body!;
  }, current: () => true });
  t.after(client.clear);
  await client.open(1, 1);
  await client.send({ question: "你好" }, "high", undefined, "gpt-test");
  assert.deepEqual(submitted, { conversationId: 1, reasoningEffort: "high", question: "你好", chatGptModel: "gpt-test" });
});
