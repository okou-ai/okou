import { QueryBuilder } from "drizzle-orm/pg-core";
import { feishuAccountOwnerCondition } from "./feishu-account-owner";
import type { FeishuDisconnectArgs } from "./feishu-disconnect-plan";
import { feishuDisconnectPublicationSql } from "./feishu-disconnect-publication";
import { object, uuid } from "zod";
import { parseRawRows } from "../../lib/db-raw-rows";
import { userFeatureSwitches } from "@okouai/db/schema/user-feature-switches";
import { connectors } from "@okouai/db/runtime/connector";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import { secrets } from "@okouai/db/schema/secret";
import type { FeishuPlatform } from "@okouai/core/feishu-platform";
import { command, computed } from "ccstate";
import { and, exists, or, asc, eq, inArray, isNull } from "drizzle-orm";
import {
  FEISHU_OAUTH_SCOPES,
  type FeishuConnectStatus,
  type FeishuInstallationStatus,
} from "@okouai/api-contracts/contracts/feishu-connect";
import { feishuOrgConnections } from "@okouai/db/schema/feishu-org-connection";
import { feishuOrgInstallations } from "@okouai/db/schema/feishu-org-installation";

import { encryptPersistentSecretValue } from "./crypto.utils";
import { logger } from "../../lib/log";
import { db$, writeDb$ } from "../external/db";
import { nowDate } from "../../lib/time";
import {
  fetchFeishuBotInfo,
  FeishuApiError,
  resolveFeishuRequestCredentials$,
  feishuTokenUpdateValues,
} from "../external/feishu-client";
import { tapError } from "../utils";
import {
  ensureManagedFeishuConnector$,
  feishuOAuthMemberReadPlan,
  feishuOAuthMemberFromRows,
  feishuOAuthInstallationReadPlan,
  feishuOAuthAccountReadPlan,
  feishuOAuthAccountFromRows,
  feishuOAuthCredentialReadPlan,
} from "./feishu-custom-connector.service";
import {
  feishuCallbackUrl,
  feishuOAuthAppCallbackUrl,
  feishuInstallationAvailabilityReadPlan,
  feishuInstallationEnabledFromRows,
} from "./feishu-config";
import { buildFeishuOAuthConnectUrl } from "./feishu-oauth-state";

const L = logger("FeishuConnect");

function feishuStatusResponse(
  installations: readonly FeishuInstallationStatus[],
  args: {
    readonly isAdmin: boolean;
    readonly platform?: FeishuPlatform;
    readonly preferredInstallationId?: string;
  },
): FeishuConnectStatus {
  const installation =
    installations.find((candidate) => {
      return candidate.id === args.preferredInstallationId;
    }) ??
    installations.find((candidate) => {
      return candidate.isConnected;
    }) ??
    installations[0];
  if (!installation) {
    return {
      platform: args.platform ?? "feishu",
      isInstalled: false,
      isConnected: false,
      connectedUserName: null,
      isAdmin: args.isAdmin,
      appId: null,
      botName: null,
      botAvatarUrl: null,
      callbackUrl: null,
      oauthRedirectUrl: null,
      oauthScopes: [...FEISHU_OAUTH_SCOPES],
      connectUrl: null,
      callbackVerified: false,
      messageReceived: false,
      tenantKey: null,
      tenantName: null,
      installationId: null,
      installations: [],
    };
  }
  return {
    platform: args.platform ?? "feishu",
    isInstalled: true,
    isConnected: installation.isConnected,
    connectedUserName: installation.connectedUserName ?? null,
    isAdmin: args.isAdmin,
    appId: installation.appId,
    botName: installation.botName,
    botAvatarUrl: installation.botAvatarUrl,
    callbackUrl: installation.callbackUrl,
    oauthRedirectUrl: installation.oauthRedirectUrl ?? null,
    oauthScopes: [...FEISHU_OAUTH_SCOPES],
    connectUrl: installation.connectUrl ?? null,
    callbackVerified: installation.callbackVerified,
    messageReceived: installation.messageReceived,
    tenantKey: installation.tenantKey,
    tenantName: installation.tenantName,
    installationId: installation.id,
    installations: [...installations],
  };
}

function feishuStatusInstallationReadPlan(args: {
  readonly orgId: string;
  readonly userId: string;
  readonly platform?: FeishuPlatform;
  readonly installationType?: "custom" | "official";
}) {
  return {
    columns: {
      id: feishuOrgInstallations.id,
      orgId: feishuOrgInstallations.orgId,
      appId: feishuOrgInstallations.appId,
      platform: feishuOrgInstallations.platform,
      installationType: feishuOrgInstallations.installationType,
      botName: feishuOrgInstallations.botName,
      botAvatarUrl: feishuOrgInstallations.botAvatarUrl,
      tenantKey: feishuOrgInstallations.feishuTenantKey,
      tenantName: feishuOrgInstallations.feishuTenantName,
      callbackVerifiedAt: feishuOrgInstallations.callbackVerifiedAt,
      setupCompletedAt: feishuOrgInstallations.setupCompletedAt,
      removedAt: feishuOrgInstallations.removedAt,
      messageReceivedAt: feishuOrgInstallations.messageReceivedAt,
    },
    condition: and(
      isNull(feishuOrgInstallations.removedAt),
      or(
        eq(feishuOrgInstallations.orgId, args.orgId),
        exists(
          new QueryBuilder()
            .select({ id: feishuOrgConnections.id })
            .from(feishuOrgConnections)
            .where(
              and(
                eq(
                  feishuOrgConnections.installationId,
                  feishuOrgInstallations.id,
                ),
                eq(feishuOrgConnections.userId, args.userId),
                eq(feishuOrgConnections.orgId, args.orgId),
              ),
            ),
        ),
      ),
      eq(feishuOrgInstallations.platform, args.platform ?? "feishu"),
      eq(
        feishuOrgInstallations.installationType,
        args.installationType ?? "custom",
      ),
    ),
  };
}

type FeishuStatusInstallationRow = Pick<
  typeof feishuOrgInstallations.$inferSelect,
  | "id"
  | "orgId"
  | "appId"
  | "platform"
  | "botName"
  | "botAvatarUrl"
  | "callbackVerifiedAt"
  | "setupCompletedAt"
  | "messageReceivedAt"
> & {
  readonly tenantKey: typeof feishuOrgInstallations.$inferSelect.feishuTenantKey;
  readonly tenantName: typeof feishuOrgInstallations.$inferSelect.feishuTenantName;
};

function feishuInstallationStatusFromRow(
  installation: FeishuStatusInstallationRow,
  connectedUserNameByInstallationId: ReadonlyMap<string, string | null>,
  args: {
    readonly orgId: string;
    readonly userId: string;
    readonly isAdmin: boolean;
  },
): FeishuInstallationStatus {
  return {
    id: installation.id,
    canManage: args.isAdmin && installation.orgId === args.orgId,
    platform: installation.platform,
    isConnected: connectedUserNameByInstallationId.has(installation.id),
    connectedUserName:
      connectedUserNameByInstallationId.get(installation.id) ?? null,
    appId: installation.appId,
    botName: installation.botName,
    botAvatarUrl: installation.botAvatarUrl,
    callbackUrl: feishuCallbackUrl(installation.id),
    oauthRedirectUrl: feishuOAuthAppCallbackUrl(installation.platform),
    oauthScopes: [...FEISHU_OAUTH_SCOPES],
    connectUrl: installation.setupCompletedAt
      ? buildFeishuOAuthConnectUrl({
          installationId: installation.id,
          platform: installation.platform,
          orgId: args.orgId,
          userId: args.userId,
        })
      : null,
    callbackVerified: Boolean(installation.callbackVerifiedAt),
    setupCompleted: Boolean(installation.setupCompletedAt),
    messageReceived: Boolean(installation.messageReceivedAt),
    tenantKey: installation.tenantKey,
    tenantName: installation.tenantName,
  };
}

function feishuStatusMemberReadPlan(
  installations: readonly { readonly id: string }[],
  args: { readonly userId: string; readonly orgId: string },
) {
  return {
    columns: {
      installationId: feishuOrgConnections.installationId,
      userName: feishuOrgConnections.feishuUserName,
      connectorId: feishuOrgConnections.connectorId,
      feishuOpenId: feishuOrgConnections.feishuOpenId,
    },
    condition: and(
      inArray(
        feishuOrgConnections.installationId,
        installations.map((installation) => {
          return installation.id;
        }),
      ),
      feishuAccountOwnerCondition(args),
    ),
  };
}

export const feishuConnectStatus = (args: {
  readonly orgId: string;
  readonly userId: string;
  readonly platform?: FeishuPlatform;
  readonly isAdmin: boolean;
  readonly preferredInstallationId?: string;
  readonly installationType?: "custom" | "official";
}) => {
  return computed(async (get) => {
    const db = get(db$);
    const installationPlan = feishuStatusInstallationReadPlan(args);
    const installations = await db
      .select(installationPlan.columns)
      .from(feishuOrgInstallations)
      .where(installationPlan.condition)
      .orderBy(asc(feishuOrgInstallations.createdAt));
    const orgId = args.orgId;
    const userId = args.userId;
    let connectedUserNameByInstallationId: Map<string, string | null>;
    if (installations.length === 0) {
      connectedUserNameByInstallationId = new Map();
    } else {
      const memberPlan = feishuStatusMemberReadPlan(installations, args);
      const rows = await db
        .select(memberPlan.columns)
        .from(feishuOrgConnections)
        .where(memberPlan.condition);
      const connectedRows = await Promise.all(
        rows.map(async (connection) => {
          const connected = await (async () => {
            const scope = {
              orgId,
              userId,
              installationId: connection.installationId,
              memberConnectorId: connection.connectorId,
              feishuOpenId: connection.feishuOpenId,
            };
            return (
              (await (async () => {
                const memberPlan = feishuOAuthMemberReadPlan(scope);
                const memberRows = memberPlan.needsRead
                  ? await db
                      .select(memberPlan.columns)
                      .from(feishuOrgConnections)
                      .where(memberPlan.condition)
                      .limit(2)
                  : [];
                const member = feishuOAuthMemberFromRows(scope, memberRows);
                if (!member) {
                  return null;
                }
                const installationPlan = feishuOAuthInstallationReadPlan(scope);
                const [installation] = await db
                  .select(installationPlan.columns)
                  .from(feishuOrgInstallations)
                  .where(installationPlan.condition)
                  .limit(1);
                const customConnectorId = installation?.customConnectorId;
                if (!customConnectorId) {
                  return null;
                }
                const accountScope = { ...scope, ...member, customConnectorId };
                const accountPlan = feishuOAuthAccountReadPlan(accountScope);
                const [exactRows, defaultRows] = await Promise.all([
                  accountPlan.exactWhere
                    ? db
                        .select(accountPlan.columns)
                        .from(connectors)
                        .where(accountPlan.exactWhere)
                    : [],
                  accountPlan.defaultWhere
                    ? db
                        .select(accountPlan.columns)
                        .from(connectors)
                        .where(accountPlan.defaultWhere)
                    : [],
                ]);
                const accountId = feishuOAuthAccountFromRows(accountPlan, {
                  exactRows,
                  defaultRows,
                });
                if (accountId === null) {
                  return null;
                }
                const credentialPlan = feishuOAuthCredentialReadPlan({
                  ...accountScope,
                  memberConnectorId: accountId,
                });
                const [matchedConnection] = await db
                  .select(credentialPlan.columns)
                  .from(connectors)
                  .innerJoin(orgCustomConnectors, credentialPlan.connectorJoin)
                  .innerJoin(secrets, credentialPlan.secretJoin)
                  .where(credentialPlan.condition)
                  .limit(1);
                return matchedConnection?.id ?? null;
              })()) !== null
            );
          })();
          return connected ? connection : null;
        }),
      );
      connectedUserNameByInstallationId = new Map(
        connectedRows.flatMap((connection) => {
          return connection
            ? [[connection.installationId, connection.userName] as const]
            : [];
        }),
      );
    }
    const statuses = installations.map((installation) => {
      return feishuInstallationStatusFromRow(
        installation,
        connectedUserNameByInstallationId,
        args,
      );
    });
    return feishuStatusResponse(statuses, args);
  });
};

export const removeFeishuInstallation$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly installationId: string;
      readonly platform?: FeishuPlatform;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const db = set(writeDb$);
    const emptySecret = await encryptPersistentSecretValue(
      "",
      { orgId: args.orgId },
      signal,
    );
    signal.throwIfAborted();
    const removed = await db
      .update(feishuOrgInstallations)
      .set({
        removedAt: nowDate(),
        encryptedAppSecret: emptySecret,
        encryptedVerificationToken: emptySecret,
        encryptedEncryptKey: emptySecret,
        encryptedTenantAccessToken: null,
        tenantAccessTokenExpiresAt: null,
        callbackVerifiedAt: null,
        setupCompletedAt: null,
        messageReceivedAt: null,
        botOpenId: null,
        updatedAt: nowDate(),
      })
      .where(
        and(
          eq(feishuOrgInstallations.id, args.installationId),
          eq(feishuOrgInstallations.orgId, args.orgId),
          eq(feishuOrgInstallations.platform, args.platform ?? "feishu"),
          eq(feishuOrgInstallations.installationType, "custom"),
          isNull(feishuOrgInstallations.removedAt),
        ),
      )
      .returning({ id: feishuOrgInstallations.id });
    signal.throwIfAborted();
    return removed.length > 0;
  },
);

const disconnectedFeishuMemberSchema = object({ id: uuid() });

export const disconnectFeishuConnection$ = command(
  async ({ set }, args: FeishuDisconnectArgs, signal: AbortSignal) => {
    const db = set(writeDb$);
    signal.throwIfAborted();
    const rows = parseRawRows(
      disconnectedFeishuMemberSchema,
      await db.execute(feishuDisconnectPublicationSql(args)),
    );
    signal.throwIfAborted();
    return rows.length > 0;
  },
);

type UpdateFeishuInstallationResult =
  | { readonly kind: "ok" }
  | { readonly kind: "installation_not_found" }
  | { readonly kind: "bot_identity_mismatch" };

interface UpdateFeishuInstallationAgentArgs {
  readonly orgId: string;
  readonly userId: string;
  readonly installationId: string;
  readonly platform?: FeishuPlatform;
  readonly setupCompleted?: boolean;
}

function feishuInstallationAgentUpdateValues(
  args: UpdateFeishuInstallationAgentArgs,
  botInfo: Awaited<ReturnType<typeof fetchFeishuBotInfo>> | undefined,
) {
  return {
    ...(args.setupCompleted
      ? {
          ...(botInfo
            ? {
                botOpenId: botInfo.openId,
                botName: botInfo.name,
                botAvatarUrl: botInfo.avatarUrl,
              }
            : {}),
          setupCompletedAt: nowDate(),
        }
      : {}),
    updatedAt: nowDate(),
  };
}

function feishuInstallationAgentUpdateCondition(
  args: UpdateFeishuInstallationAgentArgs,
) {
  return and(
    eq(feishuOrgInstallations.id, args.installationId),
    eq(feishuOrgInstallations.orgId, args.orgId),
    eq(feishuOrgInstallations.platform, args.platform ?? "feishu"),
    eq(feishuOrgInstallations.installationType, "custom"),
  );
}

const readFeishuInstallationBotInfo$ = command(
  async ({ get, set }, installationId: string, signal: AbortSignal) => {
    const db = set(writeDb$);
    const [installation] = await get(db$)
      .select()
      .from(feishuOrgInstallations)
      .where(eq(feishuOrgInstallations.id, installationId))
      .limit(1);
    signal.throwIfAborted();
    if (!installation) {
      throw new Error("Bot installation not found");
    }
    const availability = feishuInstallationAvailabilityReadPlan(installation);
    const enabled =
      availability.kind === "resolved"
        ? availability.enabled
        : feishuInstallationEnabledFromRows(
            availability.scope,
            await db
              .select(availability.columns)
              .from(userFeatureSwitches)
              .where(availability.condition),
          );
    signal.throwIfAborted();
    if (!enabled) {
      throw new FeishuApiError("Bot integration is not enabled", 403);
    }
    const credentials = await set(
      resolveFeishuRequestCredentials$,
      installation,
      signal,
    );
    if (credentials.refreshedToken) {
      await db
        .update(feishuOrgInstallations)
        .set(feishuTokenUpdateValues(credentials.refreshedToken))
        .where(eq(feishuOrgInstallations.id, installationId));
      signal.throwIfAborted();
    }
    return fetchFeishuBotInfo(
      {
        platform: installation.platform,
        tenantAccessToken: credentials.context.token,
      },
      signal,
    );
  },
);

export const updateFeishuInstallationAgent$ = command(
  async (
    { set },
    args: UpdateFeishuInstallationAgentArgs,
    signal: AbortSignal,
  ): Promise<UpdateFeishuInstallationResult> => {
    const db = set(writeDb$);
    const [installation] = await db
      .select({
        botOpenId: feishuOrgInstallations.botOpenId,
        platform: feishuOrgInstallations.platform,
        installationType: feishuOrgInstallations.installationType,
        setupCompletedAt: feishuOrgInstallations.setupCompletedAt,
        removedAt: feishuOrgInstallations.removedAt,
      })
      .from(feishuOrgInstallations)
      .where(
        and(
          eq(feishuOrgInstallations.id, args.installationId),
          eq(feishuOrgInstallations.orgId, args.orgId),
          eq(feishuOrgInstallations.platform, args.platform ?? "feishu"),
          eq(feishuOrgInstallations.installationType, "custom"),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!installation) {
      return { kind: "installation_not_found" };
    }
    const botInfo = args.setupCompleted
      ? await tapError(
          set(readFeishuInstallationBotInfo$, args.installationId, signal),
          (error) => {
            L.warn("Failed to load Feishu bot profile", {
              error,
              installationId: args.installationId,
            });
          },
        )
      : undefined;
    signal.throwIfAborted();
    if (
      botInfo &&
      installation.botOpenId &&
      installation.botOpenId !== botInfo.openId
    ) {
      return { kind: "bot_identity_mismatch" };
    }
    const rows = await db
      .update(feishuOrgInstallations)
      .set(feishuInstallationAgentUpdateValues(args, botInfo))
      .where(feishuInstallationAgentUpdateCondition(args))
      .returning({ id: feishuOrgInstallations.id });
    signal.throwIfAborted();
    if (rows.length === 0) {
      return { kind: "installation_not_found" };
    }
    if (args.setupCompleted) {
      await set(
        ensureManagedFeishuConnector$,
        {
          orgId: args.orgId,
          userId: args.userId,
          installationId: args.installationId,
        },
        signal,
      );
      signal.throwIfAborted();
    }
    return { kind: "ok" };
  },
);
