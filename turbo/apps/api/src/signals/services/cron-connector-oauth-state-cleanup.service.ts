import { command } from "ccstate";
import { discordOauthStates } from "@okouai/db/schema/discord-oauth-state";
import {
  connectorOauthCompletions,
  connectorOauthStates,
} from "@okouai/db/schema/connector-oauth-state";
import { and, asc, inArray, isNotNull, isNull, lte } from "drizzle-orm";
import { discordOrgGrants } from "@okouai/db/schema/discord-org-grant";
import { hostedSiteBrowserSessions } from "@okouai/db/schema/hosted-site-browser-session";
import { mcpElicitations } from "@okouai/db/schema/mcp-elicitation";
import { providerResponseCache } from "@okouai/db/schema/provider-response-cache";
import { workflowOwnerProfileCache } from "@okouai/db/schema/workflow-owner-profile-cache";

import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";

const DELETE_BATCH_SIZE = 1000;
const MAX_BATCHES = 10;

const cleanupExpiredOAuthRows$ = command(
  async (
    { set },
    table:
      | typeof connectorOauthStates
      | typeof connectorOauthCompletions
      | typeof discordOauthStates
      | typeof discordOrgGrants
      | typeof hostedSiteBrowserSessions
      | typeof mcpElicitations,
    args: {
      readonly cutoff: Date;
      readonly batchSize: number;
    },
    signal: AbortSignal,
  ): Promise<number> => {
    const db = set(writeDb$);
    const { cutoff, batchSize } = args;
    const expiredWhere = and(
      lte(table.expiresAt, cutoff),
      table === discordOauthStates
        ? isNotNull(discordOauthStates.completionTokenHash)
        : undefined,
      table === discordOrgGrants
        ? isNull(discordOrgGrants.approvedAt)
        : undefined,
    );
    let totalDeleted = 0;

    for (let batch = 0; batch < MAX_BATCHES; batch += 1) {
      const expiredStates = db
        .select({ id: table.id })
        .from(table)
        .where(expiredWhere)
        .orderBy(asc(table.expiresAt))
        .limit(batchSize);
      const { rowCount } = await db
        .delete(table)
        // Recheck eligibility on the row actually deleted after any concurrent
        // update wait. A consumed/approved grant must not cascade-revoke a
        // binding merely because the candidate subquery saw its older state.
        .where(and(inArray(table.id, expiredStates), expiredWhere));
      signal.throwIfAborted();

      const batchDeleted = rowCount ?? 0;
      totalDeleted += batchDeleted;
      if (batchDeleted < batchSize) {
        break;
      }
    }

    return totalDeleted;
  },
);

/** Readers already ignore expired copies; these tables stay small. */
const cleanupExpiredCopies$ = command(
  async ({ set }, cutoff: Date, signal: AbortSignal): Promise<number> => {
    const db = set(writeDb$);
    const responses = await db
      .delete(providerResponseCache)
      .where(lte(providerResponseCache.expiresAt, cutoff));
    signal.throwIfAborted();
    const profiles = await db
      .delete(workflowOwnerProfileCache)
      .where(lte(workflowOwnerProfileCache.expiresAt, cutoff));
    signal.throwIfAborted();
    return (responses.rowCount ?? 0) + (profiles.rowCount ?? 0);
  },
);

export const cleanupConnectorOauthStates$ = command(
  async ({ set }, signal: AbortSignal): Promise<number> => {
    const args = { cutoff: nowDate(), batchSize: DELETE_BATCH_SIZE };
    const states = await set(
      cleanupExpiredOAuthRows$,
      connectorOauthStates,
      args,
      signal,
    );
    const completions = await set(
      cleanupExpiredOAuthRows$,
      connectorOauthCompletions,
      args,
      signal,
    );
    const discord = await set(
      cleanupExpiredOAuthRows$,
      discordOauthStates,
      args,
      signal,
    );
    const installationConsents = await set(
      cleanupExpiredOAuthRows$,
      discordOrgGrants,
      args,
      signal,
    );
    const siteSessions = await set(
      cleanupExpiredOAuthRows$,
      hostedSiteBrowserSessions,
      args,
      signal,
    );
    const mcp = await set(
      cleanupExpiredOAuthRows$,
      mcpElicitations,
      args,
      signal,
    );
    const copies = await set(cleanupExpiredCopies$, args.cutoff, signal);
    return (
      states +
      completions +
      discord +
      installationConsents +
      siteSessions +
      mcp +
      copies
    );
  },
);
