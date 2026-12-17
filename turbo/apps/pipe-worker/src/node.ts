import { DurableObject } from "cloudflare:workers";

const PATH =
  /^\/v1\/nodes\/([a-f0-9-]{36})\/([1-9]\d{0,14})\/(host|presence|event|[\w-]{43})$/u;
const PIPE = /^[\w-]{43}$/u;
const MAX_SIGNAL = 65536;
const absent = () => {
  return new Response(null, { status: 409 });
};

function fresh(exp: string) {
  const ms = Number(exp) * 1000 - Date.now();
  return /^\d{10}$/u.test(exp) && ms > 0 && ms <= 60000;
}

// The MAC covers the exact event ciphertext too. Browser grants authorize
// only one answer stream, never host registration or event delivery.
export async function nodeRequest(
  request: Request,
  namespace: DurableObjectNamespace<NodeRendezvous>,
  key: CryptoKey | null,
  decode: (s: string) => Uint8Array<ArrayBuffer> | null,
) {
  const url = new URL(request.url);
  const [, id, , role] = PATH.exec(url.pathname) ?? [];
  const exp = url.searchParams.get("exp") ?? "";
  const sig = decode(url.searchParams.get("sig") ?? "");
  const post = role === "event";
  const socket = !post && role !== "presence";
  if (
    !id ||
    !role ||
    !key ||
    !sig ||
    !fresh(exp) ||
    request.method !== (post ? "POST" : "GET") ||
    socket !== (request.headers.get("Upgrade")?.toLowerCase() === "websocket")
  )
    return new Response(null, { status: 403 });
  if (post && Number(request.headers.get("Content-Length") ?? Infinity) > 16384)
    return new Response(null, { status: 413 });
  const body = post ? await request.clone().text() : "";
  const data = new TextEncoder().encode(
    `node-v1:${url.pathname}:${exp}:${body}`,
  );
  if (!(await crypto.subtle.verify("HMAC", key, sig, data)))
    return new Response(null, { status: 403 });
  return namespace.get(namespace.idFromName(id)).fetch(request);
}

interface Ready {
  slot: string;
  offer: string;
  until: number;
}
export class NodeRendezvous extends DurableObject<unknown> {
  constructor(ctx: DurableObjectState, env: unknown) {
    super(ctx, env);
    ctx.setWebSocketAutoResponse(
      new WebSocketRequestResponsePair("ping", "pong"),
    );
  }
  private host() {
    const active = this.ctx.storage.kv.get<string>("active");
    return active
      ? this.ctx.getWebSockets(active).find((ws) => {
          const last =
            this.ctx.getWebSocketAutoResponseTimestamp(ws)?.getTime() ??
            Number(this.ctx.getTags(ws)[2]);
          return ws.readyState === WebSocket.OPEN && Date.now() - last < 35000;
        })
      : undefined;
  }
  private clear() {
    this.ctx.storage.kv.delete("ready");
    this.ctx.storage.kv.delete("active");
    for (const ws of this.ctx.getWebSockets())
      if (ws.readyState === WebSocket.OPEN) ws.close(4001, "Node disconnected");
  }
  private claims() {
    return (
      this.ctx.storage.kv.get<{ pipe: string; expires: number }[]>("claims") ??
      []
    ).filter(({ expires }) => {
      return expires > Date.now();
    });
  }
  private async schedule() {
    let next = this.ctx.storage.kv.get<Ready>("ready")?.until ?? Infinity;
    for (const ws of this.ctx.getWebSockets("clients"))
      if (ws.readyState === WebSocket.OPEN)
        next = Math.min(next, Number(this.ctx.getTags(ws)[2]));
    for (const claim of this.claims()) next = Math.min(next, claim.expires);
    if (Number.isFinite(next)) await this.ctx.storage.setAlarm(next);
  }
  override async fetch(request: Request) {
    const url = new URL(request.url);
    const [, , gen, role] = PATH.exec(url.pathname) ?? [];
    if (!gen || !role) return absent();
    const generation = Number(gen);
    const current = this.ctx.storage.kv.get<number>("generation") ?? 0;
    if (role === "host") {
      if (generation < current) return absent();
      this.clear();
      const id = crypto.randomUUID();
      this.ctx.storage.kv.put("generation", generation);
      this.ctx.storage.kv.put("active", id);
      const { 0: client, 1: server } = new WebSocketPair();
      this.ctx.acceptWebSocket(server, ["host", id, String(Date.now())]);
      return new Response(null, { status: 101, webSocket: client });
    }
    const body = role === "event" ? await request.text() : undefined;
    const host = this.host();
    if (!host || generation !== this.ctx.storage.kv.get<number>("generation"))
      return absent();
    if (role === "presence") return new Response(null, { status: 204 });
    if (body !== undefined) {
      host.send(body);
      return new Response(null, { status: 204 });
    }
    return this.admitBrowser(
      host,
      role,
      Number(url.searchParams.get("exp")) * 1000,
    );
  }

  private async admitBrowser(host: WebSocket, role: string, until: number) {
    const claims = this.claims();
    if (
      !PIPE.test(role) ||
      claims.length >= 256 ||
      claims.some(({ pipe }) => {
        return pipe === role;
      }) ||
      this.ctx.getWebSockets("clients").length >= 128
    )
      return absent();
    const { 0: client, 1: server } = new WebSocketPair();
    this.ctx.storage.kv.put("claims", [
      ...claims,
      { pipe: role, expires: until },
    ]);
    this.ctx.acceptWebSocket(server, [
      "clients",
      role,
      String(until),
      this.ctx.getTags(host)[1] ?? "",
    ]);
    const ready = this.ctx.storage.kv.get<Ready>("ready");
    this.ctx.storage.kv.delete("ready");
    const warm = ready && ready.until > Date.now() ? ready : undefined;
    host.send(
      JSON.stringify({ type: "start", pipeId: role, slot: warm?.slot }),
    );
    if (warm) server.send(warm.offer);
    await this.schedule();
    return new Response(null, { status: 101, webSocket: client });
  }
  override async webSocketMessage(ws: WebSocket, raw: string | ArrayBuffer) {
    if (typeof raw !== "string" || raw.length > MAX_SIGNAL) {
      ws.close(1009, "Invalid signal");
      return;
    }
    const [role, id, until] = this.ctx.getTags(ws);
    const host = this.host();
    if (!host || !id || ws.readyState !== WebSocket.OPEN) return;
    if (role === "clients") {
      if (this.ctx.getTags(ws)[3] !== this.ctx.getTags(host)[1]) return;
      if (Number(until) <= Date.now()) {
        ws.close(4000, "Expired");
        return;
      }
      const count = Number(ws.deserializeAttachment() ?? 0);
      if (count >= 128) {
        ws.close(4000, "Signal limit");
        return;
      }
      ws.serializeAttachment(count + 1);
      host.send(JSON.stringify({ type: "signal", pipeId: id, frame: raw }));
      return;
    }
    if (host === ws) await this.publishOffer(host, raw);
  }
  private async publishOffer(host: WebSocket, raw: string) {
    let msg: unknown;
    try {
      msg = JSON.parse(raw);
    } catch {
      return;
    }
    if (
      !msg ||
      typeof msg !== "object" ||
      !("offer" in msg) ||
      typeof msg.offer !== "string"
    )
      return;
    if (
      "pipeId" in msg &&
      typeof msg.pipeId === "string" &&
      PIPE.test(msg.pipeId)
    ) {
      const client = this.ctx.getWebSockets(msg.pipeId)[0];
      if (client?.readyState === WebSocket.OPEN) client.send(msg.offer);
    } else if (
      "slot" in msg &&
      typeof msg.slot === "string" &&
      msg.slot.length === 36
    ) {
      this.ctx.storage.kv.put("ready", {
        slot: msg.slot,
        offer: msg.offer,
        until: Date.now() + 20000,
      });
      // Ordered behind any start frame that already claimed the previous slot.
      host.send(JSON.stringify({ type: "stored", slot: msg.slot }));
      await this.schedule();
    }
  }
  override async alarm() {
    this.ctx.storage.kv.put("claims", this.claims());
    if (
      (this.ctx.storage.kv.get<Ready>("ready")?.until ?? Infinity) <= Date.now()
    )
      this.ctx.storage.kv.delete("ready");
    for (const ws of this.ctx.getWebSockets("clients"))
      if (Number(this.ctx.getTags(ws)[2]) <= Date.now())
        ws.close(4000, "Expired");
    await this.schedule();
  }
  override async webSocketClose(ws: WebSocket) {
    const [role, id] = this.ctx.getTags(ws);
    if (role === "host" && id === this.ctx.storage.kv.get("active"))
      this.clear();
    if (ws.readyState !== WebSocket.CLOSED) ws.close();
  }
  override async webSocketError(ws: WebSocket) {
    await this.webSocketClose(ws);
  }
}
