const ROUTE_HEADER = "X-Okou-API-Route";
const MAX_INSPECTION_BYTES = 4.5 * 1024 * 1024;

// The send contract shares its path with recall and interrupt. Read only
// sampled JSON, preserving the original stream and never logging the body.
async function isMessageSend(request) {
  if (
    !request.body ||
    request.headers
      .get("Content-Type")
      ?.split(";", 1)[0]
      .trim()
      .toLowerCase() !== "application/json" ||
    Number(request.headers.get("Content-Length")) > MAX_INSPECTION_BYTES ||
    (request.headers.get("Content-Encoding") || "identity") !== "identity"
  ) {
    return false;
  }

  // Bound streamed bodies even when Content-Length is absent.
  const reader = request.clone().body.getReader();
  const decoder = new globalThis.TextDecoder();
  let size = 0;
  let text = "";
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) {
        break;
      }
      size += value.byteLength;
      if (size > MAX_INSPECTION_BYTES) {
        // The other branch is forwarded below. Waiting for it here can deadlock.
        void reader.cancel();
        return false;
      }
      text += decoder.decode(value, { stream: true });
    }
  } finally {
    reader.releaseLock();
  }
  try {
    const body = JSON.parse(text + decoder.decode());
    return (
      typeof body?.prompt === "string" &&
      body.prompt.length > 0 &&
      body.interruptsRunId === undefined
    );
  } catch (error) {
    if (error instanceof SyntaxError) {
      return false;
    }
    throw error;
  }
}

// Session allocation is only a routing hint. Both origins authenticate callers.
async function useApiWorker(request, url, env) {
  if (
    !env.API ||
    url.protocol !== "https:" ||
    request.method === "OPTIONS" ||
    request.headers.get("X-Client-Type") !== "App"
  ) {
    return false;
  }

  // Lab can opt the Web client into any API call. Its control requests
  // stay on the origin so the user can turn this off during an incident.
  if (
    request.headers.get(ROUTE_HEADER) === "worker" &&
    url.pathname.startsWith("/api/") &&
    !/^\/api\/feature-switches(?:\/|$)/.test(url.pathname)
  ) {
    return true;
  }

  const indicators =
    request.method === "GET" && url.pathname === "/api/indicators";
  const chat =
    request.method === "POST" &&
    url.pathname === "/api/chat/events" &&
    !url.search;
  if (!indicators && !chat) {
    return false;
  }
  const percent = indicators
    ? env.INDICATORS_CF_PERCENT
    : env.CHAT_SEND_CF_PERCENT;
  if (typeof percent !== "string" || !/^(?:[1-9][0-9]?|100)$/.test(percent)) {
    return false;
  }

  const session = request.headers.get("X-Client-Session-Id");
  if (!session || session.length > 128) {
    return false;
  }
  const key = new globalThis.TextEncoder().encode(
    "okou-api-router:v1:" + session,
  );
  const digest = await globalThis.crypto.subtle.digest("SHA-256", key);
  const fraction = new DataView(digest).getUint32(0) / 2 ** 32;
  if (fraction * 100 >= Number(percent)) {
    return false;
  }
  return indicators || isMessageSend(request);
}

export default {
  async fetch(request, env) {
    const url = new globalThis.URL(request.url);
    if (url.hostname !== "api.okou.ai") {
      return new globalThis.Response(null, { status: 404 });
    }
    // A same-zone route goes straight to the DNS origin via global fetch.
    // Select once, before sending. Never replay a request on the other backend.
    const useWorker = await useApiWorker(request, url, env);
    const upstream = useWorker
      ? await env.API.fetch(request)
      : await globalThis.fetch(request);
    if (upstream.webSocket) {
      return upstream;
    }
    const response = new globalThis.Response(upstream.body, upstream);
    response.headers.set(ROUTE_HEADER, useWorker ? "worker" : "vercel");
    return response;
  },
};
