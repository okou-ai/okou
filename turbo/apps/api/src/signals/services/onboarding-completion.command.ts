import type { OnboardingIndustry } from "@okouai/api-contracts/contracts/onboarding";
import { orgMetadataCanonicalWrites } from "@okouai/db/operations/org-metadata-canonical-write";
import { orgMembersMetadata } from "@okouai/db/runtime/org-members-metadata";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { command } from "ccstate";
import { and, eq, isNull, sql } from "drizzle-orm";
import { object, string } from "zod";
import { parseRawRows } from "../../lib/db-raw-rows";
import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import { bootstrapOrgMetadataWithDefaultEntitlementSql } from "./org-plan-entitlements.service";

interface OrgOnboardingCompletion {
  readonly orgId: string;
  readonly userId: string;
  readonly industry?: OnboardingIndustry;
  readonly enableSuggestions: boolean;
}

const createdMetadataSchema = object({
  org_id: string(),
  tier: string(),
});

/** Metadata and entitlement bootstrap commit together. */
export const markOrgOnboardingComplete$ = command(
  async ({ set }, args: OrgOnboardingCompletion, signal: AbortSignal) => {
    const db = set(writeDb$);
    const now = nowDate();
    const industry =
      args.industry === undefined ? {} : { onboardingIndustry: args.industry };
    signal.throwIfAborted();
    const metadata = db
      .insert(orgMetadataCanonicalWrites)
      .values({
        orgId: args.orgId,
        // When a personal default is due, the final UPDATE commits it with completion.
        onboardingComplete: !args.enableSuggestions,
        ...industry,
        updatedAt: now,
      })
      .onConflictDoNothing({ target: orgMetadataCanonicalWrites.orgId })
      .returning({ orgId: orgMetadata.orgId, tier: orgMetadata.tier })
      .getSQL();
    // Keep the partial Plan target list: Drizzle insert-select requires every
    // column and would replace omitted database defaults. Both DML CTEs execute
    // once, atomically, even though only the metadata identity is selected.
    const [created] = parseRawRows(
      createdMetadataSchema,
      await db.execute(
        bootstrapOrgMetadataWithDefaultEntitlementSql({
          orgId: args.orgId,
          metadata,
          selectSql: sql`SELECT org_id, tier FROM metadata LIMIT 1`,
        }),
      ),
    );
    signal.throwIfAborted();
    if (created && !args.enableSuggestions) {
      return true;
    }
    const suggestionsDefault = db.$with("enabled_suggestions").as(
      db
        .insert(orgMembersMetadata)
        .values({
          orgId: args.orgId,
          userId: args.userId,
          proactiveSuggestionsEnabled: true,
        })
        .onConflictDoUpdate({
          target: [orgMembersMetadata.orgId, orgMembersMetadata.userId],
          set: { proactiveSuggestionsEnabled: true, updatedAt: now },
          setWhere: isNull(orgMembersMetadata.proactiveSuggestionsEnabled),
        })
        .returning({ userId: orgMembersMetadata.userId }),
    );
    const completion = args.enableSuggestions
      ? db.with(suggestionsDefault)
      : db;
    // A conflicting INSERT can wait for a creator invisible to its statement
    // snapshot. Keep this UPDATE in a fresh snapshot; existing metadata
    // never repairs or replaces Plan.
    const [written] = await completion
      .update(orgMetadataCanonicalWrites)
      .set({ onboardingComplete: true, ...industry, updatedAt: now })
      .where(
        and(
          eq(orgMetadataCanonicalWrites.orgId, args.orgId),
          eq(orgMetadataCanonicalWrites.onboardingComplete, false),
        ),
      )
      .returning({ orgId: orgMetadata.orgId });
    signal.throwIfAborted();
    return written !== undefined;
  },
);
