import { publishCustomConnectorChanged$ } from "../services/connector-client-invalidation.service";
import { recordConnectorOAuthCompletion$ } from "../services/connector-oauth-completion.service";
import {
  connectorCallbackResultUrl,
  connectorHttpsReturn,
  connectorNativeDirectCallbackUrl,
} from "../services/connector-native-return";
import type { ConnectorNativeAppReturn } from "@okouai/api-contracts/validators/connectors";
import { requestIO } from "../context/request-io";
import { publishGetStartedTaskRefresh$ } from "../services/get-started-task-facts.service";
import { getMemberRoleAndUpdateCache$ } from "../services/auth.service";
import { checkOAuthCallbackActor$ } from "../services/oauth-callback-actor";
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
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import type { ConnectorAccountMutationIntent } from "@okouai/api-contracts/contracts/connector-accounts";
import { feishuOauthContract } from "@okouai/api-contracts/contracts/feishu-oauth";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import { feishuOrgInstallations } from "@okouai/db/schema/feishu-org-installation";

import { env } from "../../lib/env";
import { recordConnectorOAuthEvent } from "../../lib/connector-oauth-state";
import { logger } from "../../lib/log";
import { queryOf } from "../context/request";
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
  readUnboundCustomOAuthState$,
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
import { bestEffort, tapError, settleIncludingAbort } from "../utils";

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
  readonly providerContext: NonNullable<
    CustomConnectorCustomOAuthStateContext["providerContext"]
  >;
};

interface FeishuCustomCompletionTarget {
  readonly connectorId: string;
  readonly attemptId: string;
  readonly nativeAppReturn?: ConnectorNativeAppReturn;
}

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

function customCompletionUrl(
  customCompletion: FeishuCustomCompletionTarget,
  result:
    | { readonly status: "success"; readonly username: string | null }
    | { readonly status: "error"; readonly message: string },
  responseMode: FeishuOAuthCallbackQuery["responseMode"],
): string {
  const callbackResult =
    result.status === "success"
      ? {
          status: "success" as const,
          username: result.username,
          customConnectorId: customCompletion.connectorId,
          nativeAppReturn: customCompletion.nativeAppReturn,
        }
      : {
          status: "error" as const,
          message: result.message,
          customConnectorId: customCompletion.connectorId,
          nativeAppReturn: customCompletion.nativeAppReturn,
        };
  const directUrl =
    responseMode === "json"
      ? undefined
      : connectorNativeDirectCallbackUrl(callbackResult);
  return directUrl ?? connectorCallbackResultUrl("custom", callbackResult);
}

function completionErrorResponse(
  message: string,
  responseMode: "json" | undefined,
  platform: FeishuPlatform = "feishu",
  customCompletion?: FeishuCustomCompletionTarget,
): ReturnType<typeof callbackRedirectResponse> {
  return callbackRedirectResponse(
    customCompletion
      ? customCompletionUrl(
          customCompletion,
          { status: "error", message },
          responseMode,
        )
      : settingsUrl({ error: message }, platform),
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

function dedicatedFeishuContext(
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
    providerContext: context.providerContext,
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
      eq(feishuOrgInstallations.installationType, "custom"),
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
      readonly accountId: string;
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
  ): Promise<
    | {
        readonly result: "connected";
        readonly accountId: string;
        readonly rewardEventId: string;
      }
    | {
        readonly result: Exclude<FeishuConnectionCompletionResult, "connected">;
        readonly rewardEventId: null;
      }
  > => {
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
      return {
        result: "identity_mismatch",
        rewardEventId: null,
      };
    }
    if (
      args.installation.tenantKey &&
      args.userInfo.tenantKey &&
      args.installation.tenantKey !== args.userInfo.tenantKey
    ) {
      return {
        result: "tenant_mismatch",
        rewardEventId: null,
      };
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
      return {
        result: "account_in_use",
        rewardEventId: null,
      };
    }

    await Promise.all([
      set(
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
      ),
      set(
        publishCustomConnectorChanged$,
        { orgId: args.state.orgId, userId: args.state.userId },
        args.connector.id,
      ),
    ]);
    signal.throwIfAborted();
    if (connection.shouldNotify) {
      const backgroundSignal = new AbortController().signal;
      await bestEffort(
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
      accountId: connection.accountId,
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
      readonly customCompletion?: FeishuCustomCompletionTarget;
    },
    signal: AbortSignal,
  ) => {
    const completed = await set(finishFeishuOAuthConnection$, args, signal);
    if (completed.rewardEventId) {
      requestIO().join(
        set(publishGetStartedTaskRefresh$, completed.rewardEventId, signal),
      );
    }
    if (args.customCompletion) {
      if (completed.result !== "connected") {
        return completionErrorResponse(
          completed.result === "identity_mismatch"
            ? `Reconnect using the original ${FEISHU_PLATFORMS[args.platform].name} account.`
            : connectionErrorMessage(completed.result, args.platform),
          args.responseMode,
          args.platform,
          args.customCompletion,
        );
      }
      await set(
        recordConnectorOAuthCompletion$,
        {
          attemptId: args.customCompletion.attemptId,
          connectionId: completed.accountId,
          orgId: args.state.orgId,
          userId: args.state.userId,
        },
        signal,
      );
      signal.throwIfAborted();
      return callbackRedirectResponse(
        customCompletionUrl(
          args.customCompletion,
          { status: "success", username: args.userInfo.name },
          args.responseMode,
        ),
        args.responseMode,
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
        completionTarget: "feishu",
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
  customCompletion?: FeishuCustomCompletionTarget,
) {
  if (query.error) {
    return {
      response: completionErrorResponse(
        query.error_description ?? query.error,
        query.responseMode,
        platform,
        customCompletion,
      ),
    };
  }
  if (!query.code) {
    return {
      response: customCompletion
        ? completionErrorResponse(
            "Missing authorization code",
            query.responseMode,
            platform,
            customCompletion,
          )
        : jsonErrorResponse("Missing authorization code"),
    };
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
    args: CompleteClaimedFeishuOAuthArgs & {
      readonly customCompletion?: FeishuCustomCompletionTarget;
    },
    signal: AbortSignal,
  ) => {
    const { context, query, state, customCompletion } = args;
    const platform = callbackPlatform(state.redirectUri);
    const actorError = await set(checkOAuthCallbackActor$, state, signal);
    if (actorError) {
      return {
        response: completionErrorResponse(
          actorError,
          query.responseMode,
          platform,
          customCompletion,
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
          customCompletion,
        ),
      };
    }
    const input = feishuOAuthCallbackInput(query, platform, customCompletion);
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
          customCompletion,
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
          customCompletion,
        ),
      };
    }
    if (!(await set(isFeishuInstallationEnabled$, installation, signal))) {
      return {
        response: customCompletion
          ? completionErrorResponse(
              "Lark integration is not enabled",
              query.responseMode,
              platform,
              customCompletion,
            )
          : jsonErrorResponse("Lark integration is not enabled"),
      };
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
          customCompletion,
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

const completeClaimedCustomFeishuOAuth$ = command(
  async (
    { set },
    args: CompleteClaimedFeishuOAuthArgs,
    signal: AbortSignal,
  ) => {
    const { context, query, state } = args;
    const platform = callbackPlatform(state.redirectUri);
    const customCompletion: FeishuCustomCompletionTarget | undefined =
      context.providerContext.completionTarget === "custom"
        ? {
            connectorId: context.connectorId,
            attemptId: state.id,
            nativeAppReturn: connectorHttpsReturn(state),
          }
        : undefined;
    const prepared = await set(
      prepareClaimedFeishuOAuth$,
      { ...args, customCompletion },
      signal,
    );
    if ("response" in prepared) {
      return prepared.response;
    }
    const { connector, installation, featureContext, credentials, code } =
      prepared;
    if (customCompletion) {
      recordConnectorOAuthEvent({ phase: "exchange", family: "custom" });
    }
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
        customCompletion,
      );
    }
    return await set(
      finalizeFeishuOAuthConnection$,
      {
        state: {
          installationId: installation.installationId,
          orgId: state.orgId,
          userId: state.userId,
          accountMutation: state.accountMutation,
        },
        installation,
        connector,
        ...exchanged,
        expectedOpenId: context.providerContext.expectedOpenId,
        featureContext,
        platform,
        responseMode: query.responseMode,
        customCompletion,
      },
      signal,
    );
  },
);

// Managed connectors use the same installation and identity checks as the
// dedicated Feishu flow. Only a custom start may publish a connector receipt.
export const finishBoundFeishuConnector$ = command(
  async (
    { set },
    state: StoredCustomConnectorOAuthState,
    context: FeishuCustomConnectorOAuthContext,
    code: string,
    signal: AbortSignal,
  ) => {
    if (context.providerContext.completionTarget !== "custom") {
      throw new Error("Expected a managed connector authorization");
    }
    const result = await set(
      completeClaimedCustomFeishuOAuth$,
      {
        state,
        context,
        query: { state: state.state, code, responseMode: "json" },
      },
      signal,
    );
    if (result instanceof Response) {
      throw new Error("Expected a managed connector result");
    }
    return new URL(result.body.redirectUrl);
  },
);

export const readDedicatedFeishuState$ = command(
  async ({ set }, state: string, signal: AbortSignal) => {
    const stored = await set(readUnboundCustomOAuthState$, state, signal);
    return stored && dedicatedFeishuContext(stored) ? stored : null;
  },
);

const completeCustomFeishuOAuth$ = command(
  async (
    { set },
    args: {
      readonly query: FeishuOAuthCallbackQuery & { readonly state: string };
    },
    signal: AbortSignal,
  ) => {
    const { query } = args;
    const preview = await set(readDedicatedFeishuState$, query.state, signal);
    if (!preview) {
      return jsonErrorResponse("Invalid or expired connect state");
    }
    if (
      Object.values(FEISHU_PLATFORMS).some((platform) => {
        return (
          preview.redirectUri ===
          new URL(platform.callbackPath, env("APP_URL")).toString()
        );
      }) &&
      query.responseMode !== "json"
    ) {
      return noStoreRedirect(
        appCallbackUrl(query, callbackPlatform(preview.redirectUri)),
      );
    }

    const claimed = await set(
      claimCustomConnectorOAuthState$,
      query.state,
      signal,
    );
    signal.throwIfAborted();
    const context =
      claimed.kind === "usable" ? dedicatedFeishuContext(claimed.state) : null;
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
