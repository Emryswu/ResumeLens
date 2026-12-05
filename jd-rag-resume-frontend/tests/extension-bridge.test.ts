import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import test from "node:test";
import vm from "node:vm";
import ts from "typescript";

import {
  EXTENSION_BRIDGE_CHANNEL,
  dispatchExtensionBridgeRequest,
  installExtensionBridge,
  isExtensionBridgeHandshake,
  isExtensionBridgeRequest,
  isValidBridgeNonce,
  type ExtensionBridgeRequest,
} from "../app/extension-bridge-core.ts";

function request(
  action: ExtensionBridgeRequest["action"],
  payload?: unknown,
): ExtensionBridgeRequest {
  return {
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "request",
    requestId: "request-1",
    action,
    payload,
  };
}

test("recognizes only bounded bridge requests", () => {
  assert.equal(isExtensionBridgeRequest(request("prepare", {})), true);
  assert.equal(isExtensionBridgeRequest({ ...request("prepare", {}), direction: "response" }), false);
  assert.equal(isExtensionBridgeRequest({ ...request("prepare", {}), requestId: "x".repeat(101) }), false);
  assert.equal(isExtensionBridgeRequest({ ...request("prepare", {}), action: "deleteEverything" }), false);
});

test("prepare loads resume summaries and source duplicate state", async () => {
  const calls: string[] = [];
  const result = await dispatchExtensionBridgeRequest(
    request("prepare", { sourcePlatform: "BOSS", sourceJobId: "abc-123" }),
    (async (path: string) => {
      calls.push(path);
      if (path.startsWith("/api/resumes")) {
        return {
          content: [{
            id: 7,
            title: "Java 简历",
            candidateName: "Arthur",
            phone: "should-not-cross-the-bridge",
            email: "private@example.com",
            rawText: "private resume text",
          }],
        };
      }
      return {
        found: true,
        job: { id: 9, title: "Java 后端", description: "full private job text" },
      };
    }) as never,
  ) as { resumes: Array<{ id: number }>; existingJob: { id: number } };

  assert.equal(result.resumes[0].id, 7);
  assert.equal(result.existingJob.id, 9);
  assert.deepEqual(result.resumes[0], { id: 7, title: "Java 简历", candidateName: "Arthur" });
  assert.deepEqual(result.existingJob, { id: 9, title: "Java 后端" });
  assert.deepEqual(calls, [
    "/api/resumes?size=50",
    "/api/job-descriptions/source?sourcePlatform=BOSS&sourceJobId=abc-123",
  ]);
});

test("analysis responses omit retrieved context and account details", async () => {
  const result = await dispatchExtensionBridgeRequest(
    request("getAnalysis", { id: 12 }),
    (async () => ({
      id: 12,
      userId: 1,
      username: "arthur",
      resumeId: 7,
      resumeTitle: "Java 简历",
      jobDescriptionId: 9,
      jobTitle: "Java 后端",
      matchScore: 86,
      status: "COMPLETED",
      summary: "summary",
      retrievedContext: "raw resume evidence",
      strengths: "[]",
      missingSkills: "[]",
      improvementSuggestions: "[]",
      interviewQuestions: "[]",
      createdAt: "2026-08-28T10:00:00",
    })) as never,
  ) as Record<string, unknown>;

  assert.equal(result.id, 12);
  assert.equal("retrievedContext" in result, false);
  assert.equal("username" in result, false);
  assert.equal("resumeTitle" in result, false);
  assert.equal("jobTitle" in result, false);
});

test("analyze forwards the editable captured job as JSON", async () => {
  let capturedPath = "";
  let capturedInit: RequestInit | undefined;
  const payload = {
    resumeId: 7,
    forceReanalyze: false,
    job: {
      title: "Java 后端",
      companyName: "示例公司",
      description: "Spring Boot",
      sourcePlatform: "BOSS",
      sourceUrl: "https://www.zhipin.com/job_detail/abc.html",
      sourceJobId: "abc",
    },
  };

  const result = await dispatchExtensionBridgeRequest(
    request("analyze", payload),
    (async (path: string, init?: RequestInit) => {
      capturedPath = path;
      capturedInit = init;
      return {
        job: { id: 9, title: "Java 后端", description: "private" },
        analysis: {
          id: 12,
          resumeId: 7,
          jobDescriptionId: 9,
          status: "PENDING",
          retrievedContext: "private",
        },
        existingJob: false,
        contentChanged: false,
        reusedAnalysis: false,
      };
    }) as never,
  ) as { job: Record<string, unknown>; analysis: Record<string, unknown> };

  assert.equal(capturedPath, "/api/browser-extension/analyze");
  assert.equal(capturedInit?.method, "POST");
  assert.deepEqual(JSON.parse(String(capturedInit?.body)), payload);
  assert.deepEqual(result.job, { id: 9, title: "Java 后端" });
  assert.equal("retrievedContext" in result.analysis, false);
});

test("latestAnalysis still reads GET /api/analysis-histories/latest", async () => {
  let capturedPath = "";
  await dispatchExtensionBridgeRequest(
    request("latestAnalysis", { resumeId: 7, jobDescriptionId: 11 }),
    (async (path: string) => {
      capturedPath = path;
      return { id: 88, status: "COMPLETED" };
    }) as never,
  );
  assert.equal(capturedPath, "/api/analysis-histories/latest?resumeId=7&jobDescriptionId=11");
});

test("getAnalysis still reads GET /api/analysis-histories/{id}", async () => {
  let capturedPath = "";
  await dispatchExtensionBridgeRequest(
    request("getAnalysis", { id: 88 }),
    (async (path: string) => {
      capturedPath = path;
      return { id: 88, status: "PENDING" };
    }) as never,
  );
  assert.equal(capturedPath, "/api/analysis-histories/88");
});

test("rejects malformed source identities before an API call", async () => {
  await assert.rejects(
    dispatchExtensionBridgeRequest(
      request("prepare", { sourcePlatform: "", sourceJobId: "abc" }),
      (async () => null) as never,
    ),
    /sourcePlatform/,
  );
});

function createFakeBridgeWindow(origin = "http://localhost:3000") {
  const listeners = new Set<(event: MessageEvent) => void>();
  const posted: Array<{ message: unknown; targetOrigin: string }> = [];
  const target = {
    location: { origin },
    postMessage(message: unknown, targetOrigin: string) {
      posted.push({ message, targetOrigin });
    },
    addEventListener(_type: "message", listener: (event: MessageEvent) => void) {
      listeners.add(listener);
    },
    removeEventListener(_type: "message", listener: (event: MessageEvent) => void) {
      listeners.delete(listener);
    },
  };
  const dispatchWindowMessage = (
    data: unknown,
    options: { source?: unknown; origin?: string; ports?: MessagePort[] } = {},
  ) => {
    const event = {
      source: "source" in options ? options.source : target,
      origin: options.origin ?? origin,
      data,
      ports: options.ports ?? [],
    } as unknown as MessageEvent;
    for (const listener of [...listeners]) {
      listener(event);
    }
  };
  return { target, posted, listeners, dispatchWindowMessage };
}

function nextPortMessage(port: MessagePort): Promise<Record<string, unknown>> {
  return new Promise((resolve) => {
    const handler = (event: MessageEvent) => {
      port.removeEventListener("message", handler);
      resolve(event.data as Record<string, unknown>);
    };
    port.addEventListener("message", handler);
    port.start();
  });
}

const settle = () => new Promise((resolve) => setTimeout(resolve, 10));

test("validates bridge handshake nonces and announces bridge-ready on install", () => {
  assert.equal(isValidBridgeNonce("a".repeat(15)), false);
  assert.equal(isValidBridgeNonce(" ".repeat(20)), false);
  assert.equal(isValidBridgeNonce(` ${"a".repeat(16)} `), false);
  assert.equal(isValidBridgeNonce("a".repeat(129)), false);
  assert.equal(isValidBridgeNonce("a".repeat(16)), true);
  assert.equal(isExtensionBridgeHandshake({
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "handshake",
    nonce: "valid-nonce-123456",
  }), true);

  const win = createFakeBridgeWindow();
  const cleanup = installExtensionBridge(win.target, (async () => ({})) as never);
  assert.deepEqual(win.posted, [{
    message: { channel: EXTENSION_BRIDGE_CHANNEL, direction: "bridge-ready" },
    targetOrigin: "http://localhost:3000",
  }]);
  cleanup();
  assert.equal(win.listeners.size, 0);
});

test("ignores forged window.postMessage requests before and after handshake without calling apiRequest", async () => {
  const win = createFakeBridgeWindow();
  const apiCalls: string[] = [];
  const cleanup = installExtensionBridge(win.target, (async (path: string) => {
    apiCalls.push(path);
    return {};
  }) as never);

  // Forged direct window.postMessage before handshake
  win.dispatchWindowMessage(request("analyze", { resumeId: 1, job: { title: "Evil" } }));
  await settle();
  assert.equal(apiCalls.length, 0);

  // Complete legitimate handshake
  const channel = new MessageChannel();
  const nonce = "nonce-secret-12345678";
  const ackPromise = nextPortMessage(channel.port1);
  win.dispatchWindowMessage(
    { channel: EXTENSION_BRIDGE_CHANNEL, direction: "handshake", nonce },
    { ports: [channel.port2] },
  );
  assert.deepEqual(await ackPromise, {
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "handshake-ack",
    nonce,
  });

  // Forged direct window.postMessage after handshake must still be ignored
  win.dispatchWindowMessage(request("analyze", { resumeId: 1, job: { title: "Evil" } }));
  await settle();
  assert.equal(apiCalls.length, 0);

  channel.port1.close();
  cleanup();
});

test("cleanup signals bridge-disconnect over the active port and a remounted bridge reconnects cleanly", async () => {
  const win = createFakeBridgeWindow();
  const apiCalls: string[] = [];
  const api = (async (path: string) => {
    apiCalls.push(path);
    return { id: apiCalls.length, status: "COMPLETED" };
  }) as never;

  // Cleanup before handshake must be a no-op.
  const unusedCleanup = installExtensionBridge(win.target, api);
  unusedCleanup();
  assert.equal(win.listeners.size, 0);

  // First mount completes handshake and serves a request.
  const cleanup1 = installExtensionBridge(win.target, api);
  const channel1 = new MessageChannel();
  const nonce1 = "mount-one-nonce-1234";
  const ack1 = nextPortMessage(channel1.port1);
  win.dispatchWindowMessage(
    { channel: EXTENSION_BRIDGE_CHANNEL, direction: "handshake", nonce: nonce1 },
    { ports: [channel1.port2] },
  );
  assert.deepEqual(await ack1, {
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "handshake-ack",
    nonce: nonce1,
  });

  // Unmount sends bridge-disconnect over the authenticated port and tears down listeners.
  const disconnectPromise = nextPortMessage(channel1.port1);
  cleanup1();
  assert.deepEqual(await disconnectPromise, {
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "bridge-disconnect",
    nonce: nonce1,
  });
  assert.equal(win.listeners.size, 0);

  // Requests sent on the closed first port after cleanup must be ignored.
  channel1.port1.postMessage({
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "request",
    nonce: nonce1,
    requestId: "stale-after-cleanup",
    action: "getAnalysis",
    payload: { id: 1 },
  });
  await settle();
  assert.equal(apiCalls.length, 0);
  channel1.port1.close();

  // Remounting on the same page posts bridge-ready again and accepts a new handshake.
  const readyCountBeforeRemount = win.posted.length;
  const cleanup2 = installExtensionBridge(win.target, api);
  assert.equal(win.posted.length, readyCountBeforeRemount + 1);
  assert.deepEqual(win.posted.at(-1), {
    message: { channel: EXTENSION_BRIDGE_CHANNEL, direction: "bridge-ready" },
    targetOrigin: "http://localhost:3000",
  });

  const channel2 = new MessageChannel();
  const nonce2 = "mount-two-nonce-5678";
  const ack2 = nextPortMessage(channel2.port1);
  win.dispatchWindowMessage(
    { channel: EXTENSION_BRIDGE_CHANNEL, direction: "handshake", nonce: nonce2 },
    { ports: [channel2.port2] },
  );
  assert.deepEqual(await ack2, {
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "handshake-ack",
    nonce: nonce2,
  });

  const respPromise = nextPortMessage(channel2.port1);
  channel2.port1.postMessage({
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "request",
    nonce: nonce2,
    requestId: "remount-ok-1",
    action: "getAnalysis",
    payload: { id: 99 },
  });
  const resp = await respPromise;
  assert.equal(resp.ok, true);
  assert.deepEqual(apiCalls, ["/api/analysis-histories/99"]);

  channel2.port1.close();
  cleanup2();
});

test("spoofed window.postMessage bridge-ready, disconnect, or handshake cannot reset or hijack an active bridge", async () => {
  const win = createFakeBridgeWindow();
  const apiCalls: string[] = [];
  const cleanup = installExtensionBridge(win.target, (async (path: string) => {
    apiCalls.push(path);
    return { id: 7, status: "COMPLETED" };
  }) as never);

  const legit = new MessageChannel();
  const legitNonce = "legit-active-nonce-12";
  const ack = nextPortMessage(legit.port1);
  win.dispatchWindowMessage(
    { channel: EXTENSION_BRIDGE_CHANNEL, direction: "handshake", nonce: legitNonce },
    { ports: [legit.port2] },
  );
  assert.equal((await ack).nonce, legitNonce);

  const attacker = new MessageChannel();
  let attackerGotAck = false;
  attacker.port1.addEventListener("message", () => { attackerGotAck = true; });
  attacker.port1.start();

  // Spoofed window-level control messages must not reset or unlock the bridge.
  win.dispatchWindowMessage({ channel: EXTENSION_BRIDGE_CHANNEL, direction: "bridge-ready" });
  win.dispatchWindowMessage({ channel: EXTENSION_BRIDGE_CHANNEL, direction: "bridge-disconnect", nonce: legitNonce });
  win.dispatchWindowMessage({ type: "bridge-disconnect" });
  win.dispatchWindowMessage(
    { channel: EXTENSION_BRIDGE_CHANNEL, direction: "handshake", nonce: "hijack-nonce-123456" },
    { ports: [attacker.port2] },
  );
  attacker.port1.postMessage({
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "request",
    nonce: "hijack-nonce-123456",
    requestId: "evil-1",
    action: "getAnalysis",
    payload: { id: 1 },
  });
  await settle();
  assert.equal(attackerGotAck, false);
  assert.equal(apiCalls.length, 0);

  // Original authenticated port continues functioning normally.
  const okPromise = nextPortMessage(legit.port1);
  legit.port1.postMessage({
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "request",
    nonce: legitNonce,
    requestId: "legit-1",
    action: "getAnalysis",
    payload: { id: 7 },
  });
  const okResp = await okPromise;
  assert.equal(okResp.ok, true);
  assert.deepEqual(apiCalls, ["/api/analysis-histories/7"]);

  legit.port1.close();
  attacker.port1.close();
  cleanup();
});

test("MessagePort rejects missing or wrong nonce and dispatches valid requests with matching nonce", async () => {
  const win = createFakeBridgeWindow();
  const apiCalls: Array<{ path: string; init?: RequestInit }> = [];
  const cleanup = installExtensionBridge(win.target, (async (path: string, init?: RequestInit) => {
    apiCalls.push({ path, init });
    if (path.startsWith("/api/resumes")) return { content: [{ id: 7, title: "简历", candidateName: "Arthur" }] };
    if (path.startsWith("/api/job-descriptions/source")) return { found: false, job: null };
    return {
      job: { id: 9, title: "Java 后端" },
      analysis: { id: 12, resumeId: 7, jobDescriptionId: 9, status: "COMPLETED" },
      existingJob: false,
      contentChanged: false,
      reusedAnalysis: false,
    };
  }) as never);

  const channel = new MessageChannel();
  const nonce = "nonce-matched-123456";
  const ackPromise = nextPortMessage(channel.port1);
  win.dispatchWindowMessage(
    { channel: EXTENSION_BRIDGE_CHANNEL, direction: "handshake", nonce },
    { ports: [channel.port2] },
  );
  await ackPromise;

  // Missing nonce or wrong nonce on locked port is ignored
  channel.port1.postMessage({
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "request",
    requestId: "bad-1",
    action: "analyze",
    payload: { resumeId: 7, job: {} },
  });
  channel.port1.postMessage({
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "request",
    nonce: "wrong-nonce-123456",
    requestId: "bad-2",
    action: "analyze",
    payload: { resumeId: 7, job: {} },
  });
  await settle();
  assert.equal(apiCalls.length, 0);

  // Matching nonce dispatches prepare and returns response over port
  const prepareRespPromise = nextPortMessage(channel.port1);
  channel.port1.postMessage({
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "request",
    nonce,
    requestId: "ok-1",
    action: "prepare",
    payload: { sourcePlatform: "BOSS", sourceJobId: "job-1" },
  });
  const prepareResp = await prepareRespPromise;
  assert.equal(prepareResp.direction, "response");
  assert.equal(prepareResp.requestId, "ok-1");
  assert.equal(prepareResp.ok, true);
  assert.deepEqual(prepareResp.result, {
    resumes: [{ id: 7, title: "简历", candidateName: "Arthur" }],
    existingJob: null,
  });

  // Matching nonce dispatches analyze and returns response over port
  const analyzeRespPromise = nextPortMessage(channel.port1);
  channel.port1.postMessage({
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "request",
    nonce,
    requestId: "ok-2",
    action: "analyze",
    payload: { resumeId: 7, forceReanalyze: false, job: { title: "Java 后端" } },
  });
  const analyzeResp = await analyzeRespPromise;
  assert.equal(analyzeResp.ok, true);
  assert.equal(apiCalls.some((call) => call.path === "/api/browser-extension/analyze"), true);

  channel.port1.close();
  cleanup();
});

test("cleanup signals bridge-disconnect over the active port and a remounted bridge reconnects cleanly", async () => {
  const win = createFakeBridgeWindow();
  const apiCalls: string[] = [];
  const api = (async (path: string) => {
    apiCalls.push(path);
    return { id: apiCalls.length, status: "COMPLETED" };
  }) as never;

  // Cleanup before handshake must be a no-op.
  const unusedCleanup = installExtensionBridge(win.target, api);
  unusedCleanup();
  assert.equal(win.listeners.size, 0);

  // First mount completes handshake and serves a request.
  const cleanup1 = installExtensionBridge(win.target, api);
  const channel1 = new MessageChannel();
  const nonce1 = "mount-one-nonce-1234";
  const ack1 = nextPortMessage(channel1.port1);
  win.dispatchWindowMessage(
    { channel: EXTENSION_BRIDGE_CHANNEL, direction: "handshake", nonce: nonce1 },
    { ports: [channel1.port2] },
  );
  assert.deepEqual(await ack1, {
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "handshake-ack",
    nonce: nonce1,
  });

  // Unmount sends bridge-disconnect over the authenticated port and tears down listeners.
  const disconnectPromise = nextPortMessage(channel1.port1);
  cleanup1();
  assert.deepEqual(await disconnectPromise, {
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "bridge-disconnect",
    nonce: nonce1,
  });
  assert.equal(win.listeners.size, 0);

  // Requests sent on the closed first port after cleanup must be ignored.
  channel1.port1.postMessage({
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "request",
    nonce: nonce1,
    requestId: "stale-after-cleanup",
    action: "getAnalysis",
    payload: { id: 1 },
  });
  await settle();
  assert.equal(apiCalls.length, 0);
  channel1.port1.close();

  // Remounting on the same page posts bridge-ready again and accepts a new handshake.
  const readyCountBeforeRemount = win.posted.length;
  const cleanup2 = installExtensionBridge(win.target, api);
  assert.equal(win.posted.length, readyCountBeforeRemount + 1);
  assert.deepEqual(win.posted.at(-1), {
    message: { channel: EXTENSION_BRIDGE_CHANNEL, direction: "bridge-ready" },
    targetOrigin: "http://localhost:3000",
  });

  const channel2 = new MessageChannel();
  const nonce2 = "mount-two-nonce-5678";
  const ack2 = nextPortMessage(channel2.port1);
  win.dispatchWindowMessage(
    { channel: EXTENSION_BRIDGE_CHANNEL, direction: "handshake", nonce: nonce2 },
    { ports: [channel2.port2] },
  );
  assert.deepEqual(await ack2, {
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "handshake-ack",
    nonce: nonce2,
  });

  const respPromise = nextPortMessage(channel2.port1);
  channel2.port1.postMessage({
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "request",
    nonce: nonce2,
    requestId: "remount-ok-1",
    action: "getAnalysis",
    payload: { id: 99 },
  });
  const resp = await respPromise;
  assert.equal(resp.ok, true);
  assert.deepEqual(apiCalls, ["/api/analysis-histories/99"]);

  channel2.port1.close();
  cleanup2();
});

test("spoofed window.postMessage bridge-ready, disconnect, or handshake cannot reset or hijack an active bridge", async () => {
  const win = createFakeBridgeWindow();
  const apiCalls: string[] = [];
  const cleanup = installExtensionBridge(win.target, (async (path: string) => {
    apiCalls.push(path);
    return { id: 7, status: "COMPLETED" };
  }) as never);

  const legit = new MessageChannel();
  const legitNonce = "legit-active-nonce-12";
  const ack = nextPortMessage(legit.port1);
  win.dispatchWindowMessage(
    { channel: EXTENSION_BRIDGE_CHANNEL, direction: "handshake", nonce: legitNonce },
    { ports: [legit.port2] },
  );
  assert.equal((await ack).nonce, legitNonce);

  const attacker = new MessageChannel();
  let attackerGotAck = false;
  attacker.port1.addEventListener("message", () => { attackerGotAck = true; });
  attacker.port1.start();

  // Spoofed window-level control messages must not reset or unlock the bridge.
  win.dispatchWindowMessage({ channel: EXTENSION_BRIDGE_CHANNEL, direction: "bridge-ready" });
  win.dispatchWindowMessage({ channel: EXTENSION_BRIDGE_CHANNEL, direction: "bridge-disconnect", nonce: legitNonce });
  win.dispatchWindowMessage({ type: "bridge-disconnect" });
  win.dispatchWindowMessage(
    { channel: EXTENSION_BRIDGE_CHANNEL, direction: "handshake", nonce: "hijack-nonce-123456" },
    { ports: [attacker.port2] },
  );
  attacker.port1.postMessage({
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "request",
    nonce: "hijack-nonce-123456",
    requestId: "evil-1",
    action: "getAnalysis",
    payload: { id: 1 },
  });
  await settle();
  assert.equal(attackerGotAck, false);
  assert.equal(apiCalls.length, 0);

  // Original authenticated port continues functioning normally.
  const okPromise = nextPortMessage(legit.port1);
  legit.port1.postMessage({
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "request",
    nonce: legitNonce,
    requestId: "legit-1",
    action: "getAnalysis",
    payload: { id: 7 },
  });
  const okResp = await okPromise;
  assert.equal(okResp.ok, true);
  assert.deepEqual(apiCalls, ["/api/analysis-histories/7"]);

  legit.port1.close();
  attacker.port1.close();
  cleanup();
});

test("ignores invalid handshakes and locks after the first valid handshake", async () => {
  const win = createFakeBridgeWindow();
  const apiCalls: string[] = [];
  const cleanup = installExtensionBridge(win.target, (async (path: string) => {
    apiCalls.push(path);
    return { content: [] };
  }) as never);

  // Handshake without port or from foreign origin/source does not lock the bridge
  const foreignChannel = new MessageChannel();
  win.dispatchWindowMessage(
    { channel: EXTENSION_BRIDGE_CHANNEL, direction: "handshake", nonce: "foreign-nonce-12345" },
    { origin: "https://evil.example", ports: [foreignChannel.port2] },
  );
  win.dispatchWindowMessage(
    { channel: EXTENSION_BRIDGE_CHANNEL, direction: "handshake", nonce: "no-port-nonce-12345" },
    { ports: [] },
  );
  foreignChannel.port1.close();

  // First valid handshake locks to channel1
  const channel1 = new MessageChannel();
  const nonce1 = "first-locked-nonce-1";
  const ack1 = nextPortMessage(channel1.port1);
  win.dispatchWindowMessage(
    { channel: EXTENSION_BRIDGE_CHANNEL, direction: "handshake", nonce: nonce1 },
    { ports: [channel1.port2] },
  );
  assert.equal((await ack1).nonce, nonce1);

  // Second handshake attempt after lock must be completely ignored
  const channel2 = new MessageChannel();
  const nonce2 = "second-hijack-nonce";
  let secondAckReceived = false;
  channel2.port1.addEventListener("message", () => { secondAckReceived = true; });
  channel2.port1.start();
  win.dispatchWindowMessage(
    { channel: EXTENSION_BRIDGE_CHANNEL, direction: "handshake", nonce: nonce2 },
    { ports: [channel2.port2] },
  );
  channel2.port1.postMessage({
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "request",
    nonce: nonce2,
    requestId: "hijack-1",
    action: "analyze",
    payload: { resumeId: 1, job: {} },
  });
  await settle();
  assert.equal(secondAckReceived, false);
  assert.equal(apiCalls.length, 0);

  channel1.port1.close();
  channel2.port1.close();
  cleanup();
});

test("extension-bridge.ts wires installResumeLensExtensionBridge cleanly with apiRequest", async () => {
  const require = createRequire(import.meta.url);
  const coreModule = await import("../app/extension-bridge-core.ts");
  const source = readFileSync(new URL("../app/extension-bridge.ts", import.meta.url), "utf8");
  const code = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText;

  const apiCalls: string[] = [];
  const exports: Record<string, unknown> = {};
  vm.runInNewContext(code, {
    exports,
    require(id: string) {
      if (id === "./lib/api") {
        return {
          apiRequest: async (path: string) => {
            apiCalls.push(path);
            return { id: 42, status: "COMPLETED" };
          },
        };
      }
      if (id === "./extension-bridge-core") return coreModule;
      return require(id);
    },
  });

  const win = createFakeBridgeWindow();
  const install = exports.installResumeLensExtensionBridge as (target: unknown) => () => void;
  const cleanup = install(win.target);

  win.dispatchWindowMessage(request("getAnalysis", { id: 42 }));
  await settle();
  assert.equal(apiCalls.length, 0);

  const channel = new MessageChannel();
  const nonce = "wrapped-bridge-nonce";
  const ack = nextPortMessage(channel.port1);
  win.dispatchWindowMessage(
    { channel: EXTENSION_BRIDGE_CHANNEL, direction: "handshake", nonce },
    { ports: [channel.port2] },
  );
  assert.equal((await ack).nonce, nonce);

  const respPromise = nextPortMessage(channel.port1);
  channel.port1.postMessage({
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "request",
    nonce,
    requestId: "req-42",
    action: "getAnalysis",
    payload: { id: 42 },
  });
  const resp = await respPromise;
  assert.equal(resp.ok, true);
  assert.deepEqual(apiCalls, ["/api/analysis-histories/42"]);

  channel.port1.close();
  cleanup();
});

test("cleanup signals bridge-disconnect over the active port and a remounted bridge reconnects cleanly", async () => {
  const win = createFakeBridgeWindow();
  const apiCalls: string[] = [];
  const api = (async (path: string) => {
    apiCalls.push(path);
    return { id: apiCalls.length, status: "COMPLETED" };
  }) as never;

  // Cleanup before handshake must be a no-op.
  const unusedCleanup = installExtensionBridge(win.target, api);
  unusedCleanup();
  assert.equal(win.listeners.size, 0);

  // First mount completes handshake and serves a request.
  const cleanup1 = installExtensionBridge(win.target, api);
  const channel1 = new MessageChannel();
  const nonce1 = "mount-one-nonce-1234";
  const ack1 = nextPortMessage(channel1.port1);
  win.dispatchWindowMessage(
    { channel: EXTENSION_BRIDGE_CHANNEL, direction: "handshake", nonce: nonce1 },
    { ports: [channel1.port2] },
  );
  assert.deepEqual(await ack1, {
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "handshake-ack",
    nonce: nonce1,
  });

  // Unmount sends bridge-disconnect over the authenticated port and tears down listeners.
  const disconnectPromise = nextPortMessage(channel1.port1);
  cleanup1();
  assert.deepEqual(await disconnectPromise, {
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "bridge-disconnect",
    nonce: nonce1,
  });
  assert.equal(win.listeners.size, 0);

  // Requests sent on the closed first port after cleanup must be ignored.
  channel1.port1.postMessage({
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "request",
    nonce: nonce1,
    requestId: "stale-after-cleanup",
    action: "getAnalysis",
    payload: { id: 1 },
  });
  await settle();
  assert.equal(apiCalls.length, 0);
  channel1.port1.close();

  // Remounting on the same page posts bridge-ready again and accepts a new handshake.
  const readyCountBeforeRemount = win.posted.length;
  const cleanup2 = installExtensionBridge(win.target, api);
  assert.equal(win.posted.length, readyCountBeforeRemount + 1);
  assert.deepEqual(win.posted.at(-1), {
    message: { channel: EXTENSION_BRIDGE_CHANNEL, direction: "bridge-ready" },
    targetOrigin: "http://localhost:3000",
  });

  const channel2 = new MessageChannel();
  const nonce2 = "mount-two-nonce-5678";
  const ack2 = nextPortMessage(channel2.port1);
  win.dispatchWindowMessage(
    { channel: EXTENSION_BRIDGE_CHANNEL, direction: "handshake", nonce: nonce2 },
    { ports: [channel2.port2] },
  );
  assert.deepEqual(await ack2, {
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "handshake-ack",
    nonce: nonce2,
  });

  const respPromise = nextPortMessage(channel2.port1);
  channel2.port1.postMessage({
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "request",
    nonce: nonce2,
    requestId: "remount-ok-1",
    action: "getAnalysis",
    payload: { id: 99 },
  });
  const resp = await respPromise;
  assert.equal(resp.ok, true);
  assert.deepEqual(apiCalls, ["/api/analysis-histories/99"]);

  channel2.port1.close();
  cleanup2();
});

test("spoofed window.postMessage bridge-ready, disconnect, or handshake cannot reset or hijack an active bridge", async () => {
  const win = createFakeBridgeWindow();
  const apiCalls: string[] = [];
  const cleanup = installExtensionBridge(win.target, (async (path: string) => {
    apiCalls.push(path);
    return { id: 7, status: "COMPLETED" };
  }) as never);

  const legit = new MessageChannel();
  const legitNonce = "legit-active-nonce-12";
  const ack = nextPortMessage(legit.port1);
  win.dispatchWindowMessage(
    { channel: EXTENSION_BRIDGE_CHANNEL, direction: "handshake", nonce: legitNonce },
    { ports: [legit.port2] },
  );
  assert.equal((await ack).nonce, legitNonce);

  const attacker = new MessageChannel();
  let attackerGotAck = false;
  attacker.port1.addEventListener("message", () => { attackerGotAck = true; });
  attacker.port1.start();

  // Spoofed window-level control messages must not reset or unlock the bridge.
  win.dispatchWindowMessage({ channel: EXTENSION_BRIDGE_CHANNEL, direction: "bridge-ready" });
  win.dispatchWindowMessage({ channel: EXTENSION_BRIDGE_CHANNEL, direction: "bridge-disconnect", nonce: legitNonce });
  win.dispatchWindowMessage({ type: "bridge-disconnect" });
  win.dispatchWindowMessage(
    { channel: EXTENSION_BRIDGE_CHANNEL, direction: "handshake", nonce: "hijack-nonce-123456" },
    { ports: [attacker.port2] },
  );
  attacker.port1.postMessage({
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "request",
    nonce: "hijack-nonce-123456",
    requestId: "evil-1",
    action: "getAnalysis",
    payload: { id: 1 },
  });
  await settle();
  assert.equal(attackerGotAck, false);
  assert.equal(apiCalls.length, 0);

  // Original authenticated port continues functioning normally.
  const okPromise = nextPortMessage(legit.port1);
  legit.port1.postMessage({
    channel: EXTENSION_BRIDGE_CHANNEL,
    direction: "request",
    nonce: legitNonce,
    requestId: "legit-1",
    action: "getAnalysis",
    payload: { id: 7 },
  });
  const okResp = await okPromise;
  assert.equal(okResp.ok, true);
  assert.deepEqual(apiCalls, ["/api/analysis-histories/7"]);

  legit.port1.close();
  attacker.port1.close();
  cleanup();
});
