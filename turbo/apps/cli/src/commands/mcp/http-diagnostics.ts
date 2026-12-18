import {
  extractWWWAuthenticateParams,
  type SdkHttpError,
} from "@modelcontextprotocol/client";
import { array, literal, object, string } from "zod";

// Only expose known protocol labels. Bodies, URLs and descriptions can contain secrets.
const methods = new Set([
  "server/discover",
  "initialize",
  "tools/list",
  "tools/call",
]);
const challengeErrors = new Set([
  "invalid_request",
  "invalid_token",
  "insufficient_scope",
]);
const authError = object({
  error: literal([
    "mcp_request_denied",
    "permission_denied",
    "FORBIDDEN",
    "UNAUTHORIZED",
    "CONNECTOR_NOT_CONFIGURED",
    "TOKEN_REFRESH_FAILED",
    "invalid_token",
    "insufficient_scope",
  ]),
});
const mcpDenial = object({
  error: literal("mcp_request_denied"),
  failureReason: literal([
    "policy_missing",
    "endpoint_mismatch",
    "invalid_request",
    "tool_not_allowed",
    "arguments_denied",
    "invalid_confirmation",
    "firewall_binding_missing",
  ]),
});
const googleReasons = new Set([
  "ACCESS_TOKEN_EXPIRED",
  "ACCESS_TOKEN_SCOPE_INSUFFICIENT",
  "ACCESS_TOKEN_TYPE_UNSUPPORTED",
  "CREDENTIALS_MISSING",
  "SERVICE_DISABLED",
]);
const googleError = object({
  error: object({
    status: literal(["UNAUTHENTICATED", "PERMISSION_DENIED"]),
    details: array(object({ reason: string().optional() })).optional(),
  }),
});

function authDetails(text: unknown): string[] {
  if (typeof text !== "string") return [];
  let json: unknown;
  try {
    json = JSON.parse(text);
  } catch {
    // MCP error bodies can also be plain text.
    return [];
  }
  const denied = mcpDenial.safeParse(json);
  if (denied.success) return [denied.data.error, denied.data.failureReason];
  const code = authError.safeParse(json);
  if (code.success) return [code.data.error];
  const result = googleError.safeParse(json);
  if (!result.success) return [];
  const { status, details } = result.data.error;
  const reason = details?.find((detail) => {
    return detail.reason && googleReasons.has(detail.reason);
  })?.reason;
  return reason ? [status, reason] : [status];
}

// The SDK keeps the status and bounded error body but drops the request
// method and challenge. Keep only safe labels for this operation's last POST.
export interface McpHttpContext {
  failure?: { status: number; labels: string[] };
}

export function recordMcpPost(
  context: McpHttpContext,
  request: Request,
  response: Response,
): void {
  if (request.method !== "POST") return;
  if (response.ok) {
    delete context.failure;
    return;
  }
  const method = request.headers.get("Mcp-Method");
  const labels = method && methods.has(method) ? [method] : [];
  const scheme = response.headers
    .get("WWW-Authenticate")
    ?.split(" ", 1)[0]
    ?.toLowerCase();
  if (scheme === "bearer" || scheme === "dpop") {
    const name = scheme === "bearer" ? "Bearer" : "DPoP";
    const { error } = extractWWWAuthenticateParams(response);
    labels.push(
      error && challengeErrors.has(error) ? name + " " + error : name,
    );
  }
  context.failure = { status: response.status, labels };
}

export function mcpHttpMessage(
  error: SdkHttpError,
  context: McpHttpContext,
): string {
  const parts = ["HTTP " + error.status];
  if (context.failure?.status === error.status) {
    parts.push(...context.failure.labels);
  }
  if ([401, 403, 424, 502].includes(error.status)) {
    parts.push(...authDetails(error.data.text));
  }
  const details = "(" + parts.join(", ") + ")";
  if (error.status === 401) {
    return (
      "MCP server rejected authentication " +
      details +
      ". Reconnect the connector account and try again."
    );
  }
  return "MCP server request failed " + details;
}
