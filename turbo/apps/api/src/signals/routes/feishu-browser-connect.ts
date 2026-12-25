import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { feishuBrowserConnectContract } from "@okouai/api-contracts/contracts/feishu-browser-connect";
import { feishuOrgConnections } from "@okouai/db/schema/feishu-org-connection";
import { feishuOrgInstallations } from "@okouai/db/schema/feishu-org-installation";

import { badRequestMessage, conflict, notFound } from "../../lib/error";
import { env } from "../../lib/env";
import {
  organizationAuthContext$,
  requiredAuthContext$,
} from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { request$ } from "../context/hono";
import { bodyResultOf, queryOf } from "../context/request";
import { writeDb$ } from "../external/db";
import type { RouteEntry } from "../route-entry";
import { startCustomConnectorOAuth2$ } from "../services/custom-connector-oauth2.service";
import {
  ensureManagedFeishuConnector$,
  feishuOAuthAccountId,
  feishuConnectorAccountMutationReadPlan,
  feishuConnectorAccountMutationFromRows,
} from "../services/feishu-custom-connector.service";
import {
  isFeishuInstallationEnabled$,
  feishuBotOpenUrl,
  feishuAppCallbackUrl,
} from "../services/feishu-config";
import { verifyFeishuConnectToken } from "../services/feishu-connect-token";

const REDIRECT_STATUS = 307;

function redirect(url: string): Response {
  return new Response(null, {
    status: REDIRECT_STATUS,
    headers: { location: url },
  });
}

function worksRedirect(params: Readonly<Record<string, string>>): Response {
  return redirect(
    `${env("APP_URL")}/works?${new URLSearchParams(params).toString()}`,
  );
}

interface FeishuConnectTokenInput {
  readonly installationId: string;
  readonly openId: string;
  readonly chatId: string;
  readonly ts: number;
  readonly sig: string;
}

interface FeishuConnectArgs extends FeishuConnectTokenInput {
  readonly orgId: string;
  readonly userId: string;
}

const verifyAndLoadBrowserInstallation$ = command(
  async ({ set }, input: FeishuConnectTokenInput, signal: AbortSignal) => {
    if (
      !verifyFeishuConnectToken({
        installationId: input.installationId,
        openId: input.openId,
        chatId: input.chatId,
        timestamp: input.ts,
        signature: input.sig,
      })
    ) {
      return { kind: "invalid" as const };
    }
    const [installation] = await set(writeDb$)
      .select({
        orgId: feishuOrgInstallations.orgId,
        platform: feishuOrgInstallations.platform,
        installationType: feishuOrgInstallations.installationType,
        setupCompletedAt: feishuOrgInstallations.setupCompletedAt,
        removedAt: feishuOrgInstallations.removedAt,
        ownerUserId: feishuOrgInstallations.ownerUserId,
        appId: feishuOrgInstallations.appId,
        botName: feishuOrgInstallations.botName,
      })
      .from(feishuOrgInstallations)
      .where(eq(feishuOrgInstallations.id, input.installationId))
      .limit(1);
    signal.throwIfAborted();
    if (!installation) {
      return { kind: "not_found" as const };
    }
    if (
      !(await set(isFeishuInstallationEnabled$, installation, signal, {
        useWriteDb: true,
      }))
    ) {
      return { kind: "disabled" as const };
    }
    return { kind: "ok" as const, installation };
  },
);

type FeishuConnectResult =
  | { readonly kind: "invalid" }
  | { readonly kind: "installation_not_found" }
  | { readonly kind: "setup_incomplete" }
  | { readonly kind: "oauth_error"; readonly message: string }
  | {
      readonly kind: "success";
      readonly authorizationUrl: string;
      readonly botName: string | null;
    };

const startFeishuAccountOAuth$ = command(
  async (
    { set },
    args: FeishuConnectArgs,
    signal: AbortSignal,
  ): Promise<FeishuConnectResult> => {
    const loaded = await set(verifyAndLoadBrowserInstallation$, args, signal);
    if (loaded.kind === "invalid") {
      return { kind: "invalid" };
    }
    if (loaded.kind !== "ok") {
      return { kind: "installation_not_found" };
    }
    const { installation } = loaded;
    if (!installation.setupCompletedAt) {
      return { kind: "setup_incomplete" };
    }

    const db = set(writeDb$);

    const connectorId = await set(
      ensureManagedFeishuConnector$,
      {
        orgId: args.orgId,
        userId: args.userId,
        installationId: args.installationId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!connectorId) {
      return { kind: "installation_not_found" };
    }
    const accountPlan = feishuConnectorAccountMutationReadPlan({
      orgId: args.orgId,
      installationId: args.installationId,
      userId: args.userId,
    });
    const account = feishuConnectorAccountMutationFromRows(
      await db
        .select(accountPlan.columns)
        .from(accountPlan.from)
        .where(accountPlan.condition)
        .limit(2),
    );
    signal.throwIfAborted();
    const oauth = await set(
      startCustomConnectorOAuth2$,
      {
        orgId: args.orgId,
        userId: args.userId,
        connectorId,
        redirectUri: feishuAppCallbackUrl(installation.platform),
        account,
        feishuContext: {
          completionTarget: "feishu",
          installationId: args.installationId,
          expectedOpenId: args.openId,
        },
      },
      signal,
    );
    signal.throwIfAborted();
    if ("status" in oauth) {
      if (oauth.status === 400) {
        return { kind: "oauth_error", message: oauth.body.error.message };
      }
      return { kind: "installation_not_found" };
    }
    if (oauth.result !== "authorization") {
      throw new Error(
        "Feishu Custom OAuth unexpectedly completed without OAuth",
      );
    }
    return {
      kind: "success",
      authorizationUrl: oauth.authorizationUrl,
      botName: installation.botName,
    };
  },
);

function legacyConnectResult(result: FeishuConnectResult): Response {
  switch (result.kind) {
    case "invalid": {
      return worksRedirect({ feishuError: "Invalid or expired connect link" });
    }
    case "installation_not_found": {
      return worksRedirect({ feishuError: "Bot installation not found" });
    }
    case "setup_incomplete": {
      return worksRedirect({
        feishuError: "Finish setting up this bot before connecting",
      });
    }
    case "oauth_error": {
      return worksRedirect({ feishuError: result.message });
    }
    case "success": {
      return redirect(result.authorizationUrl);
    }
  }
}

const connect$ = command(async ({ get, set }, signal: AbortSignal) => {
  const request = get(request$);
  const auth = await set(requiredAuthContext$, {}, signal);
  if ("status" in auth) {
    const signIn = new URL("/sign-in", env("APP_URL"));
    signIn.searchParams.set("redirect_url", request.url);
    return redirect(signIn.toString());
  }
  const query = get(queryOf(feishuBrowserConnectContract.connect));
  const { installationId, openId, chatId, ts, sig } = query;
  if (!installationId || !openId || !chatId || ts === undefined || !sig) {
    return worksRedirect({ feishuError: "Invalid or expired connect link" });
  }
  if (!auth.orgId) {
    return worksRedirect({
      feishuError: "Select an organization for this connection",
    });
  }
  const result = await set(
    startFeishuAccountOAuth$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      installationId,
      openId,
      chatId,
      ts,
      sig,
    },
    signal,
  );
  return legacyConnectResult(result);
});

const connectFromApp$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const bodyResult = await get(
    bodyResultOf(feishuBrowserConnectContract.connectFromApp),
  );
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const result = await set(
    startFeishuAccountOAuth$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      ...bodyResult.data,
    },
    signal,
  );
  signal.throwIfAborted();

  switch (result.kind) {
    case "invalid": {
      return invalidFeishuConnectLink();
    }
    case "installation_not_found": {
      return notFound("Bot installation not found");
    }
    case "setup_incomplete": {
      return badRequestMessage("Finish setting up this bot before connecting");
    }
    case "oauth_error": {
      return badRequestMessage(result.message);
    }
    case "success": {
      return {
        status: 200 as const,
        body: {
          success: true as const,
          botName: result.botName,
          openUrl: result.authorizationUrl,
        },
      };
    }
  }
});

function invalidFeishuConnectLink() {
  return {
    status: 400 as const,
    body: {
      error: {
        message: "Invalid or expired bot connect link",
        code: "FEISHU_CONNECT_LINK_INVALID",
      },
    },
  };
}

const getStatus$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const query = get(queryOf(feishuBrowserConnectContract.getStatus));
  const loaded = await set(verifyAndLoadBrowserInstallation$, query, signal);
  if (loaded.kind === "invalid") {
    return invalidFeishuConnectLink();
  }
  if (loaded.kind === "not_found") {
    return notFound("Bot installation not found");
  }
  if (loaded.kind === "disabled") {
    return notFound("Bot integration is unavailable");
  }
  const { installation } = loaded;
  const [connection] = await set(writeDb$)
    .select({
      userId: feishuOrgConnections.userId,
      orgId: feishuOrgConnections.orgId,
      connectorId: feishuOrgConnections.connectorId,
    })
    .from(feishuOrgConnections)
    .where(
      and(
        eq(feishuOrgConnections.installationId, query.installationId),
        eq(feishuOrgConnections.feishuOpenId, query.openId),
      ),
    )
    .limit(1);
  signal.throwIfAborted();
  if (
    connection &&
    (connection.userId !== auth.userId || connection.orgId !== auth.orgId)
  ) {
    return conflict("This account is already connected");
  }
  const isConnected =
    connection?.userId === auth.userId &&
    (await get(
      feishuOAuthAccountId({
        orgId: auth.orgId,
        userId: auth.userId,
        installationId: query.installationId,
        memberConnectorId: connection.connectorId,
        feishuOpenId: query.openId,
      }),
    )) !== null;
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: {
      isConnected,
      botName: installation.botName,
      openUrl: feishuBotOpenUrl(installation.appId, installation.platform),
    },
  };
});

export const feishuBrowserConnectRoutes: readonly RouteEntry[] = [
  {
    route: feishuBrowserConnectContract.connect,
    handler: connect$,
  },
  {
    route: feishuBrowserConnectContract.connectFromApp,
    handler: authRoute(
      { requireOrganization: true, missingOrganizationStatus: 401 },
      connectFromApp$,
    ),
  },
  {
    route: feishuBrowserConnectContract.getStatus,
    handler: authRoute(
      { requireOrganization: true, missingOrganizationStatus: 401 },
      getStatus$,
    ),
  },
];
