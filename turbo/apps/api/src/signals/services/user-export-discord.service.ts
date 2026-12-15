import { discordOauthStates } from "@okouai/db/schema/discord-oauth-state";
import { discordOrgGrants } from "@okouai/db/schema/discord-org-grant";
import { chatDiscordContext } from "@okouai/db/schema/chat-discord-context";
import { discordChatIngress } from "@okouai/db/schema/discord-chat-ingress";
import { discordChatThreadRoutes } from "@okouai/db/schema/discord-chat-thread-route";
import { discordOrgConnections } from "@okouai/db/schema/discord-org-connection";
import { discordOrgInstallations } from "@okouai/db/schema/discord-org-installation";
import { discordUserDmPreferences } from "@okouai/db/schema/discord-user-dm-preference";
import {
  and,
  asc,
  eq,
  getTableColumns,
  gt,
  inArray,
  isNotNull,
  isNull,
  lte,
  type SQL,
} from "drizzle-orm";
import type { PgColumn, PgTable } from "drizzle-orm/pg-core";
import { enum as zEnum, type infer as zInfer } from "zod";

import { command } from "ccstate";
import { db$ } from "../external/db";

export const discordExportKindSchema = zEnum([
  "installations",
  "connections",
  "dm-preferences",
  "routes",
  "ingress",
  "contexts",
  "oauth-attempts",
  "installation-consents",
  "personal-consents",
]);

type DiscordExportKind = zInfer<typeof discordExportKindSchema>;

interface DiscordExportArgs {
  readonly userId: string;
  readonly kind: DiscordExportKind;
  readonly cursor?: string;
  readonly startedAt: Date;
}

interface DiscordExportTableSpec {
  readonly table: PgTable;
  readonly key: PgColumn;
  readonly createdAt: PgColumn;
  readonly row: Record<string, PgColumn>;
}

const PAGE_SIZE = 100;

function discordExportTable(kind: DiscordExportKind): DiscordExportTableSpec {
  const tables: Record<DiscordExportKind, () => DiscordExportTableSpec> = {
    "personal-consents": () => {
      return {
        table: discordOauthStates,
        key: discordOauthStates.id,
        createdAt: discordOauthStates.createdAt,
        row: {
          id: discordOauthStates.id,
          orgId: discordOauthStates.orgId,
          userId: discordOauthStates.userId,
          flow: discordOauthStates.flow,
          guildId: discordOauthStates.verifiedGuildId,
          discordUserId: discordOauthStates.verifiedDiscordUserId,
          botUserId: discordOauthStates.verifiedBotUserId,
          createdAt: discordOauthStates.createdAt,
        },
      };
    },
    "installation-consents": () => {
      return {
        table: discordOrgGrants,
        key: discordOrgGrants.id,
        createdAt: discordOrgGrants.createdAt,
        row: getTableColumns(discordOrgGrants),
      };
    },
    "oauth-attempts": () => {
      return {
        table: discordOauthStates,
        key: discordOauthStates.id,
        createdAt: discordOauthStates.createdAt,
        // Capability hashes and the OAuth redirect URI are not user content.
        row: {
          id: discordOauthStates.id,
          orgId: discordOauthStates.orgId,
          userId: discordOauthStates.userId,
          flow: discordOauthStates.flow,
          phase: discordOauthStates.phase,
          guildId: discordOauthStates.guildId,
          createdAt: discordOauthStates.createdAt,
          expiresAt: discordOauthStates.expiresAt,
        },
      };
    },
    installations: () => {
      return {
        table: discordOrgInstallations,
        key: discordOrgInstallations.guildId,
        createdAt: discordOrgInstallations.createdAt,
        row: getTableColumns(discordOrgInstallations),
      };
    },
    connections: () => {
      return {
        table: discordOrgConnections,
        key: discordOrgConnections.id,
        createdAt: discordOrgConnections.createdAt,
        row: getTableColumns(discordOrgConnections),
      };
    },
    "dm-preferences": () => {
      return {
        table: discordUserDmPreferences,
        key: discordUserDmPreferences.discordUserId,
        createdAt: discordUserDmPreferences.createdAt,
        row: getTableColumns(discordUserDmPreferences),
      };
    },
    routes: () => {
      return {
        table: discordChatThreadRoutes,
        key: discordChatThreadRoutes.id,
        createdAt: discordChatThreadRoutes.createdAt,
        row: getTableColumns(discordChatThreadRoutes),
      };
    },
    ingress: () => {
      return {
        table: discordChatIngress,
        key: discordChatIngress.id,
        createdAt: discordChatIngress.createdAt,
        // Lease tokens authorize a worker claim and are not user content.
        row: {
          id: discordChatIngress.id,
          connectionId: discordChatIngress.connectionId,
          routeId: discordChatIngress.routeId,
          eventId: discordChatIngress.eventId,
          messageId: discordChatIngress.messageId,
          payload: discordChatIngress.payload,
          status: discordChatIngress.status,
          createdAt: discordChatIngress.createdAt,
          updatedAt: discordChatIngress.updatedAt,
        },
      };
    },
    contexts: () => {
      return {
        table: chatDiscordContext,
        key: chatDiscordContext.id,
        createdAt: chatDiscordContext.createdAt,
        row: getTableColumns(chatDiscordContext),
      };
    },
  };
  return tables[kind]();
}

const discordExportScope$ = command(
  ({ get }, kind: DiscordExportKind, userId: string): SQL | undefined => {
    const db = get(db$);
    const connections = db
      .select({ id: discordOrgConnections.id })
      .from(discordOrgConnections)
      .where(eq(discordOrgConnections.userId, userId));
    const scopes: Record<DiscordExportKind, () => SQL | undefined> = {
      "personal-consents": () => {
        return and(
          eq(discordOauthStates.userId, userId),
          isNull(discordOauthStates.completionTokenHash),
        );
      },
      "installation-consents": () => {
        return eq(discordOrgGrants.initiatedByUserId, userId);
      },
      "oauth-attempts": () => {
        return and(
          eq(discordOauthStates.userId, userId),
          isNotNull(discordOauthStates.completionTokenHash),
        );
      },
      installations: () => {
        return eq(discordOrgInstallations.installedByUserId, userId);
      },
      connections: () => {
        return eq(discordOrgConnections.userId, userId);
      },
      "dm-preferences": () => {
        return eq(discordUserDmPreferences.userId, userId);
      },
      routes: () => {
        return inArray(discordChatThreadRoutes.connectionId, connections);
      },
      ingress: () => {
        return inArray(discordChatIngress.connectionId, connections);
      },
      contexts: () => {
        return inArray(
          chatDiscordContext.routeId,
          db
            .select({ id: discordChatThreadRoutes.id })
            .from(discordChatThreadRoutes)
            .where(inArray(discordChatThreadRoutes.connectionId, connections)),
        );
      },
    };
    return scopes[kind]();
  },
);

/** Each page is account-scoped, including ingress accepted before a route exists. */
export const readDiscordUserExportPage$ = command(
  async (
    { get, set },
    args: DiscordExportArgs,
    signal: AbortSignal,
  ): Promise<
    readonly { readonly key: string; readonly row: Record<string, unknown> }[]
  > => {
    const spec = discordExportTable(args.kind);
    const scope = set(discordExportScope$, args.kind, args.userId);
    const rows = await get(db$)
      .select({ key: spec.key, row: spec.row })
      .from(spec.table)
      .where(
        and(
          scope,
          lte(spec.createdAt, args.startedAt),
          args.cursor ? gt(spec.key, args.cursor) : undefined,
        ),
      )
      .orderBy(asc(spec.key))
      .limit(PAGE_SIZE);
    signal.throwIfAborted();
    return rows.map(({ key, row }) => {
      return { key: String(key), row };
    });
  },
);

export function nextDiscordUserExportKind(
  kind: DiscordExportKind,
): DiscordExportKind | undefined {
  return discordExportKindSchema.options.at(
    discordExportKindSchema.options.indexOf(kind) + 1,
  );
}
