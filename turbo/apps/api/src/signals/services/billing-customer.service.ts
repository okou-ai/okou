import { orgMetadataCanonicalWrites } from "@okouai/db/operations/org-metadata-canonical-write";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { command } from "ccstate";
import { and, eq, isNull, sql } from "drizzle-orm";
import { object, string } from "zod";

import { parseRawRows } from "../../lib/db-raw-rows";
import { env } from "../../lib/env";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { getStripeClient } from "../external/stripe-client";
import { settle } from "../utils";
import { stripePreviewMetadata } from "./stripe-preview-metadata.service";
import { bootstrapOrgMetadataWithDefaultEntitlementSql } from "./org-plan-entitlements.service";

interface GetOrCreateStripeCustomerArgs {
  readonly orgId: string;
}

const insertedMetadataSchema = object({ org_id: string() });

const readStripeCustomerId$ = command(
  async (
    { get },
    orgId: string,
    signal: AbortSignal,
  ): Promise<string | null> => {
    const [row] = await get(db$)
      .select({ stripeCustomerId: orgMetadata.stripeCustomerId })
      .from(orgMetadata)
      .where(eq(orgMetadata.orgId, orgId))
      .limit(1);
    signal.throwIfAborted();
    return row?.stripeCustomerId ?? null;
  },
);

const bindStripeCustomer$ = command(
  async (
    { set },
    args: GetOrCreateStripeCustomerArgs,
    customerId: string,
    signal: AbortSignal,
  ): Promise<string> => {
    signal.throwIfAborted();
    const existingCustomerId = await set(
      readStripeCustomerId$,
      args.orgId,
      signal,
    );
    if (existingCustomerId) {
      return existingCustomerId;
    }

    const db = set(writeDb$);
    const metadata = db
      .insert(orgMetadataCanonicalWrites)
      .values({
        orgId: args.orgId,
        stripeCustomerId: customerId,
        credits: 0,
      })
      .onConflictDoNothing({ target: orgMetadataCanonicalWrites.orgId })
      .returning({ orgId: orgMetadata.orgId, tier: orgMetadata.tier })
      .getSQL();
    // Only this INSERT's returned row can initialize the default entitlement.
    // Existing organizations retain their Plan, including an absent entitlement.
    const [inserted] = parseRawRows(
      insertedMetadataSchema,
      await db.execute(
        bootstrapOrgMetadataWithDefaultEntitlementSql({
          orgId: args.orgId,
          metadata,
          selectSql: sql`SELECT org_id FROM metadata`,
        }),
      ),
    );
    signal.throwIfAborted();
    if (inserted) {
      return customerId;
    }

    // A subsequent statement sees a competing newly committed metadata row,
    // even when it was invisible to the INSERT's snapshot and has no binding.
    const [bound] = await db
      .update(orgMetadata)
      .set({ stripeCustomerId: customerId, updatedAt: nowDate() })
      .where(
        and(
          eq(orgMetadata.orgId, args.orgId),
          isNull(orgMetadata.stripeCustomerId),
        ),
      )
      .returning({ stripeCustomerId: orgMetadata.stripeCustomerId });
    signal.throwIfAborted();
    if (bound?.stripeCustomerId) {
      return bound.stripeCustomerId;
    }

    const winnerCustomerId = await set(
      readStripeCustomerId$,
      args.orgId,
      signal,
    );
    if (!winnerCustomerId) {
      throw new Error("Stripe customer publication lost its organization");
    }
    return winnerCustomerId;
  },
);

const publishStripeCustomer$ = command(
  async (
    { set },
    args: GetOrCreateStripeCustomerArgs,
    customerId: string,
    signal: AbortSignal,
  ): Promise<string> => {
    const publication = await settle(
      set(bindStripeCustomer$, args, customerId, signal),
      signal,
    );
    if (publication.ok) {
      return publication.value;
    }
    // A failed SQL response does not prove rollback. Read the authoritative
    // binding before propagating the error, and never delete a possible winner.
    const published = await set(readStripeCustomerId$, args.orgId, signal);
    if (published) {
      return published;
    }
    throw publication.error;
  },
);

/** Publish one authoritative Stripe customer without replacing an existing one. */
export const getOrCreateStripeCustomer$ = command(
  async (
    { set },
    args: GetOrCreateStripeCustomerArgs,
    signal: AbortSignal,
  ): Promise<string> => {
    const published = await set(readStripeCustomerId$, args.orgId, signal);
    if (published) {
      return published;
    }
    const metadata: Record<string, string> = {
      orgId: args.orgId,
      ...stripePreviewMetadata(),
    };
    // A previous Stripe success may not have reached the local binding. Search
    // the durable remote identity before relying on Stripe's finite key cache.
    const query = Object.entries(metadata)
      .map(([key, value]) => {
        const escaped = value
          .replaceAll("\\", String.raw`\\`)
          .replaceAll("'", String.raw`\'`);
        return `metadata['${key}']:'${escaped}'`;
      })
      .join(" AND ");
    const matches = await getStripeClient().customers.search({
      query:
        metadata.vm0_environment === "preview"
          ? query
          : `${query} AND -metadata['vm0_environment']:'preview'`,
      limit: 2,
    });
    signal.throwIfAborted();
    if (matches.has_more || matches.data.length > 1) {
      throw new Error("Workspace Stripe customer binding is ambiguous");
    }
    const existing = matches.data[0];
    if (existing) {
      if (
        (metadata.vm0_environment !== "preview" &&
          existing.metadata.vm0_environment === "preview") ||
        Object.entries(metadata).some(([key, value]) => {
          return existing.metadata[key] !== value;
        })
      ) {
        throw new Error("Workspace Stripe customer identity does not match");
      }
      return await set(publishStripeCustomer$, args, existing.id, signal);
    }
    const prepared = await settle(
      getStripeClient().customers.create(
        { metadata },
        {
          // Preview routing participates in the identity because Stripe rejects
          // reuse of a key with different metadata. Production releases share
          // the same identity; Stripe's finite retention is not a durable log.
          idempotencyKey: `stripe-customer:${env("ENV")}:${metadata.job_ref ?? ""}:${args.orgId}`,
        },
      ),
      signal,
    );
    signal.throwIfAborted();
    if (prepared.ok) {
      return await set(publishStripeCustomer$, args, prepared.value.id, signal);
    }
    // Another request may have published the same remote success while this
    // request lost its provider response. Only use that committed binding.
    const winner = await set(readStripeCustomerId$, args.orgId, signal);
    if (winner) {
      return winner;
    }
    throw prepared.error;
  },
);
