import { command } from "ccstate";
import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";
import { personalModelProvidersMainContract } from "@okouai/api-contracts/contracts/personal-model-providers";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { badRequestMessage } from "../../lib/error";
import { importAntigravityRefreshToken$ } from "../services/antigravity-device-auth.service";
import { importCodexAuthJson$ } from "../services/codex-auth-json-paste-handler";
import type { RouteEntry } from "../route-entry";
import { userFeatureSwitchContext } from "../services/feature-switches.service";
import { upsertPersonalModelProviderAccount$ } from "../services/model-provider-account.service";

function shapeAccountUpsertResult(
  provider: ModelProviderResponse,
  created: boolean,
) {
  return {
    status: (created ? 201 : 200) as 200 | 201,
    body: { provider, created },
  };
}

const upsertInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);

  // Body parse
  const bodyResult = await get(
    bodyResultOf(personalModelProvidersMainContract.upsert),
  );
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const { type, secret, authMethod, secrets } = bodyResult.data;
  const featureSwitchContext = await get(
    userFeatureSwitchContext(auth.orgId, auth.userId),
  );
  signal.throwIfAborted();

  // Branch 1: codex-oauth-token + auth_json paste flow
  if (type === "codex-oauth-token" && authMethod === "auth_json") {
    const raw = secrets?.CODEX_AUTH_JSON;
    if (!raw) {
      return badRequestMessage("Missing CODEX_AUTH_JSON secret");
    }
    const imported = await set(
      importCodexAuthJson$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        rawAuthJson: raw,
        mode: { kind: "replace-active" },
        featureSwitchContext,
      },
      signal,
    );
    signal.throwIfAborted();
    return "status" in imported
      ? imported
      : shapeAccountUpsertResult(imported.provider, imported.created);
  }

  // Codex subscriptions are connected only through the auth_json paste flow.
  if (type === "codex-oauth-token") {
    return badRequestMessage(
      `Provider "${type}" requires authMethod "auth_json"`,
    );
  }

  // Antigravity subscription: local agy refresh token sync
  if (type === "antigravity") {
    if (!secret) {
      return badRequestMessage(`Provider "${type}" requires a secret`);
    }
    const imported = await set(
      importAntigravityRefreshToken$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        refreshToken: secret,
        featureSwitchContext,
      },
      signal,
    );
    signal.throwIfAborted();
    return "status" in imported
      ? imported
      : shapeAccountUpsertResult(imported.provider, imported.created);
  }

  // Claude Code subscription: single-secret provider
  if (!secret) {
    return badRequestMessage(`Provider "${type}" requires a secret`);
  }
  const result = await set(
    upsertPersonalModelProviderAccount$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      type,
      authMethod: null,
      secretValues: {
        CLAUDE_CODE_OAUTH_TOKEN: secret,
      },
      mode: { kind: "replace-active" },
      featureSwitchContext,
    },
    signal,
  );
  signal.throwIfAborted();
  return "status" in result
    ? result
    : shapeAccountUpsertResult(result.provider, result.created);
});

export const meModelProvidersUpsertRoutes: readonly RouteEntry[] = [
  {
    route: personalModelProvidersMainContract.upsert,
    handler: authRoute(
      { requireOrganization: true, missingOrganizationStatus: 401 },
      upsertInner$,
    ),
  },
];
