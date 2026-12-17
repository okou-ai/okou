import { Container } from "@cloudflare/containers";
import { DurableObject } from "cloudflare:workers";

// Cloudflare Worker edge + Container host for the official upstream
// `iroh-relay 1.7.0` binary (zero fork, zero TypeScript relay protocol layer).
//
// Architecture:
// - `IrohRelay` (SQLite Durable Object): authoritative allowlist of admitted
//   Okou Ed25519 EndpointIds (hosts, sandboxes, local bridges, and authorized
//   v3 dialers) plus per-IP connection rate limiting and fail-closed gating
//   before waking the Container.
// - `IrohRelayContainer` (Cloudflare Container DO): runs official upstream
//   `iroh-relay 1.7.0` on internal HTTP port 8080 with QAD disabled and
//   `enableInternet = false`. Every incoming Ed25519-authenticated client is
//   verified by upstream `iroh-relay`'s `[access.http]` callback via
//   `outboundByHost["okou-auth.internal"]` against `IrohRelay` DO.
// - `POST /v1/iroh/revoke` deletes the endpoint from `IrohRelay` DO and
//   immediately destroys the Container instance so active sockets for the
//   revoked endpoint drop at once (authorized peers reconnect automatically).

export interface IrohRelayEnv {
  readonly IROH_RELAY?: DurableObjectNamespace<IrohRelay>;
  readonly IROH_RELAY_CONTAINER?: DurableObjectNamespace<IrohRelayContainer>;
  readonly IROH_RELAY_ENABLED?: string;
  readonly IROH_RELAY_CANONICAL_URLS?: string;
  readonly PIPE_SIGNING_SECRET?: string;
  /** Test-only static admitted EndpointIds (comma-separated 64-hex). Never set in wrangler.jsonc. */
  readonly IROH_RELAY_STATIC_EIDS?: string;
  /** Optional overrides for rate-limit / abuse controls. */
  readonly IROH_RELAY_RATE_LIMIT_BPS?: string;
  readonly IROH_RELAY_RATE_LIMIT_BURST?: string;
  readonly IROH_RELAY_MAX_CONN_PER_IP?: string;
}

const SINGLETON_RELAY_NAME = "default";
const SINGLETON_CONTAINER_NAME = "primary";
const ADMITTED_STORAGE_KEY = "admittedEndpoints";
const ENDPOINT_ID_HEX_PATTERN = /^[0-9a-f]{64}$/u;
const EXP_PATTERN = /^[1-9]\d{0,11}$/u;
const NO_CONTENT_CHALLENGE_HEADER = "X-Iroh-Challenge";
const NO_CONTENT_RESPONSE_HEADER = "X-Iroh-Response";
const NO_CONTENT_CHALLENGE_PATTERN = /^[A-Za-z0-9._-]{1,64}$/u;

const MAX_CONTROL_BODY_BYTES = 16_384;
const MAX_CONTROL_CLOCK_SKEW_SECONDS = 5 * 60;
const MAX_ADMIT_TTL_SECONDS = 24 * 60 * 60 + MAX_CONTROL_CLOCK_SKEW_SECONDS;
const MAX_ADMIT_BATCH_SIZE = 32;
const MAX_STORED_ADMITTED_ENDPOINTS = 1024;

const DEFAULT_CLIENT_RX_BYTES_PER_SEC = 64 * 1024 * 1024;
const DEFAULT_CLIENT_RX_BURST_BYTES = 16 * 1024 * 1024;
const DEFAULT_MAX_CONN_PER_IP_PER_MINUTE = 60;
const IP_WINDOW_MS = 60_000;
const MAX_TRACKED_IPS = 1024;

const INTERNAL_AUTH_HOST = "okou-auth.internal";
const INTERNAL_AUTH_URL = `http://${INTERNAL_AUTH_HOST}/v1/iroh/authorize`;
const INTERNAL_AUTH_INFO = "okou-iroh-relay-container-auth-v1";
const INTERNAL_CANONICAL_ORIGIN_HEADER = "X-Okou-Canonical-Origin";
const INTERNAL_CLIENT_IP_HEADER = "X-Okou-Client-Ip";
const INTERNAL_REVOKE_RESET_PATH = "/internal/revoke-reset";

const UTF8_ENCODER = new TextEncoder();

function hexToBytes(hex: string): Uint8Array<ArrayBuffer> {
  const out = new Uint8Array(new ArrayBuffer(hex.length / 2));
  for (let i = 0; i < out.length; i += 1) {
    out[i] = Number.parseInt(hex.slice(i * 2, i * 2 + 2), 16);
  }
  return out;
}

function bytesToHex(bytes: Uint8Array): string {
  let out = "";
  for (const byte of bytes) {
    out += byte.toString(16).padStart(2, "0");
  }
  return out;
}

function timingSafeEqualString(a: string, b: string): boolean {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i += 1) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}

/**
 * Derives the internal bearer token shared between the Worker and the
 * `iroh-relay` Container's `[access.http]` callback via HKDF-SHA256 from
 * `PIPE_SIGNING_SECRET` so no additional secret provisioning is required.
 */
export async function deriveContainerAuthToken(
  signingSecretHex: string,
): Promise<string> {
  const keyMaterial = await crypto.subtle.importKey(
    "raw",
    hexToBytes(signingSecretHex),
    "HKDF",
    false,
    ["deriveBits"],
  );
  const bits = await crypto.subtle.deriveBits(
    {
      name: "HKDF",
      hash: "SHA-256",
      salt: new Uint8Array(0),
      info: UTF8_ENCODER.encode(INTERNAL_AUTH_INFO),
    },
    keyMaterial,
    256,
  );
  return bytesToHex(new Uint8Array(bits));
}

function parsePositiveInt(
  raw: string | undefined,
  fallback: number,
  min = 1,
): number {
  if (!raw) return fallback;
  const parsed = Number.parseInt(raw, 10);
  if (!Number.isFinite(parsed) || parsed < min) return fallback;
  return parsed;
}

function parseStaticAdmittedEndpoints(raw: string | undefined): Set<string> {
  const set = new Set<string>();
  if (!raw) return set;
  for (const entry of raw.split(",")) {
    const normalized = entry.trim().toLowerCase();
    if (ENDPOINT_ID_HEX_PATTERN.test(normalized)) {
      set.add(normalized);
    }
  }
  return set;
}

function normalizeCanonicalRelayUrls(
  raw: string | undefined,
  fallbackOrigin: string,
): string {
  const urls: string[] = [];
  if (raw) {
    for (const part of raw.split(",")) {
      const trimmed = part.trim();
      if (!trimmed) continue;
      try {
        const parsed = new URL(trimmed);
        if (parsed.protocol === "https:" || parsed.protocol === "http:") {
          urls.push(`${parsed.origin}/`);
        }
      } catch {
        // Ignore malformed entries.
      }
    }
  }
  if (urls.length === 0 && fallbackOrigin) {
    try {
      const parsed = new URL(fallbackOrigin);
      if (parsed.protocol === "https:" || parsed.protocol === "http:") {
        urls.push(`${parsed.origin}/`);
      }
    } catch {
      // Ignore invalid fallback origin.
    }
  }
  return [...new Set(urls)].join(",");
}

function singleSearchParam(url: URL, name: string): string | null {
  const values = url.searchParams.getAll(name);
  return values.length === 1 ? (values[0] ?? null) : null;
}

async function verifyControlRequest(
  request: Request,
  url: URL,
  signingKey: CryptoKey | null,
  bytesFromBase64Url: (value: string) => Uint8Array<ArrayBuffer> | null,
): Promise<{ ok: true; body: string } | { ok: false; response: Response }> {
  if (!signingKey) {
    return {
      ok: false,
      response: new Response("Pipe signing secret is not configured", {
        status: 503,
      }),
    };
  }
  const rawExp = singleSearchParam(url, "exp");
  const rawSig = singleSearchParam(url, "sig");
  if (!rawExp || !EXP_PATTERN.test(rawExp) || !rawSig) {
    return {
      ok: false,
      response: new Response("Unauthorized", { status: 401 }),
    };
  }
  const exp = Number(rawExp);
  const nowSec = Math.floor(Date.now() / 1000);
  if (
    !Number.isSafeInteger(exp) ||
    exp <= nowSec ||
    exp > nowSec + MAX_CONTROL_CLOCK_SKEW_SECONDS
  ) {
    return {
      ok: false,
      response: new Response("Unauthorized", { status: 401 }),
    };
  }
  const signature = bytesFromBase64Url(rawSig);
  if (!signature) {
    return {
      ok: false,
      response: new Response("Unauthorized", { status: 401 }),
    };
  }
  const body = await request.text();
  if (UTF8_ENCODER.encode(body).byteLength > MAX_CONTROL_BODY_BYTES) {
    return {
      ok: false,
      response: new Response("Payload too large", { status: 413 }),
    };
  }
  const payload = `iroh-admit-v1:${url.pathname}:${rawExp}:${body}`;
  const valid = await crypto.subtle.verify(
    "HMAC",
    signingKey,
    signature,
    UTF8_ENCODER.encode(payload),
  );
  if (!valid) {
    return {
      ok: false,
      response: new Response("Unauthorized", { status: 401 }),
    };
  }
  return { ok: true, body };
}

/**
 * Handles the upstream `iroh-relay` `[access.http]` callback (invoked both via
 * `IrohRelayContainer.outboundByHost["okou-auth.internal"]` inside Cloudflare
 * Containers and directly on `/v1/iroh/authorize` in local/unit tests).
 */
export async function handleContainerAuthorizeRequest(
  request: Request,
  env: IrohRelayEnv,
): Promise<Response> {
  if (env.IROH_RELAY_ENABLED !== "true" || !env.IROH_RELAY) {
    return new Response("false", { status: 404 });
  }
  if (request.method !== "POST") {
    return new Response("Method not allowed", { status: 405 });
  }
  if (!env.PIPE_SIGNING_SECRET) {
    return new Response("false", { status: 503 });
  }
  const authHeader = request.headers.get("Authorization") ?? "";
  if (!authHeader.startsWith("Bearer ")) {
    return new Response("false", { status: 401 });
  }
  const presentedToken = authHeader.slice("Bearer ".length).trim();
  const expectedToken = await deriveContainerAuthToken(env.PIPE_SIGNING_SECRET);
  if (!timingSafeEqualString(presentedToken, expectedToken)) {
    return new Response("false", { status: 401 });
  }

  const rawEndpointId = (
    request.headers.get("X-Iroh-Endpoint-Id") ??
    request.headers.get("X-Iroh-NodeId") ??
    ""
  )
    .trim()
    .toLowerCase();
  if (!ENDPOINT_ID_HEX_PATTERN.test(rawEndpointId)) {
    return new Response("false", { status: 403 });
  }

  const stub = env.IROH_RELAY.get(
    env.IROH_RELAY.idFromName(SINGLETON_RELAY_NAME),
  );
  return stub.fetch(
    new Request("https://internal/internal/authorize", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ endpointId: rawEndpointId }),
    }),
  );
}

export function isIrohRelayRoute(pathname: string): boolean {
  return (
    pathname === "/relay" ||
    pathname === "/ping" ||
    pathname === "/generate_204" ||
    pathname === "/v1/iroh/admit" ||
    pathname === "/v1/iroh/revoke" ||
    pathname === "/v1/iroh/authorize"
  );
}

function handleEdgeProbe(request: Request, pathname: string): Response {
  if (request.method !== "GET" && request.method !== "HEAD") {
    return new Response("Method not allowed", { status: 405 });
  }
  if (pathname === "/ping") {
    return new Response(request.method === "HEAD" ? null : "ok", {
      status: 200,
      headers: { "Cache-Control": "no-store" },
    });
  }
  const headers = new Headers({ "Cache-Control": "no-store" });
  const challenge = request.headers.get(NO_CONTENT_CHALLENGE_HEADER);
  if (challenge) {
    if (!NO_CONTENT_CHALLENGE_PATTERN.test(challenge)) {
      return new Response("Invalid challenge", { status: 400 });
    }
    headers.set(NO_CONTENT_RESPONSE_HEADER, `response ${challenge}`);
  }
  return new Response(null, { status: 204, headers });
}

async function handleControlRoute(
  request: Request,
  url: URL,
  env: IrohRelayEnv,
  admissionNamespace: DurableObjectNamespace<IrohRelay>,
  signingKey: CryptoKey | null,
  bytesFromBase64Url: (value: string) => Uint8Array<ArrayBuffer> | null,
): Promise<Response> {
  if (request.method !== "POST") {
    return new Response("Method not allowed", { status: 405 });
  }
  const verified = await verifyControlRequest(
    request,
    url,
    signingKey,
    bytesFromBase64Url,
  );
  if (!verified.ok) {
    return verified.response;
  }
  const stub = admissionNamespace.get(
    admissionNamespace.idFromName(SINGLETON_RELAY_NAME),
  );
  const controlResponse = await stub.fetch(
    new Request(`https://internal${url.pathname}`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: verified.body,
    }),
  );
  if (
    url.pathname === "/v1/iroh/revoke" &&
    controlResponse.ok &&
    env.IROH_RELAY_CONTAINER
  ) {
    // Immediately terminate active sockets on the Container so a revoked
    // endpoint cannot keep relaying through an already-established WebSocket.
    // Authorized peers automatically reconnect and pass [access.http].
    const containerStub = env.IROH_RELAY_CONTAINER.get(
      env.IROH_RELAY_CONTAINER.idFromName(SINGLETON_CONTAINER_NAME),
    );
    await containerStub.fetch(
      new Request(`https://internal${INTERNAL_REVOKE_RESET_PATH}`, {
        method: "POST",
      }),
    );
  }
  return controlResponse;
}

async function handleRelayUpgrade(
  request: Request,
  url: URL,
  env: IrohRelayEnv,
  admissionNamespace: DurableObjectNamespace<IrohRelay>,
): Promise<Response> {
  if (
    request.method !== "GET" ||
    request.headers.get("Upgrade")?.toLowerCase() !== "websocket"
  ) {
    return new Response("WebSocket upgrade required", { status: 426 });
  }
  if (!env.IROH_RELAY_CONTAINER) {
    return new Response("Iroh relay container is not configured", {
      status: 503,
    });
  }

  const clientIp =
    request.headers.get("CF-Connecting-IP") ??
    request.headers.get("X-Forwarded-For")?.split(",")[0]?.trim() ??
    "unknown";

  // Fail closed & enforce per-IP connection budget at the edge BEFORE waking
  // or proxying to the Container.
  const admissionStub = admissionNamespace.get(
    admissionNamespace.idFromName(SINGLETON_RELAY_NAME),
  );
  const gateResponse = await admissionStub.fetch(
    new Request("https://internal/internal/check-connect", {
      method: "POST",
      headers: { [INTERNAL_CLIENT_IP_HEADER]: clientIp },
    }),
  );
  if (!gateResponse.ok) {
    return gateResponse;
  }

  // Forward only the WebSocket handshake headers upstream `iroh-relay` needs.
  const forwardHeaders = new Headers();
  forwardHeaders.set("Upgrade", "websocket");
  forwardHeaders.set("Connection", "Upgrade");
  const subprotocol = request.headers.get("Sec-WebSocket-Protocol");
  if (subprotocol) {
    forwardHeaders.set("Sec-WebSocket-Protocol", subprotocol);
  }
  forwardHeaders.set(INTERNAL_CANONICAL_ORIGIN_HEADER, url.origin);

  const containerStub = env.IROH_RELAY_CONTAINER.get(
    env.IROH_RELAY_CONTAINER.idFromName(SINGLETON_CONTAINER_NAME),
  );
  return containerStub.fetch(
    new Request("http://relay/relay", {
      method: "GET",
      headers: forwardHeaders,
    }),
  );
}

/**
 * Worker-edge entry point for the Okou `iroh-relay` endpoints.
 *
 * Production deployments set `IROH_RELAY_ENABLED = "false"` by default so
 * every relay route returns 404 without touching Durable Objects or booting
 * any Container.
 */
export async function irohRelayRequest(
  request: Request,
  env: IrohRelayEnv,
  signingKey: CryptoKey | null,
  bytesFromBase64Url: (value: string) => Uint8Array<ArrayBuffer> | null,
): Promise<Response> {
  if (env.IROH_RELAY_ENABLED !== "true" || !env.IROH_RELAY) {
    return new Response("Not found", { status: 404 });
  }
  const url = new URL(request.url);
  if (url.pathname === "/ping" || url.pathname === "/generate_204") {
    return handleEdgeProbe(request, url.pathname);
  }
  if (url.pathname === "/v1/iroh/authorize") {
    return handleContainerAuthorizeRequest(request, env);
  }
  if (url.pathname === "/v1/iroh/admit" || url.pathname === "/v1/iroh/revoke") {
    return handleControlRoute(
      request,
      url,
      env,
      env.IROH_RELAY,
      signingKey,
      bytesFromBase64Url,
    );
  }
  return handleRelayUpgrade(request, url, env, env.IROH_RELAY);
}

/**
 * Authoritative admission allowlist & edge rate-limit Durable Object for
 * Okou's `iroh-relay` Container. Holds zero relay protocol or forwarding code.
 */
export class IrohRelay extends DurableObject<IrohRelayEnv> {
  private admitted = new Map<string, number>();
  private admittedLoaded = false;
  private readonly staticAdmitted: Set<string>;
  private readonly ipConnections = new Map<string, number[]>();

  constructor(ctx: DurableObjectState, env: IrohRelayEnv) {
    super(ctx, env);
    this.staticAdmitted = parseStaticAdmittedEndpoints(
      env.IROH_RELAY_STATIC_EIDS,
    );
  }

  private async loadAdmitted(): Promise<void> {
    if (this.admittedLoaded) return;
    const stored =
      await this.ctx.storage.get<Record<string, number>>(ADMITTED_STORAGE_KEY);
    const now = Date.now();
    if (stored && typeof stored === "object") {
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
    this.admittedLoaded = true;
  }

  private async persistAdmitted(): Promise<void> {
    const obj: Record<string, number> = {};
    for (const [eid, expMs] of this.admitted.entries()) {
      obj[eid] = expMs;
    }
    await this.ctx.storage.put(ADMITTED_STORAGE_KEY, obj);
  }

  private pruneExpiredAdmitted(now: number): boolean {
    let changed = false;
    for (const [eid, expMs] of this.admitted.entries()) {
      if (expMs <= now) {
        this.admitted.delete(eid);
        changed = true;
      }
    }
    return changed;
  }

  private isAdmitted(endpointId: string, now: number): boolean {
    if (this.staticAdmitted.has(endpointId)) return true;
    const expMs = this.admitted.get(endpointId);
    if (expMs === undefined) return false;
    if (expMs <= now) {
      this.admitted.delete(endpointId);
      return false;
    }
    return true;
  }

  private hasAnyAdmitted(now: number): boolean {
    if (this.staticAdmitted.size > 0) return true;
    this.pruneExpiredAdmitted(now);
    return this.admitted.size > 0;
  }

  private allowIpConnection(ip: string, now: number): boolean {
    const limit = parsePositiveInt(
      this.env.IROH_RELAY_MAX_CONN_PER_IP,
      DEFAULT_MAX_CONN_PER_IP_PER_MINUTE,
      1,
    );
    const cutoff = now - IP_WINDOW_MS;
    const recent = (this.ipConnections.get(ip) ?? []).filter((ts) => {
      return ts > cutoff;
    });
    if (recent.length >= limit) {
      this.ipConnections.set(ip, recent);
      return false;
    }
    recent.push(now);
    if (
      !this.ipConnections.has(ip) &&
      this.ipConnections.size >= MAX_TRACKED_IPS
    ) {
      const oldestKey = this.ipConnections.keys().next().value;
      if (oldestKey !== undefined) {
        this.ipConnections.delete(oldestKey);
      }
    }
    this.ipConnections.set(ip, recent);
    return true;
  }

  override async fetch(request: Request): Promise<Response> {
    await this.loadAdmitted();
    const url = new URL(request.url);
    const now = Date.now();

    if (url.pathname === "/v1/iroh/admit") {
      return this.handleAdmit(request, now);
    }
    if (url.pathname === "/v1/iroh/revoke") {
      return this.handleRevoke(request, now);
    }
    if (url.pathname === "/internal/authorize") {
      return this.handleAuthorize(request, now);
    }
    if (url.pathname === "/internal/check-connect") {
      return this.handleCheckConnect(request, now);
    }
    return new Response("Not found", { status: 404 });
  }

  private async handleAdmit(request: Request, now: number): Promise<Response> {
    let parsed: unknown;
    try {
      parsed = await request.json();
    } catch {
      return new Response("Invalid JSON", { status: 400 });
    }
    if (typeof parsed !== "object" || parsed === null) {
      return new Response("Invalid admit payload", { status: 400 });
    }
    const record = parsed as Record<string, unknown>;
    const rawIds = record.endpointIds;
    const rawExp = record.exp;
    if (
      !Array.isArray(rawIds) ||
      rawIds.length === 0 ||
      rawIds.length > MAX_ADMIT_BATCH_SIZE
    ) {
      return new Response("Invalid endpointIds", { status: 400 });
    }
    if (typeof rawExp !== "number" || !Number.isSafeInteger(rawExp)) {
      return new Response("Invalid exp", { status: 400 });
    }
    const nowSec = Math.floor(now / 1000);
    if (rawExp <= nowSec || rawExp > nowSec + MAX_ADMIT_TTL_SECONDS) {
      return new Response("Invalid exp window", { status: 400 });
    }
    const expMs = rawExp * 1000;
    const normalizedIds: string[] = [];
    for (const item of rawIds) {
      if (typeof item !== "string") {
        return new Response("Invalid endpointId", { status: 400 });
      }
      const lower = item.trim().toLowerCase();
      if (!ENDPOINT_ID_HEX_PATTERN.test(lower)) {
        return new Response("Invalid endpointId format", { status: 400 });
      }
      normalizedIds.push(lower);
    }

    this.pruneExpiredAdmitted(now);
    for (const eid of normalizedIds) {
      const existing = this.admitted.get(eid) ?? 0;
      this.admitted.set(eid, Math.max(existing, expMs));
    }
    if (this.admitted.size > MAX_STORED_ADMITTED_ENDPOINTS) {
      const sorted = [...this.admitted.entries()].sort((a, b) => {
        return a[1] - b[1];
      });
      const excess = this.admitted.size - MAX_STORED_ADMITTED_ENDPOINTS;
      for (let i = 0; i < excess; i += 1) {
        const entry = sorted[i];
        if (entry) this.admitted.delete(entry[0]);
      }
    }
    await this.persistAdmitted();
    return new Response(null, { status: 204 });
  }

  private async handleRevoke(request: Request, now: number): Promise<Response> {
    let parsed: unknown;
    try {
      parsed = await request.json();
    } catch {
      return new Response("Invalid JSON", { status: 400 });
    }
    if (typeof parsed !== "object" || parsed === null) {
      return new Response("Invalid revoke payload", { status: 400 });
    }
    const rawId = (parsed as Record<string, unknown>).endpointId;
    if (typeof rawId !== "string") {
      return new Response("Invalid endpointId", { status: 400 });
    }
    const endpointId = rawId.trim().toLowerCase();
    if (!ENDPOINT_ID_HEX_PATTERN.test(endpointId)) {
      return new Response("Invalid endpointId format", { status: 400 });
    }

    this.pruneExpiredAdmitted(now);
    this.admitted.delete(endpointId);
    await this.persistAdmitted();
    return new Response(null, { status: 204 });
  }

  private async handleAuthorize(
    request: Request,
    now: number,
  ): Promise<Response> {
    let parsed: unknown;
    try {
      parsed = await request.json();
    } catch {
      return new Response("false", { status: 400 });
    }
    const rawId =
      typeof parsed === "object" && parsed !== null
        ? (parsed as Record<string, unknown>).endpointId
        : undefined;
    if (typeof rawId !== "string") {
      return new Response("false", { status: 403 });
    }
    const endpointId = rawId.trim().toLowerCase();
    if (!ENDPOINT_ID_HEX_PATTERN.test(endpointId)) {
      return new Response("false", { status: 403 });
    }
    if (this.pruneExpiredAdmitted(now)) {
      await this.persistAdmitted();
    }
    if (!this.isAdmitted(endpointId, now)) {
      return new Response("false", { status: 403 });
    }
    return new Response("true", {
      status: 200,
      headers: { "Content-Type": "text/plain; charset=utf-8" },
    });
  }

  private async handleCheckConnect(
    request: Request,
    now: number,
  ): Promise<Response> {
    if (this.pruneExpiredAdmitted(now)) {
      await this.persistAdmitted();
    }
    if (!this.hasAnyAdmitted(now)) {
      return new Response("No admitted endpoints", { status: 403 });
    }
    const clientIp =
      request.headers.get(INTERNAL_CLIENT_IP_HEADER) ?? "unknown";
    if (!this.allowIpConnection(clientIp, now)) {
      return new Response("Rate limit exceeded", { status: 429 });
    }
    return new Response("ok", { status: 200 });
  }
}

/**
 * Cloudflare Container Durable Object hosting the official upstream
 * `iroh-relay 1.7.0` binary (zero fork).
 *
 * Outbound internet is disabled (`enableInternet = false`). Upstream
 * `iroh-relay`'s `[access.http]` callback posts to
 * `http://okou-auth.internal/v1/iroh/authorize`, which Cloudflare intercepts
 * in-process via `ContainerProxy` -> `outboundByHost` -> `IrohRelay` DO.
 */
export class IrohRelayContainer extends Container<IrohRelayEnv> {
  override defaultPort = 8080;
  override sleepAfter = "10m";
  override enableInternet = false;
  override pingEndpoint = "relay/ping";

  static override outboundByHost = {
    [INTERNAL_AUTH_HOST]: async (
      request: Request,
      env: IrohRelayEnv,
    ): Promise<Response> => {
      return handleContainerAuthorizeRequest(request, env);
    },
  };

  override async fetch(request: Request): Promise<Response> {
    const url = new URL(request.url);
    if (
      request.method === "POST" &&
      url.pathname === INTERNAL_REVOKE_RESET_PATH
    ) {
      try {
        await this.destroy();
      } catch {
        // Container may already be stopped; ignore destroy error.
      }
      return new Response(null, { status: 204 });
    }

    if (!this.env.PIPE_SIGNING_SECRET) {
      return new Response("Pipe signing secret is not configured", {
        status: 503,
      });
    }

    const canonicalOrigin =
      request.headers.get(INTERNAL_CANONICAL_ORIGIN_HEADER) ?? "";
    const canonicalUrls = normalizeCanonicalRelayUrls(
      this.env.IROH_RELAY_CANONICAL_URLS,
      canonicalOrigin,
    );
    const bearerToken = await deriveContainerAuthToken(
      this.env.PIPE_SIGNING_SECRET,
    );
    const rateBps = String(
      parsePositiveInt(
        this.env.IROH_RELAY_RATE_LIMIT_BPS,
        DEFAULT_CLIENT_RX_BYTES_PER_SEC,
        1024,
      ),
    );
    const rateBurst = String(
      parsePositiveInt(
        this.env.IROH_RELAY_RATE_LIMIT_BURST,
        DEFAULT_CLIENT_RX_BURST_BYTES,
        1024,
      ),
    );

    this.envVars = {
      IROH_RELAY_PORT: "8080",
      IROH_RELAY_METRICS_PORT: "9090",
      IROH_RELAY_AUTH_URL: INTERNAL_AUTH_URL,
      IROH_RELAY_HTTP_BEARER_TOKEN: bearerToken,
      IROH_RELAY_RATE_LIMIT_BPS: rateBps,
      IROH_RELAY_RATE_LIMIT_BURST: rateBurst,
      ...(canonicalUrls ? { IROH_RELAY_CANONICAL_URLS: canonicalUrls } : {}),
    };

    const forwardHeaders = new Headers(request.headers);
    forwardHeaders.delete(INTERNAL_CANONICAL_ORIGIN_HEADER);
    return super.fetch(
      new Request("http://relay/relay", {
        method: request.method,
        headers: forwardHeaders,
      }),
    );
  }
}
