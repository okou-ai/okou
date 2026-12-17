import { DurableObject } from "cloudflare:workers";

import {
  bytesToHex,
  CHALLENGE_BYTES,
  decodeClientAuth,
  decodeClientFrame,
  encodeEndpointGone,
  encodeHealthOrStatus,
  encodePong,
  encodeRelayToClientDatagrams,
  encodeServerChallenge,
  encodeServerConfirmsAuth,
  encodeServerDeniesAuth,
  hexToBytes,
  IROH_PROTOCOL_V1,
  IrohStatus,
  isIrohProtocolVersion,
  NO_CONTENT_CHALLENGE_HEADER,
  NO_CONTENT_CHALLENGE_PATTERN,
  NO_CONTENT_RESPONSE_HEADER,
  offeredProtocolVersions,
  parseCanonicalRelayUrls,
  parseSubprotocolHeader,
  selectProtocolVersion,
  verifyClientAuthSignature,
  type IrohProtocolVersion,
} from "./protocol";

// Preview/test-only standards-compliant `iroh-relay 1.7.0` server running on
// Cloudflare Durable Objects.
//
// Access control (no open relay):
// - Preview API signs `POST /v1/iroh/admit` and `POST /v1/iroh/revoke` using
//   `PIPE_SIGNING_SECRET` (`iroh-admit-v1:${pathname}:${exp}:${body}`) whenever
//   a v3 host registers, a sandbox offers, or a v3 connect/bridge session is issued.
// - The DO fails closed when zero endpoints are admitted.
// - Admitted hosts/sandboxes/bridges authenticate and connect as `registered`.
// - Ephemeral dialers (CLI `okou-node`, browser `okou-tunnel-wasm`) may connect
//   only while at least one admitted endpoint exists, are capped in count and
//   idle lifetime, AND datagrams are forwarded strictly when `src` OR `dst` is
//   currently admitted. Two non-admitted endpoints can never exchange a byte.

export interface IrohRelayEnv {
  readonly IROH_RELAY?: DurableObjectNamespace<IrohRelay>;
  readonly IROH_RELAY_ENABLED?: string;
  readonly IROH_RELAY_CANONICAL_URLS?: string;
  /** Test-only static admitted EndpointIds (comma-separated 64-hex). Never set in wrangler.jsonc. */
  readonly IROH_RELAY_STATIC_EIDS?: string;
  /** Test-only overrides for rate-limit / abuse unit tests. */
  readonly IROH_RELAY_RATE_LIMIT_BPS?: string;
  readonly IROH_RELAY_RATE_LIMIT_BURST?: string;
  readonly IROH_RELAY_MAX_CONN_PER_IP?: string;
}

const SINGLETON_RELAY_NAME = "default";
const ADMITTED_STORAGE_KEY = "admittedEndpoints";
const ENDPOINT_ID_HEX_PATTERN = /^[0-9a-f]{64}$/u;
const EXP_PATTERN = /^[1-9]\d{0,11}$/u;
const MAX_CONTROL_BODY_BYTES = 16_384;
const MAX_CONTROL_CLOCK_SKEW_SECONDS = 5 * 60;
const MAX_ADMIT_TTL_SECONDS = 24 * 60 * 60 + MAX_CONTROL_CLOCK_SKEW_SECONDS;
const MAX_ADMIT_BATCH_SIZE = 32;
const MAX_STORED_ADMITTED_ENDPOINTS = 1024;

const HANDSHAKE_TIMEOUT_MS = 15_000;
const EPHEMERAL_IDLE_TIMEOUT_MS = 30_000;
const MAX_TOTAL_CONNECTIONS = 256;
const MAX_EPHEMERAL_CONNECTIONS = 128;
const MAX_CONNS_PER_ENDPOINT = 4;
const MAX_SENT_TO_PER_SENDER = 64;
const MAX_UNAUTHORIZED_ATTEMPTS = 5;

// Generous defaults so real-device throughput benchmarks are never throttled
// while still bounding runaway floods inside a single Durable Object.
const DEFAULT_CLIENT_RX_BYTES_PER_SEC = 32 * 1024 * 1024;
const DEFAULT_CLIENT_RX_BURST_BYTES = 4 * 1024 * 1024;
const DEFAULT_MAX_CONN_PER_IP_PER_MINUTE = 60;
const IP_WINDOW_MS = 60_000;
const MAX_TRACKED_IPS = 1024;

const INTERNAL_VERSION_HEADER = "X-Okou-Iroh-Version";
const INTERNAL_CLIENT_IP_HEADER = "X-Okou-Client-Ip";

const UTF8_ENCODER = new TextEncoder();

interface SocketAttachment {
  readonly connId: string;
  readonly seq: number;
  readonly version: IrohProtocolVersion;
  readonly state: "challenge" | "ready";
  readonly challengeHex: string | null;
  readonly endpointId: string | null;
  readonly registered: boolean;
  readonly connectedAt: number;
  readonly lastPeerTrafficAt: number;
  readonly invalidAttempts: number;
  readonly rateLimitNotified: boolean;
}

interface TokenBucket {
  tokens: number;
  lastRefillMs: number;
}

interface IpWindow {
  count: number;
  windowStartMs: number;
}

function parsePositiveInt(raw: string | undefined, fallback: number): number {
  if (!raw || !/^[1-9]\d{0,9}$/u.test(raw)) {
    return fallback;
  }
  const value = Number(raw);
  return Number.isSafeInteger(value) && value > 0 ? value : fallback;
}

function singleSearchParam(url: URL, name: string): string | null {
  const values = url.searchParams.getAll(name);
  return values.length === 1 ? (values[0] ?? null) : null;
}

function parseStaticEndpointIds(raw: string | undefined): Set<string> {
  const set = new Set<string>();
  if (!raw) {
    return set;
  }
  for (const part of raw.split(",")) {
    const normalized = part.trim().toLowerCase();
    if (ENDPOINT_ID_HEX_PATTERN.test(normalized)) {
      set.add(normalized);
    }
  }
  return set;
}

function handlePing(request: Request): Response {
  if (request.method === "OPTIONS") {
    return new Response(null, {
      status: 204,
      headers: {
        "Access-Control-Allow-Origin": "*",
        "Access-Control-Allow-Methods": "GET, HEAD, OPTIONS",
      },
    });
  }
  if (request.method !== "GET" && request.method !== "HEAD") {
    return new Response("Method Not Allowed", { status: 405 });
  }
  return new Response(null, {
    status: 200,
    headers: {
      "Access-Control-Allow-Origin": "*",
      "Cache-Control": "no-store",
    },
  });
}

function handleGenerate204(request: Request): Response {
  if (request.method === "OPTIONS") {
    return new Response(null, {
      status: 204,
      headers: {
        "Access-Control-Allow-Origin": "*",
        "Access-Control-Allow-Methods": "GET, HEAD, OPTIONS",
        "Access-Control-Allow-Headers": NO_CONTENT_CHALLENGE_HEADER,
      },
    });
  }
  if (request.method !== "GET" && request.method !== "HEAD") {
    return new Response("Method Not Allowed", { status: 405 });
  }
  const headers = new Headers({
    "Access-Control-Allow-Origin": "*",
    "Access-Control-Expose-Headers": NO_CONTENT_RESPONSE_HEADER,
    "Cache-Control": "no-store",
  });
  const challenge = request.headers.get(NO_CONTENT_CHALLENGE_HEADER);
  if (challenge && NO_CONTENT_CHALLENGE_PATTERN.test(challenge)) {
    headers.set(NO_CONTENT_RESPONSE_HEADER, `response ${challenge}`);
  }
  return new Response(null, { status: 204, headers });
}

async function handleControlRequest(
  request: Request,
  url: URL,
  namespace: DurableObjectNamespace<IrohRelay>,
  signingKey: CryptoKey | null,
  decodeBase64Url: (value: string) => Uint8Array<ArrayBuffer> | null,
): Promise<Response> {
  if (request.method !== "POST") {
    return new Response("Method Not Allowed", { status: 405 });
  }
  const expRaw = singleSearchParam(url, "exp");
  const sigRaw = singleSearchParam(url, "sig");
  const signature = sigRaw ? decodeBase64Url(sigRaw) : null;
  const nowSec = Math.floor(Date.now() / 1000);
  const exp = expRaw && EXP_PATTERN.test(expRaw) ? Number(expRaw) : null;
  if (
    !signingKey ||
    !signature ||
    exp === null ||
    exp <= nowSec ||
    exp > nowSec + MAX_CONTROL_CLOCK_SKEW_SECONDS
  ) {
    return new Response("Unauthorized", { status: 401 });
  }
  const contentLength = Number(request.headers.get("Content-Length") ?? "0");
  if (
    !Number.isFinite(contentLength) ||
    contentLength > MAX_CONTROL_BODY_BYTES
  ) {
    return new Response("Payload Too Large", { status: 413 });
  }
  const body = await request.text();
  if (UTF8_ENCODER.encode(body).byteLength > MAX_CONTROL_BODY_BYTES) {
    return new Response("Payload Too Large", { status: 413 });
  }
  const signedPayload = UTF8_ENCODER.encode(
    `iroh-admit-v1:${url.pathname}:${expRaw}:${body}`,
  );
  if (
    !(await crypto.subtle.verify("HMAC", signingKey, signature, signedPayload))
  ) {
    return new Response("Unauthorized", { status: 401 });
  }
  const stub = namespace.get(namespace.idFromName(SINGLETON_RELAY_NAME));
  return stub.fetch(
    new Request(request.url, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body,
    }),
  );
}

export function isIrohRelayRoute(pathname: string): boolean {
  return (
    pathname === "/relay" ||
    pathname === "/ping" ||
    pathname === "/generate_204" ||
    pathname === "/v1/iroh/admit" ||
    pathname === "/v1/iroh/revoke"
  );
}

/**
 * Handles preview/test-only `iroh-relay 1.7.0` HTTP/WebSocket routes and
 * signed API admission control endpoints.
 */
export async function irohRelayRequest(
  request: Request,
  env: IrohRelayEnv,
  signingKey: CryptoKey | null,
  decodeBase64Url: (value: string) => Uint8Array<ArrayBuffer> | null,
): Promise<Response> {
  if (env.IROH_RELAY_ENABLED !== "true" || !env.IROH_RELAY) {
    return new Response("Not found", { status: 404 });
  }
  const url = new URL(request.url);
  if (url.pathname === "/ping") {
    return handlePing(request);
  }
  if (url.pathname === "/generate_204") {
    return handleGenerate204(request);
  }
  if (url.pathname === "/v1/iroh/admit" || url.pathname === "/v1/iroh/revoke") {
    return handleControlRequest(
      request,
      url,
      env.IROH_RELAY,
      signingKey,
      decodeBase64Url,
    );
  }
  if (url.pathname !== "/relay") {
    return new Response("Not found", { status: 404 });
  }
  if (request.method !== "GET") {
    return new Response("Method Not Allowed", { status: 405 });
  }
  if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") {
    return new Response("WebSocket upgrade required", {
      status: 426,
      headers: { Upgrade: "websocket" },
    });
  }
  const canonicalUrls = parseCanonicalRelayUrls(env.IROH_RELAY_CANONICAL_URLS);
  const offered = offeredProtocolVersions(canonicalUrls);
  const rawProtocolHeader = request.headers.get("Sec-WebSocket-Protocol");
  if (!rawProtocolHeader) {
    return new Response("Missing Sec-WebSocket-Protocol header", {
      status: 400,
    });
  }
  const requestedProtocols = parseSubprotocolHeader(rawProtocolHeader);
  if (requestedProtocols.length === 0) {
    return new Response("Invalid Sec-WebSocket-Protocol header", {
      status: 400,
    });
  }
  const selected = selectProtocolVersion(requestedProtocols, offered);
  if (!selected) {
    return new Response(
      `Unsupported relay protocol version; supported: ${offered.join(", ")}`,
      {
        status: 426,
        headers: {
          Upgrade: "websocket",
          "Sec-WebSocket-Protocol": offered.join(", "),
        },
      },
    );
  }

  const forwardedHeaders = new Headers(request.headers);
  forwardedHeaders.set(INTERNAL_VERSION_HEADER, selected);
  forwardedHeaders.set(
    INTERNAL_CLIENT_IP_HEADER,
    request.headers.get("CF-Connecting-IP") ?? "unknown",
  );
  const stub = env.IROH_RELAY.get(
    env.IROH_RELAY.idFromName(SINGLETON_RELAY_NAME),
  );
  return stub.fetch(new Request(request, { headers: forwardedHeaders }));
}

function readAttachment(ws: WebSocket): SocketAttachment | null {
  const raw: unknown = ws.deserializeAttachment();
  if (typeof raw !== "object" || raw === null) {
    return null;
  }
  const record = raw as Record<string, unknown>;
  const version =
    typeof record.version === "string" && isIrohProtocolVersion(record.version)
      ? record.version
      : null;
  if (
    typeof record.connId !== "string" ||
    typeof record.seq !== "number" ||
    !version ||
    (record.state !== "challenge" && record.state !== "ready") ||
    (record.challengeHex !== null && typeof record.challengeHex !== "string") ||
    (record.endpointId !== null && typeof record.endpointId !== "string") ||
    typeof record.registered !== "boolean" ||
    typeof record.connectedAt !== "number" ||
    typeof record.lastPeerTrafficAt !== "number" ||
    typeof record.invalidAttempts !== "number" ||
    typeof record.rateLimitNotified !== "boolean"
  ) {
    return null;
  }
  return {
    connId: record.connId,
    seq: record.seq,
    version,
    state: record.state,
    challengeHex: record.challengeHex,
    endpointId: record.endpointId,
    registered: record.registered,
    connectedAt: record.connectedAt,
    lastPeerTrafficAt: record.lastPeerTrafficAt,
    invalidAttempts: record.invalidAttempts,
    rateLimitNotified: record.rateLimitNotified,
  };
}

function writeAttachment(ws: WebSocket, attachment: SocketAttachment): void {
  try {
    ws.serializeAttachment(attachment);
  } catch {
    // Socket already closing.
  }
}

function sendFrameQuietly(ws: WebSocket, frame: Uint8Array): boolean {
  if (ws.readyState !== WebSocket.OPEN) {
    return false;
  }
  try {
    ws.send(frame);
    return true;
  } catch {
    return false;
  }
}

function closeQuietly(ws: WebSocket, code: number, reason: string): void {
  try {
    ws.close(code, reason);
  } catch {
    // Already closing.
  }
}

export class IrohRelay extends DurableObject<IrohRelayEnv> {
  private readonly admitted = new Map<string, number>();
  private readonly staticEids: ReadonlySet<string>;
  private readonly canonicalUrls: readonly string[];
  private readonly rxRateBps: number;
  private readonly rxBurstBytes: number;
  private readonly maxConnPerIp: number;
  private readonly clientsByEndpoint = new Map<string, WebSocket[]>();
  private readonly sentTo = new Map<string, Set<string>>();
  private readonly buckets = new Map<string, TokenBucket>();
  private readonly ipWindows = new Map<string, IpWindow>();
  private nextSeq = 1;

  constructor(ctx: DurableObjectState, env: IrohRelayEnv) {
    super(ctx, env);
    this.staticEids = parseStaticEndpointIds(env.IROH_RELAY_STATIC_EIDS);
    this.canonicalUrls = parseCanonicalRelayUrls(env.IROH_RELAY_CANONICAL_URLS);
    this.rxRateBps = parsePositiveInt(
      env.IROH_RELAY_RATE_LIMIT_BPS,
      DEFAULT_CLIENT_RX_BYTES_PER_SEC,
    );
    this.rxBurstBytes = parsePositiveInt(
      env.IROH_RELAY_RATE_LIMIT_BURST,
      DEFAULT_CLIENT_RX_BURST_BYTES,
    );
    this.maxConnPerIp = parsePositiveInt(
      env.IROH_RELAY_MAX_CONN_PER_IP,
      DEFAULT_MAX_CONN_PER_IP_PER_MINUTE,
    );
    this.hydrateFromStorage();
    this.rebuildSocketIndex();
  }

  private hydrateFromStorage(): void {
    const stored =
      this.ctx.storage.kv.get<Record<string, number>>(ADMITTED_STORAGE_KEY);
    const now = Date.now();
    if (!stored || typeof stored !== "object") {
      return;
    }
    for (const [eid, expMs] of Object.entries(stored)) {
      if (
        ENDPOINT_ID_HEX_PATTERN.test(eid) &&
        typeof expMs === "number" &&
        expMs > now
      ) {
        this.admitted.set(eid, expMs);
      }
    }
  }

  private persistAdmitted(): void {
    if (this.admitted.size === 0) {
      this.ctx.storage.kv.delete(ADMITTED_STORAGE_KEY);
      return;
    }
    const record: Record<string, number> = {};
    for (const [eid, expMs] of this.admitted.entries()) {
      record[eid] = expMs;
    }
    this.ctx.storage.kv.put(ADMITTED_STORAGE_KEY, record);
  }

  private rebuildSocketIndex(): void {
    const grouped = new Map<string, { seq: number; ws: WebSocket }[]>();
    for (const ws of this.ctx.getWebSockets()) {
      const attachment = readAttachment(ws);
      if (!attachment) {
        continue;
      }
      if (attachment.seq >= this.nextSeq) {
        this.nextSeq = attachment.seq + 1;
      }
      if (
        attachment.state === "ready" &&
        attachment.endpointId &&
        ws.readyState === WebSocket.OPEN
      ) {
        const list = grouped.get(attachment.endpointId) ?? [];
        list.push({ seq: attachment.seq, ws });
        grouped.set(attachment.endpointId, list);
      }
    }
    for (const [eid, entries] of grouped.entries()) {
      entries.sort((a, b) => {
        return a.seq - b.seq;
      });
      this.clientsByEndpoint.set(
        eid,
        entries.map((entry) => {
          return entry.ws;
        }),
      );
    }
  }

  private pruneExpiredAdmissions(now: number): boolean {
    let changed = false;
    for (const [eid, expMs] of this.admitted.entries()) {
      if (expMs <= now) {
        this.admitted.delete(eid);
        changed = true;
      }
    }
    if (changed) {
      this.persistAdmitted();
    }
    return changed;
  }

  private isAdmitted(eidHex: string, now: number): boolean {
    if (this.staticEids.has(eidHex)) {
      return true;
    }
    const expMs = this.admitted.get(eidHex);
    if (expMs === undefined) {
      return false;
    }
    if (expMs <= now) {
      this.admitted.delete(eidHex);
      this.persistAdmitted();
      return false;
    }
    return true;
  }

  private hasAnyAdmitted(now: number): boolean {
    if (this.staticEids.size > 0) {
      return true;
    }
    this.pruneExpiredAdmissions(now);
    return this.admitted.size > 0;
  }

  private checkIpRateLimit(clientIp: string, now: number): boolean {
    if (this.ipWindows.size >= MAX_TRACKED_IPS) {
      for (const [ip, entry] of this.ipWindows.entries()) {
        if (now - entry.windowStartMs >= IP_WINDOW_MS) {
          this.ipWindows.delete(ip);
        }
      }
      if (this.ipWindows.size >= MAX_TRACKED_IPS) {
        const oldestKey = this.ipWindows.keys().next().value;
        if (oldestKey !== undefined) {
          this.ipWindows.delete(oldestKey);
        }
      }
    }
    const existing = this.ipWindows.get(clientIp);
    if (!existing || now - existing.windowStartMs >= IP_WINDOW_MS) {
      this.ipWindows.set(clientIp, { count: 1, windowStartMs: now });
      return true;
    }
    if (existing.count >= this.maxConnPerIp) {
      return false;
    }
    existing.count += 1;
    return true;
  }

  private consumeRateLimit(
    connId: string,
    bytes: number,
    now: number,
  ): boolean {
    let bucket = this.buckets.get(connId);
    if (!bucket) {
      bucket = { tokens: this.rxBurstBytes, lastRefillMs: now };
      this.buckets.set(connId, bucket);
    }
    const elapsedSec = Math.max(0, (now - bucket.lastRefillMs) / 1000);
    if (elapsedSec > 0) {
      bucket.tokens = Math.min(
        this.rxBurstBytes,
        bucket.tokens + elapsedSec * this.rxRateBps,
      );
      bucket.lastRefillMs = now;
    }
    if (bucket.tokens < bytes) {
      return false;
    }
    bucket.tokens -= bytes;
    return true;
  }

  private countEphemeralConnections(now: number): number {
    let count = 0;
    for (const ws of this.ctx.getWebSockets()) {
      if (ws.readyState !== WebSocket.OPEN) {
        continue;
      }
      const attachment = readAttachment(ws);
      if (
        attachment?.state === "ready" &&
        attachment.endpointId &&
        !this.isAdmitted(attachment.endpointId, now)
      ) {
        count += 1;
      }
    }
    return count;
  }

  private async scheduleAlarm(): Promise<void> {
    const now = Date.now();
    let earliest = Infinity;
    for (const ws of this.ctx.getWebSockets()) {
      if (ws.readyState !== WebSocket.OPEN) {
        continue;
      }
      const attachment = readAttachment(ws);
      if (!attachment) {
        continue;
      }
      if (attachment.state === "challenge") {
        earliest = Math.min(
          earliest,
          attachment.connectedAt + HANDSHAKE_TIMEOUT_MS,
        );
      } else if (
        attachment.endpointId &&
        !this.isAdmitted(attachment.endpointId, now)
      ) {
        earliest = Math.min(
          earliest,
          attachment.lastPeerTrafficAt + EPHEMERAL_IDLE_TIMEOUT_MS,
        );
      }
    }
    for (const expMs of this.admitted.values()) {
      earliest = Math.min(earliest, expMs);
    }
    if (Number.isFinite(earliest)) {
      await this.ctx.storage.setAlarm(Math.max(now + 1000, earliest));
    } else {
      await this.ctx.storage.deleteAlarm();
    }
  }

  override async fetch(request: Request): Promise<Response> {
    const url = new URL(request.url);
    if (url.pathname === "/v1/iroh/admit" && request.method === "POST") {
      return this.handleAdmit(request);
    }
    if (url.pathname === "/v1/iroh/revoke" && request.method === "POST") {
      return this.handleRevoke(request);
    }
    if (url.pathname === "/relay" && request.method === "GET") {
      return this.handleRelayUpgrade(request);
    }
    return new Response("Not found", { status: 404 });
  }

  private async handleAdmit(request: Request): Promise<Response> {
    let parsed: unknown;
    try {
      parsed = await request.json();
    } catch {
      return new Response("Invalid JSON", { status: 400 });
    }
    if (typeof parsed !== "object" || parsed === null) {
      return new Response("Invalid payload", { status: 400 });
    }
    const record = parsed as Record<string, unknown>;
    const rawIds = record.endpointIds;
    const rawExp = record.exp;
    const now = Date.now();
    const nowSec = Math.floor(now / 1000);
    if (
      !Array.isArray(rawIds) ||
      rawIds.length === 0 ||
      rawIds.length > MAX_ADMIT_BATCH_SIZE ||
      typeof rawExp !== "number" ||
      !Number.isInteger(rawExp) ||
      rawExp <= nowSec ||
      rawExp > nowSec + MAX_ADMIT_TTL_SECONDS
    ) {
      return new Response("Invalid admission request", { status: 400 });
    }
    const validIds: string[] = [];
    for (const item of rawIds) {
      if (typeof item !== "string" || !ENDPOINT_ID_HEX_PATTERN.test(item)) {
        return new Response("Invalid endpointId", { status: 400 });
      }
      validIds.push(item);
    }

    this.pruneExpiredAdmissions(now);
    const expMs = rawExp * 1000;
    for (const eid of validIds) {
      const existing = this.admitted.get(eid) ?? 0;
      this.admitted.set(eid, Math.max(existing, expMs));
    }
    while (this.admitted.size > MAX_STORED_ADMITTED_ENDPOINTS) {
      let oldestEid: string | null = null;
      let oldestExp = Infinity;
      for (const [eid, until] of this.admitted.entries()) {
        if (until < oldestExp) {
          oldestExp = until;
          oldestEid = eid;
        }
      }
      if (!oldestEid) {
        break;
      }
      this.admitted.delete(oldestEid);
    }
    this.persistAdmitted();
    await this.scheduleAlarm();
    return new Response(null, { status: 204 });
  }

  private async handleRevoke(request: Request): Promise<Response> {
    let parsed: unknown;
    try {
      parsed = await request.json();
    } catch {
      return new Response("Invalid JSON", { status: 400 });
    }
    if (typeof parsed !== "object" || parsed === null) {
      return new Response("Invalid payload", { status: 400 });
    }
    const endpointId = (parsed as Record<string, unknown>).endpointId;
    if (
      typeof endpointId !== "string" ||
      !ENDPOINT_ID_HEX_PATTERN.test(endpointId)
    ) {
      return new Response("Invalid endpointId", { status: 400 });
    }

    const removed = this.admitted.delete(endpointId);
    if (removed) {
      this.persistAdmitted();
    }
    const sockets = [...(this.clientsByEndpoint.get(endpointId) ?? [])];
    for (const ws of sockets) {
      closeQuietly(ws, 1008, "Access revoked");
      this.unregisterSocket(ws);
    }
    await this.scheduleAlarm();
    return new Response(null, { status: 204 });
  }

  private async handleRelayUpgrade(request: Request): Promise<Response> {
    const versionHeader = request.headers.get(INTERNAL_VERSION_HEADER);
    if (!isIrohProtocolVersion(versionHeader)) {
      return new Response("Invalid relay version", { status: 400 });
    }
    const now = Date.now();
    const clientIp =
      request.headers.get(INTERNAL_CLIENT_IP_HEADER) ?? "unknown";
    if (!this.checkIpRateLimit(clientIp, now)) {
      return new Response("Too Many Requests", {
        status: 429,
        headers: { "Retry-After": "60" },
      });
    }
    if (this.ctx.getWebSockets().length >= MAX_TOTAL_CONNECTIONS) {
      return new Response("Relay at capacity", { status: 503 });
    }

    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair) as [WebSocket, WebSocket];
    const connId = crypto.randomUUID();
    const seq = this.nextSeq;
    this.nextSeq += 1;

    const challenge = new Uint8Array(CHALLENGE_BYTES);
    crypto.getRandomValues(challenge);

    this.ctx.acceptWebSocket(server, [connId]);
    writeAttachment(server, {
      connId,
      seq,
      version: versionHeader,
      state: "challenge",
      challengeHex: bytesToHex(challenge),
      endpointId: null,
      registered: false,
      connectedAt: now,
      lastPeerTrafficAt: now,
      invalidAttempts: 0,
      rateLimitNotified: false,
    });

    // Immediately send ServerChallenge (no TLS exported keying material in CF Workers).
    sendFrameQuietly(server, encodeServerChallenge(challenge));
    await this.scheduleAlarm();

    return new Response(null, {
      status: 101,
      webSocket: client,
      headers: {
        "Sec-WebSocket-Protocol": versionHeader,
      },
    });
  }

  override async webSocketMessage(
    ws: WebSocket,
    message: string | ArrayBuffer,
  ): Promise<void> {
    const attachment = readAttachment(ws);
    if (!attachment) {
      closeQuietly(ws, 1011, "Invalid socket state");
      return;
    }
    if (typeof message === "string") {
      closeQuietly(ws, 1003, "Binary frames required");
      this.unregisterSocket(ws);
      return;
    }
    const bytes = new Uint8Array(message);
    if (attachment.state === "challenge") {
      await this.handleHandshakeMessage(ws, attachment, bytes);
      return;
    }
    this.handleRelayMessage(ws, attachment, bytes);
  }

  private async handleHandshakeMessage(
    ws: WebSocket,
    attachment: SocketAttachment,
    bytes: Uint8Array,
  ): Promise<void> {
    const decoded = decodeClientAuth(bytes);
    const challenge = attachment.challengeHex
      ? hexToBytes(attachment.challengeHex)
      : null;
    if (!decoded || !challenge || challenge.byteLength !== CHALLENGE_BYTES) {
      sendFrameQuietly(ws, encodeServerDeniesAuth("invalid handshake frame"));
      closeQuietly(ws, 1002, "Invalid handshake frame");
      return;
    }

    const signatureOk = await verifyClientAuthSignature(
      decoded,
      challenge,
      attachment.version,
      this.canonicalUrls,
    );
    if (!signatureOk) {
      sendFrameQuietly(ws, encodeServerDeniesAuth("signature invalid"));
      closeQuietly(ws, 1008, "Signature invalid");
      return;
    }

    const now = Date.now();
    if (!this.hasAnyAdmitted(now)) {
      sendFrameQuietly(ws, encodeServerDeniesAuth("not authorized"));
      closeQuietly(ws, 1008, "Not authorized");
      return;
    }

    const endpointIdHex = bytesToHex(decoded.publicKey);
    const admitted = this.isAdmitted(endpointIdHex, now);
    if (
      !admitted &&
      this.countEphemeralConnections(now) >= MAX_EPHEMERAL_CONNECTIONS
    ) {
      sendFrameQuietly(ws, encodeServerDeniesAuth("not authorized"));
      closeQuietly(ws, 1008, "Ephemeral capacity reached");
      return;
    }

    const nextAttachment: SocketAttachment = {
      ...attachment,
      state: "ready",
      challengeHex: null,
      endpointId: endpointIdHex,
      registered: admitted,
      lastPeerTrafficAt: now,
    };
    writeAttachment(ws, nextAttachment);

    // Register as active for this EndpointId; demote any previous active socket.
    const existing = this.clientsByEndpoint.get(endpointIdHex) ?? [];
    const activePrev = existing.at(-1);
    if (activePrev && activePrev !== ws) {
      const prevAttachment = readAttachment(activePrev);
      if (prevAttachment) {
        sendFrameQuietly(
          activePrev,
          encodeHealthOrStatus(
            prevAttachment.version,
            IrohStatus.SameEndpointIdConnected,
          ),
        );
      }
    }
    const updated = [
      ...existing.filter((item) => {
        return item !== ws && item.readyState === WebSocket.OPEN;
      }),
      ws,
    ];
    while (updated.length > MAX_CONNS_PER_ENDPOINT) {
      const oldest = updated.shift();
      if (oldest) {
        this.buckets.delete(readAttachment(oldest)?.connId ?? "");
        closeQuietly(oldest, 1000, "Superseded connection");
      }
    }
    this.clientsByEndpoint.set(endpointIdHex, updated);

    sendFrameQuietly(ws, encodeServerConfirmsAuth());
    await this.scheduleAlarm();
  }

  private handleRelayMessage(
    ws: WebSocket,
    attachment: SocketAttachment,
    bytes: Uint8Array,
  ): void {
    const srcEidHex = attachment.endpointId;
    if (!srcEidHex) {
      closeQuietly(ws, 1011, "Missing endpointId");
      this.unregisterSocket(ws);
      return;
    }
    const decoded = decodeClientFrame(bytes);
    if (!decoded.ok) {
      closeQuietly(
        ws,
        decoded.reason === "too_large" ? 1009 : 1002,
        decoded.reason === "too_large" ? "Frame too large" : "Invalid frame",
      );
      this.unregisterSocket(ws);
      return;
    }

    const frame = decoded.frame;
    if (frame.kind === "ping") {
      sendFrameQuietly(ws, encodePong(frame.data));
      return;
    }
    if (frame.kind === "pong") {
      return;
    }
    this.forwardDatagrams(ws, attachment, srcEidHex, bytes.byteLength, frame);
  }

  private forwardDatagrams(
    ws: WebSocket,
    attachment: SocketAttachment,
    srcEidHex: string,
    frameByteLength: number,
    frame: {
      readonly dstEndpointId: Uint8Array<ArrayBuffer>;
      readonly ecnByte: number;
      readonly segmentSize: number | null;
      readonly contents: Uint8Array<ArrayBuffer>;
    },
  ): void {
    const now = Date.now();
    const dstEidHex = bytesToHex(frame.dstEndpointId);

    // Asymmetric routing gate: at least one endpoint MUST be admitted by the API.
    if (!this.isAdmitted(srcEidHex, now) && !this.isAdmitted(dstEidHex, now)) {
      const invalidAttempts = attachment.invalidAttempts + 1;
      writeAttachment(ws, { ...attachment, invalidAttempts });
      if (invalidAttempts >= MAX_UNAUTHORIZED_ATTEMPTS) {
        closeQuietly(ws, 1008, "Unauthorized peer");
        this.unregisterSocket(ws);
      }
      return;
    }

    // Per-client ingress byte rate limit.
    if (!this.consumeRateLimit(attachment.connId, frameByteLength, now)) {
      if (!attachment.rateLimitNotified) {
        writeAttachment(ws, { ...attachment, rateLimitNotified: true });
        if (attachment.version !== IROH_PROTOCOL_V1) {
          sendFrameQuietly(
            ws,
            encodeHealthOrStatus(attachment.version, IrohStatus.RateLimited),
          );
        }
      }
      return;
    }

    if (now - attachment.lastPeerTrafficAt >= 5_000) {
      writeAttachment(ws, { ...attachment, lastPeerTrafficAt: now });
    }

    const dstWs = this.clientsByEndpoint.get(dstEidHex)?.at(-1);
    const srcBytes =
      dstWs?.readyState === WebSocket.OPEN ? hexToBytes(srcEidHex) : null;
    if (!dstWs || !srcBytes) {
      return;
    }

    const outFrame = encodeRelayToClientDatagrams(
      srcBytes,
      frame.ecnByte,
      frame.segmentSize,
      frame.contents,
    );
    if (!sendFrameQuietly(dstWs, outFrame)) {
      this.unregisterSocket(dstWs);
      return;
    }

    const dstAttachment = readAttachment(dstWs);
    if (dstAttachment && now - dstAttachment.lastPeerTrafficAt >= 5_000) {
      writeAttachment(dstWs, { ...dstAttachment, lastPeerTrafficAt: now });
    }
    this.recordSentTo(srcEidHex, dstEidHex);
  }

  private recordSentTo(srcEidHex: string, dstEidHex: string): void {
    let peers = this.sentTo.get(srcEidHex);
    if (!peers) {
      peers = new Set<string>();
      this.sentTo.set(srcEidHex, peers);
    }
    if (peers.has(dstEidHex)) {
      return;
    }
    if (peers.size >= MAX_SENT_TO_PER_SENDER) {
      const oldestPeer = peers.values().next().value;
      if (oldestPeer !== undefined) {
        peers.delete(oldestPeer);
      }
    }
    peers.add(dstEidHex);
  }

  private unregisterSocket(ws: WebSocket): void {
    const attachment = readAttachment(ws);
    if (!attachment) {
      return;
    }
    this.buckets.delete(attachment.connId);
    const eidHex = attachment.endpointId;
    if (!eidHex) {
      return;
    }
    const list = this.clientsByEndpoint.get(eidHex);
    if (!list) {
      return;
    }
    const index = list.indexOf(ws);
    if (index === -1) {
      return;
    }
    const wasActive = index === list.length - 1;
    list.splice(index, 1);

    if (list.length === 0) {
      this.clientsByEndpoint.delete(eidHex);
      const notifyPeers = this.sentTo.get(eidHex);
      this.sentTo.delete(eidHex);
      if (notifyPeers) {
        const eidBytes = hexToBytes(eidHex);
        if (eidBytes) {
          const goneFrame = encodeEndpointGone(eidBytes);
          for (const peerHex of notifyPeers) {
            const peerWs = this.clientsByEndpoint.get(peerHex)?.at(-1);
            if (peerWs && peerWs.readyState === WebSocket.OPEN) {
              sendFrameQuietly(peerWs, goneFrame);
            }
          }
        }
      }
    } else if (wasActive) {
      const promoted = list.at(-1);
      if (promoted && promoted.readyState === WebSocket.OPEN) {
        const promotedAttachment = readAttachment(promoted);
        if (promotedAttachment) {
          sendFrameQuietly(
            promoted,
            encodeHealthOrStatus(
              promotedAttachment.version,
              IrohStatus.Healthy,
            ),
          );
        }
      }
    }
  }

  override async webSocketClose(
    ws: WebSocket,
    code: number,
    reason: string,
  ): Promise<void> {
    closeQuietly(
      ws,
      code === 1000 || (code >= 3000 && code <= 4999) ? code : 1000,
      reason,
    );
    this.unregisterSocket(ws);
    await this.scheduleAlarm();
  }

  override async webSocketError(ws: WebSocket): Promise<void> {
    closeQuietly(ws, 1006, "WebSocket error");
    this.unregisterSocket(ws);
    await this.scheduleAlarm();
  }

  override async alarm(): Promise<void> {
    const now = Date.now();
    this.pruneExpiredAdmissions(now);
    for (const ws of this.ctx.getWebSockets()) {
      if (ws.readyState !== WebSocket.OPEN) {
        continue;
      }
      const attachment = readAttachment(ws);
      if (!attachment) {
        closeQuietly(ws, 1011, "Invalid socket state");
        continue;
      }
      if (
        attachment.state === "challenge" &&
        now - attachment.connectedAt >= HANDSHAKE_TIMEOUT_MS
      ) {
        closeQuietly(ws, 1008, "Handshake timeout");
        this.unregisterSocket(ws);
        continue;
      }
      if (
        attachment.state === "ready" &&
        attachment.endpointId &&
        !this.isAdmitted(attachment.endpointId, now) &&
        now - attachment.lastPeerTrafficAt >= EPHEMERAL_IDLE_TIMEOUT_MS
      ) {
        closeQuietly(ws, 1000, "Idle timeout");
        this.unregisterSocket(ws);
      }
    }
    await this.scheduleAlarm();
  }
}
