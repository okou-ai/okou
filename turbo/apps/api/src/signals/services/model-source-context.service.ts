import { getSecretNameForType } from "../../lib/model-provider-config";
import {
  AUTO_RUN_PROVIDER,
  isAutoRunKeyVendor,
} from "@okouai/core/auto-run-model";
import { builtInModelKeys } from "@okouai/db/schema/built-in-model-key";
import { modelProviders } from "@okouai/db/schema/model-provider";
import {
  modelProviderAccounts,
  modelProviderAccountSecrets,
} from "@okouai/db/schema/model-provider-account";
import { usagePricing } from "@okouai/db/runtime/usage-pricing";
import { computed } from "ccstate";
import { and, eq, sql } from "drizzle-orm";
import { array, object, string, unknown as zUnknown } from "zod";
import { zodDriverValueDecoder } from "../../lib/db-structured-result";
import { now } from "../../lib/time";
import {
  contextJsonProjection,
  contextProjectionSchema,
} from "./context-rowset";
import { db$ } from "../external/db";
import { usagePricingByKey } from "./built-in-route-pricing";
import { personalSubscriptionAccountAccessCondition } from "./model-provider-account.service";
import type { ModelSourceSnapshot } from "./execution-model-source.service";
import type { MemberModelBootstrap } from "./model-bootstrap.service";
import { isSubscriptionUsageCacheDue } from "./subscription-usage-cache";

function providerProjection() {
  return {
    // Only identity and runtime configuration participate in these facts.
    // Account selection and identity remain on the account projection.
    provider: {
      id: modelProviders.id,
      type: modelProviders.type,
    },
  };
}

type ProviderRow = {
  readonly provider: Pick<typeof modelProviders.$inferSelect, "id" | "type">;
};

function providerFacts(rows: readonly ProviderRow[]) {
  return [
    ...new Map(
      rows.map((row) => {
        return [row.provider.id, row.provider];
      }),
    ).values(),
  ];
}

function memberModelSourcePredicates(orgId: string, userId: string) {
  return {
    account: and(
      eq(modelProviderAccounts.modelProviderId, modelProviders.id),
      eq(modelProviderAccounts.orgId, orgId),
      eq(modelProviderAccounts.userId, userId),
      personalSubscriptionAccountAccessCondition(),
    ),
    secret: eq(
      modelProviderAccountSecrets.modelProviderAccountId,
      modelProviderAccounts.id,
    ),
    provider: and(
      eq(modelProviders.orgId, orgId),
      eq(modelProviders.userId, userId),
    ),
  };
}

const sourceSecretSchema = object({
  name: string(),
}).nullable();

const accountSourceColumns = Object.freeze({
  id: modelProviderAccounts.id,
  type: modelProviderAccounts.type,
  authMethod: modelProviderAccounts.authMethod,
  isActive: modelProviderAccounts.isActive,
  needsReconnect: modelProviderAccounts.needsReconnect,
  externalAccountId: modelProviderAccounts.externalAccountId,
  subscriptionUsageCache: modelProviderAccounts.subscriptionUsageCache,
  subscriptionUsageCachedAt: modelProviderAccounts.subscriptionUsageCachedAt,
});

type AccountSourceRow = Pick<
  typeof modelProviderAccounts.$inferSelect,
  keyof typeof accountSourceColumns
>;

/**
 * The same member-source join as one JSON aggregate, for statements that
 * already read this member. Column decoders still own timestamps and enums.
 */
export function memberModelSourcesAggregate(orgId: string, userId: string) {
  const on = memberModelSourcePredicates(orgId, userId);
  const payload = sql`COALESCE(jsonb_agg(jsonb_build_object(
      'provider', ${contextJsonProjection(providerProjection().provider)},
      'account', CASE WHEN ${modelProviderAccounts.id} IS NULL THEN NULL
        ELSE ${contextJsonProjection(accountSourceColumns)} END,
      'secret', CASE WHEN ${modelProviderAccountSecrets.modelProviderAccountId} IS NULL THEN NULL
        ELSE jsonb_build_object('name', ${modelProviderAccountSecrets.name}) END)), '[]'::jsonb)`;
  const rowSchema = object({
    provider: contextProjectionSchema(providerProjection().provider),
    account: contextProjectionSchema(accountSourceColumns).nullable(),
    secret: sourceSecretSchema,
  });
  return {
    payload: payload.mapWith(zodDriverValueDecoder(zUnknown())),
    joins: on,
    decode(value: unknown) {
      return memberModelSourcesFromRows(
        orgId,
        userId,
        array(rowSchema).parse(value),
      );
    },
  };
}

export function memberModelSourcesFromRows(
  orgId: string,
  userId: string,
  joined: readonly (ProviderRow & {
    readonly account: AccountSourceRow | null;
    readonly secret: {
      readonly name: string;
    } | null;
  })[],
) {
  const rows = [
    ...new Map(
      joined.flatMap((row) => {
        return row.account
          ? [
              [
                JSON.stringify([row.account.id, row.secret?.name]),
                {
                  account: {
                    ...row.account,
                    orgId,
                    userId,
                    modelProviderId: row.provider.id,
                  },
                  secret: row.secret,
                },
              ] as const,
            ]
          : [];
      }),
    ).values(),
  ];
  return { orgId, userId, providers: providerFacts(joined), rows };
}

export function memberAccountSourceFromSnapshot(
  snapshot: MemberModelBootstrap,
  accountId: string,
): ModelSourceSnapshot | null {
  const rows = snapshot.rows.filter((row) => {
    return row.account.id === accountId;
  });
  const first = rows[0];
  if (!first) {
    return null;
  }
  const subscriptionUsageDue =
    first.account.type === "codex-oauth-token" ||
    first.account.type === "antigravity" ||
    first.account.type === "claude-code-oauth-token"
      ? isSubscriptionUsageCacheDue(first.account, now())
      : false;
  return {
    identity: {
      kind: "member",
      accountId,
      externalAccountId: first.account.externalAccountId,
      subscriptionUsageDue,
    },
    configuration: {
      providerType: first.account.type,
      authMethod: first.account.authMethod,
    },
    credentials: rows.flatMap((row) => {
      return row.secret
        ? [{ kind: "secret-reference" as const, name: row.secret.name }]
        : [];
    }),
  };
}

/** Global managed source identities; credential values stay at firewall auth. */
export function createManagedModelKeys() {
  return computed(async (get) => {
    return await get(db$)
      .select({
        id: builtInModelKeys.id,
        vendor: builtInModelKeys.vendor,
      })
      .from(builtInModelKeys);
  });
}

export function managedSourceFromSnapshot(
  key:
    | Awaited<
        ReturnType<ReturnType<typeof createManagedModelKeys>["read"]>
      >[number]
    | undefined,
): ModelSourceSnapshot | null {
  if (!key) {
    return null;
  }
  if (!isAutoRunKeyVendor(key.vendor)) {
    throw new Error("Managed model key vendor is unsupported");
  }
  const name = getSecretNameForType(AUTO_RUN_PROVIDER);
  if (!name) {
    throw new Error("Managed model key has no credential binding");
  }
  return {
    identity: { kind: "built-in", modelKeyId: key.id },
    configuration: {
      providerType: "built-in",
      authMethod: null,
    },
    credentials: [{ kind: "managed-key", name, modelKeyId: key.id }],
  };
}

/** Global raw pricing keys; request-specific aliases select from this projection. */
export function createModelPricing() {
  return computed(async (get) => {
    return usagePricingByKey(
      await get(db$)
        .select({
          kind: usagePricing.kind,
          provider: usagePricing.provider,
          category: usagePricing.category,
        })
        .from(usagePricing),
    );
  });
}
