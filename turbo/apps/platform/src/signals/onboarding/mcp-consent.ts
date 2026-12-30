import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { computed } from "ccstate";
import { resolveApiBase } from "../api-base.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { onboardingStatus$ } from "../okou-page/onboarding.ts";
import { searchParams$ } from "../route.ts";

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
  const switches = await get(featureSwitches$);
  if (
    !switches[FeatureSwitchKey.DeveloperOnboarding] ||
    !(await get(onboardingStatus$)).needsOnboarding
  ) {
    return null;
  }
  return {
    oauthClientId,
    redirectUri,
    scope: params.get("scope") ?? undefined,
  };
});
