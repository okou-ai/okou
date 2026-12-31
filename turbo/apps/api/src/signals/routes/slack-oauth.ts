import { INTEGRATION_SETTINGS_PATHS } from "@okouai/core/integration-routes";
import { randomBytes } from "node:crypto";

import { command } from "ccstate";
import { slackOauthContract } from "@okouai/api-contracts/contracts/slack-oauth";
import { slackOrgInstallations } from "@okouai/db/schema/slack-org-installation";
import { eq } from "drizzle-orm";
import { literal, null as zNull, number, object, string } from "zod";

import { request$ } from "../context/hono";
import {
  createIntegrationOAuthCallbackHandler,
  jsonErrorMessageResponse,
  noStoreRedirect,
} from "../services/integration-oauth-callback";
import { queryOf } from "../context/request";
import { writeDb$ } from "../external/db";
import {
  isTimestampWithinSeconds,
  signJsonToken,
  verifyJsonToken,
} from "../../lib/signed-token";
import { now } from "../../lib/time";
import { exchangeSlackOAuthCode } from "../external/slack-oauth-client";
import { logger } from "../../lib/log";
import { env, optionalEnv } from "../../lib/env";
import { tapError } from "../utils";
import { encryptPersistentSecretValue } from "../services/crypto.utils";
import { persistSlackInstallation$ } from "../services/slack-installation-write.service";
import { SLACK_BOT_SCOPES } from "../services/slack-data.service";
import type { RouteEntry } from "../route-entry";
import { getApiCallbackOrigin } from "../../lib/oauth-origin";
import {
  completeSlackConnectorOAuth$,
  startSlackConnectorOAuth$,
} from "../services/slack-connector-oauth.service";
import { SLACK_CONNECTOR_OAUTH_STATE_PREFIX } from "../services/slack-connector-oauth-state";

const L = logger("SlackOAuth");
const SLACK_OAUTH_URL = "https://slack.com/oauth/v2/authorize";
const SLACK_CALLBACK_PATH = "/api/integrations/slack/oauth/callback";
const SLACK_STATE_MAX_AGE_SECONDS = 15 * 60;
const ANONYMOUS_STATE_DOMAIN_PREFIX = "slack-oauth-state-v2:";

const slackOAuthRejectionSchema = object({
  code: literal("slack_webapi_platform_error"),
  data: object({
    ok: literal(false),
    error: literal(["invalid_code", "code_already_used", "access_denied"]),
  }),
});

// Only anonymous bot installs use this state format. A previously issued
// named authorization must restart through the authenticated connector flow.
const anonymousStateSchema = object({
  flow: literal("install"),
  orgId: zNull(),
  userId: zNull(),
  issuedAt: number().int(),
  redirectUri: string().refine(isSlackCallbackRedirectUri),
});

function appUrl(path: string): string {
  return `${env("APP_URL")}${path}`;
}

function failedRedirect(message: string): Response {
  return noStoreRedirect(
    appUrl(
      `${INTEGRATION_SETTINGS_PATHS.slack}?error=${encodeURIComponent(message)}`,
    ),
  );
}

function isSlackCallbackRedirectUri(value: string): boolean {
  if (!URL.canParse(value)) {
    return false;
  }
  const url = new URL(value);
  const isLocalHttp =
    url.protocol === "http:" &&
    (url.hostname === "localhost" || url.hostname === "127.0.0.1");
  return (
    (url.protocol === "https:" || isLocalHttp) &&
    url.username === "" &&
    url.password === "" &&
    url.pathname === SLACK_CALLBACK_PATH &&
    url.search === "" &&
    url.hash === ""
  );
}

function createAnonymousState(redirectUri: string): string {
  return signJsonToken(
    {
      flow: "install",
      orgId: null,
      userId: null,
      issuedAt: Math.floor(now() / 1000),
      redirectUri,
      nonce: randomBytes(32).toString("hex"),
    },
    { domainPrefix: ANONYMOUS_STATE_DOMAIN_PREFIX },
  );
}

function parseAnonymousState(
  state: string,
): { readonly issuedAt: number; readonly redirectUri: string } | null {
  const parsed = verifyJsonToken(state, anonymousStateSchema, {
    domainPrefix: ANONYMOUS_STATE_DOMAIN_PREFIX,
  });
  return parsed &&
    isTimestampWithinSeconds(parsed.issuedAt, SLACK_STATE_MAX_AGE_SECONDS)
    ? { issuedAt: parsed.issuedAt, redirectUri: parsed.redirectUri }
    : null;
}

function callbackRedirectUri(origin: string): string {
  return `${origin}${SLACK_CALLBACK_PATH}`;
}

function slackCredentials(): {
  readonly clientId: string;
  readonly clientSecret: string;
} | null {
  const clientId = env("SLACK_OAUTH_CLIENT_ID");
  const clientSecret = optionalEnv("SLACK_OAUTH_CLIENT_SECRET");
  if (!clientId || !clientSecret) {
    return null;
  }
  return { clientId, clientSecret };
}

const installOauth$ = command(async ({ get, set }, signal: AbortSignal) => {
  const request = get(request$).raw;
  const origin = getApiCallbackOrigin();
  const clientId = env("SLACK_OAUTH_CLIENT_ID");
  if (!clientId) {
    return jsonErrorMessageResponse("Slack integration is not configured", 503);
  }

  const query = get(queryOf(slackOauthContract.install));
  if (query.connectorState) {
    return await set(
      startSlackConnectorOAuth$,
      {
        flow: "install",
        connectorState: query.connectorState,
        redirectUri: callbackRedirectUri(origin),
      },
      signal,
    );
  }
  // Old named links must not silently become anonymous bot installations.
  const params = new URL(request.url).searchParams;
  if (params.has("orgId") || params.has("userId")) {
    return noStoreRedirect(appUrl(INTEGRATION_SETTINGS_PATHS.slack));
  }
  const redirectUri = callbackRedirectUri(origin);
  const state = createAnonymousState(redirectUri);
  const authUrl = new URL(SLACK_OAUTH_URL);
  authUrl.searchParams.set("client_id", clientId);
  authUrl.searchParams.set("scope", SLACK_BOT_SCOPES.join(","));
  authUrl.searchParams.set("redirect_uri", redirectUri);
  authUrl.searchParams.set("state", state);

  return noStoreRedirect(authUrl.toString());
});

const connectOauth$ = command(async ({ get, set }, signal: AbortSignal) => {
  const origin = getApiCallbackOrigin();
  const clientId = env("SLACK_OAUTH_CLIENT_ID");
  if (!clientId) {
    return jsonErrorMessageResponse("Slack integration is not configured", 503);
  }

  const query = get(queryOf(slackOauthContract.connect));
  if (query.connectorState) {
    return await set(
      startSlackConnectorOAuth$,
      {
        flow: "connect",
        connectorState: query.connectorState,
        redirectUri: callbackRedirectUri(origin),
      },
      signal,
    );
  }
  return noStoreRedirect(appUrl(INTEGRATION_SETTINGS_PATHS.slack));
});

const handleAnonymousInstallCallback$ = command(
  async (
    { set },
    args: {
      readonly code: string;
      readonly credentials: {
        readonly clientId: string;
        readonly clientSecret: string;
      };
      readonly redirectUri: string;
    },
    signal: AbortSignal,
  ): Promise<Response> => {
    const oauthResult = await tapError(
      exchangeSlackOAuthCode(
        args.credentials.clientId,
        args.credentials.clientSecret,
        args.code,
        args.redirectUri,
      ),
      (error) => {
        const rejection = slackOAuthRejectionSchema.safeParse(error);
        if (rejection.success) {
          L.warn("Slack OAuth exchange rejected", {
            reason: rejection.data.data.error,
          });
          return;
        }
        L.error("Slack OAuth exchange failed", { error });
      },
    );
    signal.throwIfAborted();

    if (!oauthResult) {
      return failedRedirect(
        "Failed to complete Slack installation. Please try again.",
      );
    }

    const writeDb = set(writeDb$);
    const encryptedBotToken = await encryptPersistentSecretValue(
      oauthResult.accessToken,
      {},
    );
    signal.throwIfAborted();
    const botScopes = oauthResult.scope
      ? JSON.stringify(oauthResult.scope.split(",").filter(Boolean))
      : null;

    const [existing] = await writeDb
      .select()
      .from(slackOrgInstallations)
      .where(eq(slackOrgInstallations.slackWorkspaceId, oauthResult.teamId))
      .limit(1);
    signal.throwIfAborted();

    await set(
      persistSlackInstallation$,
      {
        fields: {
          encryptedBotToken,
          botUserId: oauthResult.botUserId,
          slackWorkspaceName: oauthResult.teamName,
          botScopes,
        },
        workspaceId: oauthResult.teamId,
        orgId: null,
        userId: null,
        mode: existing ? "reinstall" : "install",
      },
      signal,
    );
    signal.throwIfAborted();

    return noStoreRedirect(
      appUrl(
        `${INTEGRATION_SETTINGS_PATHS.slack}?w=${encodeURIComponent(oauthResult.teamId)}&u=${encodeURIComponent(oauthResult.authedUserId)}`,
      ),
    );
  },
);

const completeCallbackOauth$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const query = get(queryOf(slackOauthContract.callback));
    if (query.state?.startsWith(SLACK_CONNECTOR_OAUTH_STATE_PREFIX)) {
      return await set(
        completeSlackConnectorOAuth$,
        {
          state: query.state,
          code: query.code,
          error: query.error,
        },
        signal,
      );
    }
    const credentials = slackCredentials();
    if (!credentials) {
      return jsonErrorMessageResponse(
        "Slack integration is not configured",
        503,
      );
    }
    if (query.error) {
      return failedRedirect(query.error);
    }
    if (!query.code) {
      return jsonErrorMessageResponse("Missing authorization code", 400);
    }
    const state = query.state ? parseAnonymousState(query.state) : null;
    if (!state) {
      return failedRedirect(
        "Invalid OAuth state. Please reconnect Slack from settings.",
      );
    }
    return await set(
      handleAnonymousInstallCallback$,
      {
        code: query.code,
        credentials,
        redirectUri: state.redirectUri,
      },
      signal,
    );
  },
);

const callbackOauth$ = createIntegrationOAuthCallbackHandler({
  integration: "slack",
  query$: queryOf(slackOauthContract.callback),
  requiresAppAuthState: (state) => {
    return Boolean(state?.startsWith(SLACK_CONNECTOR_OAUTH_STATE_PREFIX));
  },
  complete$: completeCallbackOauth$,
});

export const slackOauthRoutes: readonly RouteEntry[] = [
  {
    route: slackOauthContract.install,
    handler: installOauth$,
  },
  {
    route: slackOauthContract.connect,
    handler: connectOauth$,
  },
  {
    route: slackOauthContract.callback,
    handler: callbackOauth$,
  },
];
