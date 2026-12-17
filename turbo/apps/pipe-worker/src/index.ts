import { ContainerProxy } from "@cloudflare/containers";
import {
  IrohRelay,
  IrohRelayContainer,
  irohRelayRequest,
  isIrohRelayRoute,
  type IrohRelayEnv,
} from "./iroh/relay";
import { NodeRendezvous, nodeRequest } from "./node";
import { DurableObject } from "cloudflare:workers";
export { ContainerProxy, IrohRelay, IrohRelayContainer, NodeRendezvous };

// Rendezvous relay for `okou pipe`: a sandbox (client) and a user's computer
// (host) each dial out to the same unguessable pipe ID, and this Worker pairs
// one socket per role and forwards binary messages verbatim. Admission is
// authenticated at the Worker edge before reaching Durable Objects via a
// role- and port-bound HMAC-SHA256 presigned grant
// (`?mode=tunnel&role=<client|host>&sub=<orgId>:<userId>&port=<1..65535>&exp=<unixSeconds>&sig=<base64url>`)
// Signed tunnel grants pair once. Disconnect closes both peers.
//
// Text messages are relay control: "ping" is answered with "pong";
// {"type":"close","reason"} from a peer ends the pipe; the relay sends
// {"type":"paired"} on every pairing and {"type":"closed","reason"} before it
// closes a socket for good.
//
// Observability: each PipeRendezvous tracks per-direction bytes/frames in
// hibernation-safe WebSocket attachments (avoiding per-frame storage writes)
// and rolls them into DO storage on socket disconnect, emitting
// one structured `pipe.closed` JSON log when the pipe terminates.

interface Env extends IrohRelayEnv {
  readonly NODE_RENDEZVOUS: DurableObjectNamespace<NodeRendezvous>;
  readonly PIPE_RENDEZVOUS: DurableObjectNamespace<PipeRendezvous>;
  /** Dedicated 256-bit HMAC-SHA256 signing subkey, encoded as 64 hex digits. */
  readonly PIPE_SIGNING_SECRET?: string;
}

type Role = "client" | "host";

interface PipeSubject {
  readonly raw: string;
  readonly orgId: string;
  readonly userId: string;
}

interface SocketMetricsAttachment {
  readonly role: Role;
  readonly forwardedFrames: number;
  readonly forwardedBytes: number;
  readonly droppedFrames: number;
  readonly droppedBytes: number;
  readonly flushed: boolean;
}

interface PipeMetrics {
  readonly pipeId: string;
  readonly orgId: string;
  readonly userId: string;
  readonly port: number;
  readonly createdAt: number;
  readonly firstPairedAt: number | null;
  readonly clientConnects: number;
  readonly hostConnects: number;
  readonly clientToHostFrames: number;
  readonly clientToHostBytes: number;
  readonly hostToClientFrames: number;
  readonly hostToClientBytes: number;
  readonly droppedFrames: number;
  readonly droppedBytes: number;
}

type PipeCloseOutcome =
  | "peer_close"
  | "revoked"
  | "expired"
  | "pair_timeout"
  | "peer_gone"
  | "unpaired_disconnect";

// base64url without padding of 32 random bytes.
const PIPE_PATH = /^\/v1\/pipes\/([A-Za-z0-9_-]{43})$/;
const PIPE_SUBJECT_PATTERN = /^([A-Za-z0-9_-]{1,128}):([A-Za-z0-9_-]{1,128})$/;
const PIPE_EXP_PATTERN = /^[1-9]\d{0,11}$/;
const PIPE_PORT_PATTERN = /^[1-9]\d{0,4}$/;
const PIPE_SIG_PATTERN = /^[A-Za-z0-9_-]{43}$/;
const PIPE_SECRET_PATTERN = /^[0-9a-f]{64}$/i;

// The host is woken through Desktop Shell after the client connects; allow
// for queueing, Desktop claim latency, and host startup.
const PAIR_TIMEOUT_MS = 90_000;
// Matches the one-hour device/shell approval window; close pipes after that.
const MAX_PIPE_LIFETIME_MS = 60 * 60 * 1000;
const MAX_PIPE_GRANT_TTL_SECONDS = MAX_PIPE_LIFETIME_MS / 1000;
const MAX_CLOCK_SKEW_SECONDS = 5 * 60;
const REVOKED_UNTIL = "revokedUntil";
const EXPIRES_AT_KEY = "expiresAt";
const PIPE_METRICS_KEY = "metrics";

const PAIRED_MESSAGE = JSON.stringify({ type: "paired" });

const CLOSE_EXPIRED = 4408;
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

function edgeHeaders(request: Request, role: Role) {
  // Only tell the host about its own edge. Never forward IPs or client geography.
  const headers = new Headers();
  if (role === "host") {
    const country = request.cf?.country;
    const colo = request.cf?.colo;
    if (
      typeof country === "string" &&
      /^[A-Z]{2}$/.test(country) &&
      country !== "XX"
    ) {
      headers.set("X-Okou-Country", country);
    }
    if (typeof colo === "string" && /^[A-Z]{3}$/.test(colo)) {
      headers.set("X-Okou-Colo", colo);
    }
  }
  return headers;
}

function parseRole(value: string | null): Role | null {
  return value === "client" || value === "host" ? value : null;
}

function peerRole(role: Role): Role {
  return role === "client" ? "host" : "client";
}

function emptySocketAttachment(role: Role): SocketMetricsAttachment {
  return {
    role,
    forwardedFrames: 0,
    forwardedBytes: 0,
    droppedFrames: 0,
    droppedBytes: 0,
    flushed: false,
  };
}

function readSocketAttachment(
  ws: WebSocket,
  fallbackRole: Role,
): SocketMetricsAttachment {
  const raw: unknown = ws.deserializeAttachment();
  if (typeof raw !== "object" || raw === null) {
    return emptySocketAttachment(fallbackRole);
  }
  const record = raw as Record<string, unknown>;
  const role = parseRole(
    typeof record.role === "string" ? record.role : fallbackRole,
  );
  if (
    !role ||
    typeof record.forwardedFrames !== "number" ||
    typeof record.forwardedBytes !== "number" ||
    typeof record.droppedFrames !== "number" ||
    typeof record.droppedBytes !== "number" ||
    typeof record.flushed !== "boolean"
  ) {
    return emptySocketAttachment(fallbackRole);
  }
  return {
    role,
    forwardedFrames: record.forwardedFrames,
    forwardedBytes: record.forwardedBytes,
    droppedFrames: record.droppedFrames,
    droppedBytes: record.droppedBytes,
    flushed: record.flushed,
  };
}

function writeSocketAttachment(
  ws: WebSocket,
  attachment: SocketMetricsAttachment,
): void {
  try {
    ws.serializeAttachment(attachment);
  } catch {
    // Socket is already closing; counters will be or have been folded.
  }
}

function foldSocketIntoMetrics(
  metrics: PipeMetrics,
  ws: WebSocket,
  fallbackRole: Role,
): { readonly metrics: PipeMetrics; readonly changed: boolean } {
  const stats = readSocketAttachment(ws, fallbackRole);
  if (stats.flushed) {
    return { metrics, changed: false };
  }
  writeSocketAttachment(ws, { ...stats, flushed: true });
  if (
    stats.forwardedFrames === 0 &&
    stats.forwardedBytes === 0 &&
    stats.droppedFrames === 0 &&
    stats.droppedBytes === 0
  ) {
    return { metrics, changed: false };
  }
  const isClient = stats.role === "client";
  return {
    changed: true,
    metrics: {
      ...metrics,
      clientToHostFrames:
        metrics.clientToHostFrames + (isClient ? stats.forwardedFrames : 0),
      clientToHostBytes:
        metrics.clientToHostBytes + (isClient ? stats.forwardedBytes : 0),
      hostToClientFrames:
        metrics.hostToClientFrames + (isClient ? 0 : stats.forwardedFrames),
      hostToClientBytes:
        metrics.hostToClientBytes + (isClient ? 0 : stats.forwardedBytes),
      droppedFrames: metrics.droppedFrames + stats.droppedFrames,
      droppedBytes: metrics.droppedBytes + stats.droppedBytes,
    },
  };
}

function recordConnectMetrics(
  existing: PipeMetrics | undefined,
  pipeId: string,
  subject: PipeSubject,
  port: number,
  role: Role,
  now: number,
): PipeMetrics | null {
  if (!existing) {
    return {
      pipeId,
      orgId: subject.orgId,
      userId: subject.userId,
      port,
      createdAt: now,
      firstPairedAt: null,
      clientConnects: role === "client" ? 1 : 0,
      hostConnects: role === "host" ? 1 : 0,
      clientToHostFrames: 0,
      clientToHostBytes: 0,
      hostToClientFrames: 0,
      hostToClientBytes: 0,
      droppedFrames: 0,
      droppedBytes: 0,
    };
  }
  if (
    existing.orgId !== subject.orgId ||
    existing.userId !== subject.userId ||
    existing.port !== port
  ) {
    return null;
  }
  return {
    ...existing,
    clientConnects: existing.clientConnects + (role === "client" ? 1 : 0),
    hostConnects: existing.hostConnects + (role === "host" ? 1 : 0),
  };
}

function logPipeClosed(
  metrics: PipeMetrics,
  closeOutcome: PipeCloseOutcome,
  closeCode: number,
  closeReason: string,
  closedAt: number,
): void {
  const pairLatencyMs =
    metrics.firstPairedAt === null
      ? null
      : Math.max(0, metrics.firstPairedAt - metrics.createdAt);
  console.log(
    JSON.stringify({
      event: "pipe.closed",
      pipeId: metrics.pipeId,
      orgId: metrics.orgId,
      userId: metrics.userId,
      closeOutcome,
      closeCode,
      closeReason: truncateCloseReason(closeReason),
      paired: metrics.firstPairedAt !== null,
      pairLatencyMs,
      durationMs: Math.max(0, closedAt - metrics.createdAt),
      clientConnects: metrics.clientConnects,
      hostConnects: metrics.hostConnects,
      clientToHostFrames: metrics.clientToHostFrames,
      clientToHostBytes: metrics.clientToHostBytes,
      hostToClientFrames: metrics.hostToClientFrames,
      hostToClientBytes: metrics.hostToClientBytes,
      totalFrames: metrics.clientToHostFrames + metrics.hostToClientFrames,
      totalBytes: metrics.clientToHostBytes + metrics.hostToClientBytes,
      droppedFrames: metrics.droppedFrames,
      droppedBytes: metrics.droppedBytes,
    }),
  );
}

export class PipeRendezvous extends DurableObject<Env> {
  // Hydrate once when the object wakes. Forwarding a frame does not need
  // storage I/O. Revocation changes the in-memory gate before its first await.
  private revokedUntil: number | undefined;
  private expiresAt: number | undefined;
  constructor(ctx: DurableObjectState, env: Env) {
    super(ctx, env);
    this.revokedUntil = ctx.storage.kv.get<number>(REVOKED_UNTIL);
    this.expiresAt = ctx.storage.kv.get<number>(EXPIRES_AT_KEY);
    // Liveness probes from both peers are answered without waking the
    // object, so idle pipes stay hibernated.
    ctx.setWebSocketAutoResponse(
      new WebSocketRequestResponsePair("ping", "pong"),
    );
  }

  override async fetch(request: Request): Promise<Response> {
    const requestUrl = new URL(request.url);
    const pathMatch = PIPE_PATH.exec(requestUrl.pathname);
    if (!pathMatch?.[1]) {
      return new Response("Not found", { status: 404 });
    }
    const pipeId = pathMatch[1];
    if (request.method === "DELETE") {
      // The edge authenticates the command. Persist the refusal even if neither
      // peer has connected yet. A late upgrade must not resurrect this pipe.
      return this.ctx.blockConcurrencyWhile(async () => {
        const until =
          Date.now() + MAX_PIPE_LIFETIME_MS + MAX_CLOCK_SKEW_SECONDS * 1000;
        this.revokedUntil = until;
        await this.ctx.storage.put(REVOKED_UNTIL, until);
        await this.ctx.storage.setAlarm(until);
        await this.shutdown(4403, "Access revoked", "revoked");
        return new Response(null, { status: 204 });
      });
    }
    const role = parseRole(singleSearchParam(requestUrl, "role"));
    if (!role) {
      return new Response("Invalid role", { status: 400 });
    }
    const subject = parseGrantSubject(requestUrl);
    const grantPort = parseGrantPort(requestUrl);
    const grantExp = parseGrantExpiry(requestUrl);
    const now = Date.now();
    if (
      !subject ||
      grantPort === null ||
      grantExp === null ||
      grantExp * 1000 <= now
    ) {
      return new Response("Unauthorized", { status: 401 });
    }
    const maxExpiresAt = Math.min(now + MAX_PIPE_LIFETIME_MS, grantExp * 1000);

    const existingMetrics =
      await this.ctx.storage.get<PipeMetrics>(PIPE_METRICS_KEY);
    if (this.revoked() || maxExpiresAt <= Date.now()) {
      return new Response("Grant inactive", { status: 403 });
    }
    if (this.current(role) || existingMetrics?.firstPairedAt != null) {
      return new Response("Tunnel already connected", { status: 409 });
    }
    let metrics = recordConnectMetrics(
      existingMetrics,
      pipeId,
      subject,
      grantPort,
      role,
      now,
    );
    if (!metrics) {
      return new Response("Unauthorized", { status: 401 });
    }

    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair) as [WebSocket, WebSocket];
    this.ctx.acceptWebSocket(server, [role]);
    writeSocketAttachment(server, emptySocketAttachment(role));

    const peer = this.current(peerRole(role));
    if (peer) {
      this.expiresAt = maxExpiresAt;
      metrics = { ...metrics, firstPairedAt: now };
      await this.ctx.storage.put({
        [EXPIRES_AT_KEY]: maxExpiresAt,
        [PIPE_METRICS_KEY]: metrics,
      });
      await this.ctx.storage.setAlarm(maxExpiresAt);
      try {
        server.send(PAIRED_MESSAGE);
        peer.send(PAIRED_MESSAGE);
      } catch {
        await this.shutdown(
          CLOSE_PEER_GONE,
          "Tunnel peer disconnected",
          "peer_gone",
        );
      }
    } else {
      await this.ctx.storage.put(PIPE_METRICS_KEY, metrics);
      await this.ctx.storage.setAlarm(
        Math.min(maxExpiresAt, Date.now() + PAIR_TIMEOUT_MS),
      );
    }

    const headers = edgeHeaders(request, role);
    return new Response(null, { status: 101, webSocket: client, headers });
  }

  private revoked(): boolean {
    return this.revokedUntil !== undefined;
  }

  override async webSocketMessage(
    ws: WebSocket,
    message: string | ArrayBuffer,
  ): Promise<void> {
    const role = this.roleOf(ws);
    if (!role || this.current(role) !== ws || this.revoked()) return;
    const deadline = this.expiresAt;
    if (deadline !== undefined && Date.now() >= deadline) {
      await this.shutdown(CLOSE_EXPIRED, "Pipe expired", "expired");
      return;
    }
    if (typeof message === "string") {
      const reason = parseCloseRequest(message);
      if (reason !== null) await this.shutdown(1000, reason, "peer_close");
      return;
    }
    const peer = this.current(peerRole(role));
    const byteLength = message.byteLength;
    let forwarded = false;
    if (peer) {
      try {
        peer.send(message);
        forwarded = true;
      } catch {
        // Peer closed concurrently.
      }
    }
    const stats = readSocketAttachment(ws, role);
    if (!stats.flushed) {
      writeSocketAttachment(ws, {
        ...stats,
        forwardedFrames: stats.forwardedFrames + (forwarded ? 1 : 0),
        forwardedBytes: stats.forwardedBytes + (forwarded ? byteLength : 0),
        droppedFrames: stats.droppedFrames + (forwarded ? 0 : 1),
        droppedBytes: stats.droppedBytes + (forwarded ? 0 : byteLength),
      });
    }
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
    await this.onDisconnect(ws, code, reason);
  }

  override async webSocketError(ws: WebSocket): Promise<void> {
    await this.onDisconnect(ws, 1006, "WebSocket error");
  }

  override async alarm(): Promise<void> {
    const until = this.revokedUntil;
    if (until !== undefined) {
      if (until > Date.now()) {
        await this.ctx.storage.setAlarm(until);
      } else {
        await this.ctx.storage.deleteAll();
        this.revokedUntil = undefined;
      }
      return;
    }
    const expiresAt = await this.ctx.storage.get<number>(EXPIRES_AT_KEY);
    if (expiresAt !== undefined && Date.now() >= expiresAt) {
      await this.shutdown(CLOSE_EXPIRED, "Pipe expired", "expired");
      return;
    }
    if (
      expiresAt !== undefined &&
      this.current("client") &&
      this.current("host")
    ) {
      await this.ctx.storage.setAlarm(expiresAt);
      return;
    }
    await this.shutdown(
      expiresAt === undefined ? CLOSE_EXPIRED : CLOSE_PEER_GONE,
      expiresAt === undefined
        ? "The other end of the pipe did not connect"
        : "Tunnel peer disconnected",
      expiresAt === undefined ? "pair_timeout" : "peer_gone",
    );
  }

  private async onDisconnect(
    ws: WebSocket,
    code: number,
    reason: string,
  ): Promise<void> {
    const role = this.roleOf(ws);
    if (!role || this.current(role, ws) || this.revoked()) return;
    const expiresAt = await this.ctx.storage.get<number>(EXPIRES_AT_KEY);
    const storedMetrics =
      await this.ctx.storage.get<PipeMetrics>(PIPE_METRICS_KEY);
    const folded = storedMetrics
      ? foldSocketIntoMetrics(storedMetrics, ws, role)
      : null;

    // After shutdown() clears storage, or when an unpaired peer leaves with no
    // surviving peer, no open socket remains and no alarm is needed.
    if (expiresAt === undefined && !this.current(peerRole(role), ws)) {
      await this.ctx.storage.deleteAlarm();
      if (folded) {
        await this.ctx.storage.deleteAll();
        logPipeClosed(
          folded.metrics,
          "unpaired_disconnect",
          code,
          reason || "Peer disconnected before pairing",
          Date.now(),
        );
      }
      return;
    }

    if (folded?.changed) {
      await this.ctx.storage.put(PIPE_METRICS_KEY, folded.metrics);
    }
    await this.shutdown(
      CLOSE_PEER_GONE,
      "Tunnel peer disconnected",
      "peer_gone",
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

  private async shutdown(
    code: number,
    reason: string,
    outcome: PipeCloseOutcome,
  ): Promise<void> {
    let metrics = await this.ctx.storage.get<PipeMetrics>(PIPE_METRICS_KEY);
    for (const ws of this.ctx.getWebSockets()) {
      const role = this.roleOf(ws);
      if (metrics && role) {
        metrics = foldSocketIntoMetrics(metrics, ws, role).metrics;
      }
      closeWithNotice(ws, code, reason);
    }
    if (metrics && metrics.port >= 16 && !this.revoked()) {
      const until = this.expiresAt;
      if (until !== undefined && until > Date.now()) {
        this.revokedUntil = until;
        await this.ctx.storage.put(REVOKED_UNTIL, until);
        await this.ctx.storage.setAlarm(until);
      }
    }
    this.expiresAt = undefined;
    if (this.revoked()) {
      await this.ctx.storage.delete([EXPIRES_AT_KEY, PIPE_METRICS_KEY]);
    } else {
      await this.ctx.storage.deleteAlarm();
      await this.ctx.storage.deleteAll();
    }
    if (metrics) {
      logPipeClosed(metrics, outcome, code, reason, Date.now());
    }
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

function parseGrantSubject(url: URL): PipeSubject | null {
  const raw = singleSearchParam(url, "sub");
  if (!raw) return null;
  const match = PIPE_SUBJECT_PATTERN.exec(raw);
  if (!match?.[1] || !match[2]) return null;
  return { raw, orgId: match[1], userId: match[2] };
}

function parseGrantExpiry(url: URL): number | null {
  const exp = singleSearchParam(url, "exp");
  return exp !== null && PIPE_EXP_PATTERN.test(exp) ? Number(exp) : null;
}

function parseGrantPort(url: URL): number | null {
  const raw = singleSearchParam(url, "port");
  if (raw === null || !PIPE_PORT_PATTERN.test(raw)) return null;
  const port = Number(raw);
  return Number.isInteger(port) && port >= 1 && port <= 65_535 ? port : null;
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
  role: Role,
  url: URL,
  env: Env,
): Promise<boolean> {
  const subject = parseGrantSubject(url);
  if (!subject) return false;
  const port = parseGrantPort(url);
  if (port === null) return false;
  const exp = parseGrantExpiry(url);
  const nowSeconds = Math.floor(Date.now() / 1000);
  if (
    exp === null ||
    exp <= nowSeconds ||
    exp > nowSeconds + MAX_PIPE_GRANT_TTL_SECONDS + MAX_CLOCK_SKEW_SECONDS
  ) {
    return false;
  }
  const sigRaw = singleSearchParam(url, "sig");
  if (!sigRaw) return false;
  const signature = bytesFromBase64Url(sigRaw);
  if (!signature) return false;
  const key = await getSigningKey(env.PIPE_SIGNING_SECRET);
  if (!key) return false;
  if (singleSearchParam(url, "mode") !== "tunnel") return false;
  // v5 signatures use a separate domain so an older Worker cannot accept
  // an access-controlled pipe before it can honor revocations.
  const prefix = port >= 16 ? "v5:tunnel" : "v4:tunnel";
  const message = UTF8_ENCODER.encode(
    `${prefix}:${pipeId}:${subject.raw}:${role}:${port}:${exp}`,
  );
  return crypto.subtle.verify("HMAC", key, signature, message);
}

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const url = new URL(request.url);
    if (isIrohRelayRoute(url.pathname)) {
      return irohRelayRequest(
        request,
        env,
        await getSigningKey(env.PIPE_SIGNING_SECRET),
        bytesFromBase64Url,
      );
    }
    if (url.pathname.startsWith("/v1/nodes/")) {
      return nodeRequest(
        request,
        env.NODE_RENDEZVOUS,
        await getSigningKey(env.PIPE_SIGNING_SECRET),
        bytesFromBase64Url,
      );
    }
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
    if (request.method === "DELETE") {
      const key = await getSigningKey(env.PIPE_SIGNING_SECRET);
      const signature = bytesFromBase64Url(
        request.headers.get("X-Pipe-Revocation") ?? "",
      );
      const expires = parseGrantExpiry(url);
      const now = Math.floor(Date.now() / 1000);
      if (
        !key ||
        !signature ||
        !expires ||
        expires <= now ||
        expires > now + MAX_CLOCK_SKEW_SECONDS ||
        !(await crypto.subtle.verify(
          "HMAC",
          key,
          signature,
          UTF8_ENCODER.encode(`v5:revoke:${match[1]}:${expires}`),
        ))
      ) {
        return new Response("Unauthorized", { status: 401 });
      }
      const stub = env.PIPE_RENDEZVOUS.get(
        env.PIPE_RENDEZVOUS.idFromName(match[1]),
      );
      return stub.fetch(request);
    }
    if (
      request.method !== "GET" ||
      request.headers.get("Upgrade")?.toLowerCase() !== "websocket"
    ) {
      return new Response("WebSocket upgrade required", { status: 426 });
    }
    const role = parseRole(singleSearchParam(url, "role"));
    if (!role) {
      return new Response("Invalid role", { status: 400 });
    }
    if (!(await verifyPipeGrant(match[1], role, url, env))) {
      return new Response("Unauthorized", { status: 401 });
    }
    const stub = env.PIPE_RENDEZVOUS.get(
      env.PIPE_RENDEZVOUS.idFromName(match[1]),
    );
    return stub.fetch(request);
  },
} satisfies ExportedHandler<Env>;
