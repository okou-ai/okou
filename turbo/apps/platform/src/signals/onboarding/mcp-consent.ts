import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command } from "ccstate";
import { number, object, string, uuid } from "zod";
import { now } from "../../lib/time.ts";
import { resolveApiBase } from "../api-base.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { sessionStorageSignals } from "../external/session-storage.ts";
import { onboardingStatus$ } from "../okou-page/onboarding.ts";
import { ROUTES } from "../route-paths.ts";
import { detachedNavigateTo$ } from "../route.ts";
import { jsonParseOr } from "../utils.ts";

const pending = sessionStorageSignals("mcp_onboarding_consent");
const request = object({
  id: uuid(),
  owner: string(),
  expires: number(),
  query: string(),
});

// Only a routing hint. Clerk still validates the request and collects consent.
function isMcpRequest(params: URLSearchParams): boolean {
  if (!params.get("client_id") || !params.get("redirect_uri")) {
    return false;
  }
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

export const startMcpOnboarding$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const owner = get(authenticatedSessionKey$);
    const params = new URLSearchParams(location.search);
    if (!owner || !isMcpRequest(params)) {
      return false;
    }
    const switches = await get(featureSwitches$);
    signal.throwIfAborted();
    if (!switches[FeatureSwitchKey.DeveloperOnboarding]) {
      return false;
    }
    const status = await get(onboardingStatus$);
    signal.throwIfAborted();
    if (!status.needsOnboarding) {
      return false;
    }

    // Keep OAuth state, PKCE and prompt out of onboarding URLs and drafts.
    params.delete("__clerk_db_jwt");
    const id = crypto.randomUUID();
    set(
      pending.set$,
      JSON.stringify({
        id,
        owner,
        expires: now() + 15 * 60_000,
        query: params.toString(),
      }),
    );
    set(detachedNavigateTo$, ROUTES.onboarding, {
      searchParams: new URLSearchParams({ flow: "developer", mcpConsent: id }),
      replace: true,
    });
    return true;
  },
);

export const resumeMcpConsent$ = command(
  ({ get, set }, params: URLSearchParams) => {
    const id = params.get("mcpConsent");
    if (!id || params.get("flow") !== "developer") {
      return false;
    }
    const saved = request.safeParse(
      jsonParseOr(set(pending.readFresh$) ?? "null", null),
    );
    if (!saved.success || saved.data.id !== id) {
      return false;
    }
    set(pending.clear$);
    if (
      saved.data.owner !== get(authenticatedSessionKey$) ||
      saved.data.expires <= now()
    ) {
      return false;
    }
    set(detachedNavigateTo$, ROUTES.oauthConsent, {
      searchParams: new URLSearchParams(saved.data.query),
      replace: true,
    });
    return true;
  },
);
