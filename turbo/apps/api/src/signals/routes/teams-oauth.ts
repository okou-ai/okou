import { accept } from "@okouai/connectors/accept";
import {
  isTeamsFileGrant,
  teamsFileGrantedScopes,
  TEAMS_FILE_SCOPES,
  TEAMS_IDENTITY_SCOPES,
} from "@okouai/connectors/auth-providers/oauth/microsoft";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { INTEGRATION_SETTINGS_PATHS } from "@okouai/core/integration-routes";
import { command, computed } from "ccstate";
import { teamsOauthContract } from "@okouai/api-contracts/contracts/teams-oauth";
import { number, object, string } from "zod";

import { env } from "../../lib/env";
import { logger } from "../../lib/log";
import { teamsBotDisplayName } from "../../lib/teams-official-app";
import { request$ } from "../context/hono";
import { requestIO } from "../context/request-io";
import { connectorActionResolver } from "../services/connector-action-resolver.service";
import { resolveConnectorOAuthClient } from "../services/connector-oauth-request.service";
import { resolveOAuthRequestedScopeSnapshot } from "../services/connector-oauth-scope-snapshot.service";
import { loadUserFeatureSwitchContext$ } from "../services/feature-switches.service";
import { publishGetStartedTaskRefresh$ } from "../services/get-started-task-facts.service";
import {
  connectorConnectionWriteFailureMessage,
  finalizeBuiltinConnectorTokenConnection$,
  prepareBuiltinConnectorTokenConnection$,
  prepareBuiltinConnectorTokenPublication$,
} from "../services/connector-data.service";
import { queryOf } from "../context/request";
import { getMemberRoleAndUpdateCache$ } from "../services/auth.service";
import {
  buildTeamsInstallUrl,
  hasStandaloneMicrosoft365$,
  prepareTeamsBotInstallation$,
  publishTeamsChanged$,
  notifyPendingTeamsConnectWelcomes$,
} from "../services/teams-connect.service";
import { bestEffort, safeJsonParse, tapError } from "../utils";
import type { RouteEntry } from "../route-entry";
import { getOAuthApiOrigin } from "../../lib/oauth-origin";
import { requiredAuthContext$ } from "../auth/auth-context";
import {
  checkOAuthCallbackActor$,
  checkOAuthEntryActor$,
} from "../services/oauth-callback-actor";
import {
  createIntegrationOAuthCallbackHandler,
  jsonErrorMessageResponse,
  noStoreRedirect,
} from "../services/integration-oauth-callback";
import {
  claimTeamsOAuthState$,
  createTeamsOAuthState$,
} from "../services/teams-oauth-state";

import { connectTeamsAccount$ } from "../services/teams-oauth-connection.service";

const L = logger("TeamsOAuth");
const MICROSOFT_AUTHORIZATION_URL =
  "https://login.microsoftonline.com/common/oauth2/v2.0/authorize";
const MICROSOFT_TOKEN_URL =
  "https://login.microsoftonline.com/common/oauth2/v2.0/token";
const MICROSOFT_ME_URL = "https://graph.microsoft.com/v1.0/me";
const REDIRECT_STATUS = 307;
const MAX_PROMPT_STATE_LENGTH = 500;
const microsoftResolver$ = connectorActionResolver(["microsoft-365"]);
const fileConnector$ = computed(async (get) => {
  const resolved = (await get(microsoftResolver$)).resolveNewActionMethod({
    connectorSlug: "microsoft-365",
    authMethodId: "oauth",
    expectedGrantKind: "auth-code",
  });
  const clientId = env("MICROSOFT_OAUTH_CLIENT_ID");
  if (
    !clientId ||
    !resolved.ok ||
    resolved.method.access.kind !== "refresh-token" ||
    !resolveConnectorOAuthClient(resolved.runtimeMethod, {
      oauthClientId: clientId,
    })
  ) {
    return null;
  }
  return resolved;
});

const fileConsentEnabled$ = command(
  async ({ set }, orgId: string, userId: string, signal: AbortSignal) => {
    return isFeatureEnabled(
      FeatureSwitchKey.TeamsMicrosoft365,
      await set(loadUserFeatureSwitchContext$, orgId, userId, signal),
    );
  },
);

interface OAuthState {
  readonly orgId: string | null;
  readonly userId: string | null;
  readonly prompt: string | null;
  readonly redirectUri: string;
  readonly flow?: "connect" | "install";
}

interface MicrosoftTeamsUserInfo {
  readonly id: string;
  readonly displayName: string | null;
  readonly userPrincipalName: string | null;
  readonly mail: string | null;
}

interface MicrosoftTeamsOAuthResult {
  readonly tenantId: string;
  readonly user: MicrosoftTeamsUserInfo;
  readonly token: {
    readonly accessToken: string;
    readonly refreshToken?: string | null;
    readonly scope?: string;
    readonly expiresIn?: number;
  };
}

interface TeamsOauthAuth {
  readonly userId: string;
  readonly orgId: string;
  readonly orgRole: "admin" | "member";
}

function redirectResponse(url: string): Response {
  return new Response(null, {
    status: REDIRECT_STATUS,
    headers: { location: url },
  });
}

function appUrl(path: string): string {
  return `${env("APP_URL")}${path}`;
}

function settingsErrorRedirect(message: string): Response {
  return redirectResponse(
    appUrl(
      `${INTEGRATION_SETTINGS_PATHS.teams}?error=${encodeURIComponent(message)}`,
    ),
  );
}

function settingsSuccessRedirect(): Response {
  const params = new URLSearchParams({
    status: "connected",
    botName: teamsBotDisplayName(undefined),
  });
  return redirectResponse(
    appUrl(`${INTEGRATION_SETTINGS_PATHS.teams}?${params.toString()}`),
  );
}

function teamsPendingInstallationRedirect(tenantId: string): Response {
  const params = new URLSearchParams({ status: "pending", tenantId });
  return noStoreRedirect(
    appUrl(`${INTEGRATION_SETTINGS_PATHS.teams}?${params.toString()}`),
  );
}

function truncatePrompt(prompt: string): string {
  return [...prompt].slice(0, MAX_PROMPT_STATE_LENGTH).join("");
}

function optionalString(value: unknown): string | null {
  return typeof value === "string" && value.length > 0 ? value : null;
}

/**
 * Microsoft Teams uses its registered integration callback path. Keep it
 * separate from the built-in connector callback path used by other providers.
 */
function callbackRedirectUri(origin: string): string {
  return `${origin}/api/integrations/teams/oauth/callback`;
}

function microsoftCredentials(): {
  readonly clientId: string;
  readonly clientSecret: string;
} | null {
  const clientId = env("MICROSOFT_OAUTH_CLIENT_ID");
  const clientSecret = env("MICROSOFT_OAUTH_CLIENT_SECRET");
  if (!clientId || !clientSecret) {
    return null;
  }
  return { clientId, clientSecret };
}

function jwtPayload(token: string): Record<string, unknown> | null {
  const [, payload] = token.split(".");
  if (!payload) {
    return null;
  }

  const parsed = safeJsonParse(Buffer.from(payload, "base64url").toString());
  return typeof parsed === "object" && parsed !== null
    ? (parsed as Record<string, unknown>)
    : null;
}

async function fetchMicrosoftMe(
  accessToken: string,
  signal: AbortSignal,
): Promise<MicrosoftTeamsUserInfo> {
  const response = await accept(
    fetch(MICROSOFT_ME_URL, {
      signal,
      headers: { Authorization: `Bearer ${accessToken}` },
    }),
    [200],
  );

  const data = object({
    id: string().min(1),
    displayName: string().nullable().optional(),
    userPrincipalName: string().nullable().optional(),
    mail: string().nullable().optional(),
  }).parse(await response.json());

  return {
    id: data.id,
    displayName: data.displayName ?? null,
    userPrincipalName: data.userPrincipalName ?? null,
    mail: data.mail ?? null,
  };
}

async function exchangeMicrosoftTeamsOAuthCode(
  args: {
    readonly clientId: string;
    readonly clientSecret: string;
    readonly code: string;
    readonly redirectUri: string;
    readonly requestedScopes: readonly string[];
  },
  signal: AbortSignal,
): Promise<MicrosoftTeamsOAuthResult> {
  const response = await accept(
    fetch(MICROSOFT_TOKEN_URL, {
      signal,
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({
        client_id: args.clientId,
        client_secret: args.clientSecret,
        code: args.code,
        redirect_uri: args.redirectUri,
        grant_type: "authorization_code",
        ...(args.requestedScopes.length
          ? { scope: args.requestedScopes.join(" ") }
          : {}),
      }),
    }),
    [200],
  );

  const data = object({
    access_token: string().optional(),
    refresh_token: string().nullable().optional(),
    scope: string().optional(),
    expires_in: number().optional(),
    id_token: string().optional(),
    error: string().optional(),
    error_description: string().optional(),
  }).parse(await response.json());

  if (data.error) {
    throw new Error(data.error_description ?? data.error);
  }
  if (!data.access_token) {
    throw new Error("No access token in Microsoft OAuth response");
  }
  if (!data.id_token) {
    throw new Error("No ID token in Microsoft OAuth response");
  }

  const payload = jwtPayload(data.id_token);
  const tenantId = optionalString(payload?.tid);
  if (!tenantId) {
    throw new Error("No tenant id in Microsoft OAuth response");
  }

  return {
    tenantId,
    user: await fetchMicrosoftMe(data.access_token, signal),
    token: {
      accessToken: data.access_token,
      refreshToken: data.refresh_token,
      scope: data.scope,
      expiresIn: data.expires_in,
    },
  };
}

const resolveTeamsOauthStateAuth$ = command(
  async (
    { set },
    state: OAuthState,
    signal: AbortSignal,
  ): Promise<TeamsOauthAuth | null> => {
    if (!state.orgId || !state.userId) {
      return null;
    }

    const member = await set(
      getMemberRoleAndUpdateCache$,
      state.orgId,
      state.userId,
      signal,
    );
    signal.throwIfAborted();

    if (member.kind !== "member") {
      return null;
    }

    return {
      userId: state.userId,
      orgId: state.orgId,
      orgRole: member.role,
    };
  },
);

const startTeamsConsent$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly clientId: string;
      readonly origin: string;
      readonly flow?: "connect" | "install";
      readonly prompt: string | null;
    },
    signal: AbortSignal,
  ) => {
    const { flow } = args;
    const files =
      flow !== "install" &&
      (await set(fileConsentEnabled$, args.orgId, args.userId, signal));
    if (files && !(await get(fileConnector$))) {
      return settingsErrorRedirect(
        "Microsoft 365 is unavailable. Please try again.",
      );
    }
    signal.throwIfAborted();
    const redirectUri = callbackRedirectUri(args.origin);
    const state = await set(
      createTeamsOAuthState$,
      {
        purpose: "teams-callback",
        flow,
        fileClientId: files ? args.clientId : undefined,
        orgId: args.orgId,
        userId: args.userId,
        redirectUri,
        prompt: args.prompt,
      },
      signal,
    );

    const authUrl = new URL(MICROSOFT_AUTHORIZATION_URL);
    authUrl.searchParams.set("client_id", args.clientId);
    authUrl.searchParams.set("redirect_uri", redirectUri);
    authUrl.searchParams.set("response_type", "code");
    authUrl.searchParams.set(
      "scope",
      (files ? TEAMS_FILE_SCOPES : TEAMS_IDENTITY_SCOPES).join(" "),
    );
    authUrl.searchParams.set("state", state);
    authUrl.searchParams.set("prompt", "select_account");

    return noStoreRedirect(authUrl.toString());
  },
);

const connectOauth$ = command(async ({ get, set }, signal: AbortSignal) => {
  const request = get(request$).raw;
  const origin = getOAuthApiOrigin(request);
  const credentials = microsoftCredentials();
  if (!credentials) {
    return jsonErrorMessageResponse(
      "Microsoft Teams integration is not configured",
      503,
    );
  }

  const query = get(queryOf(teamsOauthContract.connect));
  const entry = query.connectState
    ? await set(
        claimTeamsOAuthState$,
        {
          state: query.connectState,
          purpose: "teams-start",
        },
        signal,
      )
    : null;
  if (query.connectState && !entry) {
    return settingsErrorRedirect(
      "This connection link has expired or was already used. Please connect again.",
    );
  }
  const auth =
    entry ??
    (await set(requiredAuthContext$, { requireOrganization: true }, signal));
  if ("status" in auth) {
    if (auth.status !== 401) {
      return settingsErrorRedirect(auth.body.error.message);
    }
    const signInUrl = new URL("/sign-in", env("APP_URL"));
    signInUrl.searchParams.set("redirect_url", request.url);
    return noStoreRedirect(signInUrl.toString());
  }
  if (
    !auth.orgId ||
    (query.orgId && query.orgId !== auth.orgId) ||
    (query.userId && query.userId !== auth.userId)
  ) {
    return settingsErrorRedirect(
      "The connection link belongs to a different account or organization. Please connect again from settings.",
    );
  }
  if (entry) {
    const actorError = await set(checkOAuthEntryActor$, entry, signal);
    if (actorError) {
      return settingsErrorRedirect(actorError);
    }
  }
  return await set(
    startTeamsConsent$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      clientId: credentials.clientId,
      origin,
      flow: entry?.flow ?? query.flow,
      prompt: query.prompt
        ? truncatePrompt(query.prompt)
        : (entry?.prompt ?? null),
    },
    signal,
  );
});

const prepareTeamsFiles$ = command(
  async (
    { get, set },
    auth: TeamsOauthAuth,
    exchange: MicrosoftTeamsOAuthResult,
    clientId: string,
    signal: AbortSignal,
  ) => {
    const resolved = await get(fileConnector$);
    signal.throwIfAborted();
    if (!resolved) {
      return settingsErrorRedirect(
        "Microsoft 365 is unavailable. Please try again.",
      );
    }
    const { user, token } = exchange;
    const granted = teamsFileGrantedScopes(token.scope);
    if (!token.refreshToken || !granted) {
      if (await set(hasStandaloneMicrosoft365$, auth, user.id, signal)) {
        return null;
      }
      return settingsErrorRedirect(
        "Microsoft did not grant read-only file access. Please connect again.",
      );
    }
    const prepared = await set(
      prepareBuiltinConnectorTokenConnection$,
      {
        userId: auth.userId,
        orgId: auth.orgId,
        runtimeMethod: resolved.runtimeMethod,
        snapshot: resolved.snapshot,
        outputs: {
          accessToken: token.accessToken,
          refreshToken: token.refreshToken,
        },
        expiresIn: token.expiresIn,
        oauthClientId: clientId,
        userInfo: {
          id: user.id,
          email: user.mail ?? user.userPrincipalName,
          username: user.displayName,
        },
        oauthRequestedScopes: TEAMS_FILE_SCOPES,
        oauthGrantedScopes: granted,
        account: { intent: "add" },
      },
      signal,
    );
    const publication = await set(
      prepareBuiltinConnectorTokenPublication$,
      prepared,
      signal,
    );
    if (publication.kind === "rejected") {
      return settingsErrorRedirect(
        connectorConnectionWriteFailureMessage(publication.result.status),
      );
    }
    // Keep the existing credentials when this identity already has a working
    // standalone Microsoft 365 connection.
    const { existing } = publication;
    if (
      existing &&
      !existing.needsReconnect &&
      !isTeamsFileGrant(
        resolveOAuthRequestedScopeSnapshot(existing.oauthScopes, []),
      )
    ) {
      return null;
    }
    return { prepared, publication };
  },
);

const completeTeamsWorkspaceIdentity$ = command(
  async (
    { set },
    args: {
      readonly auth: TeamsOauthAuth;
      readonly exchange: MicrosoftTeamsOAuthResult;
      readonly flow?: "connect" | "install";
      readonly fileClientId: string | null;
    },
    signal: AbortSignal,
  ) => {
    const { auth, exchange } = args;
    const connectArgs = { ...auth, tenantId: exchange.tenantId };
    if (args.flow === "install") {
      const prepared = await set(
        prepareTeamsBotInstallation$,
        connectArgs,
        signal,
      );
      if (prepared.kind !== "ok") {
        return settingsErrorRedirect(prepared.message);
      }
      const installUrl = buildTeamsInstallUrl(exchange.tenantId);
      await set(
        publishTeamsChanged$,
        { orgId: auth.orgId, userIds: [auth.userId] },
        signal,
      );
      return installUrl
        ? noStoreRedirect(installUrl)
        : teamsPendingInstallationRedirect(exchange.tenantId);
    }
    const files = args.fileClientId
      ? await set(prepareTeamsFiles$, auth, exchange, args.fileClientId, signal)
      : null;
    if (files instanceof Response) {
      return files;
    }
    const connected = await set(
      connectTeamsAccount$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        tenantId: exchange.tenantId,
        aadObjectId: exchange.user.id,
        displayName: exchange.user.displayName,
        principalName: exchange.user.userPrincipalName ?? exchange.user.mail,
        files: files?.publication,
      },
      signal,
    );
    if (connected.kind !== "ok") {
      return settingsErrorRedirect(connected.message);
    }
    if (files && connected.files) {
      await set(
        finalizeBuiltinConnectorTokenConnection$,
        {
          prepared: files.prepared,
          connectionResult: connected.files,
          postCommitAbort: signal.aborted ? signal.reason : null,
        },
        signal,
      );
      requestIO().join(
        set(
          publishGetStartedTaskRefresh$,
          files.publication.publication.getStartedTaskEventId,
          signal,
        ),
      );
    }
    await set(
      publishTeamsChanged$,
      { orgId: auth.orgId, userIds: [auth.userId] },
      signal,
    );
    await bestEffort(
      set(
        notifyPendingTeamsConnectWelcomes$,
        {
          orgId: auth.orgId,
          userId: auth.userId,
          tenantId: exchange.tenantId,
        },
        signal,
      ),
    );
    signal.throwIfAborted();
    return settingsSuccessRedirect();
  },
);

const completeCallbackOauth$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const credentials = microsoftCredentials();
    if (!credentials) {
      return jsonErrorMessageResponse(
        "Microsoft Teams integration is not configured",
        503,
      );
    }

    const query = get(queryOf(teamsOauthContract.callback));
    const state = query.state
      ? await set(
          claimTeamsOAuthState$,
          {
            state: query.state,
            purpose: "teams-callback",
          },
          signal,
        )
      : null;
    if (query.error) {
      return settingsErrorRedirect(query.error_description ?? query.error);
    }
    if (!query.code) {
      return jsonErrorMessageResponse("Missing authorization code", 400);
    }

    if (!state?.orgId || !state.userId) {
      return settingsErrorRedirect("Invalid connect state.");
    }
    const actorError = await set(
      checkOAuthCallbackActor$,
      { userId: state.userId, orgId: state.orgId },
      signal,
    );
    if (actorError) {
      return settingsErrorRedirect(actorError);
    }

    const auth = await set(resolveTeamsOauthStateAuth$, state, signal);
    if (!auth) {
      return settingsErrorRedirect("Invalid connect state.");
    }

    if (
      state.oauthClientId !== null &&
      (state.flow === "install" ||
        state.oauthClientId !== credentials.clientId ||
        !isTeamsFileGrant(state.requestedScopes) ||
        !(await set(fileConsentEnabled$, auth.orgId, auth.userId, signal)))
    ) {
      return settingsErrorRedirect(
        "Microsoft Teams permissions changed. Please connect again.",
      );
    }
    const exchange = await tapError(
      exchangeMicrosoftTeamsOAuthCode(
        {
          clientId: credentials.clientId,
          clientSecret: credentials.clientSecret,
          code: query.code,
          redirectUri: state.redirectUri,
          requestedScopes: state.requestedScopes,
        },
        signal,
      ),
      (error) => {
        L.error("Microsoft Teams OAuth exchange failed", { error });
      },
    );
    signal.throwIfAborted();

    if (!exchange) {
      return settingsErrorRedirect(
        "Failed to connect Microsoft Teams account. Please try again.",
      );
    }

    return await set(
      completeTeamsWorkspaceIdentity$,
      { auth, exchange, flow: state.flow, fileClientId: state.oauthClientId },
      signal,
    );
  },
);

const callbackOauth$ = createIntegrationOAuthCallbackHandler({
  integration: "teams",
  query$: queryOf(teamsOauthContract.callback),
  requiresAppAuthState: (state) => {
    return Boolean(state?.startsWith("teams-callback."));
  },
  complete$: completeCallbackOauth$,
});

export const teamsOauthRoutes: readonly RouteEntry[] = [
  {
    route: teamsOauthContract.connect,
    handler: connectOauth$,
  },
  {
    route: teamsOauthContract.callback,
    handler: callbackOauth$,
  },
];
