import { INTEGRATION_SETTINGS_PATHS } from "@okouai/core/integration-routes";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { connectors } from "@okouai/db/runtime/connector";
import { isTeamsFileGrant } from "@okouai/connectors/auth-providers/oauth/microsoft";
import type { TeamsConnectStatus } from "@okouai/api-contracts/contracts/teams-connect";
import { command, computed, type Computed } from "ccstate";
import { BRAND_PRESENTATION } from "@okouai/core/brand-presentation";
import { teamsOrgConnections } from "@okouai/db/runtime/teams-org-connection";
import { teamsOrgInstallations } from "@okouai/db/schema/teams-org-installation";
import type { TeamsInboundActivity } from "@okouai/api-contracts/contracts/teams-bot";
import { and, eq, inArray, isNull, sql, or } from "drizzle-orm";

import { env } from "../../lib/env";
import { apiBackendUrl } from "../../lib/api-backend-url";
import { logger } from "../../lib/log";
import { teamsBotDisplayName } from "../../lib/teams-official-app";
import { db$, writeDb$ } from "../external/db";
import {
  createTeamsPersonalConversation,
  sendTeamsMessageReply,
  type TeamsAdaptiveCard,
} from "../external/teams-bot-client";
import { isUniqueViolation } from "../../lib/pg-errors";
import { settle } from "../utils";
import { nowDate } from "../../lib/time";
import { createUserFeatureSwitchContext } from "./feature-switches.service";
import { resolveOAuthRequestedScopeSnapshot } from "./connector-oauth-scope-snapshot.service";
import {
  createPendingConnectWelcomeDeliverer,
  publishOrgAdminSignal$,
} from "./integration-oauth-callback";

import {
  type TeamsAccountOwner,
  teamsAccountConnection,
  teamsAccountOwnerCondition,
  removeTeamsInstallation$,
} from "./teams-workspace-identity.service";

type TeamsInstallation = typeof teamsOrgInstallations.$inferSelect;

const L = logger("TeamsConnect");

type TeamsDisconnectResult =
  | { readonly kind: "not_found"; readonly message: string }
  | {
      readonly kind: "ok";
      readonly orgId: string;
      readonly userId: string;
    };

type TeamsUninstallResult =
  | { readonly kind: "not_found"; readonly message: string }
  | {
      readonly kind: "ok";
      readonly orgId: string;
      readonly userIds: readonly string[];
    };

type TeamsInstallationActivityResult =
  | { readonly kind: "ignored" }
  | { readonly kind: "upserted"; readonly installation: TeamsInstallation }
  | {
      readonly kind: "removed";
      readonly orgId: string | null;
      readonly userIds: readonly string[];
    };

const installationNotFoundMessage =
  "Teams installation not found. Please install the Teams app first.";
const adminRequiredMessage =
  "Only org admins can connect an unconfigured Teams installation. Ask your org admin to connect first.";
const orgMismatchMessage =
  "Your active organization doesn't match this Teams installation. Please switch to the correct organization in the platform sidebar before connecting.";
const connectionNotFoundMessage = "Teams connection not found.";

function nonEmpty(value: string | null | undefined): string | undefined {
  return value && value.length > 0 ? value : undefined;
}

function setOptionalParam(
  params: URLSearchParams,
  key: string,
  value: string | null | undefined,
): void {
  const normalized = nonEmpty(value);
  if (normalized) {
    params.set(key, normalized);
  }
}

const TEAMS_BROWSER_CONNECT_PARAM_KEYS = [
  "teamsUserId",
  "teamsAadObjectId",
  "tenantName",
  "teamsUserDisplayName",
  "teamsUserPrincipalName",
  "teamId",
  "teamName",
  "serviceUrl",
  "conversationId",
  "conversationType",
  "activityId",
  "channelId",
  "threadId",
  "orgId",
  "botName",
] as const;

export function buildTeamsOauthConnectUrl(args: {
  readonly orgId: string;
  readonly userId: string;
  readonly flow?: "connect" | "install";
}): string {
  const url = new URL("/api/teams/oauth/connect", apiBackendUrl());
  url.searchParams.set("orgId", args.orgId);
  url.searchParams.set("userId", args.userId);
  if (args.flow) {
    url.searchParams.set("flow", args.flow);
  }
  return url.toString();
}

export function buildTeamsInstallUrl(tenantId?: string | null): string | null {
  const appId = env("MICROSOFT_TEAMS_BOT_APP_ID");
  if (!appId) {
    return null;
  }
  const url = new URL(`https://teams.microsoft.com/l/app/${appId}`);
  const appTenantId = env("MICROSOFT_TEAMS_APP_TENANT_ID");
  if (appTenantId) {
    url.searchParams.set("installAppPackage", "true");
    url.searchParams.set("appTenantId", appTenantId);
  }
  setOptionalParam(url.searchParams, "tenantId", tenantId);
  return url.toString();
}

function isTeamsInstallationActive(installation: TeamsInstallation): boolean {
  return Boolean(
    installation.serviceUrl || installation.teamsAppId || installation.botId,
  );
}

export function buildTeamsConnectUrlForActivity(args: {
  readonly activity: TeamsInboundActivity;
  readonly installation?: TeamsInstallation | null;
}): string | null {
  if (
    args.activity.kind !== "message" ||
    (args.activity.sender.id.length === 0 &&
      !nonEmpty(args.activity.sender.aadObjectId))
  ) {
    return null;
  }

  const paramValues = {
    tenantName: args.activity.tenantName,
    teamsUserId: args.activity.sender.id,
    teamsAadObjectId: args.activity.sender.aadObjectId,
    teamsUserDisplayName: args.activity.sender.name,
    teamsUserPrincipalName: args.activity.sender.userPrincipalName,
    teamId: args.activity.teamId,
    teamName: args.activity.teamName,
    serviceUrl: args.activity.serviceUrl,
    conversationId: args.activity.conversationId,
    conversationType: args.activity.conversationType,
    activityId: args.activity.activityId,
    channelId: args.activity.channelId,
    threadId: args.activity.threadId,
    orgId: args.installation?.orgId,
    botName: teamsBotDisplayName(args.installation?.botName),
  };
  const params = new URLSearchParams({
    tenantId: args.activity.tenantId,
  });
  for (const key of TEAMS_BROWSER_CONNECT_PARAM_KEYS) {
    setOptionalParam(params, key, paramValues[key]);
  }
  return `${env("APP_URL")}${INTEGRATION_SETTINGS_PATHS.teams}?${params.toString()}`;
}

function teamsPermissionStatus(args: {
  readonly installation: TeamsInstallation;
  readonly isAdmin: boolean;
}): {
  readonly permissionMismatch?: boolean;
  readonly reinstallUrl?: string | null;
} {
  if (!args.isAdmin) {
    return {};
  }

  const configuredAppId = env("MICROSOFT_TEAMS_BOT_APP_ID");
  const installedAppId = args.installation.teamsAppId;
  const permissionMismatch = Boolean(
    configuredAppId &&
    installedAppId &&
    configuredAppId.toLowerCase() !== installedAppId.toLowerCase(),
  );

  return {
    permissionMismatch,
    reinstallUrl: permissionMismatch
      ? buildTeamsInstallUrl(args.installation.teamsTenantId)
      : null,
  };
}

function independentTeamsStatus(
  args: {
    readonly orgId: string;
    readonly userId: string;
    readonly isAdmin: boolean;
  },
  account: Awaited<
    ReturnType<ReturnType<typeof teamsAccountConnection>["read"]>
  >,
  installation: TeamsInstallation | undefined,
): TeamsConnectStatus {
  const active = installation && isTeamsInstallationActive(installation);
  return {
    isInstalled: Boolean(active),
    isConnected: Boolean(account),
    isAdmin: args.isAdmin,
    pendingInstallation: Boolean(installation && !active),
    installUrl:
      args.isAdmin && !active
        ? installation
          ? buildTeamsInstallUrl(installation.teamsTenantId)
          : buildTeamsOauthConnectUrl({ ...args, flow: "install" })
        : null,
    connectUrl: account ? null : buildTeamsOauthConnectUrl(args),
    tenantId:
      account?.connection.teamsTenantId ?? installation?.teamsTenantId ?? null,
    tenantName: account
      ? (account.installation?.teamsTenantName ?? null)
      : (installation?.teamsTenantName ?? null),
    linkedAccounts: account
      ? [
          {
            tenantId: account.connection.teamsTenantId,
            teamsUserId: account.connection.teamsUserId,
            teamsAadObjectId: account.connection.teamsAadObjectId,
            displayName: account.connection.teamsUserDisplayName,
            userPrincipalName: account.connection.teamsUserPrincipalName,
          },
        ]
      : [],
    ...(installation
      ? teamsPermissionStatus({ installation, isAdmin: args.isAdmin })
      : {}),
  };
}

function activeTeamsFileAccount(owner: TeamsAccountOwner, objectId: string) {
  return and(
    eq(connectors.orgId, owner.orgId),
    eq(connectors.userId, owner.userId),
    eq(connectors.connectorSlug, "microsoft-365"),
    eq(connectors.authMethod, "oauth"),
    eq(connectors.externalId, objectId),
    eq(connectors.needsReconnect, false),
  );
}

// Microsoft can return previously consented scopes on a personal sign-in.
// Only the existing standalone connection can supply file access in that case.
export const hasStandaloneMicrosoft365$ = command(
  async (
    { get },
    owner: TeamsAccountOwner,
    objectId: string,
    signal: AbortSignal,
  ) => {
    const [account] = await get(db$)
      .select({ scopes: connectors.oauthScopes })
      .from(connectors)
      .where(activeTeamsFileAccount(owner, objectId))
      .limit(1);
    signal.throwIfAborted();
    return (
      account &&
      !isTeamsFileGrant(resolveOAuthRequestedScopeSnapshot(account.scopes, []))
    );
  },
);

export function teamsConnectStatus(
  args$: Computed<{
    readonly orgId: string;
    readonly userId: string;
    readonly isAdmin: boolean;
  }>,
): Computed<Promise<TeamsConnectStatus>> {
  const account$ = teamsAccountConnection(args$);
  const features$ = createUserFeatureSwitchContext(args$);
  return computed(async (get) => {
    const args = get(args$);
    const db = get(db$);
    const [installation] = await db
      .select()
      .from(teamsOrgInstallations)
      .where(eq(teamsOrgInstallations.orgId, args.orgId))
      .limit(1);

    const account = await get(account$);
    const status = independentTeamsStatus(args, account, installation);
    const objectId = account?.connection.teamsAadObjectId;
    if (
      !objectId ||
      !isFeatureEnabled(
        FeatureSwitchKey.TeamsMicrosoft365,
        await get(features$),
      )
    ) {
      return status;
    }
    const [files] = await db
      .select({ id: connectors.id })
      .from(connectors)
      .where(activeTeamsFileAccount(args, objectId))
      .limit(1);
    return files
      ? status
      : { ...status, connectUrl: buildTeamsOauthConnectUrl(args) };
  });
}

function buildTeamsWelcomeCard(
  installation: TeamsInstallation,
): TeamsAdaptiveCard {
  const { assistantName } = BRAND_PRESENTATION;
  const mentionName = teamsBotDisplayName(installation.botName);
  return {
    type: "AdaptiveCard",
    version: "1.4",
    body: [
      {
        type: "TextBlock",
        text: `You're connected to ${assistantName}! 🎉\nMention \`@${mentionName}\` in any channel or send a DM to start chatting with your agent.`,
        wrap: true,
      },
    ],
  };
}

async function resolveTeamsWelcomeConversationId(
  args: {
    readonly tenantId: string;
    readonly serviceUrl: string;
    readonly teamsUserId: string | undefined;
    readonly teamsUserDisplayName: string | undefined;
    readonly botId: string | null;
    readonly botName: string | null;
  },
  signal: AbortSignal,
): Promise<string | undefined> {
  if (args.teamsUserId && args.botId) {
    const conversation = await createTeamsPersonalConversation(
      {
        serviceUrl: args.serviceUrl,
        tenantId: args.tenantId,
        botId: args.botId,
        botName: args.botName,
        teamsUserId: args.teamsUserId,
        teamsUserDisplayName: args.teamsUserDisplayName,
      },
      signal,
    );
    signal.throwIfAborted();
    if (conversation.kind === "ok") {
      return conversation.conversationId;
    }
    L.warn("Failed to create Teams personal welcome conversation", {
      tenantId: args.tenantId,
      status: conversation.status,
      error: conversation.error,
    });
  }

  return undefined;
}

const notifyTeamsConnect$ = command(
  async (
    { set },
    args: {
      readonly connectionId: string;
      readonly installation: TeamsInstallation;
      readonly tenantId: string;
      readonly serviceUrl: string | undefined;
      readonly teamsUserId: string | undefined;
      readonly teamsUserDisplayName: string | undefined;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const writeDb = set(writeDb$);
    const [connection] = await writeDb
      .select({
        dmWelcomeSent: teamsOrgConnections.dmWelcomeSent,
        teamsUserId: teamsOrgConnections.teamsUserId,
        teamsAadObjectId: teamsOrgConnections.teamsAadObjectId,
      })
      .from(teamsOrgConnections)
      .where(eq(teamsOrgConnections.id, args.connectionId))
      .limit(1);
    signal.throwIfAborted();

    if (!connection || connection.dmWelcomeSent || !args.serviceUrl) {
      return;
    }

    const conversationId = await resolveTeamsWelcomeConversationId(
      {
        tenantId: args.tenantId,
        serviceUrl: args.serviceUrl,
        // Microsoft accepts the verified AAD object ID for personal chats.
        teamsUserId:
          args.teamsUserId ??
          connection.teamsUserId ??
          connection.teamsAadObjectId ??
          undefined,
        teamsUserDisplayName: args.teamsUserDisplayName,
        botId: args.installation.botId,
        botName: args.installation.botName,
      },
      signal,
    );
    signal.throwIfAborted();

    if (!conversationId) {
      return;
    }

    const sendResult = await sendTeamsMessageReply(
      {
        serviceUrl: args.serviceUrl,
        conversationId,
        tenantId: args.tenantId,
        text: `You're connected to ${BRAND_PRESENTATION.assistantName}!`,
        card: buildTeamsWelcomeCard(args.installation),
      },
      signal,
    );
    signal.throwIfAborted();

    if (sendResult.kind === "teams-error") {
      L.warn("Failed to send Teams connect welcome", {
        tenantId: args.tenantId,
        conversationId,
        status: sendResult.status,
        error: sendResult.error,
      });
      return;
    }

    await writeDb
      .update(teamsOrgConnections)
      .set({ dmWelcomeSent: true, updatedAt: nowDate() })
      .where(eq(teamsOrgConnections.id, args.connectionId));
    signal.throwIfAborted();
  },
);

/** Deliver pending welcomes only through the account's own workspace bot. */
const deliverPendingTeamsWelcomes$ = createPendingConnectWelcomeDeliverer({
  deliver$: notifyTeamsConnect$,
  onError: (connectionId, error) => {
    L.warn("Failed to deliver pending Teams connect welcome", {
      connectionId,
      error,
    });
  },
});

export const notifyPendingTeamsConnectWelcomes$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly tenantId: string;
      readonly userId?: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const rows = await set(writeDb$)
      .select({
        connection: teamsOrgConnections,
        installation: teamsOrgInstallations,
      })
      .from(teamsOrgConnections)
      .innerJoin(
        teamsOrgInstallations,
        eq(
          teamsOrgInstallations.teamsTenantId,
          teamsOrgConnections.teamsTenantId,
        ),
      )
      .where(
        and(
          eq(teamsOrgConnections.teamsTenantId, args.tenantId),
          eq(teamsOrgInstallations.orgId, args.orgId),
          eq(teamsOrgConnections.orgId, args.orgId),
          args.userId ? eq(teamsOrgConnections.userId, args.userId) : undefined,
          eq(teamsOrgConnections.dmWelcomeSent, false),
        ),
      );
    signal.throwIfAborted();
    await set(
      deliverPendingTeamsWelcomes$,
      {
        orgId: args.orgId,
        entries: rows.map(({ connection, installation }) => {
          return {
            connectionId: connection.id,
            userId: connection.userId,
            payload: {
              connectionId: connection.id,
              installation,
              tenantId: args.tenantId,
              serviceUrl: installation.serviceUrl ?? undefined,
              teamsUserId: connection.teamsUserId ?? undefined,
              teamsUserDisplayName:
                connection.teamsUserDisplayName ?? undefined,
            },
          };
        }),
      },
      signal,
    );
  },
);

/** Install authority and personal identity have separate lifecycles. */
export const prepareTeamsBotInstallation$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly orgRole: "admin" | "member";
      readonly tenantId: string;
    },
    signal: AbortSignal,
  ) => {
    if (args.orgRole !== "admin") {
      return { kind: "forbidden", message: adminRequiredMessage } as const;
    }
    const db = set(writeDb$);
    const saved = await settle(
      db
        .insert(teamsOrgInstallations)
        .values({
          teamsTenantId: args.tenantId,
          orgId: args.orgId,
          installedByUserId: args.userId,
        })
        .onConflictDoUpdate({
          target: teamsOrgInstallations.teamsTenantId,
          set: {
            orgId: args.orgId,
            installedByUserId: args.userId,
            updatedAt: nowDate(),
          },
          setWhere: or(
            isNull(teamsOrgInstallations.orgId),
            eq(teamsOrgInstallations.orgId, args.orgId),
          ),
        })
        .returning(),
      signal,
    );
    if (!saved.ok) {
      if (
        isUniqueViolation(saved.error, "idx_teams_org_installations_org_unique")
      ) {
        return { kind: "forbidden", message: orgMismatchMessage } as const;
      }
      throw saved.error;
    }
    const [installation] = saved.value;
    return installation
      ? ({ kind: "ok", installation } as const)
      : ({ kind: "forbidden", message: orgMismatchMessage } as const);
  },
);

export const disconnectTeamsConnection$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
    },
    signal: AbortSignal,
  ): Promise<TeamsDisconnectResult> => {
    const writeDb = set(writeDb$);
    const targetAccount = writeDb
      .select({ id: teamsOrgConnections.id })
      .from(teamsOrgConnections)
      .leftJoin(
        teamsOrgInstallations,
        eq(
          teamsOrgInstallations.teamsTenantId,
          teamsOrgConnections.teamsTenantId,
        ),
      )
      .where(teamsAccountOwnerCondition(args))
      .limit(1);
    const { rowCount } = await writeDb
      .delete(teamsOrgConnections)
      .where(inArray(teamsOrgConnections.id, targetAccount));
    signal.throwIfAborted();
    if ((rowCount ?? 0) > 0) {
      return { kind: "ok", orgId: args.orgId, userId: args.userId };
    }

    return { kind: "not_found", message: connectionNotFoundMessage };
  },
);

const removeTeamsInstallationWithUsers$ = command(
  async (
    { set },
    tenantId: string,
    signal: AbortSignal,
  ): Promise<readonly string[]> => {
    const connections = await set(writeDb$)
      .select({ userId: teamsOrgConnections.userId })
      .from(teamsOrgConnections)
      .where(eq(teamsOrgConnections.teamsTenantId, tenantId));
    signal.throwIfAborted();
    await set(removeTeamsInstallation$, tenantId, signal);
    return connections.map((connection) => {
      return connection.userId;
    });
  },
);

export const uninstallTeamsInstallation$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
    },
    signal: AbortSignal,
  ): Promise<TeamsUninstallResult> => {
    const [installation] = await set(writeDb$)
      .select()
      .from(teamsOrgInstallations)
      .where(eq(teamsOrgInstallations.orgId, args.orgId))
      .limit(1);
    signal.throwIfAborted();

    if (!installation) {
      return { kind: "not_found", message: installationNotFoundMessage };
    }

    return {
      kind: "ok",
      orgId: args.orgId,
      userIds: await set(
        removeTeamsInstallationWithUsers$,
        installation.teamsTenantId,
        signal,
      ),
    };
  },
);

export const publishTeamsChanged$ = command(
  (
    { set },
    args: {
      readonly orgId?: string | null;
      readonly userIds?: readonly string[];
    },
    signal: AbortSignal,
  ): Promise<void> => {
    return set(
      publishOrgAdminSignal$,
      { ...args, topic: "teams:changed" },
      signal,
    );
  },
);

function activityRecipient(activity: TeamsInboundActivity): {
  readonly id: string | null;
  readonly name: string | null;
} {
  if (activity.kind === "unsupported") {
    return { id: null, name: null };
  }
  return {
    id: activity.recipient?.id ?? null,
    name: activity.recipient?.name ?? null,
  };
}

export const recordTeamsInstallationActivity$ = command(
  async (
    { set },
    args: { readonly activity: TeamsInboundActivity },
    signal: AbortSignal,
  ): Promise<TeamsInstallationActivityResult> => {
    const { activity } = args;
    if (activity.kind === "unsupported") {
      return { kind: "ignored" };
    }

    const writeDb = set(writeDb$);

    if (activity.kind === "bot_removed") {
      const [installation] = await writeDb
        .select()
        .from(teamsOrgInstallations)
        .where(eq(teamsOrgInstallations.teamsTenantId, activity.tenantId))
        .limit(1);
      signal.throwIfAborted();

      if (!installation) {
        return { kind: "removed", orgId: null, userIds: [] };
      }

      return {
        kind: "removed",
        orgId: installation.orgId,
        userIds: await set(
          removeTeamsInstallationWithUsers$,
          activity.tenantId,
          signal,
        ),
      };
    }

    const recipient = activityRecipient(activity);
    const [installation] = await writeDb
      .insert(teamsOrgInstallations)
      .values({
        teamsTenantId: activity.tenantId,
        teamsTenantName: activity.tenantName,
        teamsTeamId: activity.teamId,
        teamsTeamName: activity.teamName,
        teamsAppId: activity.teamsAppId,
        botId: recipient.id,
        botName: recipient.name,
        serviceUrl: activity.serviceUrl,
      })
      .onConflictDoUpdate({
        target: teamsOrgInstallations.teamsTenantId,
        set: {
          teamsTenantName: sql`coalesce(excluded.teams_tenant_name, ${teamsOrgInstallations.teamsTenantName})`,
          teamsTeamId: sql`coalesce(excluded.teams_team_id, ${teamsOrgInstallations.teamsTeamId})`,
          teamsTeamName: sql`coalesce(excluded.teams_team_name, ${teamsOrgInstallations.teamsTeamName})`,
          teamsAppId: sql`coalesce(excluded.teams_app_id, ${teamsOrgInstallations.teamsAppId})`,
          botId: sql`coalesce(excluded.bot_id, ${teamsOrgInstallations.botId})`,
          botName: sql`coalesce(excluded.bot_name, ${teamsOrgInstallations.botName})`,
          serviceUrl: sql`coalesce(excluded.service_url, ${teamsOrgInstallations.serviceUrl})`,
          updatedAt: nowDate(),
        },
      })
      .returning();
    signal.throwIfAborted();

    if (!installation) {
      throw new Error("Failed to upsert Teams installation");
    }

    return { kind: "upserted", installation };
  },
);
