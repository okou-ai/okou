import { DurableObject } from "cloudflare:workers";

// Rendezvous relay for `okou pipe`: a sandbox (client) and a user's computer
// (host) each dial out to the same unguessable pipe ID, and this Worker pairs
// one socket per role and forwards binary messages verbatim. Admission is
// authenticated at the Worker edge before reaching Durable Objects via an
// HMAC-SHA256 presigned grant (`?exp=<unixSeconds>&sig=<base64url>`) minted by
// the Okou API using the `okou-pipe-signing-v1` HKDF subkey; the pipe ID itself
// remains a 256-bit capability secret delivered only through Desktop Shell, and
// the host enforces what a stream may access.
//
// Peers own reliability: every data frame is sequenced and kept until the
// other side acknowledges it, so a peer whose connection drops reconnects to
// the same pipe and replays what was lost. The relay therefore treats every
// socket close as a drop: it keeps the surviving side open while the other
// side reconnects, drops frames that have no peer to go to, and announces
// every (re)pairing so both sides resume. A pipe ends only when a peer sends
// an explicit close message, never because of a close code that a proxy may
// have rewritten.
//
// Text messages are relay control: "ping" is answered with "pong";
// {"type":"close","reason"} from a peer ends the pipe; the relay sends
// {"type":"paired"} on every pairing and {"type":"closed","reason"} before it
// closes a socket for good.

interface Env {
  readonly PIPE_RENDEZVOUS: DurableObjectNamespace<PipeRendezvous>;
  /** Dedicated 256-bit HMAC-SHA256 signing subkey, encoded as 64 hex digits. */
  readonly PIPE_SIGNING_SECRET?: string;
}

type Role = "client" | "host";

// base64url without padding of 32 random bytes.
const PIPE_PATH = /^\/v1\/pipes\/([A-Za-z0-9_-]{43})$/;
const PIPE_EXP_PATTERN = /^[1-9]\d{0,11}$/;
const PIPE_SIG_PATTERN = /^[A-Za-z0-9_-]{43}$/;
const PIPE_SECRET_PATTERN = /^[0-9a-f]{64}$/i;

// The host is woken through Desktop Shell after the client connects; allow
// for queueing, Desktop claim latency, and Node startup on the host.
const PAIR_TIMEOUT_MS = 90_000;
// How long the surviving side waits for a dropped peer to reconnect.
const PEER_RECONNECT_GRACE_MS = 90_000;
// A Run lasts at most two hours; close forgotten pipes after that.
const MAX_PIPE_LIFETIME_MS = 3 * 60 * 60 * 1000;
const MAX_PIPE_GRANT_TTL_SECONDS = MAX_PIPE_LIFETIME_MS / 1000;
const MAX_CLOCK_SKEW_SECONDS = 5 * 60;
const EXPIRES_AT_KEY = "expiresAt";

const PAIRED_MESSAGE = JSON.stringify({ type: "paired" });

const CLOSE_EXPIRED = 4408;
const CLOSE_REPLACED = 4409;
const CLOSE_PEER_GONE = 4410;
const MAX_CLOSE_REASON_BYTES = 123;
const UTF8_ENCODER = new TextEncoder();

function truncateCloseReason(reason: string): string {
  if (UTF8_ENCODER.encode(reason).byteLength <= MAX_CLOSE_REASON_BYTES) {
    return reason;
  }
  let result = "";
  let bytes = 0;
  for (const char of reason) {
    const charBytes = UTF8_ENCODER.encode(char).byteLength;
    if (bytes + charBytes > MAX_CLOSE_REASON_BYTES) break;
    result += char;
    bytes += charBytes;
  }
  return result;
}

/** Parses a peer's explicit close request. */
function parseCloseRequest(message: string): string | null {
  let parsed: unknown;
  try {
    parsed = JSON.parse(message);
  } catch {
    return null;
  }
  if (typeof parsed !== "object" || parsed === null) return null;
  const record = parsed as Record<string, unknown>;
  if (record.type !== "close") return null;
  return typeof record.reason === "string" && record.reason
    ? record.reason
    : "Pipe closed";
}

function parseRole(value: string | null): Role | null {
  return value === "client" || value === "host" ? value : null;
}

function peerRole(role: Role): Role {
  return role === "client" ? "host" : "client";
}

export class PipeRendezvous extends DurableObject<Env> {
  constructor(ctx: DurableObjectState, env: Env) {
    super(ctx, env);
    // Liveness probes from both peers are answered without waking the
    // object, so idle pipes stay hibernated.
    ctx.setWebSocketAutoResponse(
      new WebSocketRequestResponsePair("ping", "pong"),
    );
  }

  override async fetch(request: Request): Promise<Response> {
    const requestUrl = new URL(request.url);
    const role = parseRole(singleSearchParam(requestUrl, "role"));
    if (!role) {
      return new Response("Invalid role", { status: 400 });
    }
    const expRaw = singleSearchParam(requestUrl, "exp");
    const grantExp =
      expRaw && PIPE_EXP_PATTERN.test(expRaw) ? Number(expRaw) : Number.NaN;
    const maxExpiresAt =
      Number.isSafeInteger(grantExp) && grantExp > 0
        ? Math.min(Date.now() + MAX_PIPE_LIFETIME_MS, grantExp * 1000)
        : Date.now() + MAX_PIPE_LIFETIME_MS;

    // A reconnecting peer replaces a socket that may not have noticed the
    // drop yet.
    for (const previous of this.ctx.getWebSockets(role)) {
      closeWithNotice(
        previous,
        CLOSE_REPLACED,
        "Replaced by a newer connection",
      );
    }

    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair) as [WebSocket, WebSocket];
    this.ctx.acceptWebSocket(server, [role]);

    let expiresAt = await this.ctx.storage.get<number>(EXPIRES_AT_KEY);
    const peer = this.current(peerRole(role));
    if (peer) {
      if (expiresAt === undefined) {
        expiresAt = maxExpiresAt;
        await this.ctx.storage.put(EXPIRES_AT_KEY, expiresAt);
      }
      await this.ctx.storage.setAlarm(expiresAt);
      const livePeer = this.current(peerRole(role));
      if (livePeer) {
        server.send(PAIRED_MESSAGE);
        try {
          livePeer.send(PAIRED_MESSAGE);
        } catch {
          // Peer closed concurrently; webSocketClose schedules reconnect grace.
        }
      } else {
        await this.ctx.storage.setAlarm(
          Math.min(expiresAt, Date.now() + PEER_RECONNECT_GRACE_MS),
        );
      }
    } else {
      await this.ctx.storage.setAlarm(
        expiresAt === undefined
          ? Math.min(maxExpiresAt, Date.now() + PAIR_TIMEOUT_MS)
          : Math.min(expiresAt, Date.now() + PEER_RECONNECT_GRACE_MS),
      );
    }

    return new Response(null, { status: 101, webSocket: client });
  }

  override async webSocketMessage(
    ws: WebSocket,
    message: string | ArrayBuffer,
  ): Promise<void> {
    const role = this.roleOf(ws);
    if (!role || this.current(role) !== ws) return;
    if (typeof message === "string") {
      const reason = parseCloseRequest(message);
      if (reason !== null) await this.shutdown(1000, reason);
      return;
    }
    // Without a peer the frame is dropped; the sender replays every frame
    // its peer has not acknowledged once the peer reconnects.
    this.current(peerRole(role))?.send(message);
  }

  override async webSocketClose(
    ws: WebSocket,
    code: number,
    reason: string,
  ): Promise<void> {
    // Complete the closing handshake; reserved codes cannot be echoed.
    closeQuietly(
      ws,
      code === 1000 || (code >= 3000 && code <= 4999) ? code : 1000,
      reason,
    );
    await this.onDisconnect(ws);
  }

  override async webSocketError(ws: WebSocket): Promise<void> {
    await this.onDisconnect(ws);
  }

  override async alarm(): Promise<void> {
    const expiresAt = await this.ctx.storage.get<number>(EXPIRES_AT_KEY);
    if (expiresAt !== undefined && Date.now() >= expiresAt) {
      await this.shutdown(CLOSE_EXPIRED, "Pipe expired");
      return;
    }
    if (
      expiresAt !== undefined &&
      this.current("client") &&
      this.current("host")
    ) {
      // Both sides reconnected before an earlier grace period ended.
      await this.ctx.storage.setAlarm(expiresAt);
      return;
    }
    await this.shutdown(
      expiresAt === undefined ? CLOSE_EXPIRED : CLOSE_PEER_GONE,
      expiresAt === undefined
        ? "The other end of the pipe did not connect"
        : "The other end of the pipe did not reconnect",
    );
  }

  /** Gives a dropped side time to reconnect before ending the pipe. */
  private async onDisconnect(ws: WebSocket): Promise<void> {
    const role = this.roleOf(ws);
    // Ignore sockets that a reconnect already replaced.
    if (!role || this.current(role, ws)) return;
    const expiresAt = await this.ctx.storage.get<number>(EXPIRES_AT_KEY);
    // After shutdown() clears storage, or when an unpaired peer leaves with no
    // surviving peer, no open socket remains and no alarm is needed.
    if (expiresAt === undefined && !this.current(peerRole(role), ws)) {
      await this.ctx.storage.deleteAlarm();
      return;
    }
    await this.ctx.storage.setAlarm(
      Math.min(
        expiresAt ?? Number.POSITIVE_INFINITY,
        Date.now() +
          (expiresAt === undefined ? PAIR_TIMEOUT_MS : PEER_RECONNECT_GRACE_MS),
      ),
    );
  }

  private roleOf(ws: WebSocket): Role | null {
    return parseRole(this.ctx.getTags(ws)[0] ?? null);
  }

  /** The open socket for a role, ignoring `except` while it disconnects. */
  private current(role: Role, except?: WebSocket): WebSocket | undefined {
    return this.ctx.getWebSockets(role).find((ws) => {
      return ws !== except && ws.readyState === WebSocket.OPEN;
    });
  }

  private async shutdown(code: number, reason: string): Promise<void> {
    for (const ws of this.ctx.getWebSockets()) {
      closeWithNotice(ws, code, reason);
    }
    await this.ctx.storage.deleteAlarm();
    await this.ctx.storage.deleteAll();
  }
}

/**
 * Ends a socket for good. Peers act on the message rather than the close
 * code, which proxies may rewrite and which can take a while to arrive.
 */
function closeWithNotice(ws: WebSocket, code: number, reason: string): void {
  try {
    ws.send(JSON.stringify({ type: "closed", reason }));
  } catch {
    // Already closing.
  }
  closeQuietly(ws, code, reason);
}

function closeQuietly(ws: WebSocket, code: number, reason: string): void {
  try {
    ws.close(code, truncateCloseReason(reason));
  } catch {
    // Already closing; nothing else owns this socket.
  }
}

let cachedSigningKey: {
  readonly secret: string;
  readonly key: CryptoKey;
} | null = null;

function bytesFromHex(hex: string): Uint8Array<ArrayBuffer> {
  const bytes = new Uint8Array(hex.length / 2);
  for (let index = 0; index < bytes.length; index += 1) {
    bytes[index] = Number.parseInt(hex.slice(index * 2, index * 2 + 2), 16);
  }
  return bytes;
}

function bytesFromBase64Url(value: string): Uint8Array<ArrayBuffer> | null {
  if (!PIPE_SIG_PATTERN.test(value)) return null;
  const binary = atob(`${value.replaceAll("-", "+").replaceAll("_", "/")}=`);
  if (binary.length !== 32) return null;
  const canonical = btoa(binary)
    .replaceAll("+", "-")
    .replaceAll("/", "_")
    .replaceAll("=", "");
  if (canonical !== value) return null;
  const bytes = new Uint8Array(32);
  for (let index = 0; index < 32; index += 1) {
    bytes[index] = binary.charCodeAt(index);
  }
  return bytes;
}

function singleSearchParam(url: URL, name: string): string | null {
  const values = url.searchParams.getAll(name);
  return values.length === 1 ? (values[0] ?? null) : null;
}

async function getSigningKey(
  secret: string | undefined,
): Promise<CryptoKey | null> {
  if (!secret || !PIPE_SECRET_PATTERN.test(secret)) {
    return null;
  }
  if (cachedSigningKey?.secret === secret) {
    return cachedSigningKey.key;
  }
  const key = await crypto.subtle.importKey(
    "raw",
    bytesFromHex(secret),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["verify"],
  );
  cachedSigningKey = { secret, key };
  return key;
}

async function verifyPipeGrant(
  pipeId: string,
  url: URL,
  env: Env,
): Promise<boolean> {
  const key = await getSigningKey(env.PIPE_SIGNING_SECRET);
  if (!key) return false;
  const expRaw = singleSearchParam(url, "exp");
  const sigRaw = singleSearchParam(url, "sig");
  if (!expRaw || !sigRaw || !PIPE_EXP_PATTERN.test(expRaw)) {
    return false;
  }
  const exp = Number(expRaw);
  const nowSeconds = Math.floor(Date.now() / 1000);
  if (
    !Number.isSafeInteger(exp) ||
    exp <= nowSeconds ||
    exp > nowSeconds + MAX_PIPE_GRANT_TTL_SECONDS + MAX_CLOCK_SKEW_SECONDS
  ) {
    return false;
  }
  const signature = bytesFromBase64Url(sigRaw);
  if (!signature) return false;
  const message = UTF8_ENCODER.encode(`v1:${pipeId}:${expRaw}`);
  return crypto.subtle.verify("HMAC", key, signature, message);
}

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const url = new URL(request.url);
    if (url.pathname === "/healthz") {
      if (!(await getSigningKey(env.PIPE_SIGNING_SECRET))) {
        return new Response("Pipe signing secret is not configured", {
          status: 503,
        });
      }
      return new Response("ok");
    }
    const match = PIPE_PATH.exec(url.pathname);
    if (!match?.[1]) {
      return new Response("Not found", { status: 404 });
    }
    if (
      request.method !== "GET" ||
      request.headers.get("Upgrade")?.toLowerCase() !== "websocket"
    ) {
      return new Response("WebSocket upgrade required", { status: 426 });
    }
    if (!parseRole(singleSearchParam(url, "role"))) {
      return new Response("Invalid role", { status: 400 });
    }
    if (!(await verifyPipeGrant(match[1], url, env))) {
      return new Response("Unauthorized", { status: 401 });
    }
    const stub = env.PIPE_RENDEZVOUS.get(
      env.PIPE_RENDEZVOUS.idFromName(match[1]),
    );
    return stub.fetch(request);
  },
} satisfies ExportedHandler<Env>;
