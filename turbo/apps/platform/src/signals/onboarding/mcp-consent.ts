import { command, computed, state } from "ccstate";
import { resolveApiBase } from "../api-base.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { onboardingStatus$ } from "../okou-page/onboarding.ts";
import { searchParams$ } from "../route.ts";

export const MCP_EXAMPLES = ["computer", "agents", "files", "apps"] as const;
export type McpExampleId = (typeof MCP_EXAMPLES)[number];

const mcpExampleTabState$ = state<McpExampleId>("computer");
const mcpExampleAutoPlayState$ = state(true);

export const mcpExampleTab$ = computed((get) => {
  return get(mcpExampleTabState$);
});

export const mcpExampleAutoPlay$ = computed((get) => {
  return get(mcpExampleAutoPlayState$);
});

export const selectMcpExample$ = command(({ set }, id: McpExampleId) => {
  set(mcpExampleTabState$, id);
  set(mcpExampleAutoPlayState$, false);
});

export const advanceMcpExample$ = command(({ get, set }) => {
  if (!get(mcpExampleAutoPlayState$)) {
    return;
  }
  const current = get(mcpExampleTabState$);
  const nextIndex = (MCP_EXAMPLES.indexOf(current) + 1) % MCP_EXAMPLES.length;
  set(mcpExampleTabState$, MCP_EXAMPLES[nextIndex]);
});

export const stopMcpExampleAutoPlay$ = command(({ set }) => {
  set(mcpExampleAutoPlayState$, false);
});

// These hints only select examples. Clerk owns request validation and consent.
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

export const mcpConsentRequest$ = computed(async (get) => {
  const params = get(searchParams$);
  const oauthClientId = params.get("client_id");
  const redirectUri = params.get("redirect_uri");
  if (
    !oauthClientId ||
    !redirectUri ||
    !isMcpRequest(params) ||
    !get(authenticatedSessionKey$)
  ) {
    return null;
  }
  if (!(await get(onboardingStatus$)).needsOnboarding) {
    return null;
  }
  return {
    oauthClientId,
    redirectUri,
    scope: params.get("scope") ?? undefined,
  };
});
