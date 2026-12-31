// oxlint-disable-next-line no-restricted-imports -- this file is the api's
// CORS owner and wraps hono's cors helper into a single middleware.
import { cors } from "hono/cors";
import type { MiddlewareHandler } from "hono";
import {
  AGENT_NODE_PRESENCE_HEADER,
  CLIENT_HEADER_NAMES,
  DEVICE_FIELDS_HEADER,
  isConnectorProxyForwardHeader,
  CONNECTOR_PROXY_TARGET_HEADER,
  CONNECTOR_RETURN_HEADER,
  SESSION_TOKEN_EXPIRED_HEADER,
} from "@okouai/api-contracts/contracts/client-headers";

import { safeUrlParse } from "../signals/utils";
import { env } from "./env";

// Hono owns CORS for registered API routes directly. Their responses need
// CORS headers here because they do not pass through a frontend proxy.
const STATIC_ALLOWED_ORIGINS = Object.freeze(
  new Set(["https://okou.ai", "https://www.vm0.ai", "https://app.vm7.ai:8443"]),
);
const OKOU_APP_WORKER_PREVIEW_HOST_PATTERN =
  /^(?:staging|pr-[0-9]+)-app-okou-app-preview\.vm0\.workers\.dev$/u;

export function isOkouAppWorkerPreviewHostname(hostname: string): boolean {
  return OKOU_APP_WORKER_PREVIEW_HOST_PATTERN.test(hostname.toLowerCase());
}

export function allowedCorsOrigin(origin: string | undefined): string | null {
  if (!origin) {
    return null;
  }

  const url = safeUrlParse(origin);
  if (!url) {
    return null;
  }

  const normalizedOrigin = url.origin;
  const { hostname, protocol } = url;

  if (STATIC_ALLOWED_ORIGINS.has(normalizedOrigin)) {
    return normalizedOrigin;
  }

  const deployEnv = env("ENV");

  const allowHttpLocalhost =
    deployEnv === "development" &&
    protocol === "http:" &&
    hostname === "localhost";
  if (!allowHttpLocalhost && protocol !== "https:") {
    return null;
  }

  if (hostname.endsWith(".okou.ai")) {
    return normalizedOrigin;
  }

  if (
    deployEnv === "preview" &&
    (hostname.endsWith(".vm7.ai") ||
      hostname.endsWith(".omby.ai") ||
      (url.port === "" && isOkouAppWorkerPreviewHostname(hostname)))
  ) {
    return normalizedOrigin;
  }

  if (deployEnv === "development") {
    if (hostname === "localhost") {
      return normalizedOrigin;
    }
    if (hostname.endsWith(".vm7.ai")) {
      return normalizedOrigin;
    }
  }

  return null;
}

const firstPartyOptions = Object.freeze({
  origin: allowedCorsOrigin,
  credentials: true,
  allowMethods: ["GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS"],
  allowHeaders: [
    "Accept",
    "Content-Length",
    "Content-MD5",
    "Content-Type",
    "Date",
    "Authorization",
    "Range",
    "X-Vercel-Protection-Bypass",
    AGENT_NODE_PRESENCE_HEADER,
    CONNECTOR_RETURN_HEADER,
    DEVICE_FIELDS_HEADER,
    "X-Okou-Chat-Action",
    // Previously loaded App tabs can still send this header until reload.
    // It has no effect on routing.
    "X-Okou-API-Route",
    ...CLIENT_HEADER_NAMES,
  ],
  exposeHeaders: [SESSION_TOKEN_EXPIRED_HEADER],
  maxAge: 86_400,
});
const firstPartyCors = cors(firstPartyOptions);

const mcpCors = cors({
  origin: "*",
  allowMethods: ["POST", "GET", "DELETE", "OPTIONS"],
  allowHeaders: [
    "Authorization",
    "Content-Type",
    "Accept",
    "MCP-Protocol-Version",
    "MCP-Method",
    "MCP-Name",
    "Mcp-Session-Id",
    "Last-Event-ID",
  ],
  exposeHeaders: ["WWW-Authenticate", "MCP-Protocol-Version", "Mcp-Session-Id"],
  maxAge: 600,
});
const mcpMetadataCors = cors({ origin: "*", allowMethods: ["GET", "OPTIONS"] });

export const corsMiddleware: MiddlewareHandler = async (context, next) => {
  const { req } = context;
  if (
    req.method === "OPTIONS" &&
    /^\/api\/connector-accounts\/[^/]+\/proxy$/u.test(req.path) &&
    allowedCorsOrigin(req.header("origin"))
  ) {
    // With credentials, browsers need the actual names, not a wildcard.
    const requested = req.header("access-control-request-headers") ?? "";
    const forwarded = requested
      .toLowerCase()
      .split(",")
      .map((name) => {
        return name.trim();
      })
      .filter(isConnectorProxyForwardHeader);
    return cors({
      ...firstPartyOptions,
      allowHeaders: [
        ...firstPartyOptions.allowHeaders,
        CONNECTOR_PROXY_TARGET_HEADER,
        ...forwarded,
      ],
    })(context, next);
  }
  if (req.path === "/.well-known/oauth-protected-resource/mcp") {
    return mcpMetadataCors(context, next);
  }
  if (req.path === "/mcp") {
    const origin = req.header("Origin");
    if (origin !== undefined) {
      const url = safeUrlParse(origin);
      if (
        !url ||
        (url.protocol !== "https:" && url.protocol !== "http:") ||
        url.origin !== origin ||
        req.header("Cookie") !== undefined
      ) {
        return context.json({ error: "Forbidden Origin" }, 403);
      }
    }
    return mcpCors(context, next);
  }
  return await firstPartyCors(context, next);
};
