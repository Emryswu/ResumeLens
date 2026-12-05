import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";

import * as route from "../app/api/backend/[...path]/route.ts";
import { GET, POST } from "../app/api/backend/[...path]/route.ts";

type Handler = typeof POST;

async function proxyThrough(
  handler: Handler,
  method: string,
  headers: Record<string, string>,
  path: string[] = ["api", "auth", "refresh"],
  { base = "http://localhost:3000", trustedOrigins }: { base?: string; trustedOrigins?: string } = {},
) {
  const originalFetch = globalThis.fetch;
  const originalTrusted = process.env.TRUSTED_ORIGINS;
  const forwarded: Headers[] = [];
  globalThis.fetch = (async (_url: string | URL | Request, init?: RequestInit) => {
    forwarded.push(new Headers(init?.headers));
    return new Response("{}", { status: 200, headers: { "content-type": "application/json" } });
  }) as typeof fetch;
  if (trustedOrigins === undefined) delete process.env.TRUSTED_ORIGINS;
  else process.env.TRUSTED_ORIGINS = trustedOrigins;
  try {
    const request = new Request(`${base}/api/backend/${path.join("/")}`, {
      method,
      headers,
      body: method === "GET" ? undefined : "{}",
    });
    const response = await handler(request, { params: Promise.resolve({ path }), peer: "127.0.0.1" });
    return { response, forwarded };
  } finally {
    globalThis.fetch = originalFetch;
    if (originalTrusted === undefined) delete process.env.TRUSTED_ORIGINS;
    else process.env.TRUSTED_ORIGINS = originalTrusted;
  }
}

// refresh cookie 由浏览器自动携带。SameSite=Lax 按「站点」判断，兄弟子域发起的 POST
// 仍会带上它，所以写请求必须同源，同站也不行。
for (const site of ["cross-site", "same-site"]) {
  test(`backend proxy blocks a ${site} write before it reaches the backend`, async () => {
    const { response, forwarded } = await proxyThrough(POST, "POST", {
      cookie: "jd-rag-refresh=victim",
      "sec-fetch-site": site,
      origin: "https://sibling.example.com",
    });

    assert.equal(response.status, 403);
    assert.equal((await response.json()).code, "CROSS_SITE_REQUEST_BLOCKED");
    assert.equal(forwarded.length, 0);
  });
}

test("backend proxy falls back to Origin when the browser sends no fetch metadata", async () => {
  const foreign = await proxyThrough(POST, "POST", { origin: "https://evil.example.com" });
  assert.equal(foreign.response.status, 403);
  assert.equal(foreign.forwarded.length, 0);

  const opaque = await proxyThrough(POST, "POST", { origin: "null" });
  assert.equal(opaque.response.status, 403);
  assert.equal(opaque.forwarded.length, 0);

  const own = await proxyThrough(POST, "POST", { origin: "http://localhost:3000" });
  assert.equal(own.response.status, 200);
  assert.equal(own.forwarded.length, 1);
});

test("backend proxy forwards same-origin writes with their fetch metadata", async () => {
  const { response, forwarded } = await proxyThrough(POST, "POST", {
    "sec-fetch-site": "same-origin",
    origin: "http://localhost:3000",
  });

  assert.equal(response.status, 200);
  assert.equal(forwarded.length, 1);
  // 后端还有第二道同样的校验，前提是 BFF 把浏览器给的值原样带过去。
  assert.equal(forwarded[0].get("sec-fetch-site"), "same-origin");
  assert.equal(forwarded[0].get("origin"), "http://localhost:3000");
});

test("backend proxy leaves reads and non-browser clients alone", async () => {
  const crossSiteRead = await proxyThrough(GET, "GET", { "sec-fetch-site": "cross-site" }, ["api", "resumes"]);
  assert.equal(crossSiteRead.response.status, 200);
  assert.equal(crossSiteRead.forwarded.length, 1);

  const script = await proxyThrough(POST, "POST", {}, ["api", "auth", "login"]);
  assert.equal(script.response.status, 200);
  assert.equal(script.forwarded.length, 1);
});

test("backend proxy compares the full origin, so a scheme change is not same-origin", async () => {
  const downgraded = await proxyThrough(POST, "POST", { origin: "http://app.example.com" }, undefined, {
    base: "https://app.example.com",
  });
  assert.equal(downgraded.response.status, 403);
  assert.equal(downgraded.forwarded.length, 0);

  const otherPort = await proxyThrough(POST, "POST", { origin: "http://localhost:8081" });
  assert.equal(otherPort.response.status, 403);
  assert.equal(otherPort.forwarded.length, 0);
});

test("behind a reverse proxy TRUSTED_ORIGINS names the public origin instead of the request URL", async () => {
  // TLS 在反向代理上终止，BFF 看到的是内网 http 地址，浏览器的 Origin 是对外的 https。
  const options = { base: "http://127.0.0.1:3000", trustedOrigins: "https://resume.example.com" };

  const publicPage = await proxyThrough(POST, "POST", { origin: "https://resume.example.com" }, undefined, options);
  assert.equal(publicPage.response.status, 200);
  assert.equal(publicPage.forwarded.length, 1);

  // 配置后只认配置：内网地址本身不再被当成可信来源。
  const internal = await proxyThrough(POST, "POST", { origin: "http://127.0.0.1:3000" }, undefined, options);
  assert.equal(internal.response.status, 403);
  assert.equal(internal.forwarded.length, 0);
});

test("every method the proxy guards is also exported, so the page can send it", () => {
  // 少导出一个方法时，浏览器发出的请求在 BFF 就被 405 挡掉，到不了后端。
  const source = readFileSync(new URL("../app/api/backend/[...path]/route.ts", import.meta.url), "utf8");
  const guarded = [...(source.match(/UNSAFE_METHODS = new Set\(\[([^\]]*)\]\)/)?.[1].matchAll(/"([A-Z]+)"/g) ?? [])].map((match) => match[1]);
  assert.ok(guarded.includes("PATCH"), "the CSRF guard lists PATCH");
  for (const method of ["GET", ...guarded]) {
    assert.equal(typeof (route as Record<string, unknown>)[method], "function", `route.ts must export ${method}`);
  }
});

for (const segment of ["..", "%2e%2E", "%252e%252e", "..%2f..", "..\\\\..", "x;id=1"]) {
  test(`rejects unsafe upstream segment ${segment} before fetch`, async () => {
    const { response, forwarded } = await proxyThrough(GET, "GET", {}, ["api", segment, "actuator", "prometheus"]);
    assert.equal(response.status, 404);
    assert.equal(forwarded.length, 0);
  });
}

test("only exposes health under actuator", async () => {
  const denied = await proxyThrough(GET, "GET", {}, ["actuator", "prometheus"]);
  assert.equal(denied.response.status, 404);
  assert.equal(denied.forwarded.length, 0);
  assert.equal((await proxyThrough(GET, "GET", {}, ["actuator", "health"])).response.status, 200);
});

for (const declared of [true, false]) {
  test(`rejects an oversized ${declared ? "declared" : "streamed"} login before fetch`, async (t) => {
    const fetch = t.mock.method(globalThis, "fetch", () => new Response("{}"));
    let cancelled = false;
    let chunks = 0;
    const stream = new ReadableStream({
      pull(controller) {
        if (++chunks > 4) controller.close();
        else controller.enqueue(new Uint8Array(512 * 1024));
      },
      cancel() { cancelled = true; },
    });
    const request = new Request("http://localhost/api/backend/api/auth/login", {
      method: "POST", body: stream, duplex: "half",
      headers: declared ? { "content-length": String(2 * 1024 * 1024) } : {},
    } as RequestInit);
    const response = await POST(request, { params: Promise.resolve({ path: ["api", "auth", "login"] }), peer: "127.0.0.1" });
    assert.equal(response.status, 413);
    assert.equal(fetch.mock.callCount(), 0);
    if (declared) assert.ok(chunks <= 1);
    else assert.equal(cancelled, true);
  });
}

test("forwards request abort signal to upstream fetch and maps abort to 499", async () => {
  const originalFetch = globalThis.fetch;
  const controller = new AbortController();
  let observedSignal: AbortSignal | undefined;
  globalThis.fetch = ((_url: string | URL | Request, init?: RequestInit) => {
    observedSignal = init?.signal ?? undefined;
    return new Promise((_resolve, reject) => {
      observedSignal?.addEventListener("abort", () => {
        const err = new Error("aborted");
        err.name = "AbortError";
        reject(err);
      });
      controller.abort();
    });
  }) as typeof fetch;
  try {
    const request = new Request("http://localhost:3000/api/backend/api/agent/chat", {
      method: "POST",
      headers: { "sec-fetch-site": "same-origin", origin: "http://localhost:3000" },
      body: "{}",
      signal: controller.signal,
    });
    const response = await POST(request, { params: Promise.resolve({ path: ["api", "agent", "chat"] }), peer: "127.0.0.1" });
    assert.equal(observedSignal?.aborted, true);
    assert.equal(response.status, 499);
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("rewrites and preserves multiple set-cookie headers via getSetCookie", async () => {
  const originalFetch = globalThis.fetch;
  globalThis.fetch = (async () => {
    const headers = new Headers();
    headers.append("set-cookie", "jd-rag-refresh=abc; Path=/api/auth; HttpOnly; SameSite=Lax");
    headers.append("set-cookie", "jd-rag-csrf=xyz; Expires=Thu, 01 Jan 2099 00:00:00 GMT; Path=/api/auth");
    return new Response("{}", { status: 200, headers });
  }) as typeof fetch;
  try {
    const request = new Request("https://resume.example.com/api/backend/api/auth/login", {
      method: "POST",
      headers: { "sec-fetch-site": "same-origin", origin: "https://resume.example.com" },
      body: "{}",
    });
    const response = await POST(request, { params: Promise.resolve({ path: ["api", "auth", "login"] }), peer: "127.0.0.1" });
    assert.equal(response.status, 200);
    const cookies = response.headers.getSetCookie();
    assert.equal(cookies.length, 2);
    assert.match(cookies[0], /Path=\/api\/backend\/api\/auth/);
    assert.match(cookies[0], /; Secure$/);
    assert.match(cookies[1], /Expires=Thu, 01 Jan 2099 00:00:00 GMT/);
    assert.match(cookies[1], /Path=\/api\/backend\/api\/auth/);
    assert.match(cookies[1], /; Secure$/);
  } finally {
    globalThis.fetch = originalFetch;
  }
});

test("cross-site POST to collect-tickets/verify is forwarded with cookie and authorization stripped", async () => {
  for (const site of ["cross-site", "same-site"]) {
    const { response, forwarded } = await proxyThrough(
      POST,
      "POST",
      {
        cookie: "jd-rag-refresh=victim",
        authorization: "Bearer victim-secret-token",
        "content-type": "application/json",
        "sec-fetch-site": site,
        origin: "chrome-extension://abcdefghijklmnop",
      },
      ["api", "browser-extension", "collect-tickets", "verify"],
    );

    assert.equal(response.status, 200);
    assert.equal(forwarded.length, 1);
    assert.equal(forwarded[0].get("cookie"), null);
    assert.equal(forwarded[0].get("authorization"), null);
    assert.equal(forwarded[0].get("content-type"), "application/json");
  }
});

test("cross-site protection remains enforced for non-POST methods on verify and all other POST routes", async () => {
  const otherRoute = await proxyThrough(
    POST,
    "POST",
    {
      cookie: "jd-rag-refresh=victim",
      "sec-fetch-site": "cross-site",
      origin: "https://evil.example.com",
    },
    ["api", "browser-extension", "analyze"],
  );
  assert.equal(otherRoute.response.status, 403);
  assert.equal((await otherRoute.response.json()).code, "CROSS_SITE_REQUEST_BLOCKED");
  assert.equal(otherRoute.forwarded.length, 0);

  const nonPostVerify = await proxyThrough(
    route.PUT,
    "PUT",
    {
      cookie: "jd-rag-refresh=victim",
      "sec-fetch-site": "cross-site",
      origin: "https://evil.example.com",
    },
    ["api", "browser-extension", "collect-tickets", "verify"],
  );
  assert.equal(nonPostVerify.response.status, 403);
  assert.equal((await nonPostVerify.response.json()).code, "CROSS_SITE_REQUEST_BLOCKED");
  assert.equal(nonPostVerify.forwarded.length, 0);

  // Same-origin non-verify requests keep their session credentials intact.
  const normal = await proxyThrough(
    POST,
    "POST",
    {
      cookie: "jd-rag-refresh=legit",
      authorization: "Bearer legit-token",
      "sec-fetch-site": "same-origin",
      origin: "http://localhost:3000",
    },
    ["api", "auth", "refresh"],
  );
  assert.equal(normal.response.status, 200);
  assert.equal(normal.forwarded[0].get("cookie"), "jd-rag-refresh=legit");
  assert.equal(normal.forwarded[0].get("authorization"), "Bearer legit-token");
});

test("backend proxy strips spoofed x-forwarded-* and forwarded proxy headers before forwarding", async () => {
  const spoofedHeaders = {
    "sec-fetch-site": "same-origin",
    origin: "http://localhost:3000",
    "x-forwarded-proto": "https",
    "x-forwarded-host": "evil.example.com",
    "x-forwarded-port": "443",
    "x-forwarded-prefix": "/internal",
    forwarded: "for=198.51.100.7;host=evil.example.com;proto=https",
    "x-forwarded-for": "198.51.100.8",
    "x-real-ip": "198.51.100.9",
    "cf-connecting-ip": "198.51.100.10",
    "x-vercel-forwarded-for": "198.51.100.11",
    "x-bff-client-ip": "198.51.100.12",
  };

  for (const [handler, method, path] of [
    [GET, "GET", ["api", "resumes"]],
    [POST, "POST", ["api", "auth", "login"]],
  ] as const) {
    const { response, forwarded } = await proxyThrough(handler, method, spoofedHeaders, [...path]);
    assert.equal(response.status, 200);
    assert.equal(forwarded.length, 1);
    for (const name of [
      "x-forwarded-proto",
      "x-forwarded-host",
      "x-forwarded-port",
      "x-forwarded-prefix",
      "forwarded",
      "x-forwarded-for",
      "x-real-ip",
      "cf-connecting-ip",
      "x-vercel-forwarded-for",
    ]) {
      assert.equal(forwarded[0].has(name), false, `${name} must be stripped`);
    }
    assert.equal(forwarded[0].get("x-bff-client-ip"), "127.0.0.1");
    assert.equal(forwarded[0].get("origin"), "http://localhost:3000");
  }
});

test("spoofed x-forwarded-proto, x-forwarded-host, and forwarded headers cannot bypass CSRF origin checks", async () => {
  const { response, forwarded } = await proxyThrough(
    POST,
    "POST",
    {
      origin: "http://app.example.com",
      "x-forwarded-proto": "http",
      "x-forwarded-host": "app.example.com",
      forwarded: "proto=http;host=app.example.com",
    },
    ["api", "auth", "refresh"],
    { base: "https://app.example.com" },
  );
  assert.equal(response.status, 403);
  assert.equal((await response.json()).code, "CROSS_SITE_REQUEST_BLOCKED");
  assert.equal(forwarded.length, 0);
});
