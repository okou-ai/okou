import { authContract } from "@okouai/api-contracts/contracts/auth";
import { mcpServerContract } from "@okouai/api-contracts/contracts/mcp-server";
import type { Handler } from "hono";
import { parseAccept } from "hono/utils/accept";
import { httpError, providerUnavailable } from "../../lib/error";
import { env } from "../../lib/env";
import {
  clerkMcpEnabled,
  DEBUG_MCP_RESOURCE,
  MCP_DEFAULT_SCOPES,
  mcpServerConfig,
} from "../../lib/mcp-server-config";
import { serveClerkMcp } from "./clerk";

// Clerk grants refresh tokens independently of the challenge.
const challengeScopes = MCP_DEFAULT_SCOPES.filter((scope) => {
  return scope !== "offline_access";
});

function isBrowserNavigation({ method, headers }: Request): boolean {
  if (
    method !== "GET" ||
    headers.get("sec-fetch-dest") !== "document" ||
    headers.has("authorization") ||
    headers.has("mcp-protocol-version") ||
    headers.has("mcp-session-id") ||
    headers.has("last-event-id")
  ) {
    return false;
  }
  const accepted = parseAccept(headers.get("accept")?.toLowerCase() ?? "");
  return (
    accepted.some(({ type, q }) => {
      return type === "text/html" && q > 0;
    }) &&
    !accepted.some(({ type, q }) => {
      return type === "text/event-stream" && q > 0;
    })
  );
}

// Wrap only the registered MCP route handlers. In particular native OAuth,
// browser sessions and ordinary API requests never enter this adapter.
export function withClerkMcp(path: string, handler: Handler): Handler {
  const debug = path === authContract.debugMcp.path;
  if (!debug && path !== mcpServerContract.request.path) {
    return handler;
  }
  return async (context, next) => {
    // Keep the setup page public across both OAuth modes. The site picks the locale.
    if (!debug && isBrowserNavigation(context.req.raw)) {
      context.header("Cache-Control", "no-store");
      return context.redirect("https://www.okou.ai/mcp", 302);
    }
    if (!clerkMcpEnabled()) {
      return await handler(context, next);
    }
    context.header("Cache-Control", "no-store");
    const resourceUrl = debug
      ? DEBUG_MCP_RESOURCE
      : mcpServerConfig()?.resource;
    const issuer = env("MCP_OAUTH_ISSUER");
    const response =
      resourceUrl && issuer
        ? await serveClerkMcp(
            context,
            {
              resourceUrl,
              issuer,
              debug,
              challengeScopes: debug ? ["okou:debug:read"] : challengeScopes,
            },
            async () => {
              return (await handler(context, next)) ?? context.res;
            },
          )
        : undefined;
    if (!response) {
      return context.json(
        providerUnavailable("OAuth verification is temporarily unavailable")
          .body,
        503,
      );
    }
    // The identity probe keeps the API error contract. Debug serves the
    // public MCP challenge at its own origin.
    if (debug && response.status === 401) {
      return context.json(
        httpError(401, "UNAUTHORIZED", "Not authenticated").body,
        401,
      );
    }
    return response;
  };
}
