import { connectors } from "@okouai/db/runtime/connector";
import {
  connectorCatalog,
  connectorCatalogEntries,
} from "@okouai/db/runtime/connector-catalog";
import { orgMembersMetadata } from "@okouai/db/runtime/org-members-metadata";
import { feedPreferences } from "@okouai/db/schema/feed-preference";
import { computed } from "ccstate";
import { and, desc, eq, sql } from "drizzle-orm";
import { object, string, type infer as Infer } from "zod";
import { pgTextDecoder } from "../../lib/db-structured-result";
import { db$ } from "../external/db";
import { currentCatalogSchema } from "./connector-catalog-columns";
import { connectorAccountsByIds } from "./connector-account-lifecycle.service";
import { memberConnectorAccountAllowedSql } from "./member-connector-account-access";
import type { ProactiveScheduleOwner } from "./proactive-member-preferences.service";

export const onboardingCardSchema = object({
  title: string().trim().min(1).max(120),
  rationale: string().trim().min(1).max(200),
  label: string().trim().min(1).max(80),
  prompt: string().trim().min(1).max(1000),
}).strict();
export type OnboardingCard = Infer<typeof onboardingCardSchema>;

export function onboardingCardPreferences(owner: ProactiveScheduleOwner) {
  return computed(async (get) => {
    const [row] = await get(db$)
      .select({
        enabled: orgMembersMetadata.proactiveSuggestionsEnabled,
        delivery: feedPreferences.suggestions,
        locale: orgMembersMetadata.locale,
      })
      .from(sql`(select 1) as member`)
      .leftJoin(
        orgMembersMetadata,
        and(
          eq(orgMembersMetadata.orgId, owner.orgId),
          eq(orgMembersMetadata.userId, owner.userId),
        ),
      )
      .leftJoin(
        feedPreferences,
        and(
          eq(feedPreferences.orgId, owner.orgId),
          eq(feedPreferences.userId, owner.userId),
        ),
      );
    if (!row) {
      throw new Error("Missing onboarding preferences projection");
    }
    return row;
  });
}

// Use the catalog's connected status and current member access together.
// Never put account identifiers or credential details in the model input.
export function onboardingCardSources(owner: ProactiveScheduleOwner) {
  const candidates$ = computed(async (get) => {
    return await get(db$)
      .select({
        id: connectors.id,
        slug: connectorCatalogEntries.slug,
        label: connectorCatalogEntries.label,
        revision: sql`${connectors.updatedAt}::text`.mapWith(pgTextDecoder),
      })
      .from(connectors)
      .innerJoin(connectorCatalog, currentCatalogSchema)
      .innerJoin(
        connectorCatalogEntries,
        and(
          eq(connectorCatalogEntries.hash, connectorCatalog.hash),
          eq(connectorCatalogEntries.slug, connectors.connectorSlug),
        ),
      )
      .where(
        and(
          eq(connectors.orgId, owner.orgId),
          eq(connectors.userId, owner.userId),
          eq(connectors.isDefault, true),
          eq(connectors.needsReconnect, false),
          memberConnectorAccountAllowedSql(),
        ),
      )
      .orderBy(desc(connectors.createdAt), connectors.id);
  });
  const accounts$ = connectorAccountsByIds(
    computed(async (get) => {
      const candidates = await get(candidates$);
      return {
        orgId: owner.orgId,
        userId: owner.userId,
        connectionIds: candidates.map(({ id }) => {
          return id;
        }),
      };
    }),
  );
  return computed(async (get) => {
    const accounts = await get(accounts$);
    const connected = new Set(
      accounts.flatMap((account) => {
        return account.isDefault && account.connectionStatus === "connected"
          ? [account.id]
          : [];
      }),
    );
    return (await get(candidates$)).filter(({ id }) => {
      return connected.has(id);
    });
  });
}

function taskKey(text: string) {
  return text
    .normalize("NFKC")
    .toLowerCase()
    .replaceAll(/[\s\p{P}]+/gu, "");
}

export function repeatsTask(card: OnboardingCard, tasks: readonly string[]) {
  const prompt = taskKey(card.prompt);
  const title = taskKey(card.title);
  return tasks.some((task) => {
    const key = taskKey(task);
    return key !== "" && (key === prompt || key === title);
  });
}
