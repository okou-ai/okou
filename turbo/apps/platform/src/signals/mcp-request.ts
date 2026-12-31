import { resolveApiBase } from "./api-base.ts";
import { ROUTES } from "./route-paths.ts";

// The fragment stays in the app. Clerk forwards the query to its consent
// endpoint, so adding a parameter there would change the OAuth request.
export const MCP_SIGNUP_FRAGMENT = "#okou-mcp-signup";

function isMcpRequest(params: URLSearchParams): boolean {
  const resources = params.getAll("resource");
  if (resources.length) {
    const api = resolveApiBase();
    return resources.some((resource) => {
      return (
        resource === api + "/mcp" ||
        (api === "https://api.okou.ai" && resource === "https://okou.ai/mcp")
      );
    });
  }
  // Clients without a resource indicator can send the MCP challenge scopes.
  const scopes = params.get("scope")?.split(/\s+/u);
  return (
    scopes?.includes("okou:chat:read") === true &&
    scopes.includes("okou:connector:request")
  );
}

// These are display and analytics hints only. Clerk validates the request.
export function mcpConsentRequest(params: URLSearchParams) {
  const oauthClientId = params.get("client_id");
  const redirectUri = params.get("redirect_uri");
  if (!oauthClientId || !redirectUri || !isMcpRequest(params)) {
    return null;
  }
  return {
    oauthClientId,
    redirectUri,
    scope: params.get("scope") ?? undefined,
  };
}

export function mcpSignupRedirect(destination: string): string {
  const url = new URL(destination);
  if (
    url.origin === location.origin &&
    url.pathname === ROUTES.oauthConsent &&
    !url.hash &&
    mcpConsentRequest(url.searchParams)
  ) {
    url.hash = MCP_SIGNUP_FRAGMENT;
    return url.href;
  }
  return destination;
}
