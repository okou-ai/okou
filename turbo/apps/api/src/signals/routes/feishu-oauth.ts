import { getMemberRoleAndUpdateCache$ } from "../services/auth.service";
import { checkOAuthCallbackActor$ } from "../services/oauth-callback-actor";
import { bindOfficialLarkTenant$ } from "../services/lark-official-tenant.service";
import { refreshGetStartedTask$ } from "../services/get-started-task-facts.service";
import { randomUUID } from "node:crypto";
import {
  feishuOAuthPublicationRow,
  feishuOAuthPublicationSql,
} from "./feishu-oauth-publication";
import { parseRawRows } from "../../lib/db-raw-rows";
import {
  FEISHU_PLATFORMS,
  feishuPlatformFromTokenUrl,
  type FeishuPlatform,
} from "@okouai/core/feishu-platform";
import { command, computed } from "ccstate";
import { and, eq } from "drizzle-orm";
import type { ConnectorAccountMutationIntent } from "@okouai/api-contracts/contracts/connector-accounts";
import { feishuOauthContract } from "@okouai/api-contracts/contracts/feishu-oauth";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import { feishuOrgInstallations } from "@okouai/db/schema/feishu-org-installation";

import { env } from "../../lib/env";
import { logger } from "../../lib/log";
import { queryOf } from "../context/request";
import { waitUntil } from "../context/wait-until";
import { db$, writeDb$ } from "../external/db";
import {
  fetchFeishuUserInfo,
  type FeishuUserInfo,
} from "../external/feishu-client";
import type { RouteEntry } from "../route-entry";
import {
  jsonErrorMessageResponse,
  noStoreRedirect,
  publishOrgAdminSignal$,
} from "../services/integration-oauth-callback";
import {
  claimCustomConnectorOAuthState$,
  customConnectorOAuthStateByState,
  customConnectorOAuthStatePreview,
  type StoredCustomConnectorOAuthState,
} from "../services/connector-oauth-state.service";
import {
  customConnectorOAuthStateMatchesDefinition,
  isCustomConnectorCustomOAuthStateContext,
  decryptCustomConnectorOAuth2Credentials,
  exchangeCustomConnectorFeishuOAuthCode,
  parseValidCustomConnectorOAuthState,
  startCustomConnectorOAuth2$,
  encryptTokenValues,
  type CustomConnectorCustomOAuthStateContext,
  type CustomConnectorOAuthTokenResult,
} from "../services/custom-connector-oauth2.service";
import {
  ensureManagedFeishuConnector$,
  feishuConnectorAccountMutationReadPlan,
  feishuConnectorAccountMutationFromRows,
} from "../services/feishu-custom-connector.service";
import {
  isFeishuInstallationEnabled$,
  loadFeishuInstallationConfig$,
  feishuBotOpenUrl,
  feishuAppCallbackUrl,
  feishuOAuthCallbackUrl,
  legacyFeishuOAuthAppCallbackUrl,
} from "../services/feishu-config";
import {
  type FeishuOAuthState,
  verifyFeishuOAuthState,
} from "../services/feishu-oauth-state";
import { userFeatureSwitchContext } from "../services/feature-switches.service";
import { publishConnectorRuntimeSyncWakeups$ } from "../services/connector-runtime-wakeup.service";
import {
  getCustomConnectorById,
  type CustomConnectorHttpRow,
  type CustomConnectorRow,
} from "../services/custom-connector.service";
import { notifyFeishuConnect$ } from "../services/feishu-welcome.service";
import { tapError, settleIncludingAbort } from "../utils";

const L = logger("FeishuOAuth");

interface FeishuOAuthCallbackQuery {
  readonly code?: string;
  readonly error?: string;
  readonly error_description?: string;
  readonly responseMode?: "json";
  readonly state?: string;
}

interface FeishuConnectionState {
  readonly installationId: string;
  readonly orgId: string;
  readonly userId: string;
  readonly accountMutation: ConnectorAccountMutationIntent;
}

interface FeishuInstallationOAuthRow {
  readonly orgId: string;
  readonly appId: string;
  readonly installationType: "custom" | "official";
  readonly platform: FeishuPlatform;
  readonly tenantKey: string | null;
  readonly setupCompletedAt: Date | null;
  readonly removedAt: Date | null;
  readonly ownerUserId: string | null;
}

type FeishuCustomConnectorOAuthContext = Omit<
  CustomConnectorCustomOAuthStateContext,
  "providerContext"
> & {
  readonly providerContext: Omit<
    NonNullable<CustomConnectorCustomOAuthStateContext["providerContext"]>,
    "completionTarget"
  > & {
    readonly completionTarget: "feishu";
  };
};

function jsonErrorResponse(error: string): Response {
  return jsonErrorMessageResponse(error, 400);
}

function settingsUrl(
  params: Readonly<Record<string, string>>,
  platform: FeishuPlatform = "feishu",
): string {
  const url = new URL(FEISHU_PLATFORMS[platform].settingsPath, env("APP_URL"));
  for (const [key, value] of Object.entries(params)) {
    url.searchParams.set(key, value);
  }
  return url.toString();
}

function callbackPlatform(redirectUri: string): FeishuPlatform {
  return redirectUri === feishuAppCallbackUrl("lark") ? "lark" : "feishu";
}

function appCallbackUrl(
  query: FeishuOAuthCallbackQuery,
  platform: FeishuPlatform = "feishu",
): string {
  const url = new URL(feishuAppCallbackUrl(platform));
  for (const [key, value] of Object.entries(query)) {
    if (value !== undefined) {
      url.searchParams.set(key, value);
    }
  }
  return url.toString();
}

function legacyOAuthRedirectUri(target: "app" | undefined): string {
  return target === "app"
    ? legacyFeishuOAuthAppCallbackUrl()
    : feishuOAuthCallbackUrl();
}

function callbackRedirectResponse(
  url: string,
  responseMode: "json" | undefined,
):
  | Response
  | {
      readonly status: 200;
      readonly body: { readonly redirectUrl: string };
    } {
  return responseMode === "json"
    ? { status: 200, body: { redirectUrl: url } }
    : noStoreRedirect(url);
}

function completionErrorResponse(
  message: string,
  responseMode: "json" | undefined,
  platform: FeishuPlatform = "feishu",
): ReturnType<typeof callbackRedirectResponse> {
  return callbackRedirectResponse(
    settingsUrl({ error: message }, platform),
    responseMode,
  );
}

const loadFeishuAccountMutation$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly installationId: string;
      readonly userId: string;
    },
    signal: AbortSignal,
  ) => {
    const plan = feishuConnectorAccountMutationReadPlan(args);
    const rows = await set(writeDb$)
      .select(plan.columns)
      .from(plan.from)
      .where(plan.condition)
      .limit(2);
    signal.throwIfAborted();
    return feishuConnectorAccountMutationFromRows(rows);
  },
);

function validCustomFeishuState(
  storedState: StoredCustomConnectorOAuthState,
): FeishuCustomConnectorOAuthContext | null {
  const context = parseValidCustomConnectorOAuthState(storedState);
  if (
    !context ||
    !isCustomConnectorCustomOAuthStateContext(context) ||
    !context.providerContext ||
    context.providerContext.provider !== "feishu" ||
    context.providerContext.completionTarget !== "feishu"
  ) {
    return null;
  }
  return {
    ...context,
    providerContext: {
      ...context.providerContext,
      completionTarget: "feishu",
    },
  };
}

function isFeishuCustomOAuthConnector(
  connector: CustomConnectorRow | null,
): connector is CustomConnectorHttpRow & {
  readonly oauthConfig: NonNullable<CustomConnectorHttpRow["oauthConfig"]>;
} {
  return (
    connector?.kind === "http" &&
    connector.authMode === "oauth" &&
    connector.oauthConfig?.providerAdapter === "feishu"
  );
}

async function exchangeOAuthTokenAndUserInfo(
  args: {
    readonly connector: CustomConnectorHttpRow;
    readonly clientSecret: string;
    readonly code: string;
    readonly redirectUri: string;
    readonly installationId: string;
  },
  signal: AbortSignal,
): Promise<
  | {
      readonly token: CustomConnectorOAuthTokenResult;
      readonly userInfo: FeishuUserInfo;
    }
  | undefined
> {
  const oauthConfig = args.connector.oauthConfig;
  if (!oauthConfig) {
    return undefined;
  }
  return await tapError(
    (async () => {
      const platform = feishuPlatformFromTokenUrl(oauthConfig.tokenUrl);
      const token = await exchangeCustomConnectorFeishuOAuthCode(
        {
          appId: oauthConfig.clientId,
          platform,
          appSecret: args.clientSecret,
          code: args.code,
          redirectUri: args.redirectUri,
        },
        signal,
      );
      signal.throwIfAborted();
      const userInfo = await fetchFeishuUserInfo(
        {
          userAccessToken: token.accessToken,
          platform,
        },
        signal,
      );
      return { token, userInfo };
    })(),
    (error) => {
      L.error("Feishu OAuth exchange failed", {
        error,
        installationId: args.installationId,
      });
    },
  );
}

const loadInstallationForConnector$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly appId: string;
      readonly installationId?: string;
    },
  ): Promise<
    (FeishuInstallationOAuthRow & { readonly installationId: string }) | null
  > => {
    const db = get(db$);
    const conditions = [
      args.installationId
        ? undefined
        : eq(feishuOrgInstallations.orgId, args.orgId),
      eq(feishuOrgInstallations.appId, args.appId),
    ];
    if (args.installationId) {
      conditions.push(eq(feishuOrgInstallations.id, args.installationId));
    }
    const [installation] = await db
      .select({
        installationId: feishuOrgInstallations.id,
        orgId: feishuOrgInstallations.orgId,
        appId: feishuOrgInstallations.appId,
        installationType: feishuOrgInstallations.installationType,
        platform: feishuOrgInstallations.platform,
        tenantKey: feishuOrgInstallations.feishuTenantKey,
        setupCompletedAt: feishuOrgInstallations.setupCompletedAt,
        removedAt: feishuOrgInstallations.removedAt,
        ownerUserId: feishuOrgInstallations.ownerUserId,
      })
      .from(feishuOrgInstallations)
      .where(and(...conditions))
      .limit(1);
    return installation ?? null;
  },
);

interface PersistFeishuOAuthConnectionArgs {
  readonly state: FeishuConnectionState;
  readonly installation: FeishuInstallationOAuthRow;
  readonly connector: CustomConnectorHttpRow;
  readonly token: CustomConnectorOAuthTokenResult;
  readonly userInfo: FeishuUserInfo;
  readonly featureContext: FeatureSwitchContext;
}

type PersistFeishuOAuthConnectionResult =
  | { readonly connected: false }
  | {
      readonly connected: true;
      readonly connectionId: string;
      readonly shouldNotify: boolean;
      readonly rewardEventId: string;
    };

type PreparedFeishuTokens = Awaited<ReturnType<typeof prepareFeishuTokens>>;
function prepareFeishuTokens(args: PersistFeishuOAuthConnectionArgs) {
  return settleIncludingAbort(encryptTokenValues(args));
}
const persistFeishuOAuthConnection$ = command(
  async function persistFeishuOAuthConnection(
    { set },
    args: PersistFeishuOAuthConnectionArgs,
    prepared: PreparedFeishuTokens,
    signal: AbortSignal,
  ): Promise<PersistFeishuOAuthConnectionResult> {
    const db = set(writeDb$);
    signal.throwIfAborted();
    const rewardEventId = randomUUID();
    const [result] = parseRawRows(
      feishuOAuthPublicationRow,
      await db.execute(
        feishuOAuthPublicationSql(
          args,
          prepared.ok ? prepared.value : null,
          rewardEventId,
        ),
      ),
    );
    signal.throwIfAborted();
    if (!result?.credentialContract) {
      throw new Error(
        "Custom connector credential contract changed during OAuth connection",
      );
    }
    if (result.foreignOwner) {
      return { connected: false };
    }
    if (!prepared.ok) {
      throw prepared.error;
    }
    if (!result.definitionEnabled) {
      throw new Error(
        "Failed to authorize Feishu custom connector: customConnectorsNotFound",
      );
    }
    return result.member
      ? { connected: true, ...result.member, rewardEventId }
      : { connected: false };
  },
);

type FeishuConnectionCompletionResult =
  | "not_member"
  | "account_in_use"
  | "connected"
  | "identity_mismatch"
  | "tenant_mismatch"
  | "bot_unavailable";

const validateOfficialLarkTenant$ = command(
  async (
    { set },
    args: Pick<
      PersistFeishuOAuthConnectionArgs,
      "state" | "installation" | "userInfo"
    >,
    signal: AbortSignal,
  ): Promise<"tenant_mismatch" | "bot_unavailable" | null> => {
    if (args.installation.installationType === "official") {
      if (!args.userInfo.tenantKey) {
        return "tenant_mismatch";
      }
      const bound = await tapError(
        set(
          bindOfficialLarkTenant$,
          {
            installationId: args.state.installationId,
            orgId: args.installation.orgId,
            appId: args.installation.appId,
            tenantKey: args.userInfo.tenantKey,
          },
          signal,
        ),
      );
      signal.throwIfAborted();
      if (bound === undefined) {
        return "bot_unavailable";
      }
      if (!bound) {
        return "tenant_mismatch";
      }
    }
    return null;
  },
);

const finishFeishuOAuthConnection$ = command(
  async (
    { set },
    args: {
      readonly state: FeishuConnectionState;
      readonly installation: FeishuInstallationOAuthRow;
      readonly connector: CustomConnectorHttpRow;
      readonly token: CustomConnectorOAuthTokenResult;
      readonly userInfo: FeishuUserInfo;
      readonly expectedOpenId?: string;
      readonly featureContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<{
    readonly result: FeishuConnectionCompletionResult;
    readonly rewardEventId: string | null;
  }> => {
    if (
      (
        await set(
          getMemberRoleAndUpdateCache$,
          args.state.orgId,
          args.state.userId,
          signal,
        )
      ).kind !== "member"
    ) {
      return { result: "not_member", rewardEventId: null };
    }
    if (args.expectedOpenId && args.expectedOpenId !== args.userInfo.openId) {
      return { result: "identity_mismatch", rewardEventId: null };
    }
    if (
      args.installation.tenantKey &&
      args.userInfo.tenantKey &&
      args.installation.tenantKey !== args.userInfo.tenantKey
    ) {
      return { result: "tenant_mismatch", rewardEventId: null };
    }
    const officialError = await set(validateOfficialLarkTenant$, args, signal);
    if (officialError) {
      return { result: officialError, rewardEventId: null };
    }
    const prepared = await prepareFeishuTokens(args);
    signal.throwIfAborted();
    const connection = await set(
      persistFeishuOAuthConnection$,
      args,
      prepared,
      signal,
    );
    if (connection.connected) {
      await set(
        publishConnectorRuntimeSyncWakeups$,
        {
          scope: { orgId: args.state.orgId, userId: args.state.userId },
          targets: [{ kind: "custom", customConnectorId: args.connector.id }],
        },
        signal,
      );
    }
    signal.throwIfAborted();
    if (!connection.connected) {
      return { result: "account_in_use", rewardEventId: null };
    }

    await set(
      publishOrgAdminSignal$,
      {
        orgId: args.state.orgId,
        topic: "feishu:changed",
        userIds: args.installation.ownerUserId
          ? [args.installation.ownerUserId, args.state.userId]
          : [args.state.userId],
        useWriteDb: true,
      },
      signal,
    );
    if (connection.shouldNotify) {
      const backgroundSignal = new AbortController().signal;
      waitUntil(
        "notify_feishu_connect",
        tapError(
          set(
            notifyFeishuConnect$,
            {
              installationId: args.state.installationId,
              connectionId: connection.connectionId,
              openId: args.userInfo.openId,
            },
            backgroundSignal,
          ),
          (error) => {
            L.warn("Failed to send Feishu connect welcome", {
              error,
              installationId: args.state.installationId,
              openId: args.userInfo.openId,
            });
          },
        ),
      );
    }
    return {
      result: "connected",
      rewardEventId: connection.rewardEventId,
    };
  },
);

function connectionErrorMessage(
  result: Exclude<FeishuConnectionCompletionResult, "connected">,
  platform: FeishuPlatform,
): string {
  switch (result) {
    case "not_member": {
      return "You are no longer a member of the organization used for this connection.";
    }
    case "bot_unavailable": {
      return "Could not access the Okou bot in your Lark tenant. Ask your administrator to enable the app, then connect again.";
    }
    case "account_in_use": {
      return `This ${FEISHU_PLATFORMS[platform].name} account is already connected.`;
    }
    case "identity_mismatch": {
      return `Use the ${FEISHU_PLATFORMS[platform].name} account that opened this connect link.`;
    }
    case "tenant_mismatch": {
      return `Use an account from the ${FEISHU_PLATFORMS[platform].name} tenant connected to this workspace.`;
    }
  }
}

function feishuConnectionCompletionResponse(
  completed: FeishuConnectionCompletionResult,
  platform: FeishuPlatform,
  installation: Pick<FeishuInstallationOAuthRow, "appId" | "platform">,
  responseMode: FeishuOAuthCallbackQuery["responseMode"],
): ReturnType<typeof callbackRedirectResponse> {
  if (completed !== "connected") {
    return completionErrorResponse(
      connectionErrorMessage(completed, platform),
      responseMode,
      platform,
    );
  }
  return callbackRedirectResponse(
    feishuBotOpenUrl(installation.appId, installation.platform),
    responseMode,
  );
}

const finalizeFeishuOAuthConnection$ = command(
  async (
    { set },
    args: {
      readonly state: FeishuConnectionState;
      readonly installation: FeishuInstallationOAuthRow;
      readonly connector: CustomConnectorHttpRow;
      readonly token: CustomConnectorOAuthTokenResult;
      readonly userInfo: FeishuUserInfo;
      readonly expectedOpenId?: string;
      readonly featureContext: FeatureSwitchContext;
      readonly platform: FeishuPlatform;
      readonly responseMode: FeishuOAuthCallbackQuery["responseMode"];
    },
    signal: AbortSignal,
  ) => {
    const completed = await set(finishFeishuOAuthConnection$, args, signal);
    if (completed.rewardEventId) {
      waitUntil(
        "refresh_get_started_task",
        set(refreshGetStartedTask$, completed.rewardEventId, signal),
      );
    }
    return feishuConnectionCompletionResponse(
      completed.result,
      args.platform,
      args.installation,
      args.responseMode,
    );
  },
);

const connect$ = command(async ({ get, set }, signal: AbortSignal) => {
  const query = get(queryOf(feishuOauthContract.connect));
  const state = query.state ? verifyFeishuOAuthState(query.state) : null;
  if (!state) {
    return jsonErrorResponse("Invalid or expired connect state");
  }
  if (
    (await set(getMemberRoleAndUpdateCache$, state.orgId, state.userId, signal))
      .kind !== "member"
  ) {
    return jsonErrorResponse("You are no longer a member of this organization");
  }
  const db = set(writeDb$);
  const [installation] = await db
    .select({
      setupCompletedAt: feishuOrgInstallations.setupCompletedAt,
      removedAt: feishuOrgInstallations.removedAt,
      installationType: feishuOrgInstallations.installationType,
      platform: feishuOrgInstallations.platform,
      orgId: feishuOrgInstallations.orgId,
      ownerUserId: feishuOrgInstallations.ownerUserId,
    })
    .from(feishuOrgInstallations)
    .where(and(eq(feishuOrgInstallations.id, state.installationId)))
    .limit(1);
  signal.throwIfAborted();
  if (!installation) {
    return jsonErrorResponse(
      `${FEISHU_PLATFORMS[callbackPlatform(state.redirectUri)].name} bot not found`,
    );
  }
  if (
    !(await set(isFeishuInstallationEnabled$, installation, signal, {
      useWriteDb: true,
    }))
  ) {
    return jsonErrorResponse("Lark integration is not enabled");
  }
  if (!installation.setupCompletedAt) {
    return noStoreRedirect(
      settingsUrl(
        {
          error: `Finish setting up this ${FEISHU_PLATFORMS[installation.platform].name} bot before connecting.`,
        },
        installation.platform,
      ),
    );
  }
  const connectorId = await set(
    ensureManagedFeishuConnector$,
    {
      orgId: state.orgId,
      userId: state.userId,
      installationId: state.installationId,
    },
    signal,
  );
  signal.throwIfAborted();
  if (!connectorId) {
    return jsonErrorResponse(
      `${FEISHU_PLATFORMS[installation.platform].name} connector not found`,
    );
  }
  const account = await set(loadFeishuAccountMutation$, state, signal);
  const result = await set(
    startCustomConnectorOAuth2$,
    {
      orgId: state.orgId,
      userId: state.userId,
      connectorId,
      redirectUri: state.redirectUri,
      account,
      feishuContext: {
        installationId: state.installationId,
      },
    },
    signal,
  );
  signal.throwIfAborted();
  if ("status" in result) {
    return jsonErrorResponse(result.body.error.message);
  }
  if (result.result !== "authorization") {
    throw new Error("Feishu Custom OAuth unexpectedly completed without OAuth");
  }
  return noStoreRedirect(result.authorizationUrl);
});

function feishuOAuthCallbackInput(
  query: FeishuOAuthCallbackQuery,
  platform: FeishuPlatform,
) {
  if (query.error) {
    return {
      response: completionErrorResponse(
        query.error_description ?? query.error,
        query.responseMode,
        platform,
      ),
    };
  }
  if (!query.code) {
    return { response: jsonErrorResponse("Missing authorization code") };
  }
  return { code: query.code };
}

function legacyFeishuOAuthFailure(
  reason: "bot" | "setup" | "connector" | "unavailable" | "exchange",
  query: FeishuOAuthCallbackQuery,
  platform: FeishuPlatform,
) {
  const name = FEISHU_PLATFORMS[platform].name;
  const messages = {
    bot: `${name} bot not found.`,
    setup: `Finish setting up this ${name} bot before connecting.`,
    connector: `${name} connector not found.`,
    unavailable: `${name} connector is unavailable.`,
    exchange: `Failed to connect ${name} account. Please try again.`,
  };
  return completionErrorResponse(
    messages[reason],
    query.responseMode,
    platform,
  );
}

const completeLegacyFeishuOAuth$ = command(
  async (
    { get, set },
    args: {
      readonly query: FeishuOAuthCallbackQuery;
      readonly state: FeishuOAuthState;
    },
    signal: AbortSignal,
  ) => {
    const { query, state } = args;
    const platform = callbackPlatform(state.redirectUri);
    const actorError = await set(checkOAuthCallbackActor$, state, signal);
    if (actorError) {
      return completionErrorResponse(actorError, query.responseMode, platform);
    }
    const input = feishuOAuthCallbackInput(query, platform);
    if (input.response) {
      return input.response;
    }
    const config = await set(
      loadFeishuInstallationConfig$,
      state.installationId,
      signal,
      { useWriteDb: true },
    );
    signal.throwIfAborted();
    if (!config) {
      return legacyFeishuOAuthFailure("bot", query, platform);
    }
    const installation = await set(loadInstallationForConnector$, {
      orgId: state.orgId,
      appId: config.appId,
      installationId: state.installationId,
    });
    signal.throwIfAborted();
    if (!installation?.setupCompletedAt) {
      return legacyFeishuOAuthFailure("setup", query, platform);
    }
    const connectorId = await set(
      ensureManagedFeishuConnector$,
      {
        orgId: state.orgId,
        userId: state.userId,
        installationId: state.installationId,
      },
      signal,
    );
    if (!connectorId) {
      return legacyFeishuOAuthFailure("connector", query, platform);
    }
    const connector = await get(
      getCustomConnectorById({
        orgId: state.orgId,
        connectorId,
      }),
    );
    signal.throwIfAborted();
    if (!isFeishuCustomOAuthConnector(connector)) {
      return legacyFeishuOAuthFailure("unavailable", query, platform);
    }
    const accountMutation = await set(
      loadFeishuAccountMutation$,
      state,
      signal,
    );
    const exchanged = await exchangeOAuthTokenAndUserInfo(
      {
        connector,
        clientSecret: config.appSecret,
        code: input.code,
        redirectUri: legacyOAuthRedirectUri(state.oauthRedirectTarget),
        installationId: state.installationId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!exchanged) {
      return legacyFeishuOAuthFailure("exchange", query, platform);
    }
    const featureContext = await get(
      userFeatureSwitchContext(state.orgId, state.userId),
    );
    signal.throwIfAborted();
    return await set(
      finalizeFeishuOAuthConnection$,
      {
        state: { ...state, accountMutation },
        installation,
        connector,
        ...exchanged,
        featureContext,
        platform,
        responseMode: query.responseMode,
      },
      signal,
    );
  },
);

interface CompleteClaimedFeishuOAuthArgs {
  readonly query: FeishuOAuthCallbackQuery & { readonly state: string };
  readonly state: StoredCustomConnectorOAuthState;
  readonly context: FeishuCustomConnectorOAuthContext;
}

const prepareClaimedFeishuOAuth$ = command(
  async (
    { get, set },
    args: CompleteClaimedFeishuOAuthArgs,
    signal: AbortSignal,
  ) => {
    const { context, query, state } = args;
    const platform = callbackPlatform(state.redirectUri);
    const actorError = await set(checkOAuthCallbackActor$, state, signal);
    if (actorError) {
      return {
        response: completionErrorResponse(
          actorError,
          query.responseMode,
          platform,
        ),
      };
    }
    if (
      (
        await set(
          getMemberRoleAndUpdateCache$,
          state.orgId,
          state.userId,
          signal,
        )
      ).kind !== "member"
    ) {
      return {
        response: completionErrorResponse(
          connectionErrorMessage("not_member", platform),
          query.responseMode,
          platform,
        ),
      };
    }
    const input = feishuOAuthCallbackInput(query, platform);
    if (input.response) {
      return input;
    }

    const connector = await get(
      getCustomConnectorById({
        orgId: state.orgId,
        connectorId: context.connectorId,
      }),
    );
    signal.throwIfAborted();
    if (
      connector?.kind !== "http" ||
      !connector.oauthConfig ||
      connector.oauthConfig.providerAdapter !== "feishu" ||
      !customConnectorOAuthStateMatchesDefinition(context, connector)
    ) {
      return {
        response: completionErrorResponse(
          `${FEISHU_PLATFORMS[platform].name} connector configuration changed. Please try again.`,
          query.responseMode,
          platform,
        ),
      };
    }
    const installation = await set(loadInstallationForConnector$, {
      orgId: state.orgId,
      appId: connector.oauthConfig.clientId,
      installationId: context.providerContext.installationId,
    });
    signal.throwIfAborted();
    if (!installation?.setupCompletedAt) {
      return {
        response: completionErrorResponse(
          `Finish setting up this ${FEISHU_PLATFORMS[platform].name} bot before connecting.`,
          query.responseMode,
          platform,
        ),
      };
    }
    if (!(await set(isFeishuInstallationEnabled$, installation, signal))) {
      return { response: jsonErrorResponse("Lark integration is not enabled") };
    }
    const featureContext = await get(
      userFeatureSwitchContext(state.orgId, state.userId),
    );
    signal.throwIfAborted();
    const credentials = await tapError(
      decryptCustomConnectorOAuth2Credentials(connector, featureContext),
    );
    signal.throwIfAborted();
    if (!credentials || credentials.clientSecret === null) {
      return {
        response: completionErrorResponse(
          `Could not read ${FEISHU_PLATFORMS[platform].name} OAuth client credentials.`,
          query.responseMode,
          platform,
        ),
      };
    }
    return {
      connector,
      installation,
      featureContext,
      credentials: {
        clientId: credentials.clientId,
        clientSecret: credentials.clientSecret,
      },
      code: input.code,
    };
  },
);

// The verified OAuth tenant selects a shared store installation, never the browser.
const resolveOfficialFeishuAccount$ = command(
  async (
    { get, set },
    args: {
      readonly state: FeishuConnectionState;
      readonly installation: FeishuInstallationOAuthRow & {
        readonly installationId: string;
      };
      readonly connector: CustomConnectorHttpRow;
      readonly userInfo: FeishuUserInfo;
    },
    signal: AbortSignal,
  ) => {
    const { state, installation, connector, userInfo } = args;
    const current = {
      installation,
      connector,
      accountMutation: state.accountMutation,
    };
    if (
      installation.installationType !== "official" ||
      installation.tenantKey !== null ||
      !userInfo.tenantKey
    ) {
      return current;
    }
    if (
      (
        await set(
          getMemberRoleAndUpdateCache$,
          state.orgId,
          state.userId,
          signal,
        )
      ).kind !== "member"
    ) {
      return { error: "not_member" as const };
    }
    // The unique tenant reservation also settles concurrent first connections.
    const reserved = await tapError(
      set(
        bindOfficialLarkTenant$,
        {
          installationId: installation.installationId,
          orgId: installation.orgId,
          appId: installation.appId,
          tenantKey: userInfo.tenantKey,
        },
        signal,
      ),
    );
    signal.throwIfAborted();
    if (reserved === undefined) {
      return { error: "bot_unavailable" as const };
    }
    const [tenant] = await set(writeDb$)
      .select({ id: feishuOrgInstallations.id })
      .from(feishuOrgInstallations)
      .where(
        and(
          eq(feishuOrgInstallations.appId, installation.appId),
          eq(feishuOrgInstallations.installationType, "official"),
          eq(feishuOrgInstallations.feishuTenantKey, userInfo.tenantKey),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!tenant) {
      return { error: "bot_unavailable" as const };
    }
    if (tenant.id === installation.installationId) {
      return current;
    }
    const target = await set(loadInstallationForConnector$, {
      orgId: state.orgId,
      appId: installation.appId,
      installationId: tenant.id,
    });
    signal.throwIfAborted();
    if (
      !target?.setupCompletedAt ||
      !(await set(isFeishuInstallationEnabled$, target, signal))
    ) {
      return { error: "bot_unavailable" as const };
    }
    const definitionId = await set(
      ensureManagedFeishuConnector$,
      { ...state, installationId: target.installationId },
      signal,
    );
    const definition = definitionId
      ? await get(
          getCustomConnectorById({
            orgId: state.orgId,
            connectorId: definitionId,
          }),
        )
      : null;
    signal.throwIfAborted();
    if (!isFeishuCustomOAuthConnector(definition)) {
      return { error: "bot_unavailable" as const };
    }
    return {
      installation: target,
      connector: definition,
      accountMutation: await set(
        loadFeishuAccountMutation$,
        { ...state, installationId: target.installationId },
        signal,
      ),
    };
  },
);

const completeClaimedCustomFeishuOAuth$ = command(
  async (
    { set },
    args: CompleteClaimedFeishuOAuthArgs,
    signal: AbortSignal,
  ) => {
    const { context, query, state } = args;
    const platform = callbackPlatform(state.redirectUri);
    const prepared = await set(prepareClaimedFeishuOAuth$, args, signal);
    if ("response" in prepared) {
      return prepared.response;
    }
    const { connector, installation, featureContext, credentials, code } =
      prepared;
    const exchanged = await exchangeOAuthTokenAndUserInfo(
      {
        connector,
        clientSecret: credentials.clientSecret,
        code,
        redirectUri: state.redirectUri,
        installationId: installation.installationId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!exchanged) {
      return completionErrorResponse(
        `Failed to connect ${FEISHU_PLATFORMS[platform].name} account. Please try again.`,
        query.responseMode,
        platform,
      );
    }
    const account = await set(
      resolveOfficialFeishuAccount$,
      {
        state: { ...state, installationId: installation.installationId },
        installation,
        connector,
        userInfo: exchanged.userInfo,
      },
      signal,
    );
    if ("error" in account) {
      return completionErrorResponse(
        connectionErrorMessage(account.error, platform),
        query.responseMode,
        platform,
      );
    }
    return await set(
      finalizeFeishuOAuthConnection$,
      {
        state: {
          installationId: account.installation.installationId,
          orgId: state.orgId,
          userId: state.userId,
          accountMutation: account.accountMutation,
        },
        installation: account.installation,
        connector: account.connector,
        ...exchanged,
        expectedOpenId: context.providerContext.expectedOpenId,
        featureContext,
        platform,
        responseMode: query.responseMode,
      },
      signal,
    );
  },
);

const customConnectorOAuthState$ = customConnectorOAuthStateByState(
  computed((get) => {
    return get(queryOf(feishuOauthContract.callback)).state;
  }),
);

const completeCustomFeishuOAuth$ = command(
  async (
    { get, set },
    args: {
      readonly query: FeishuOAuthCallbackQuery & { readonly state: string };
    },
    signal: AbortSignal,
  ) => {
    const { query } = args;
    const storedState = await get(customConnectorOAuthState$);
    signal.throwIfAborted();
    const preview = customConnectorOAuthStatePreview(storedState);
    if (preview.kind !== "usable" || !validCustomFeishuState(preview.state)) {
      return jsonErrorResponse("Invalid or expired connect state");
    }
    if (
      Object.values(FEISHU_PLATFORMS).some((platform) => {
        return (
          preview.state.redirectUri ===
          new URL(platform.callbackPath, env("APP_URL")).toString()
        );
      }) &&
      query.responseMode !== "json"
    ) {
      return noStoreRedirect(
        appCallbackUrl(query, callbackPlatform(preview.state.redirectUri)),
      );
    }

    const claimed = await set(
      claimCustomConnectorOAuthState$,
      query.state,
      signal,
    );
    signal.throwIfAborted();
    const context =
      claimed.kind === "usable" ? validCustomFeishuState(claimed.state) : null;
    if (claimed.kind !== "usable" || !context) {
      return jsonErrorResponse("Invalid or expired connect state");
    }
    return await set(
      completeClaimedCustomFeishuOAuth$,
      { query, state: claimed.state, context },
      signal,
    );
  },
);

const callback$ = command(async ({ get, set }, signal: AbortSignal) => {
  const query = get(queryOf(feishuOauthContract.callback));
  if (!query.state) {
    return jsonErrorResponse("Invalid or expired connect state");
  }

  const legacyState = verifyFeishuOAuthState(query.state);
  if (legacyState?.callbackTarget === "app" && query.responseMode !== "json") {
    return noStoreRedirect(
      appCallbackUrl(query, callbackPlatform(legacyState.redirectUri)),
    );
  }

  if (legacyState) {
    return await set(
      completeLegacyFeishuOAuth$,
      { query, state: legacyState },
      signal,
    );
  }
  return await set(
    completeCustomFeishuOAuth$,
    { query: { ...query, state: query.state } },
    signal,
  );
});

export const feishuOauthRoutes: readonly RouteEntry[] = [
  {
    route: feishuOauthContract.connect,
    handler: connect$,
  },
  {
    route: feishuOauthContract.callback,
    handler: callback$,
  },
];
