import { connectors } from "@okouai/db/runtime/connector";
import {
  connectorCatalog,
  connectorCatalogEntries,
} from "@okouai/db/runtime/connector-catalog";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import { computed, type Computed } from "ccstate";
import { and, eq, inArray, isNotNull, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { pgTextDecoder } from "../../lib/db-structured-result";
import { db$ } from "../external/db";
import { currentCatalogSchema } from "./connector-catalog-columns";
import { customConnectorVisibleTo } from "./custom-connector-access";
import type { ConnectorMember } from "./member-connector-selection";

// Check the member's live accounts in the same statement as the publication.
// One connected account suffices, including a non-default account.
function connectedSkills(owner: ConnectorMember) {
  const query = new QueryBuilder();
  const connected = and(
    eq(connectors.userId, owner.userId),
    eq(connectors.orgId, owner.orgId),
    eq(connectors.needsReconnect, false),
  );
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
      eq(orgCustomConnectors.orgId, owner.orgId),
      eq(orgCustomConnectors.enabled, true),
      customConnectorVisibleTo(owner.userId),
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

// Only the background selector needs descriptions. Keep search and startup
// on their narrow projections, with the same live scope as download.
export function connectedSkillBriefs(owner$: Computed<ConnectorMember>) {
  return computed(async (get) => {
    const db = get(db$);
    const scope = connectedSkills(get(owner$));
    const rows = await db
      .select({
        slug: connectorCatalogEntries.slug,
        label: connectorCatalogEntries.label,
        description:
          sql`left(${connectorCatalogEntries.description}, 240)`.mapWith(
            pgTextDecoder,
          ),
      })
      .from(connectorCatalogEntries)
      .innerJoin(connectorCatalog, currentGeneration)
      .where(scope.builtin)
      .unionAll(
        db
          .select({
            slug: orgCustomConnectors.slug,
            label: orgCustomConnectors.displayName,
            description: sql`''`.mapWith(pgTextDecoder),
          })
          .from(orgCustomConnectors)
          .where(scope.custom),
      );
    return rows;
  });
}

export function connectedSkillBundle(
  owner$: Computed<ConnectorMember>,
  query$: Computed<{ slug: string }>,
) {
  return computed(async (get) => {
    const db = get(db$);
    const { slug } = get(query$);
    const scope = connectedSkills(get(owner$));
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
