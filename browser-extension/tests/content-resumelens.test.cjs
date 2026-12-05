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
