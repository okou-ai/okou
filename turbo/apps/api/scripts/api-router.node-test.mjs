import assert from "node:assert/strict";
import { Blob } from "node:buffer";
import { URL } from "node:url";
import { readFile } from "node:fs/promises";
import { test } from "node:test";
import { convertV4MiniflareOptions, Miniflare, Response } from "miniflare";

const config = JSON.parse(
  await readFile(new URL("../router/wrangler.json", import.meta.url), "utf8"),
);
const script = await readFile(
  new URL("../router/worker.mjs", import.meta.url),
  "utf8",
);
const header = "X-Okou-API-Route";

function setup(t) {
  const calls = [];
  const backend = (name) => {
    return (request) => {
      calls.push({ name, request });
      switch (new URL(request.url).pathname) {
        case "/api/login": {
          return new Response(null, {
            status: 302,
            headers: { Location: "/next" },
          });
        }
        case "/api/upload": {
          return new Response(request.body, { status: 503 });
        }
        default: {
          return new Response(null, { status: 204 });
        }
      }
    };
  };
  const mf = new Miniflare(
    convertV4MiniflareOptions({
      name: config.name,
      cf: false,
      telemetry: { enabled: false },
      modules: true,
      script,
      compatibilityDate: config.compatibility_date,
      compatibilityFlags: config.compatibility_flags,
      bindings: config.vars,
      outboundService: backend("vercel"),
      serviceBindings: { API: backend("worker") },
    }),
  );
  t.after(() => {
    return mf.dispose();
  });
  return async (path, expected, { session, headers, ...init } = {}) => {
    const response = await mf.dispatchFetch("https://api.okou.ai" + path, {
      ...init,
      redirect: "manual",
      duplex: "half",
      headers: {
        "X-Client-Type": "App",
        ...(session !== undefined
          ? { "X-Client-Session-Id": "test-session-" + session }
          : {}),
        ...headers,
      },
    });
    assert.equal(calls.length, 1, path);
    const { name, request } = calls.pop();
    assert.equal(name, expected, path);
    assert.equal(response.headers.get(header), expected, path);
    return { request, response };
  };
}

test("only the two Web cohorts are sampled and retain their session buckets", async (t) => {
  const call = setup(t);
  const send = {
    method: "POST",
    body: JSON.stringify({ prompt: "hello" }),
    headers: { "Content-Type": "application/json" },
  };
  // Known sessions hash below 10%, between 10 and 50%, and above 50%.
  for (const [session, indicators, chat] of [
    [1, "worker", "worker"],
    [2, "worker", "vercel"],
    [0, "vercel", "vercel"],
  ]) {
    await call("/api/indicators?includeActiveUnread=true", indicators, {
      session,
    });
    const { request } = await call("/api/chat/events", chat, {
      ...send,
      session,
    });
    assert.equal(await request.text(), send.body);
    await call("/api/v2/models", "vercel", { session });
  }
  for (const body of [
    '{"prompt":"stop","interruptsRunId":"id"}',
    '{"event":"recall"}',
    "invalid",
  ]) {
    await call("/api/chat/events", "vercel", { ...send, session: 1, body });
  }
  await call("/api/chat/events?debug=1", "vercel", { ...send, session: 1 });
  await call("/api/indicators", "vercel");
});

test("the explicit Web opt-in takes priority but leaves Lab and preflight on the origin", async (t) => {
  const call = setup(t);
  const headers = { [header]: "worker" };
  await call("/api/v2/models", "worker", { headers });
  await call("/api/indicators", "worker", { headers, session: 0 });
  await call("/api/v2/models", "vercel", { headers: { [header]: "unknown" } });
  await call("/api/v2/models", "vercel", { headers, method: "OPTIONS" });
  await call("/api/feature-switches/enabled", "vercel", { headers });
  await call("/api/feature-switches", "vercel", { headers, method: "DELETE" });
  await call("/health", "vercel", { headers });
  await call("/api/indicators", "vercel", {
    session: 1,
    headers: { ...headers, "X-Client-Type": "CLI" },
  });
  await call("/api/webhooks/run/firewall/auth", "vercel", { method: "POST" });
});

test("preserves redirects and streams failed writes exactly once on either backend", async (t) => {
  const call = setup(t);
  const { response: redirect } = await call("/api/login", "vercel");
  assert.equal(redirect.status, 302);
  assert.equal(redirect.headers.get("location"), "/next");
  for (const name of ["vercel", "worker"]) {
    const bytes = new Uint8Array([1, 0, 254, 255]);
    const { request, response } = await call("/api/upload?key=a%2Fb", name, {
      method: "PUT",
      body: new Blob([bytes]).stream(),
      headers: {
        Authorization: "Bearer test",
        Cookie: "session=test",
        ...(name === "worker" ? { [header]: name } : {}),
      },
    });
    assert.equal(request.headers.get("authorization"), "Bearer test");
    assert.equal(request.headers.get("cookie"), "session=test");
    assert.equal(request.url, "https://api.okou.ai/api/upload?key=a%2Fb");
    assert.equal(response.status, 503);
    assert.deepEqual(new Uint8Array(await response.arrayBuffer()), bytes);
  }
});
