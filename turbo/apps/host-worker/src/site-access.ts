import { object, uuid } from "zod";
import {
  HOSTED_SITE_AUTH_CALLBACK_PATH,
  HOSTED_SITE_VIEWER_HEADER,
  HOSTED_SITE_AUTH_START_PATH,
  HOSTED_SITE_ACCESS_PATH,
  hostedSiteReturnPathSchema,
  type HostedSiteAccessReason,
  hostedSiteAccessDecisionSchema,
  hostedSiteAuthCodeSchema,
  hostedSiteAuthProofSchema,
  hostedSiteSessionSchema,
  hostedSiteSessionTokenSchema,
  type HostedSiteAccessDecision,
} from "@okouai/api-contracts/contracts/hosted-site-access";

export interface SiteAuthEnv {
  readonly HOSTED_SITE_AUTH_URL?: string;
  readonly HOST_DOMAIN: string;
  readonly OKOU_HOST_DOMAIN: string;
  readonly HOSTED_SITE_API_ORIGIN?: string;
  /** Supplied only after canonical domain and delivery authority resolution. */
  readonly customHostname?: string;
}

const SESSION_COOKIE = "__Host-okou-site-session";
const LOGIN_COOKIE_PREFIX = "__Host-okou-site-login-";
const LOGIN_LIFETIME_SECONDS = 10 * 60;
const MAX_SESSION_SECONDS = 7 * 24 * 60 * 60;

function authHeaders() {
  return new Headers({
    "Cache-Control": "private, no-store",
    "Referrer-Policy": "no-referrer",
    "Content-Security-Policy": "worker-src 'none'",
    "Cross-Origin-Resource-Policy": "same-origin",
  });
}

export function cookie(request: Request, name: string) {
  return (request.headers.get("Cookie") ?? "")
    .split(";")
    .map((part) => {
      return part.trim();
    })
    .find((part) => {
      return part.startsWith(`${name}=`);
    })
    ?.slice(name.length + 1);
}

export function setCookie(
  headers: Headers,
  name: string,
  value: string,
  age: number,
) {
  headers.append(
    "Set-Cookie",
    `${name}=${value}; Path=/; Secure; HttpOnly; SameSite=Lax; Max-Age=${age}`,
  );
}

function base64url(bytes: Uint8Array) {
  return btoa(String.fromCharCode(...bytes))
    .replaceAll("+", "-")
    .replaceAll("/", "_")
    .replaceAll("=", "");
}

function randomProof() {
  return base64url(crypto.getRandomValues(new Uint8Array(32)));
}

function navigation(request: Request) {
  const destination = request.headers.get("Sec-Fetch-Dest");
  return (
    request.method === "GET" &&
    (destination === "document" ||
      (!destination &&
        request.headers.get("Accept")?.startsWith("text/html") === true))
  );
}

/** Recovery UI belongs to the trusted App, never to publisher-controlled origins. */
export function hostedSiteRecoveryResponse(
  request: Request,
  env: SiteAuthEnv,
  response: Response,
  reason?: HostedSiteAccessReason,
  returnTo?: string,
): Response {
  if (
    !navigation(request) ||
    ![400, 401, 403, 404, 503].includes(response.status)
  )
    return response;
  const source = new URL(request.url);
  if (
    source.protocol !== "https:" ||
    (!source.hostname.endsWith(`.${env.OKOU_HOST_DOMAIN}`) &&
      source.hostname !== env.customHostname &&
      source.pathname !== HOSTED_SITE_AUTH_CALLBACK_PATH) ||
    (source.hostname.endsWith(`.${env.OKOU_HOST_DOMAIN}`) &&
      /^(?:pv|ps|sh)-/u.test(source.hostname)) ||
    !env.HOSTED_SITE_AUTH_URL ||
    !URL.canParse(env.HOSTED_SITE_AUTH_URL)
  )
    return response;
  const target = new URL(HOSTED_SITE_ACCESS_PATH, env.HOSTED_SITE_AUTH_URL);
  if (target.protocol !== "https:" || target.origin === source.origin)
    return response;
  // Callback query parameters contain a one-use credential, not a destination.
  const path =
    returnTo ??
    (source.pathname.startsWith("/.okou/")
      ? "/"
      : `${source.pathname}${source.search}`);
  target.searchParams.set("url", new URL(path, source.origin).href);
  target.searchParams.set(
    "reason",
    reason ??
      (response.status === 503
        ? "unavailable"
        : response.status === 401
          ? "authenticate"
          : "denied"),
  );
  const headers = authHeaders();
  for (const value of response.headers.getSetCookie())
    headers.append("Set-Cookie", value);
  headers.set("Location", target.href);
  return new Response(null, { status: 302, headers });
}

function siteIdOf(endpoint: URL) {
  const siteId = /^\/api\/host\/(?:sites|delivery)\/([^/]+)\//u.exec(
    endpoint.pathname,
  )?.[1];
  if (!siteId) throw new Error("Invalid hosted site authority endpoint");
  return siteId;
}

async function beginLogin(
  request: Request,
  env: SiteAuthEnv,
  endpoint: URL,
  headers: Headers,
  returnTo: string,
) {
  const url = new URL(request.url);
  if (!navigation(request)) {
    return new Response("Authentication required", { status: 401, headers });
  }
  if (!env.HOSTED_SITE_AUTH_URL)
    throw new Error("Hosted site sign-in is not configured");
  const bridge = new URL(env.HOSTED_SITE_AUTH_URL);
  if (
    url.protocol !== "https:" ||
    bridge.protocol !== "https:" ||
    bridge.origin === url.origin ||
    (!url.hostname.endsWith(`.${env.OKOU_HOST_DOMAIN}`) &&
      url.hostname !== env.customHostname)
  ) {
    throw new Error("Invalid hosted site sign-in origin");
  }
  const verifier = randomProof();
  const state = randomProof();
  const challenge = base64url(
    new Uint8Array(
      await crypto.subtle.digest("SHA-256", new TextEncoder().encode(verifier)),
    ),
  );
  const pending = base64url(
    new TextEncoder().encode(
      JSON.stringify({ verifier, returnTo, siteId: siteIdOf(endpoint) }),
    ),
  );
  // A cookie per flow lets separate tabs complete without overwriting each other.
  setCookie(
    headers,
    `${LOGIN_COOKIE_PREFIX}${state}`,
    pending,
    LOGIN_LIFETIME_SECONDS,
  );
  bridge.searchParams.set("siteId", siteIdOf(endpoint));
  bridge.searchParams.set("origin", url.origin);
  bridge.searchParams.set("codeChallenge", challenge);
  bridge.searchParams.set("state", state);
  bridge.searchParams.set("returnTo", returnTo);
  headers.set("Location", bridge.href);
  return new Response(null, { status: 302, headers });
}

const pendingLoginSchema = object({
  siteId: uuid(),
  verifier: hostedSiteAuthProofSchema,
  returnTo: hostedSiteReturnPathSchema,
});

function pendingLogin(value: string | undefined) {
  if (!value) return null;
  try {
    const bytes = Uint8Array.from(
      atob(value.replaceAll("-", "+").replaceAll("_", "/")),
      (c) => {
        return c.charCodeAt(0);
      },
    );
    const parsed = pendingLoginSchema.safeParse(
      JSON.parse(new TextDecoder().decode(bytes)),
    );
    return parsed.success ? parsed.data : null;
  } catch (error) {
    if (error instanceof SyntaxError || error instanceof DOMException)
      return null;
    throw error;
  }
}

export async function hostedSiteAuthCallback(
  request: Request,
  env: SiteAuthEnv,
): Promise<Response | null> {
  const url = new URL(request.url);
  if (url.pathname !== HOSTED_SITE_AUTH_CALLBACK_PATH) return null;
  const headers = authHeaders();
  const code = hostedSiteAuthCodeSchema.safeParse(url.searchParams.get("code"));
  const state = hostedSiteAuthProofSchema.safeParse(
    url.searchParams.get("state"),
  );
  const name = state.success ? `${LOGIN_COOKIE_PREFIX}${state.data}` : null;
  const pending = name ? pendingLogin(cookie(request, name)) : null;
  if (name) setCookie(headers, name, "", 0);
  if (
    request.method !== "GET" ||
    !env.HOSTED_SITE_API_ORIGIN ||
    url.protocol !== "https:" ||
    !code.success ||
    !pending
  ) {
    return hostedSiteRecoveryResponse(
      request,
      env,
      new Response("Sign-in link expired. Open the website again.", {
        status: 400,
        headers,
      }),
      "expired",
      pending?.returnTo,
    );
  }
  const exchange = new URL(
    `/api/host/sites/${pending.siteId}/sessions`,
    env.HOSTED_SITE_API_ORIGIN,
  );
  const response = await fetch(exchange, {
    method: "POST",
    redirect: "manual",
    cache: "no-store",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      origin: url.origin,
      code: code.data,
      codeVerifier: pending.verifier,
    }),
    signal: AbortSignal.any([request.signal, AbortSignal.timeout(5000)]),
  });
  if (response.status === 401) {
    return hostedSiteRecoveryResponse(
      request,
      env,
      new Response("Sign-in link expired. Open the website again.", {
        status: 401,
        headers,
      }),
      "expired",
      pending.returnTo,
    );
  }
  if (response.status !== 200)
    throw new Error("Hosted site sign-in is unavailable");
  const session = hostedSiteSessionSchema.parse(await response.json());
  const age = Math.min(
    MAX_SESSION_SECONDS,
    Math.floor((Date.parse(session.expiresAt) - Date.now()) / 1000),
  );
  if (age <= 0) throw new Error("Hosted site session has expired");
  setCookie(headers, SESSION_COOKIE, session.sessionToken, age);
  const returnTo = new URL(pending.returnTo, url.origin);
  if (
    returnTo.origin !== url.origin ||
    returnTo.pathname === HOSTED_SITE_AUTH_CALLBACK_PATH
  ) {
    throw new Error("Invalid hosted site return URL");
  }
  // Consume every callback before any document, including after a change to Public.
  headers.set("Location", returnTo.href);
  return new Response(null, { status: 303, headers });
}

export function siteSessionToken(request: Request) {
  const token = hostedSiteSessionTokenSchema.safeParse(
    cookie(request, SESSION_COOKIE),
  );
  return token.success ? token.data : undefined;
}

async function decision(endpoint: URL, signal: AbortSignal, token?: string) {
  const response = await fetch(endpoint, {
    cache: "no-store",
    redirect: "manual",
    headers: token ? { Authorization: `Bearer ${token}` } : undefined,
    signal: AbortSignal.any([signal, AbortSignal.timeout(3000)]),
  });
  if (response.status !== 200)
    throw new Error("Hosted site authority is unavailable");
  const body = hostedSiteAccessDecisionSchema.parse(await response.json());
  const viewer = response.headers.get(HOSTED_SITE_VIEWER_HEADER);
  return { body, viewer };
}

async function resolveDecision(
  endpoint: URL,
  signal: AbortSignal,
  token: string | undefined,
  delivery: boolean,
) {
  // A headerless delivery API needs an anonymous lookup to distinguish missing
  // targets from denied viewers. Remove that lookup after headerless APIs have
  // drained and are excluded from production rollback (#52928).
  const credentialed =
    token && delivery ? await decision(endpoint, signal, token) : undefined;
  if (
    credentialed?.viewer === "anonymous" ||
    credentialed?.viewer === "session"
  )
    return {
      body: credentialed.body,
      session: credentialed.viewer === "session",
    };
  const anonymous = await decision(endpoint, signal);
  if (!token || anonymous.body.decision !== "authenticate")
    return { body: anonymous.body, session: false };
  const authenticated =
    credentialed ?? (await decision(endpoint, signal, token));
  return { body: authenticated.body, session: true };
}

type DecisionMode = "access" | "delivery" | "asset-renewal";

async function liveDecision(
  endpoint: URL,
  signal: AbortSignal,
  token: string | undefined,
  mode: DecisionMode,
) {
  const checkedAt = Date.now();
  return {
    ...(await resolveDecision(endpoint, signal, token, mode !== "access")),
    checkedAt,
  };
}

// Share only the in-flight, parsed authority decision in this isolate. Each
// caller constructs its own response, cookies and R2 streams.
const renewals = new Map<
  string,
  { signal: AbortSignal; result: ReturnType<typeof liveDecision> }
>();
async function requestDecision(
  request: Request,
  endpoint: URL,
  token: string | undefined,
  mode: DecisionMode,
) {
  const { signal } = request;
  if (mode !== "asset-renewal")
    return liveDecision(endpoint, signal, token, mode);
  const key = JSON.stringify([
    new URL(request.url).origin,
    endpoint.href,
    token,
  ]);
  const pending = renewals.get(key);
  if (pending && !pending.signal.aborted) {
    try {
      const result = await pending.result;
      signal.throwIfAborted();
      return result;
    } catch (error) {
      if (signal.aborted || !pending.signal.aborted) throw error;
      // The request that owned the fetch disconnected. This caller is still live.
    }
  }
  signal.throwIfAborted();
  const result = liveDecision(endpoint, signal, token, mode);
  renewals.set(key, { result, signal });
  try {
    return await result;
  } finally {
    if (renewals.get(key)?.result === result) renewals.delete(key);
  }
}

export function siteAccessHeaders(session: boolean) {
  return session
    ? authHeaders()
    : new Headers({ "Cache-Control": "private, no-store" });
}

export function withSiteAuthHeaders(
  response: Response,
  headers: Headers,
  cacheControl = "private, no-store",
): Response {
  const output = new Headers(response.headers);
  for (const cookie of headers.getSetCookie())
    output.append("Set-Cookie", cookie);
  if (headers.has("Cache-Control")) output.set("Cache-Control", cacheControl);
  if (headers.has("Referrer-Policy"))
    output.set("Referrer-Policy", "no-referrer");
  if (headers.has("Content-Security-Policy"))
    output.append("Content-Security-Policy", "worker-src 'none'");
  if (headers.has("Cross-Origin-Resource-Policy"))
    output.set("Cross-Origin-Resource-Policy", "same-origin");
  return new Response(response.body, {
    status: response.status,
    headers: output,
  });
}

/** Public access is resolved without session or identity-provider work. */
export async function authorizeSiteRequest(
  request: Request,
  env: SiteAuthEnv,
  endpoint: URL,
  mode: DecisionMode = "access",
): Promise<
  | {
      readonly session: boolean;
      readonly checkedAt: number;
      readonly headers: Headers;
      readonly presentation?: Extract<
        HostedSiteAccessDecision,
        { allowed: true }
      >["presentation"];
      readonly response?: never;
    }
  | { readonly response: Response; readonly headers?: never }
> {
  const completed = await hostedSiteAuthCallback(request, env);
  if (completed) return { response: completed };
  const url = new URL(request.url);
  const token =
    url.pathname === HOSTED_SITE_AUTH_START_PATH
      ? undefined
      : siteSessionToken(request);
  const { body, session, checkedAt } = await requestDecision(
    request,
    endpoint,
    token,
    mode,
  );
  if (url.pathname === HOSTED_SITE_AUTH_START_PATH) {
    const returnTo = hostedSiteReturnPathSchema.safeParse(
      url.searchParams.get("returnTo"),
    );
    if (!returnTo.success)
      return {
        response: hostedSiteRecoveryResponse(
          request,
          env,
          new Response("Invalid website return path", {
            status: 400,
            headers: authHeaders(),
          }),
          "expired",
        ),
      };
    if (body.allowed) {
      const headers = authHeaders();
      headers.set("Location", new URL(returnTo.data, url.origin).href);
      return { response: new Response(null, { status: 303, headers }) };
    }
    if (body.decision === "authenticate")
      return {
        response: await beginLogin(
          request,
          env,
          endpoint,
          authHeaders(),
          returnTo.data,
        ),
      };
  }
  const headers = siteAccessHeaders(session);
  if (body.allowed)
    return { headers, presentation: body.presentation, session, checkedAt };
  if (body.decision === "deny") {
    if (!session)
      return {
        response: new Response("Not found", {
          status: 404,
          headers: authHeaders(),
        }),
      };
    return {
      response: hostedSiteRecoveryResponse(
        request,
        env,
        new Response("Access denied", { status: 403, headers }),
        "denied",
      ),
    };
  }
  return {
    response: await beginLogin(
      request,
      env,
      endpoint,
      authHeaders(),
      `${url.pathname}${url.search}`,
    ),
  };
}

export async function withHostedSiteAccess(
  request: Request,
  env: SiteAuthEnv,
  siteId: string,
  serve: () => Promise<Response>,
): Promise<Response> {
  const completed = await hostedSiteAuthCallback(request, env);
  if (completed) return completed;
  if (!env.HOSTED_SITE_API_ORIGIN)
    throw new Error("Hosted site authority is unavailable");
  const endpoint = new URL(
    `/api/host/sites/${encodeURIComponent(siteId)}/access`,
    env.HOSTED_SITE_API_ORIGIN,
  );
  endpoint.searchParams.set("origin", new URL(request.url).origin);
  const access = await authorizeSiteRequest(request, env, endpoint);
  if (access.response) return access.response;
  return withSiteAuthHeaders(await serve(), access.headers);
}
