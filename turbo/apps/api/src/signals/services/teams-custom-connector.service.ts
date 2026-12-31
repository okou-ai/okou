import { command } from "ccstate";
import { and, eq, exists, sql, type SQL } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { connectors } from "@okouai/db/runtime/connector";
import { teamsOrgConnections } from "@okouai/db/runtime/teams-org-connection";
import { orgCustomConnectors as definitions } from "@okouai/db/schema/org-custom-connector";
import { orgCustomConnectorOauthConfigs as configs } from "@okouai/db/schema/org-custom-connector-oauth-config";
import { env } from "../../lib/env";
import { db$, writeDb$ } from "../external/db";
import { publishCustomConnectorChanged$ } from "./connector-client-invalidation.service";
import { wakeConnectorRuntimesBestEffort$ } from "./connector-runtime-wakeup.service";
import { customConnectorOAuthCreateSource } from "./custom-connector.service";
import type { TeamsAccountOwner } from "./teams-workspace-identity.service";
import {
  TEAMS_AUTHORIZATION_URL,
  TEAMS_TOKEN_URL,
  TEAMS_FILES_BUNDLE,
  TEAMS_FILES_PREFIX,
  TEAMS_FILES_SLUG,
  TEAMS_FILE_SCOPES,
} from "./teams-file-connector";

const definition = Object.freeze({
  slug: TEAMS_FILES_SLUG,
  displayName: "Teams files",
  prefixTemplates: [TEAMS_FILES_PREFIX],
  headerInjections: [
    { name: "Authorization", valueTemplate: "Bearer {{oauth.access_token}}" },
  ],
  permissionBundleRef: TEAMS_FILES_BUNDLE,
  authMode: "oauth" as const,
});

export const publishTeamsFileConnectorChange$ = command(
  async (
    { set },
    owner: TeamsAccountOwner,
    customConnectorId: string,
    signal: AbortSignal,
  ) => {
    await set(publishCustomConnectorChanged$, owner, customConnectorId);
    signal.throwIfAborted();
    await set(wakeConnectorRuntimesBestEffort$, {
      scope: owner,
      targets: [{ kind: "custom", customConnectorId }],
    });
    signal.throwIfAborted();
  },
);

function teamsDefinitionCondition(orgId: string | SQL, clientId: string) {
  return and(
    eq(definitions.orgId, orgId),
    eq(definitions.slug, TEAMS_FILES_SLUG),
    eq(definitions.authMode, "oauth"),
    eq(definitions.enabled, true),
    eq(definitions.permissionBundleRef, TEAMS_FILES_BUNDLE),
    eq(definitions.prefixTemplates, definition.prefixTemplates),
    eq(configs.providerAdapter, "teams"),
    eq(configs.clientId, clientId),
    eq(configs.tokenUrl, TEAMS_TOKEN_URL),
  );
}

/** Only the definition is shared. The application secret stays in the API environment. */
export const ensureTeamsFileConnector$ = command(
  async (
    { set },
    owner: TeamsAccountOwner,
    clientId: string,
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const created = db.$with("created_teams_files").as(
      db
        .insert(definitions)
        .values({
          ...definition,
          orgId: owner.orgId,
          createdBy: owner.userId,
        })
        .onConflictDoNothing({ target: [definitions.orgId, definitions.slug] })
        .returning({ id: definitions.id }),
    );
    await db
      .with(created)
      .insert(configs)
      .select(
        db
          .select(
            customConnectorOAuthCreateSource(
              sql`${created.id}`,
              owner.orgId,
              {
                providerAdapter: "teams",
                clientId,
                authorizationUrl: TEAMS_AUTHORIZATION_URL,
                tokenUrl: TEAMS_TOKEN_URL,
                tokenEndpointAuthMethod: "client_secret_post",
                pkceMethod: "none",
                scopes: [...TEAMS_FILE_SCOPES],
                authorizationParams: {},
              },
              null,
            ),
          )
          .from(created),
      );
    signal.throwIfAborted();
    // An existing user-defined connector with the same slug must never receive a grant.
    const [connector] = await db
      .select({
        id: definitions.id,
        storageVersion: definitions.storageVersion,
        updatedAt: definitions.updatedAt,
      })
      .from(definitions)
      .innerJoin(configs, eq(configs.connectorId, definitions.id))
      .where(teamsDefinitionCondition(owner.orgId, clientId));
    signal.throwIfAborted();
    return connector;
  },
);

/** Only the Teams consent page can refresh this integration's file grant. */
export const teamsFileActionTarget$ = command(
  async (
    { get },
    owner: TeamsAccountOwner,
    target: { readonly connectorSlug: string; readonly connectionId?: string },
    signal: AbortSignal,
  ) => {
    const { connectorSlug, connectionId } = target;
    if (
      connectionId
        ? !connectorSlug.startsWith("custom:")
        : connectorSlug !== TEAMS_FILES_SLUG
    ) {
      return null;
    }
    const db = get(db$);
    const [definition] = await db
      .select({ customConnectorId: definitions.id })
      .from(definitions)
      .innerJoin(configs, eq(configs.connectorId, definitions.id))
      .where(
        and(
          teamsDefinitionCondition(
            owner.orgId,
            env("MICROSOFT_OAUTH_CLIENT_ID") ?? "",
          ),
          connectionId ? eq(definitions.id, connectorSlug.slice(7)) : undefined,
          connectionId
            ? exists(
                db
                  .select({ id: connectors.id })
                  .from(connectors)
                  .where(
                    and(
                      eq(connectors.id, connectionId),
                      eq(connectors.customConnectorId, definitions.id),
                      eq(connectors.orgId, owner.orgId),
                      eq(connectors.userId, owner.userId),
                    ),
                  ),
              )
            : undefined,
        ),
      );
    signal.throwIfAborted();
    return definition ? { ...definition, connectionId } : null;
  },
);

export function teamsFileAccount(
  owner: { readonly orgId: string | SQL; readonly userId: string | SQL },
  objectId?: string,
) {
  return new QueryBuilder()
    .select({
      customConnectorId: sql`${definitions.id}`
        .mapWith(definitions.id)
        .as("teams_file_definition_id"),
      connectionId: connectors.id,
    })
    .from(definitions)
    .innerJoin(configs, eq(configs.connectorId, definitions.id))
    .innerJoin(connectors, eq(connectors.customConnectorId, definitions.id))
    .innerJoin(
      teamsOrgConnections,
      and(
        eq(teamsOrgConnections.orgId, connectors.orgId),
        eq(teamsOrgConnections.userId, connectors.userId),
      ),
    )
    .where(
      and(
        teamsDefinitionCondition(
          owner.orgId,
          env("MICROSOFT_OAUTH_CLIENT_ID") ?? "",
        ),
        objectId === undefined
          ? undefined
          : eq(teamsOrgConnections.teamsAadObjectId, objectId),
        eq(connectors.orgId, owner.orgId),
        eq(connectors.userId, owner.userId),
        eq(
          connectors.externalId,
          sql`${teamsOrgConnections.teamsTenantId} || ':' || ${teamsOrgConnections.teamsAadObjectId}`,
        ),
        eq(connectors.storageVersion, definitions.storageVersion),
        eq(connectors.authMethod, "oauth"),
        eq(connectors.needsReconnect, false),
      ),
    )
    .as("teams_file_account");
}
