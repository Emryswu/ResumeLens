(function installResumeLensBridgeContentScript() {
  "use strict";
  if (globalThis.__resumeLensBridgeContentInstalled) return;
  globalThis.__resumeLensBridgeContentInstalled = true;

  const CHANNEL = "resumelens-browser-extension-v1";
  const MAX_PENDING_HANDSHAKES = 4;
  let bridgeNonce = "";
  let bridgePort = null;
  let handshakeConfirmed = false;
  const pendingHandshakes = new Map();
  const pendingCalls = new Map();

  function disconnectActiveBridge(port) {
    if (!handshakeConfirmed || port !== bridgePort) return;
    handshakeConfirmed = false;
    bridgeNonce = "";
    bridgePort = null;
    port.onmessage = null;
    port.close?.();
    for (const settle of [...pendingCalls.values()]) {
      settle({ ok: false, error: "ResumeLens 网页桥接连接已断开，请重试" });
    }
    pendingCalls.clear();
    window.addEventListener("message", onBridgeReady);
    initiateHandshake();
  }

  function onBridgePortMessage(nonce, port, event) {
    const data = event.data;
    if (!data || data.channel !== CHANNEL) return;
    if (data.direction === "handshake-ack" && data.nonce === nonce) {
      if (handshakeConfirmed) return;
      handshakeConfirmed = true;
      bridgeNonce = nonce;
      bridgePort = port;
      window.removeEventListener("message", onBridgeReady);
      for (const [otherNonce, otherPort] of pendingHandshakes.entries()) {
        if (otherNonce !== nonce) {
          otherPort.onmessage = null;
          otherPort.close?.();
        }
      }
      pendingHandshakes.clear();
      return;
    }
    if (!handshakeConfirmed || port !== bridgePort) return;
    if (data.direction === "bridge-disconnect" && data.nonce === bridgeNonce) {
      disconnectActiveBridge(port);
      return;
    }
    if (data.direction !== "response" || typeof data.requestId !== "string") return;
    const settle = pendingCalls.get(data.requestId);
    if (!settle) return;
    pendingCalls.delete(data.requestId);
    settle(data.ok ? { ok: true, result: data.result } : { ok: false, error: data.error });
  }

  function initiateHandshake() {
    if (handshakeConfirmed || pendingHandshakes.size >= MAX_PENDING_HANDSHAKES) return;
    const nonce = requestIdentifier();
    const channel = new MessageChannel();
    const port = channel.port1;
    pendingHandshakes.set(nonce, port);
    port.onmessage = (event) => onBridgePortMessage(nonce, port, event);
    window.postMessage(
      { channel: CHANNEL, direction: "handshake", nonce },
      window.location.origin,
      [channel.port2],
    );
  }

  function onBridgeReady(event) {
    if (handshakeConfirmed) return;
    if (event.source !== window || event.origin !== window.location.origin) return;
    const data = event.data;
    if (!data || data.channel !== CHANNEL || data.direction !== "bridge-ready") return;
    initiateHandshake();
  }

  window.addEventListener("message", onBridgeReady);
  initiateHandshake();

  chrome.runtime.onMessage.addListener((message, _sender, sendResponse) => {
    if (!message || message.type !== "RESUMELENS_BRIDGE_CALL") return false;
    if (!handshakeConfirmed || !bridgePort) {
      sendResponse({ ok: false, error: "ResumeLens 网页桥接尚未完成握手，请刷新 ResumeLens 网页后重试" });
      return false;
    }

    const requestId = requestIdentifier();
    let settled = false;

    const finish = (response) => {
      if (settled) return;
      settled = true;
      pendingCalls.delete(requestId);
      window.clearTimeout(timer);
      sendResponse(response);
    };
    const timer = window.setTimeout(() => {
      finish({ ok: false, error: "ResumeLens 网页桥接超时，请刷新网页后重试" });
    }, 30_000);

    pendingCalls.set(requestId, finish);
    try {
      bridgePort.postMessage({
        channel: CHANNEL,
        direction: "request",
        nonce: bridgeNonce,
        requestId,
        action: message.action,
        payload: message.payload,
      });
    } catch {
      finish({ ok: false, error: "ResumeLens 网页桥接连接已断开，请刷新网页后重试" });
    }
    return true;
  });

  // Commands from the page (the assistant asking for a BOSS search) go to the service worker
  // over a port; every event the worker sends comes back as a window message.
  const relayModule = globalThis.ResumeLensCommandRelay;
  if (relayModule) {
    const relay = relayModule.create({
      connect: () => chrome.runtime.connect({ name: relayModule.PORT_NAME }),
      postToPage: (requestId, event) => {
        window.postMessage({ channel: CHANNEL, direction: "event", requestId, event }, window.location.origin);
      },
      version: chrome.runtime.getManifest().version,
      capabilities: ["collectBossJobs", "verifyBossJob", "listApiCapture", "dailyPageLimit", "experienceFilter", "sharedPageBudget", "collectTicket"],
    });
    window.addEventListener("message", (event) => {
      if (event.source !== window || event.origin !== window.location.origin) return;
      const data = event.data;
      if (!data || data.channel !== CHANNEL || data.direction !== "command") return;
      if (typeof data.requestId !== "string" || !data.requestId || data.requestId.length > 100) return;
      if (!relayModule.isAction(data.action)) return;
      relay.handle({ requestId: data.requestId, action: data.action, payload: data.payload });
    });
  }

  function requestIdentifier() {
    if (globalThis.crypto && typeof globalThis.crypto.randomUUID === "function") {
      return globalThis.crypto.randomUUID();
    }
    if (globalThis.crypto && typeof globalThis.crypto.getRandomValues === "function") {
      const bytes = new Uint8Array(16);
      globalThis.crypto.getRandomValues(bytes);
      return Array.from(bytes, (byte) => byte.toString(16).padStart(2, "0")).join("");
    }
    return `${Date.now()}-${Math.random().toString(16).slice(2)}-${Math.random().toString(16).slice(2)}`;
  }
})();
