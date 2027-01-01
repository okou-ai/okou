import { createHash } from "node:crypto";

import {
  CLIENT_DISTRIBUTION_HEADER,
  CLIENT_FORCE_UPGRADE_STATUS,
  CLIENT_REQUEST_ID_HEADER,
  CLIENT_SESSION_ID_HEADER,
  CLIENT_TYPE_APP,
  CLIENT_TYPE_DESKTOP,
  CLIENT_TYPE_HEADER,
  CLIENT_TYPE_IOS,
  CLIENT_TYPE_ANDROID,
  CLIENT_VERSION_HEADER,
  CONNECTOR_PROXY_RESPONSE_SOURCE_HEADER,
  SESSION_TOKEN_EXPIRED_HEADER,
} from "@okouai/api-contracts/contracts/client-headers";
import { deviceNodeContract } from "@okouai/api-contracts/contracts/computer-use";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { MCP_VOICE_UPLOAD_TOOL } from "@okouai/api-contracts/contracts/mcp-server";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { redactedErrorFields } from "@okouai/core/log-utils";
import { command } from "ccstate";
// oxlint-disable-next-line no-restricted-imports -- app factory owns the Hono instance
import { Hono, type Context, type Next } from "hono";
import { HTTPException } from "hono/http-exception";
import { bodyLimit } from "hono/body-limit";
import { routePath } from "hono/route";

import { compareAppVersions } from "./lib/app-version";
import { corsMiddleware } from "./lib/cors";
import {
  desktopHostUpgradeMinimum,
  desktopMinimumSupportedVersion,
  desktopUpgradeRequired,
} from "./lib/desktop-compatibility";
import { desktopVersionIsSupported } from "./lib/desktop-version";
import { env } from "./lib/env";
import { providerUnavailable } from "./lib/error";
import {
  iosMinimumSupportedVersion,
  iosUpgradeRequired,
  iosDistribution,
} from "./lib/ios-client-compatibility";
import {
  androidMinimumSupportedVersion,
  androidUpgradeRequired,
  isSupportedAndroidClientVersion,
} from "./lib/android-client-compatibility";
import { flushLogs, logger, writePreviewIssue } from "./lib/log";
import {
  cookieHeaderValue,
  previewAutomationBypassSecret,
  requestHasPreviewAutomationBypassHeaderOrCookie,
  PREVIEW_BYPASS_HEADER,
} from "./lib/preview-automation-bypass";
import {
  currentRequestRuntime,
  type RequestRoute,
} from "./lib/request-runtime";
import { monotonicNow, now } from "./lib/time";
import { isSupportedWebClientVersion } from "./lib/web-client-compatibility";
import {
  runInvocation,
  type InvocationMetrics,
} from "./signals/context/request-io";
import { honoSignalHandler } from "./signals/context/route";
import {
  flushAxiom,
  getDatasetName,
  ingestToAxiom,
} from "./signals/external/axiom";
import { withClerkMcp } from "./signals/external/clerk-mcp";
import type { AuthContext } from "./types/auth";
import { clerkReadUnavailable } from "./signals/external/clerk";
import type { RouteEntry } from "./signals/route-entry";
import { configureChatRunFinishedEventDispatcher$ } from "./signals/services/chat-run-finished-event-registration.service";
import {
  isAbortError,
  normalizeThrown,
  safeSync,
  safeUrlParse,
  settleIncludingAbort,
} from "./signals/utils";

const L = logger("App");

const initializeApiServices$ = command(({ set }): void => {
  set(configureChatRunFinishedEventDispatcher$);
});

const AUTH_PATHS = ["/sign-in", "/sign-up"] as const;
const PREVIEW_AUTOMATION_BYPASS_ERROR = "Preview automation bypass required";
const BYPASS_FINGERPRINT_LENGTH = 12;
interface ClientHeaderLogFields {
  readonly x_client_version?: string;
  readonly x_client_type?: string;
  readonly x_client_distribution?: ReturnType<typeof iosDistribution>;
  readonly ios_minimum_supported_version?: string | null;
  readonly x_client_session_id?: string;
  readonly x_client_request_id?: string;
}

interface AxiomRequestLogFields
  extends ClientHeaderLogFields, Record<string, unknown> {
  readonly _time: string;
  readonly method: string;
  readonly status: number;
  readonly host: string;
  readonly request_time_ms: number;
  readonly body_bytes_sent?: number;
  readonly remote_addr?: string;
  readonly user_agent?: string;
}

function redirectToApp(context: Context): Response {
  const incoming = new URL(context.req.url);
  const target = new URL(
    `${incoming.pathname}${incoming.search}`,
    env("APP_URL"),
  );
  return context.redirect(target.toString());
}

function requestRouteTemplate(context: Context): string | undefined {
  const path = routePath(context);
  return path && path !== "*" && path !== "/*" ? path : undefined;
}

// A global middleware can answer before any candidate route runs.
function requestRoute(context: Context): RequestRoute {
  const template = requestRouteTemplate(context);
  if (template) {
    return { path_template: template };
  }
  if (isCorsPreflightRequest(context)) {
    return { request_kind: "cors_preflight" };
  }
  if (context.get("clientUpgradeRequired") === true) {
    return { request_kind: "client_upgrade" };
  }
  return { request_kind: "unknown" };
}

function presentHeaderValue(value: string | null): string | undefined {
  const trimmed = value?.trim();
  return trimmed || undefined;
}

function requestHeader(context: Context, name: string): string | undefined {
  return presentHeaderValue(context.req.raw.headers.get(name));
}

function requestHasPreviewAutomationBypass(
  context: Context,
  secret: string,
): boolean {
  if (
    requestHasPreviewAutomationBypassHeaderOrCookie(context.req.raw, secret)
  ) {
    return true;
  }
  const url = safeUrlParse(context.req.url);
  return url?.searchParams.get(PREVIEW_BYPASS_HEADER) === secret;
}

function isCorsPreflightRequest(context: Context): boolean {
  return (
    context.req.method === "OPTIONS" &&
    Boolean(requestHeader(context, "origin")) &&
    Boolean(requestHeader(context, "access-control-request-method"))
  );
}

// External server-to-server webhook callers cannot present the preview bypass
// secret, so the preview automation guard must let their paths through even on
// protected preview/staging deployments. This covers every third-party and
// runner webhook (Stripe/Clerk/GitHub/... and `/api/webhooks/agent/*`). Each of
// these endpoints authenticates its own requests (webhook signatures, runner
// auth tokens), so exempting them from the preview guard does not widen access.
// Browser-driven OAuth callbacks are intentionally excluded: they carry the
// bypass cookie and stay behind the guard.
function isPreviewAutomationBypassExemptPath(context: Context): boolean {
  return context.req.path.startsWith("/api/webhooks/");
}

function bypassFingerprint(value: string | undefined): string | undefined {
  if (!value) {
    return undefined;
  }
  return createHash("sha256")
    .update(value)
    .digest("hex")
    .slice(0, BYPASS_FINGERPRINT_LENGTH);
}

function previewAutomationBypassDebug(context: Context, secret: string) {
  const url = safeUrlParse(context.req.url);
  return {
    expected: bypassFingerprint(secret),
    header: bypassFingerprint(requestHeader(context, PREVIEW_BYPASS_HEADER)),
    query: bypassFingerprint(
      url?.searchParams.get(PREVIEW_BYPASS_HEADER) ?? undefined,
    ),
    cookie: bypassFingerprint(
      cookieHeaderValue(
        requestHeader(context, "cookie"),
        PREVIEW_BYPASS_HEADER,
      ),
    ),
    cookieHeaderPresent: Boolean(requestHeader(context, "cookie")),
  };
}

async function previewAutomationBypassMiddleware(
  context: Context,
  next: Next,
): Promise<Response | void> {
  const secret = previewAutomationBypassSecret();
  if (
    !secret ||
    isCorsPreflightRequest(context) ||
    isPreviewAutomationBypassExemptPath(context) ||
    requestHasPreviewAutomationBypass(context, secret)
  ) {
    await next();
    return;
  }

  return context.json(
    {
      error: PREVIEW_AUTOMATION_BYPASS_ERROR,
      debug: previewAutomationBypassDebug(context, secret),
    },
    403,
  );
}

function clientHeaderLogFields(context: Context): ClientHeaderLogFields {
  const clientVersion = requestHeader(context, CLIENT_VERSION_HEADER);
  const clientType = requestHeader(context, CLIENT_TYPE_HEADER);
  const clientSessionId = requestHeader(context, CLIENT_SESSION_ID_HEADER);
  const clientRequestId = requestHeader(context, CLIENT_REQUEST_ID_HEADER);
  const channel =
    clientType === CLIENT_TYPE_IOS
      ? iosDistribution(requestHeader(context, CLIENT_DISTRIBUTION_HEADER))
      : undefined;

  return {
    ...(channel
      ? {
          x_client_distribution: channel,
          ios_minimum_supported_version: iosMinimumSupportedVersion(channel),
        }
      : {}),
    ...(clientVersion ? { x_client_version: clientVersion } : {}),
    ...(clientType ? { x_client_type: clientType } : {}),
    ...(clientSessionId ? { x_client_session_id: clientSessionId } : {}),
    ...(clientRequestId ? { x_client_request_id: clientRequestId } : {}),
  };
}

function requireClientUpgrade(
  context: Context,
  body:
    | { error: string }
    | ReturnType<typeof desktopUpgradeRequired>["body"]
    | ReturnType<typeof iosUpgradeRequired>
    | ReturnType<typeof androidUpgradeRequired>,
): Response {
  context.set("clientUpgradeRequired", true);
  return context.json(body, CLIENT_FORCE_UPGRADE_STATUS, {
    "Cache-Control": "no-store",
  });
}

function isHostRefresh(context: Context): boolean {
  const { state, realtimeToken } = deviceNodeContract;
  const { method, path } = context.req;
  return (
    (method === state.method && path === state.path) ||
    (method === realtimeToken.method && path === realtimeToken.path)
  );
}

async function clientCompatibilityMiddleware(
  context: Context,
  next: Next,
): Promise<Response | void> {
  const clientVersion = requestHeader(context, CLIENT_VERSION_HEADER);
  // Installed clients must retain a public recovery path after business API exclusion.
  if (
    !clientVersion ||
    (context.req.method === "GET" &&
      context.req.path === "/api/android/updates")
  ) {
    await next();
    return;
  }
  const clientType = requestHeader(context, CLIENT_TYPE_HEADER);
  if (
    clientType === CLIENT_TYPE_APP &&
    !isSupportedWebClientVersion(clientVersion)
  ) {
    return requireClientUpgrade(context, { error: "Client update required" });
  }

  // The Computers view polls between version checks, even on a Mac that
  // never registers as a host.
  if (
    clientType === CLIENT_TYPE_DESKTOP &&
    context.req.method === remoteDevicesContract.list.method &&
    context.req.path === remoteDevicesContract.list.path
  ) {
    const minimum = desktopMinimumSupportedVersion();
    if (
      minimum !== null &&
      !desktopVersionIsSupported(clientVersion, minimum)
    ) {
      return requireClientUpgrade(
        context,
        desktopUpgradeRequired(minimum).body,
      );
    }
  }

  // An already-running host can renew presence without registering again.
  // Deliver the upgrade before the shared v3 route parses its old body.
  if (isHostRefresh(context)) {
    const minimum = desktopHostUpgradeMinimum(context.req.raw.headers);
    if (minimum !== null) {
      return requireClientUpgrade(
        context,
        desktopUpgradeRequired(minimum).body,
      );
    }
  }

  if (clientType === CLIENT_TYPE_IOS) {
    const channel = iosDistribution(
      requestHeader(context, CLIENT_DISTRIBUTION_HEADER),
    );
    const minimumSupportedVersion = iosMinimumSupportedVersion(channel);
    if (
      minimumSupportedVersion !== null &&
      (compareAppVersions(clientVersion, minimumSupportedVersion) ?? 0) < 0
    ) {
      return requireClientUpgrade(
        context,
        iosUpgradeRequired(minimumSupportedVersion, channel),
      );
    }
  }

  if (clientType === CLIENT_TYPE_ANDROID) {
    const minimumSupportedVersion = androidMinimumSupportedVersion();
    if (
      minimumSupportedVersion !== null &&
      !isSupportedAndroidClientVersion(clientVersion)
    ) {
      return requireClientUpgrade(
        context,
        androidUpgradeRequired(minimumSupportedVersion),
      );
    }
  }

  await next();
}

function requestHost(context: Context): string {
  const headerHost = requestHeader(context, "host");
  if (headerHost) {
    return headerHost;
  }
  return safeUrlParse(context.req.url)?.host ?? "";
}

function firstForwardedAddress(value: string | undefined): string | undefined {
  return presentHeaderValue(value?.split(",")[0] ?? null);
}

function requestRemoteAddress(context: Context): string | undefined {
  return (
    firstForwardedAddress(requestHeader(context, "x-forwarded-for")) ??
    requestHeader(context, "x-real-ip") ??
    requestHeader(context, "cf-connecting-ip")
  );
}

function responseBodyBytes(response: Response): number | undefined {
  const raw = response.headers.get("content-length");
  if (!raw) {
    return undefined;
  }
  const value = Number(raw);
  return Number.isFinite(value) && value >= 0 ? value : undefined;
}

function axiomRequestLogEvent(
  context: Context,
  startedAt: number,
): AxiomRequestLogFields & RequestRoute {
  const response = context.res;
  const bodyBytes = responseBodyBytes(response);
  const remoteAddress = requestRemoteAddress(context);
  const userAgent = requestHeader(context, "user-agent");

  return {
    _time: new Date(startedAt).toISOString(),
    method: context.req.method,
    status: response.status,
    ...(response.status === 401 &&
      response.headers.get(SESSION_TOKEN_EXPIRED_HEADER) === "1" && {
        session_rejection: "token-expired",
      }),
    host: requestHost(context),
    ...requestRoute(context),
    request_time_ms: Math.max(0, now() - startedAt),
    ...(bodyBytes !== undefined ? { body_bytes_sent: bodyBytes } : {}),
    ...(remoteAddress ? { remote_addr: remoteAddress } : {}),
    ...(userAgent ? { user_agent: userAgent } : {}),
    ...clientHeaderLogFields(context),
  };
}

interface RequestLifecycleTiming {
  readonly startedAt: number;
  readonly startedMonotonicAt: number;
  requestTimeMs: number;
  foregroundTimeMs: number;
  handlerFailed: boolean;
}

function recordRequestLifecycle(
  context: Context,
  timing: RequestLifecycleTiming,
  lifecycle: InvocationMetrics,
): Promise<void> | undefined {
  const ingested = safeSync(() => {
    const lifecycleTimeMs = Math.max(
      0,
      monotonicNow() - timing.startedMonotonicAt,
    );
    return ingestToAxiom(getDatasetName("web-logs"), [
      {
        ...axiomRequestLogEvent(context, timing.startedAt),
        type: "request_lifecycle",
        ...currentRequestRuntime()?.dbDiagnostics.failure,
        ...context.get("sandboxRelay"),
        ...(!timing.handlerFailed &&
          context.res.ok &&
          context.get("artifactUpload")),
        request_time_ms: timing.requestTimeMs + lifecycle.joinTimeMs,
        request_io_join_ms: lifecycle.joinTimeMs,
        request_hint_failures: lifecycle.ioFailures.hints,
        request_telemetry_failures: lifecycle.ioFailures.telemetry,
        lifecycle_time_ms: lifecycleTimeMs,
        background_time_ms: Math.max(
          0,
          lifecycleTimeMs - timing.foregroundTimeMs - lifecycle.joinTimeMs,
        ),
        lifecycle_error: context.res.status >= 500 || timing.handlerFailed,
      },
    ]);
  });
  if ("ok" in ingested && ingested.ok && !currentRequestRuntime()) {
    return flushAxiom();
  }
  return undefined;
}

// Temporary PR-only comparison. No endpoint, database call or real data.
function previewIssueMode(context: Context) {
  if (
    !isCorsPreflightRequest(context) ||
    context.req.path !== "/" ||
    requestHeader(context, "origin") !== "https://issues-abe783cf.invalid" ||
    env("ENV") !== "preview" ||
    env("APP_URL") !== "https://pr-62035-app.omby.ai" ||
    !currentRequestRuntime()
  ) {
    return undefined;
  }
  return requestHeader(context, "x-okou-preview-mode");
}

function previewIssueProbe(context: Context, next: Next) {
  if (previewIssueMode(context)) {
    const kind = requestHeader(context, "x-okou-preview-case");
    if (kind === "type") {
      throw new TypeError("hidden_preview_type_abe783cf");
    }
    const cause = {
      severity: "ERROR",
      code: "42P01",
      detail: "hidden_preview_detail_abe783cf",
    };
    if (kind === "another-site") {
      throw new Error("Failed query: SELECT 'hidden_preview_alt_abe783cf'", {
        cause,
      });
    }
    if (kind === "db" || kind === "repeat") {
      const value =
        kind === "db"
          ? "hidden_preview_first_abe783cf"
          : "hidden_preview_repeat_abe783cf";
      throw new Error(
        `Failed query: SELECT '${value}'\n    at hidden_preview_fake.js:7:9`,
        { cause },
      );
    }
  }
  return next();
}

function handleError(
  error: Error,
  context: Context,
  captureException?: (error: unknown) => void,
): Response {
  if (isAbortError(error)) {
    return context.json({ error: "Internal server error" }, 500);
  }

  const unavailable = clerkReadUnavailable(error);
  if (unavailable) {
    const route = requestRouteTemplate(context);
    L.error("Clerk read unavailable during request", {
      type: "provider_unavailable",
      provider: "clerk",
      provider_status: unavailable.providerStatus,
      failure_class: unavailable.failureClass,
      method: context.req.method,
      ...(route ? { route } : {}),
      ...clientHeaderLogFields(context),
    });
    const response = providerUnavailable(
      "Authentication provider is temporarily unavailable",
    );
    return context.json(response.body, response.status, {
      "Cache-Control": "no-store",
    });
  }

  if (!(error instanceof HTTPException) || error.status >= 500) {
    // Hono turns the exception into a response before the Worker can observe it.
    if (currentRequestRuntime()) {
      const fields = {
        type: "unhandled_request_error",
        method: context.req.method,
        ...requestRoute(context),
        status: error instanceof HTTPException ? error.status : 500,
        ...redactedErrorFields(error),
      };
      const mode = previewIssueMode(context);
      if (!mode || !writePreviewIssue(mode, fields)) {
        L.error("Unhandled request error", fields);
      }
    }
    captureException?.(error);
  }

  if (error instanceof HTTPException) {
    return error.getResponse();
  }

  return context.json({ error: "Internal server error" }, 500);
}

export interface CreateAppWithRoutesOptions {
  readonly captureException?: (error: unknown) => void;
  readonly signal: AbortSignal | (() => AbortSignal);
  readonly routes: readonly RouteEntry[];
  /** Only for the in-process app serving the explicit MCP tool allowlist. */
  readonly mcpToolAuth?: Extract<AuthContext, { tokenType: "oauth" }>;
}

export function createAppWithRoutes({
  captureException,
  mcpToolAuth,
  routes,
  signal,
}: CreateAppWithRoutesOptions): Hono {
  const app = new Hono();
  app.onError((error, context) => {
    return handleError(error, context, captureException);
  });

  app.use("*", (context, next) => {
    if (mcpToolAuth) {
      context.set("mcpToolAuth", mcpToolAuth);
    }
    return normalizeThrown(next);
  });

  app.use("*", (context, next) => {
    const runtime = currentRequestRuntime();
    if (!runtime) {
      return next();
    }
    return next().finally(() => {
      runtime.observeHttp(
        context.req.method,
        requestRoute(context),
        context.res.status,
      );
    });
  });

  app.use("*", async (c, next) => {
    const timing: RequestLifecycleTiming = {
      startedAt: now(),
      startedMonotonicAt: monotonicNow(),
      requestTimeMs: 0,
      foregroundTimeMs: 0,
      handlerFailed: false,
    };
    await runInvocation(
      async () => {
        const result = await settleIncludingAbort(next);
        // Measure handler time and the final request I/O join separately.
        timing.requestTimeMs = Math.max(0, now() - timing.startedAt);
        timing.foregroundTimeMs = Math.max(
          0,
          monotonicNow() - timing.startedMonotonicAt,
        );
        timing.handlerFailed = !result.ok;
        if (!result.ok) {
          throw result.error;
        }
      },
      (result) => {
        return recordRequestLifecycle(c, timing, result);
      },
    );
  });

  app.use("*", previewIssueProbe);
  // Browser cross-origin requests (e.g. https://app.okou.ai -> api.okou.ai). Must
  // wrap access checks as well as route handlers so preview denials remain
  // readable and OPTIONS preflight short-circuits before authentication.
  app.use("*", corsMiddleware);
  // Access and version checks can answer before the proxy handler runs.
  // Only a forwarded response already carries the source and exposes it.
  app.use(connectorAccountsContract.proxyGet.path, async (context, next) => {
    await next();
    const { headers } = context.res;
    if (!headers.has(CONNECTOR_PROXY_RESPONSE_SOURCE_HEADER)) {
      headers.set(CONNECTOR_PROXY_RESPONSE_SOURCE_HEADER, "okou");
      headers.append(
        "Access-Control-Expose-Headers",
        CONNECTOR_PROXY_RESPONSE_SOURCE_HEADER,
      );
    }
  });
  app.use("*", previewAutomationBypassMiddleware);
  const mcpLimit = bodyLimit({ maxSize: 64 * 1024 });
  // Up to 256 base64 packets of 1,700 characters plus the JSON-RPC envelope.
  // The modern MCP transport checks both headers against the request body.
  const voiceLimit = bodyLimit({ maxSize: 512 * 1024 });
  app.use("/mcp", (context, next) => {
    const { headers } = context.req.raw;
    const voice =
      headers.get("mcp-protocol-version") === "2026-07-28" &&
      headers.get("mcp-method") === "tools/call" &&
      headers.get("mcp-name") === MCP_VOICE_UPLOAD_TOOL;
    return voice ? voiceLimit(context, next) : mcpLimit(context, next);
  });

  // Only Node owns a buffered application logger. Workers emit structured logs.
  app.use("*", async (c, next) => {
    await next();
    if (!currentRequestRuntime()) {
      await settleIncludingAbort(flushLogs());
    }
  });

  app.use("*", clientCompatibilityMiddleware);

  for (const path of AUTH_PATHS) {
    app.get(path, redirectToApp);
    app.get(`${path}/*`, redirectToApp);
  }

  const getSignal =
    typeof signal === "function"
      ? signal
      : () => {
          return signal;
        };

  // A route is registered at the path its contract declares. Registration
  // does not reject a repeated method and path, because test apps
  // deliberately compose overlapping route slices; Hono answers a duplicate
  // with its first registration.
  for (const entry of routes) {
    const { route } = entry;
    const routeHandler = honoSignalHandler(entry.handler, route, getSignal, {
      initializeServices$: initializeApiServices$,

      requestBodyPolicy: entry.requestBodyPolicy,
      responseTransforms: entry.responseTransforms,
    });
    app.on(route.method, route.path, withClerkMcp(route.path, routeHandler));
  }

  app.notFound((context) => {
    return context.json({ error: "Not found" }, 404);
  });

  return app;
}
