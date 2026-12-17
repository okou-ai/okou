import { DurableObject } from "cloudflare:workers";

import {
  bytesToHex,
  bytesToHexSlice,
  CHALLENGE_BYTES,
  decodeClientAuth,
  encodeEndpointGone,
  encodeHealthOrStatus,
  encodePong,
  encodeRelayToClientDatagrams,
  encodeServerChallenge,
  encodeServerConfirmsAuth,
  encodeServerDeniesAuth,
  ENDPOINT_ID_BYTES,
  FrameType,
  hexToBytes,
  IROH_PROTOCOL_V1,
  IrohStatus,
  isIrohProtocolVersion,
  MAX_PACKET_SIZE,
  NO_CONTENT_CHALLENGE_HEADER,
  NO_CONTENT_CHALLENGE_PATTERN,
  NO_CONTENT_RESPONSE_HEADER,
  offeredProtocolVersions,
  parseCanonicalRelayUrls,
  parseSubprotocolHeader,
  PING_PAYLOAD_BYTES,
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

interface SocketState {
  connId: string;
  seq: number;
  version: IrohProtocolVersion;
  state: "challenge" | "ready";
  challengeHex: string | null;
  endpointId: string | null;
  endpointIdBytes: Uint8Array<ArrayBuffer> | null;
  registered: boolean;
  connectedAt: number;
  lastPeerTrafficAt: number;
  lastAttachmentPersistAt: number;
  invalidAttempts: number;
  rateLimitNotified: boolean;
  // Single-entry hot-path peer cache invalidated whenever `routingGeneration` changes.
  lastPeerBytes: Uint8Array<ArrayBuffer> | null;
  lastPeerHex: string | null;
  lastPeerWs: WebSocket | null;
  lastPeerState: SocketState | null;
  lastPeerGen: number;
}

const ATTACHMENT_PERSIST_INTERVAL_MS = 5_000;

function toSocketState(attachment: SocketAttachment): SocketState {
  return {
    connId: attachment.connId,
    seq: attachment.seq,
    version: attachment.version,
    state: attachment.state,
    challengeHex: attachment.challengeHex,
    endpointId: attachment.endpointId,
    endpointIdBytes: attachment.endpointId
      ? hexToBytes(attachment.endpointId)
      : null,
    registered: attachment.registered,
    connectedAt: attachment.connectedAt,
    lastPeerTrafficAt: attachment.lastPeerTrafficAt,
    lastAttachmentPersistAt: attachment.lastPeerTrafficAt,
    invalidAttempts: attachment.invalidAttempts,
    rateLimitNotified: attachment.rateLimitNotified,
    lastPeerBytes: null,
    lastPeerHex: null,
    lastPeerWs: null,
    lastPeerState: null,
    lastPeerGen: 0,
  };
}

function toSocketAttachment(state: SocketState): SocketAttachment {
  return {
    connId: state.connId,
    seq: state.seq,
    version: state.version,
    state: state.state,
    challengeHex: state.challengeHex,
    endpointId: state.endpointId,
    registered: state.registered,
    connectedAt: state.connectedAt,
    lastPeerTrafficAt: state.lastPeerTrafficAt,
    invalidAttempts: state.invalidAttempts,
    rateLimitNotified: state.rateLimitNotified,
  };
}

function matchesEndpointIdAtFrameOffset(
  frame: Uint8Array,
  cached: Uint8Array,
): boolean {
  for (let i = 0; i < ENDPOINT_ID_BYTES; i += 1) {
    if (frame[1 + i] !== cached[i]) {
      return false;
    }
  }
  return true;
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
  private readonly sockets = new Map<WebSocket, SocketState>();
  private readonly sentTo = new Map<string, Set<string>>();
  private readonly buckets = new Map<string, TokenBucket>();
  private readonly ipWindows = new Map<string, IpWindow>();
  private nextSeq = 1;
  private routingGeneration = 1;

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

  private getSocketState(ws: WebSocket): SocketState | null {
    const cached = this.sockets.get(ws);
    if (cached) {
      return cached;
    }
    const attachment = readAttachment(ws);
    if (!attachment) {
      return null;
    }
    const hydrated = toSocketState(attachment);
    this.sockets.set(ws, hydrated);
    return hydrated;
  }

  private persistSocketState(
    ws: WebSocket,
    state: SocketState,
    now: number,
  ): void {
    state.lastAttachmentPersistAt = now;
    writeAttachment(ws, toSocketAttachment(state));
  }

  private rebuildSocketIndex(): void {
    const grouped = new Map<string, { seq: number; ws: WebSocket }[]>();
    for (const ws of this.ctx.getWebSockets()) {
      const attachment = readAttachment(ws);
      if (!attachment) {
        continue;
      }
      const state = toSocketState(attachment);
      this.sockets.set(ws, state);
      if (state.seq >= this.nextSeq) {
        this.nextSeq = state.seq + 1;
      }
      if (
        state.state === "ready" &&
        state.endpointId &&
        ws.readyState === WebSocket.OPEN
      ) {
        const list = grouped.get(state.endpointId) ?? [];
        list.push({ seq: state.seq, ws });
        grouped.set(state.endpointId, list);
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
    this.routingGeneration += 1;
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
      const state = this.getSocketState(ws);
      if (
        state?.state === "ready" &&
        state.endpointId &&
        !this.isAdmitted(state.endpointId, now)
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
      const state = this.getSocketState(ws);
      if (!state) {
        continue;
      }
      if (state.state === "challenge") {
        earliest = Math.min(earliest, state.connectedAt + HANDSHAKE_TIMEOUT_MS);
      } else if (state.endpointId && !this.isAdmitted(state.endpointId, now)) {
        earliest = Math.min(
          earliest,
          state.lastPeerTrafficAt + EPHEMERAL_IDLE_TIMEOUT_MS,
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
    this.routingGeneration += 1;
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
    const initialAttachment: SocketAttachment = {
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
    };
    this.sockets.set(server, toSocketState(initialAttachment));
    writeAttachment(server, initialAttachment);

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
    const state = this.getSocketState(ws);
    if (!state) {
      closeQuietly(ws, 1011, "Invalid socket state");
      return;
    }
    if (typeof message === "string") {
      closeQuietly(ws, 1003, "Binary frames required");
      this.unregisterSocket(ws);
      return;
    }
    const bytes = new Uint8Array(message);
    if (state.state === "challenge") {
      await this.handleHandshakeMessage(ws, state, bytes);
      return;
    }
    this.handleRelayMessage(ws, state, bytes);
  }

  private async handleHandshakeMessage(
    ws: WebSocket,
    state: SocketState,
    bytes: Uint8Array,
  ): Promise<void> {
    const decoded = decodeClientAuth(bytes);
    const challenge = state.challengeHex
      ? hexToBytes(state.challengeHex)
      : null;
    if (!decoded || !challenge || challenge.byteLength !== CHALLENGE_BYTES) {
      sendFrameQuietly(ws, encodeServerDeniesAuth("invalid handshake frame"));
      closeQuietly(ws, 1002, "Invalid handshake frame");
      this.sockets.delete(ws);
      return;
    }

    const signatureOk = await verifyClientAuthSignature(
      decoded,
      challenge,
      state.version,
      this.canonicalUrls,
    );
    if (!signatureOk) {
      sendFrameQuietly(ws, encodeServerDeniesAuth("signature invalid"));
      closeQuietly(ws, 1008, "Signature invalid");
      this.sockets.delete(ws);
      return;
    }

    const now = Date.now();
    if (!this.hasAnyAdmitted(now)) {
      sendFrameQuietly(ws, encodeServerDeniesAuth("not authorized"));
      closeQuietly(ws, 1008, "Not authorized");
      this.sockets.delete(ws);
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
      this.sockets.delete(ws);
      return;
    }

    state.state = "ready";
    state.challengeHex = null;
    state.endpointId = endpointIdHex;
    state.endpointIdBytes = decoded.publicKey;
    state.registered = admitted;
    state.lastPeerTrafficAt = now;
    this.persistSocketState(ws, state, now);

    // Register as active for this EndpointId; demote any previous active socket.
    const existing = this.clientsByEndpoint.get(endpointIdHex) ?? [];
    const activePrev = existing.at(-1);
    if (activePrev && activePrev !== ws) {
      const prevState = this.getSocketState(activePrev);
      if (prevState) {
        sendFrameQuietly(
          activePrev,
          encodeHealthOrStatus(
            prevState.version,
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
        const oldestState = this.getSocketState(oldest);
        this.buckets.delete(oldestState?.connId ?? "");
        this.sockets.delete(oldest);
        closeQuietly(oldest, 1000, "Superseded connection");
      }
    }
    this.clientsByEndpoint.set(endpointIdHex, updated);
    this.routingGeneration += 1;

    sendFrameQuietly(ws, encodeServerConfirmsAuth());
    await this.scheduleAlarm();
  }

  private handleRelayMessage(
    ws: WebSocket,
    state: SocketState,
    bytes: Uint8Array,
  ): void {
    const srcEidHex = state.endpointId;
    const srcBytes = state.endpointIdBytes;
    if (!srcEidHex || !srcBytes) {
      closeQuietly(ws, 1011, "Missing endpointId");
      this.unregisterSocket(ws);
      return;
    }
    const frameByteLength = bytes.byteLength;
    if (frameByteLength === 0) {
      closeQuietly(ws, 1002, "Invalid frame");
      this.unregisterSocket(ws);
      return;
    }
    if (frameByteLength > MAX_PACKET_SIZE) {
      closeQuietly(ws, 1009, "Frame too large");
      this.unregisterSocket(ws);
      return;
    }

    const tag = bytes[0];
    if (
      tag === FrameType.ClientToRelayDatagram ||
      tag === FrameType.ClientToRelayDatagramBatch
    ) {
      const isBatch = tag === FrameType.ClientToRelayDatagramBatch;
      const minLen = 1 + ENDPOINT_ID_BYTES + 1 + (isBatch ? 2 : 0);
      if (frameByteLength < minLen) {
        closeQuietly(ws, 1002, "Invalid frame");
        this.unregisterSocket(ws);
        return;
      }
      this.forwardDatagramFrameInPlace(
        ws,
        state,
        srcEidHex,
        srcBytes,
        bytes,
        isBatch,
      );
      return;
    }
    if (tag === FrameType.Ping || tag === FrameType.Pong) {
      if (frameByteLength !== 1 + PING_PAYLOAD_BYTES) {
        closeQuietly(ws, 1002, "Invalid frame");
        this.unregisterSocket(ws);
        return;
      }
      if (tag === FrameType.Ping) {
        sendFrameQuietly(
          ws,
          encodePong(bytes.subarray(1, 1 + PING_PAYLOAD_BYTES)),
        );
      }
      return;
    }
    closeQuietly(ws, 1002, "Invalid frame");
    this.unregisterSocket(ws);
  }

  private resolveCachedPeer(
    state: SocketState,
    bytes: Uint8Array,
  ): {
    dstEidHex: string;
    dstWs: WebSocket;
    dstState: SocketState | null;
  } | null {
    if (
      state.lastPeerGen === this.routingGeneration &&
      state.lastPeerBytes !== null &&
      state.lastPeerHex !== null &&
      state.lastPeerWs !== null &&
      state.lastPeerWs.readyState === WebSocket.OPEN &&
      matchesEndpointIdAtFrameOffset(bytes, state.lastPeerBytes)
    ) {
      return {
        dstEidHex: state.lastPeerHex,
        dstWs: state.lastPeerWs,
        dstState: state.lastPeerState,
      };
    }
    return null;
  }

  private lookupAndCachePeer(
    state: SocketState,
    dstEidHex: string,
  ): { dstWs: WebSocket; dstState: SocketState | null } | null {
    const dstWs = this.clientsByEndpoint.get(dstEidHex)?.at(-1);
    if (!dstWs || dstWs.readyState !== WebSocket.OPEN) {
      return null;
    }
    const dstState = this.getSocketState(dstWs);
    if (dstState?.endpointIdBytes) {
      state.lastPeerBytes = dstState.endpointIdBytes;
      state.lastPeerHex = dstEidHex;
      state.lastPeerWs = dstWs;
      state.lastPeerState = dstState;
      state.lastPeerGen = this.routingGeneration;
    }
    return { dstWs, dstState };
  }

  private rewriteFrameForClient(
    bytes: Uint8Array,
    srcBytes: Uint8Array<ArrayBuffer>,
    isBatch: boolean,
  ): Uint8Array {
    // In-place zero-copy wire rewrite:
    //   ClientToRelayDatagram (0x04)      -> RelayToClientDatagram (0x06)
    //   ClientToRelayDatagramBatch (0x05) -> RelayToClientDatagramBatch (0x07)
    // Both pairs share identical header lengths and byte layouts; only tag,
    // 32-byte EndpointId, and masked ECN byte change.
    const ecnOffset = 1 + ENDPOINT_ID_BYTES;
    const ecnByte = (bytes[ecnOffset] ?? 0) & 0x03;
    if (isBatch) {
      const segSize =
        ((bytes[ecnOffset + 1] ?? 0) << 8) | (bytes[ecnOffset + 2] ?? 0);
      if (segSize === 0) {
        // Degenerate zero-segment batch converts to single datagram (0x06).
        return encodeRelayToClientDatagrams(
          srcBytes,
          ecnByte,
          null,
          bytes.subarray(ecnOffset + 3),
        );
      }
      bytes[0] = FrameType.RelayToClientDatagramBatch;
    } else {
      bytes[0] = FrameType.RelayToClientDatagram;
    }
    bytes.set(srcBytes, 1);
    bytes[ecnOffset] = ecnByte;
    return bytes;
  }

  private touchPeerTraffic(
    ws: WebSocket,
    state: SocketState,
    now: number,
  ): void {
    state.lastPeerTrafficAt = now;
    if (now - state.lastAttachmentPersistAt >= ATTACHMENT_PERSIST_INTERVAL_MS) {
      this.persistSocketState(ws, state, now);
    }
  }

  private forwardDatagramFrameInPlace(
    ws: WebSocket,
    state: SocketState,
    srcEidHex: string,
    srcBytes: Uint8Array<ArrayBuffer>,
    bytes: Uint8Array,
    isBatch: boolean,
  ): void {
    const now = Date.now();
    const cachedPeer = this.resolveCachedPeer(state, bytes);
    const dstEidHex =
      cachedPeer?.dstEidHex ?? bytesToHexSlice(bytes, 1, 1 + ENDPOINT_ID_BYTES);

    // Asymmetric routing gate: at least one endpoint MUST be admitted by the API.
    if (!this.isAdmitted(srcEidHex, now) && !this.isAdmitted(dstEidHex, now)) {
      state.invalidAttempts += 1;
      this.persistSocketState(ws, state, now);
      if (state.invalidAttempts >= MAX_UNAUTHORIZED_ATTEMPTS) {
        closeQuietly(ws, 1008, "Unauthorized peer");
        this.unregisterSocket(ws);
      }
      return;
    }

    // Per-client ingress byte rate limit.
    if (!this.consumeRateLimit(state.connId, bytes.byteLength, now)) {
      if (!state.rateLimitNotified) {
        state.rateLimitNotified = true;
        this.persistSocketState(ws, state, now);
        if (state.version !== IROH_PROTOCOL_V1) {
          sendFrameQuietly(
            ws,
            encodeHealthOrStatus(state.version, IrohStatus.RateLimited),
          );
        }
      }
      return;
    }

    this.touchPeerTraffic(ws, state, now);

    const target = cachedPeer ?? this.lookupAndCachePeer(state, dstEidHex);
    if (!target) {
      return;
    }

    const outFrame = this.rewriteFrameForClient(bytes, srcBytes, isBatch);
    if (!sendFrameQuietly(target.dstWs, outFrame)) {
      this.unregisterSocket(target.dstWs);
      return;
    }

    if (target.dstState) {
      this.touchPeerTraffic(target.dstWs, target.dstState, now);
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
    const state = this.getSocketState(ws);
    this.sockets.delete(ws);
    if (!state) {
      return;
    }
    this.buckets.delete(state.connId);
    const eidHex = state.endpointId;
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
    this.routingGeneration += 1;

    if (list.length === 0) {
      this.clientsByEndpoint.delete(eidHex);
      const notifyPeers = this.sentTo.get(eidHex);
      this.sentTo.delete(eidHex);
      if (notifyPeers) {
        const eidBytes = state.endpointIdBytes ?? hexToBytes(eidHex);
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
        const promotedState = this.getSocketState(promoted);
        if (promotedState) {
          sendFrameQuietly(
            promoted,
            encodeHealthOrStatus(promotedState.version, IrohStatus.Healthy),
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
      const state = this.getSocketState(ws);
      if (!state) {
        closeQuietly(ws, 1011, "Invalid socket state");
        continue;
      }
      if (
        state.state === "challenge" &&
        now - state.connectedAt >= HANDSHAKE_TIMEOUT_MS
      ) {
        closeQuietly(ws, 1008, "Handshake timeout");
        this.unregisterSocket(ws);
        continue;
      }
      if (
        state.state === "ready" &&
        state.endpointId &&
        !this.isAdmitted(state.endpointId, now) &&
        now - state.lastPeerTrafficAt >= EPHEMERAL_IDLE_TIMEOUT_MS
      ) {
        closeQuietly(ws, 1000, "Idle timeout");
        this.unregisterSocket(ws);
      }
    }
    await this.scheduleAlarm();
  }
}
