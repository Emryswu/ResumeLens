const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");
const test = require("node:test");

const relayModule = require("../src/command-relay.js");
const source = fs.readFileSync(require.resolve("../src/content-resumelens.js"), "utf8");

function loadContentScript({ origin = "http://localhost:3000" } = {}) {
  const windowListeners = new Set();
  const runtimeListeners = [];
  const postedToPage = [];
  const openedPorts = [];

  const windowObj = {
    location: { origin },
    setTimeout,
    clearTimeout,
    addEventListener(type, listener) {
      if (type === "message") windowListeners.add(listener);
    },
    removeEventListener(type, listener) {
      if (type === "message") windowListeners.delete(listener);
    },
    postMessage(message, targetOrigin, transfer = []) {
      for (const item of transfer) {
        if (item && typeof item.close === "function") openedPorts.push(item);
      }
      postedToPage.push({ message, targetOrigin, ports: transfer });
    },
  };

  const sandbox = {
    window: windowObj,
    globalThis: null,
    MessageChannel,
    crypto: globalThis.crypto,
    ResumeLensCommandRelay: relayModule,
    chrome: {
      runtime: {
        getManifest: () => ({ version: "0.5.0" }),
        connect: () => ({
          onMessage: { addListener() {} },
          onDisconnect: { addListener() {} },
          postMessage() {},
          disconnect() {},
        }),
        onMessage: {
          addListener(listener) {
            runtimeListeners.push(listener);
          },
        },
      },
    },
  };
  sandbox.globalThis = sandbox;

  vm.runInNewContext(source, sandbox);

  const dispatchWindow = (data, overrides = {}) => {
    const event = {
      source: "source" in overrides ? overrides.source : windowObj,
      origin: overrides.origin ?? origin,
      data,
    };
    for (const listener of [...windowListeners]) {
      listener(event);
    }
  };

  const sendRuntimeMessage = (message) => new Promise((resolve) => {
    const listener = runtimeListeners[0];
    let responded = false;
    let ret;
    ret = listener(message, {}, (resp) => {
      responded = true;
      queueMicrotask(() => resolve({ ret, resp }));
    });
    if (ret === false && !responded) resolve({ ret, resp: null });
  });

  const close = () => {
    for (const port of openedPorts) {
      try { port.close(); } catch {}
    }
  };

  return { postedToPage, windowListeners, dispatchWindow, sendRuntimeMessage, close };
}

test("performs MessagePort + nonce handshake, supports bridge-ready before ack, and locks after ack", async (t) => {
  const ctx = loadContentScript();
  t.after(ctx.close);

  assert.equal(ctx.postedToPage.length, 1);
  const firstHandshake = ctx.postedToPage[0];
  assert.equal(firstHandshake.message.direction, "handshake");
  assert.equal(firstHandshake.targetOrigin, "http://localhost:3000");
  assert.ok(typeof firstHandshake.message.nonce === "string" && firstHandshake.message.nonce.length >= 16);
  assert.equal(firstHandshake.ports.length, 1);

  // Before handshake-ack, RESUMELENS_BRIDGE_CALL fails fast with a clear error.
  const premature = await ctx.sendRuntimeMessage({
    type: "RESUMELENS_BRIDGE_CALL",
    action: "prepare",
    payload: {},
  });
  assert.equal(premature.resp.ok, false);
  assert.match(premature.resp.error, /握手/);

  // Simulate page installing bridge later and announcing bridge-ready:
  ctx.dispatchWindow({ channel: firstHandshake.message.channel, direction: "bridge-ready" });
  assert.equal(ctx.postedToPage.length, 2);
  const secondHandshake = ctx.postedToPage[1];
  assert.equal(secondHandshake.message.direction, "handshake");
  assert.notEqual(secondHandshake.message.nonce, firstHandshake.message.nonce);

  const pagePort = secondHandshake.ports[0];
  const portMessages = [];
  pagePort.onmessage = (event) => {
    portMessages.push(event.data);
    if (event.data.direction === "request") {
      pagePort.postMessage({
        channel: firstHandshake.message.channel,
        direction: "response",
        requestId: event.data.requestId,
        ok: true,
        result: { resumes: [] },
      });
    }
  };

  // Acknowledge the active nonce over the transferred port
  pagePort.postMessage({
    channel: firstHandshake.message.channel,
    direction: "handshake-ack",
    nonce: secondHandshake.message.nonce,
  });
  await new Promise((resolve) => setTimeout(resolve, 10));

  // Subsequent forged bridge-ready must be ignored after ack
  const countBeforeForgedReady = ctx.postedToPage.length;
  ctx.dispatchWindow({ channel: firstHandshake.message.channel, direction: "bridge-ready" });
  assert.equal(ctx.postedToPage.length, countBeforeForgedReady);

  // RESUMELENS_BRIDGE_CALL now travels solely over MessagePort with the locked nonce
  const countBeforeCall = ctx.postedToPage.length;
  const callResult = await ctx.sendRuntimeMessage({
    type: "RESUMELENS_BRIDGE_CALL",
    action: "prepare",
    payload: { sourcePlatform: "BOSS", sourceJobId: "j1" },
  });
  assert.equal(ctx.postedToPage.length, countBeforeCall, "must not post bridge request over window.postMessage");
  assert.deepEqual(structuredClone(callResult.resp), { ok: true, result: { resumes: [] } });
  assert.equal(portMessages.length, 1);
  assert.equal(portMessages[0].direction, "request");
  assert.equal(portMessages[0].nonce, secondHandshake.message.nonce);
  assert.equal(portMessages[0].action, "prepare");
});

test("advertises collectTicket capability in ping pong responses", (t) => {
  const ctx = loadContentScript();
  t.after(ctx.close);

  ctx.dispatchWindow({
    channel: "resumelens-browser-extension-v1",
    direction: "command",
    requestId: "ping-1",
    action: "ping",
  });

  const pongMsg = ctx.postedToPage.find((item) => item.message.direction === "event");
  assert.ok(pongMsg);
  assert.equal(pongMsg.message.event.type, "pong");
  assert.ok(pongMsg.message.event.capabilities.includes("collectTicket"));
});

test("keeps first pending port alive when bridge-ready arrives before first handshake-ack", async (t) => {
  const ctx = loadContentScript();
  t.after(ctx.close);

  const firstHandshake = ctx.postedToPage[0];
  const firstPort = firstHandshake.ports[0];

  // Page announces bridge-ready, triggering a second handshake before firstPort's ack arrives.
  ctx.dispatchWindow({ channel: firstHandshake.message.channel, direction: "bridge-ready" });
  assert.equal(ctx.postedToPage.length, 2);
  const secondHandshake = ctx.postedToPage[1];
  const secondPort = secondHandshake.ports[0];

  const firstPortRequests = [];
  const secondPortRequests = [];
  firstPort.onmessage = (event) => {
    firstPortRequests.push(event.data);
    if (event.data.direction === "request") {
      firstPort.postMessage({
        channel: firstHandshake.message.channel,
        direction: "response",
        requestId: event.data.requestId,
        ok: true,
        result: { matchedVia: "first-port" },
      });
    }
  };
  secondPort.onmessage = (event) => {
    secondPortRequests.push(event.data);
  };

  // Page had already locked onto firstPort and now delivers firstPort's handshake-ack.
  firstPort.postMessage({
    channel: firstHandshake.message.channel,
    direction: "handshake-ack",
    nonce: firstHandshake.message.nonce,
  });
  await new Promise((resolve) => setTimeout(resolve, 10));

  const callResult = await ctx.sendRuntimeMessage({
    type: "RESUMELENS_BRIDGE_CALL",
    action: "analyze",
    payload: { jobTitle: "Java" },
  });
  assert.deepEqual(structuredClone(callResult.resp), { ok: true, result: { matchedVia: "first-port" } });
  assert.equal(firstPortRequests.length, 1);
  assert.equal(firstPortRequests[0].nonce, firstHandshake.message.nonce);
  assert.equal(secondPortRequests.length, 0);
});

test("caps pending handshakes while keeping the earliest port reachable", async (t) => {
  const ctx = loadContentScript();
  t.after(ctx.close);

  const firstHandshake = ctx.postedToPage[0];
  for (let i = 0; i < 10; i++) {
    ctx.dispatchWindow({ channel: firstHandshake.message.channel, direction: "bridge-ready" });
  }
  assert.equal(ctx.postedToPage.length, 4);

  const firstPort = firstHandshake.ports[0];
  firstPort.onmessage = (event) => {
    if (event.data.direction === "request") {
      firstPort.postMessage({
        channel: firstHandshake.message.channel,
        direction: "response",
        requestId: event.data.requestId,
        ok: true,
        result: { ok: true },
      });
    }
  };
  firstPort.postMessage({
    channel: firstHandshake.message.channel,
    direction: "handshake-ack",
    nonce: firstHandshake.message.nonce,
  });
  await new Promise((resolve) => setTimeout(resolve, 10));

  const callResult = await ctx.sendRuntimeMessage({
    type: "RESUMELENS_BRIDGE_CALL",
    action: "prepare",
    payload: {},
  });
  assert.deepEqual(structuredClone(callResult.resp), { ok: true, result: { ok: true } });
});

test("same-page remount reconnects after authenticated port sends bridge-disconnect without page reload", async (t) => {
  const ctx = loadContentScript();
  t.after(ctx.close);

  const firstHandshake = ctx.postedToPage[0];
  const port1 = firstHandshake.ports[0];
  port1.onmessage = (event) => {
    if (event.data.direction === "request") {
      port1.postMessage({
        channel: firstHandshake.message.channel,
        direction: "response",
        requestId: event.data.requestId,
        ok: true,
        result: { generation: 1 },
      });
    }
  };
  port1.postMessage({
    channel: firstHandshake.message.channel,
    direction: "handshake-ack",
    nonce: firstHandshake.message.nonce,
  });
  await new Promise((resolve) => setTimeout(resolve, 10));

  const firstCall = await ctx.sendRuntimeMessage({
    type: "RESUMELENS_BRIDGE_CALL",
    action: "prepare",
    payload: {},
  });
  assert.deepEqual(structuredClone(firstCall.resp), { ok: true, result: { generation: 1 } });

  // Simulate ExtensionBridgeHost unmount sending authenticated bridge-disconnect before closing port1.
  port1.postMessage({
    channel: firstHandshake.message.channel,
    direction: "bridge-disconnect",
    nonce: firstHandshake.message.nonce,
  });
  port1.close();
  await new Promise((resolve) => setTimeout(resolve, 10));

  // Content script unlocks and issues a new handshake; remounted bridge also announces bridge-ready.
  const countAfterDisconnect = ctx.postedToPage.length;
  assert.equal(countAfterDisconnect >= 2, true);
  ctx.dispatchWindow({ channel: firstHandshake.message.channel, direction: "bridge-ready" });
  assert.equal(ctx.postedToPage.length, countAfterDisconnect + 1);

  const remountHandshake = ctx.postedToPage.at(-1);
  const port2 = remountHandshake.ports[0];
  const port2Requests = [];
  port2.onmessage = (event) => {
    port2Requests.push(event.data);
    if (event.data.direction === "request") {
      port2.postMessage({
        channel: remountHandshake.message.channel,
        direction: "response",
        requestId: event.data.requestId,
        ok: true,
        result: { generation: 2 },
      });
    }
  };
  port2.postMessage({
    channel: remountHandshake.message.channel,
    direction: "handshake-ack",
    nonce: remountHandshake.message.nonce,
  });
  await new Promise((resolve) => setTimeout(resolve, 10));

  const secondCall = await ctx.sendRuntimeMessage({
    type: "RESUMELENS_BRIDGE_CALL",
    action: "analyze",
    payload: { resumeId: 1 },
  });
  assert.deepEqual(structuredClone(secondCall.resp), { ok: true, result: { generation: 2 } });
  assert.equal(port2Requests.length, 1);
  assert.equal(port2Requests[0].nonce, remountHandshake.message.nonce);
});

test("remount reconnects even if bridge-ready arrives before bridge-disconnect and fails in-flight calls cleanly", async (t) => {
  const ctx = loadContentScript();
  t.after(ctx.close);

  const firstHandshake = ctx.postedToPage[0];
  const port1 = firstHandshake.ports[0];
  port1.postMessage({
    channel: firstHandshake.message.channel,
    direction: "handshake-ack",
    nonce: firstHandshake.message.nonce,
  });
  await new Promise((resolve) => setTimeout(resolve, 10));

  // Start an in-flight call on port1 that never gets a response because the page unmounts.
  const inflightCall = ctx.sendRuntimeMessage({
    type: "RESUMELENS_BRIDGE_CALL",
    action: "prepare",
    payload: {},
  });

  // New bridge mounts and posts bridge-ready BEFORE port1's bridge-disconnect arrives.
  const countBeforeReady = ctx.postedToPage.length;
  ctx.dispatchWindow({ channel: firstHandshake.message.channel, direction: "bridge-ready" });
  assert.equal(ctx.postedToPage.length, countBeforeReady, "bridge-ready is ignored while port1 is still confirmed");

  // Now authenticated port1 delivers bridge-disconnect -> fails in-flight call fast and initiates new handshake.
  port1.postMessage({
    channel: firstHandshake.message.channel,
    direction: "bridge-disconnect",
    nonce: firstHandshake.message.nonce,
  });
  port1.close();

  const inflightResp = await inflightCall;
  assert.equal(inflightResp.resp.ok, false);
  assert.match(inflightResp.resp.error, /断开/);

  assert.equal(ctx.postedToPage.length, countBeforeReady + 1);
  const remountHandshake = ctx.postedToPage.at(-1);
  const port2 = remountHandshake.ports[0];
  port2.onmessage = (event) => {
    if (event.data.direction === "request") {
      port2.postMessage({
        channel: remountHandshake.message.channel,
        direction: "response",
        requestId: event.data.requestId,
        ok: true,
        result: { recovered: true },
      });
    }
  };
  port2.postMessage({
    channel: remountHandshake.message.channel,
    direction: "handshake-ack",
    nonce: remountHandshake.message.nonce,
  });
  await new Promise((resolve) => setTimeout(resolve, 10));

  const recoveredCall = await ctx.sendRuntimeMessage({
    type: "RESUMELENS_BRIDGE_CALL",
    action: "prepare",
    payload: {},
  });
  assert.deepEqual(structuredClone(recoveredCall.resp), { ok: true, result: { recovered: true } });
});

test("spoofed window.postMessage bridge-ready or fake disconnect cannot reset or hijack an active port", async (t) => {
  const ctx = loadContentScript();
  t.after(ctx.close);

  const firstHandshake = ctx.postedToPage[0];
  const port1 = firstHandshake.ports[0];
  const requests = [];
  port1.onmessage = (event) => {
    requests.push(event.data);
    if (event.data.direction === "request") {
      port1.postMessage({
        channel: firstHandshake.message.channel,
        direction: "response",
        requestId: event.data.requestId,
        ok: true,
        result: { activePort: 1 },
      });
    }
  };
  port1.postMessage({
    channel: firstHandshake.message.channel,
    direction: "handshake-ack",
    nonce: firstHandshake.message.nonce,
  });
  await new Promise((resolve) => setTimeout(resolve, 10));

  const countAfterAck = ctx.postedToPage.length;
  // Spoofed page window messages (even if claiming bridge-disconnect with the nonce or bridge-ready)
  ctx.dispatchWindow({ channel: firstHandshake.message.channel, direction: "bridge-ready" });
  ctx.dispatchWindow({
    channel: firstHandshake.message.channel,
    direction: "bridge-disconnect",
    nonce: firstHandshake.message.nonce,
  });
  ctx.dispatchWindow({ type: "bridge-disconnect" });
  ctx.dispatchWindow({
    channel: firstHandshake.message.channel,
    direction: "handshake-ack",
    nonce: "forged-nonce-123456",
  });
  // Even a bridge-disconnect over the port itself with a mismatched nonce must be ignored.
  port1.postMessage({
    channel: firstHandshake.message.channel,
    direction: "bridge-disconnect",
    nonce: "wrong-nonce-123456",
  });
  await new Promise((resolve) => setTimeout(resolve, 10));

  assert.equal(ctx.postedToPage.length, countAfterAck);

  const callResult = await ctx.sendRuntimeMessage({
    type: "RESUMELENS_BRIDGE_CALL",
    action: "prepare",
    payload: {},
  });
  assert.deepEqual(structuredClone(callResult.resp), { ok: true, result: { activePort: 1 } });
  assert.equal(requests.length, 1);
  assert.equal(requests[0].nonce, firstHandshake.message.nonce);
});
