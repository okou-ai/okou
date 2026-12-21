import { array, string } from "zod";
import { computed, type Computed } from "ccstate";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { isGmailConnector } from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import type { ConnectorRuntimeMethod } from "./connector-catalog-runtime.service";
import { createUserFeatureSwitchContext } from "./feature-switches.service";

const oauthScopesSchema = array(string());
const GMAIL_FILTER_SCOPE =
  "https://www.googleapis.com/auth/gmail.settings.filters";

export function gmailFilterScopeEnabled(
  identity$: Computed<{ readonly orgId: string; readonly userId: string }>,
) {
  const features$ = createUserFeatureSwitchContext(identity$);
  return computed(async (get) => {
    return isFeatureEnabled(
      FeatureSwitchKey.GmailFilterScope,
      await get(features$),
    );
  });
}

// Extend only this user's consent request. The shared catalog describes
// baseline access for existing grants, including mail and draft operations.
export function oauthRequestMethod(
  { connectorSlug, authMethodId, method }: ConnectorRuntimeMethod,
  requestFilters: boolean,
) {
  const { grant } = method;
  if (
    !requestFilters ||
    !isGmailConnector(connectorSlug) ||
    authMethodId !== "oauth" ||
    grant.kind !== "auth-code" ||
    grant.scopes.includes(GMAIL_FILTER_SCOPE)
  ) {
    return method;
  }
  return {
    ...method,
    grant: { ...grant, scopes: [...grant.scopes, GMAIL_FILTER_SCOPE] },
  };
}

export function resolveOAuthRequestedScopeSnapshot(
  storedScopes: string | null,
  currentRequestedScopes: readonly string[],
): readonly string[] {
  return storedScopes === null
    ? currentRequestedScopes
    : oauthScopesSchema.parse(JSON.parse(storedScopes));
}
