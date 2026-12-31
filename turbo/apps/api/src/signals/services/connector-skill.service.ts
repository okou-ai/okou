import { workspaceReplacements } from "@okouai/connectors/connector-catalog/artifacts/google-workspace";
import { connectors } from "@okouai/db/runtime/connector";
import {
  connectorCatalog,
  connectorCatalogEntries,
} from "@okouai/db/runtime/connector-catalog";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import { computed, type Computed } from "ccstate";
import { and, eq, inArray, isNotNull, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import {
  pgBooleanDecoder,
  pgTextDecoder,
} from "../../lib/db-structured-result";
import { db$ } from "../external/db";
import { currentCatalogSchema } from "./connector-catalog-columns";
import { customConnectorVisibleTo } from "./custom-connector-access";
import { createUserFeatureSwitchContext } from "./feature-switches.service";
import {
  isLegacyWorkspaceConnector,
  workspaceMcpOnly,
} from "./google-workspace-access";
import { memberConnectorAccountAllowedSql } from "./member-connector-account-access";
import type { ConnectorMember } from "./member-connector-selection";

function connectedAccounts(owner: ConnectorMember) {
  return and(
    eq(connectors.userId, owner.userId),
    eq(connectors.orgId, owner.orgId),
    eq(connectors.needsReconnect, false),
  );
}

function visibleCustomConnectors(owner: ConnectorMember) {
  return and(
    eq(orgCustomConnectors.orgId, owner.orgId),
    eq(orgCustomConnectors.enabled, true),
    customConnectorVisibleTo(owner.userId),
  );
}

// Check the member's live accounts in the same statement as the publication.
// One connected account suffices, including a non-default account.
function connectedSkills(owner: ConnectorMember) {
  const query = new QueryBuilder();
  const connected = connectedAccounts(owner);
  return {
    builtin: and(
      currentCatalogSchema,
      isNotNull(connectorCatalogEntries.skillContentBundle),
      inArray(
        connectorCatalogEntries.slug,
        query
          .select({ slug: connectors.connectorSlug })
          .from(connectors)
          .where(connected),
      ),
    ),
    custom: and(
      visibleCustomConnectors(owner),
      isNotNull(orgCustomConnectors.skillContentBundle),
      inArray(
        orgCustomConnectors.id,
        query
          .select({ id: connectors.customConnectorId })
          .from(connectors)
          .where(connected),
      ),
    ),
  };
}

const currentGeneration = eq(
  connectorCatalogEntries.hash,
  connectorCatalog.hash,
);

export function connectedSkillSlugs(owner$: Computed<ConnectorMember>) {
  return computed(async (get) => {
    const db = get(db$);
    const scope = connectedSkills(get(owner$));
    const rows = await db
      .select({ slug: connectorCatalogEntries.slug })
      .from(connectorCatalogEntries)
      .innerJoin(connectorCatalog, currentGeneration)
      .where(scope.builtin)
      .unionAll(
        db
          .select({ slug: orgCustomConnectors.slug })
          .from(orgCustomConnectors)
          .where(scope.custom),
      );
    return new Set(
      rows.map(({ slug }) => {
        return slug;
      }),
    );
  });
}

// Discover MCP and published skills in one read, including MCP servers with
// no skill. Chat access gates MCP guidance, not member-scoped skill downloads.
export function connectorWhisperCandidates(owner$: Computed<ConnectorMember>) {
  const features$ = createUserFeatureSwitchContext(owner$);
  return computed(async (get) => {
    const db = get(db$);
    const owner = get(owner$);
    const accounts = db.$with("connected_accounts").as(
      db
        .select({
          slug: connectors.connectorSlug,
          customId: connectors.customConnectorId,
          chatAllowed: sql`bool_or(${memberConnectorAccountAllowedSql()})`
            .mapWith(pgBooleanDecoder)
            .as("chat_allowed"),
        })
        .from(connectors)
        .where(connectedAccounts(owner))
        .groupBy(connectors.connectorSlug, connectors.customConnectorId),
    );
    const candidates = db
      .select({
        slug: connectorCatalogEntries.slug,
        label: connectorCatalogEntries.label,
        description: sql`left(${connectorCatalogEntries.description}, 240)`
          .mapWith(pgTextDecoder)
          .as("description"),
        hasSkill: isNotNull(connectorCatalogEntries.skillContentBundle)
          .mapWith(pgBooleanDecoder)
          .as("has_skill"),
        isMcp:
          sql`${and(accounts.chatAllowed, isNotNull(connectorCatalogEntries.mcp))}`
            .mapWith(pgBooleanDecoder)
            .as("is_mcp"),
      })
      .from(connectorCatalogEntries)
      .innerJoin(connectorCatalog, currentGeneration)
      .innerJoin(accounts, eq(accounts.slug, connectorCatalogEntries.slug))
      .where(currentCatalogSchema)
      .unionAll(
        db
          .select({
            slug: orgCustomConnectors.slug,
            label: orgCustomConnectors.displayName,
            description: sql`''`.mapWith(pgTextDecoder),
            hasSkill: isNotNull(orgCustomConnectors.skillContentBundle).mapWith(
              pgBooleanDecoder,
            ),
            isMcp:
              sql`${and(accounts.chatAllowed, isNotNull(orgCustomConnectors.mcpEndpoint))}`.mapWith(
                pgBooleanDecoder,
              ),
          })
          .from(orgCustomConnectors)
          .innerJoin(accounts, eq(accounts.customId, orgCustomConnectors.id))
          .where(visibleCustomConnectors(owner)),
      );
    const rows = await db
      .with(accounts)
      .select()
      .from(candidates.as("candidates"));
    const features = rows.some((row) => {
      return row.hasSkill && workspaceReplacements.has(row.slug);
    })
      ? await get(features$)
      : undefined;
    return {
      hasMcp: rows.some((row) => {
        return row.isMcp;
      }),
      skills: rows.flatMap(({ slug, label, description, hasSkill }) => {
        return hasSkill &&
          !(
            features &&
            workspaceReplacements.has(slug) &&
            workspaceMcpOnly(features, slug)
          )
          ? [{ slug, label, description }]
          : [];
      }),
    };
  });
}

export function connectedSkillBundle(
  owner$: Computed<ConnectorMember>,
  query$: Computed<{ slug: string } | Promise<{ slug: string }>>,
) {
  const features$ = createUserFeatureSwitchContext(owner$);
  return computed(async (get) => {
    const db = get(db$);
    const { slug } = await get(query$);
    if (
      isLegacyWorkspaceConnector(slug) &&
      workspaceMcpOnly(await get(features$), slug)
    ) {
      return undefined;
    }
    const owner = get(owner$);
    const scope = connectedSkills(owner);
    const [skill] = slug.startsWith("_")
      ? await db
          .select({ bundle: orgCustomConnectors.skillContentBundle })
          .from(orgCustomConnectors)
          .where(and(scope.custom, eq(orgCustomConnectors.slug, slug)))
          .limit(1)
      : await db
          .select({ bundle: connectorCatalogEntries.skillContentBundle })
          .from(connectorCatalogEntries)
          .innerJoin(connectorCatalog, currentGeneration)
          .where(and(scope.builtin, eq(connectorCatalogEntries.slug, slug)))
          .limit(1);
    return skill?.bundle;
  });
}
