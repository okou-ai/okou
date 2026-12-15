import {
  USAGE_PACKS_USD,
  type UsagePackUsd,
} from "@okouai/api-contracts/contracts/billing";
import {
  usagePackAllocationChanges,
  usagePackAllocations,
  usagePackInvoiceFulfillments,
  usagePackSubscriptions,
} from "@okouai/db/schema/usage-pack-subscription";
import {
  and,
  desc,
  DrizzleQueryError,
  eq,
  getTableColumns,
  inArray,
  is,
  isNotNull,
  notInArray,
  or,
  sql,
  SQL,
  type Column,
  type GetColumnData,
} from "drizzle-orm";
import { PgDialect, type PgColumn, type PgTable } from "drizzle-orm/pg-core";
import {
  nullableDriverValueDecoder,
  zodDriverValueDecoder,
} from "../../lib/db-structured-result";
import type { ReadonlyDb } from "../external/db";
import type {
  StripePriceRecurring,
  StripeSchedulePhaseItemParam,
  StripeSubscription,
  StripeSubscriptionItem,
  StripeSubscriptionUpdateItemParam,
} from "../external/stripe-client";
import {
  isUsagePackPlanPriceId,
  tierForKnownPriceId,
  usagePackUsdForKnownPriceId,
} from "./billing-checkout.service";
import {
  contextJsonProjection,
  contextJsonRows,
  contextProjectionSchema,
} from "./context-rowset";
import {
  invoiceLineAmount,
  invoiceLinePriceId,
  recurringPriceDuration,
  subscriptionPhaseItem,
  type StripeInvoiceLineLike,
  type UsagePackPeriodSubscriptionInput,
} from "./stripe-billing-helpers";

const USAGE_PACK_SUBSCRIPTION_PURPOSE = "usage_pack_subscription";
const USAGE_PACK_SUBSCRIPTION_ID_METADATA_KEY = "usagePackSubscriptionId";
const UUID_PATTERN =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;

export const TERMINAL_USAGE_PACK_SUBSCRIPTION_STATUSES = [
  "canceled",
  "incomplete_expired",
  "invalid",
] as const;

const PROJECTED_USAGE_PACK_ALLOCATION_STATUSES = [
  "pending_payment",
  "active",
  "pending_invitation",
] as const;

export const OPEN_USAGE_PACK_ALLOCATION_CHANGE_STATUSES = [
  "previewed",
  "applying",
  "pending_payment",
  "scheduled",
  "applied",
] as const;

type UsagePackTier = "pro" | "team";
type UsagePackSubscriptionRow = typeof usagePackSubscriptions.$inferSelect;
type UsagePackAllocationRow = typeof usagePackAllocations.$inferSelect;
type UsagePackAllocationChangeRow =
  typeof usagePackAllocationChanges.$inferSelect;

export function parseUsagePackUsd(value: number): UsagePackUsd {
  const matched = USAGE_PACKS_USD.find((candidate) => {
    return candidate === value;
  });
  if (!matched) {
    throw new Error(`Invalid usage pack amount: ${value}`);
  }
  return matched;
}

export function isProjectedUsagePackAllocation(
  allocation: Pick<UsagePackAllocationRow, "status">,
): boolean {
  return PROJECTED_USAGE_PACK_ALLOCATION_STATUSES.some((status) => {
    return allocation.status === status;
  });
}

export function activeMemberAllocations(
  allocations: readonly UsagePackAllocationRow[],
): readonly UsagePackAllocationRow[] {
  return allocations.filter((allocation) => {
    return allocation.userId !== null && allocation.status === "active";
  });
}

export function activeAllocationForMember(
  allocations: readonly UsagePackAllocationRow[],
  userId: string,
): UsagePackAllocationRow | null {
  return (
    activeMemberAllocations(allocations).find((allocation) => {
      return allocation.userId === userId;
    }) ?? null
  );
}

function projectedAllocationOwnerMap(
  allocations: readonly UsagePackAllocationRow[],
  requireOwner: boolean,
): Map<string, string> {
  const packageByOwner = new Map<string, string>();
  for (const allocation of allocations) {
    if (!isProjectedUsagePackAllocation(allocation)) {
      continue;
    }
    const ownerKey = allocation.userId
      ? `user:${allocation.userId}`
      : allocation.invitationId
        ? `invitation:${allocation.invitationId}`
        : null;
    if (ownerKey) {
      packageByOwner.set(ownerKey, allocation.stripePriceId);
    } else if (requireOwner) {
      throw new Error(`Usage pack allocation ${allocation.id} has no owner`);
    }
  }
  return packageByOwner;
}

export function projectedUsagePackMemberQuantities(
  allocations: readonly UsagePackAllocationRow[],
  changes: readonly UsagePackAllocationChangeRow[],
  options?: {
    readonly validateSource?: boolean;
    readonly requireTargetPrice?: boolean;
    readonly missingTargetMessage?: (changeId: string) => string;
  },
): ReadonlyMap<string, number> {
  const packageByOwner = projectedAllocationOwnerMap(
    allocations,
    options?.validateSource !== undefined,
  );
  for (const change of changes) {
    const ownerKey = `user:${change.userId}`;
    if (options?.validateSource) {
      const expected =
        change.kind === "addition" ? undefined : change.sourceStripePriceId;
      if (packageByOwner.get(ownerKey) !== expected) {
        throw new Error(
          `Usage pack change ${change.id} no longer matches its source allocation`,
        );
      }
    }
    if (change.kind === "removal") {
      packageByOwner.delete(ownerKey);
    } else if (change.targetStripePriceId) {
      packageByOwner.set(ownerKey, change.targetStripePriceId);
    } else if (options?.validateSource || options?.requireTargetPrice) {
      throw new Error(
        options.missingTargetMessage?.(change.id) ??
          `Usage pack change ${change.id} has no target Price`,
      );
    }
  }
  const quantities = new Map<string, number>();
  for (const priceId of packageByOwner.values()) {
    quantities.set(priceId, (quantities.get(priceId) ?? 0) + 1);
  }
  return quantities;
}

export function findSinglePositiveUsagePackInvoiceLine<
  TLine extends StripeInvoiceLineLike & { readonly quantity?: number | null },
>(args: {
  readonly lines: readonly TLine[];
  readonly priceId: string;
  readonly expectedQuantity: number;
  readonly singleLineError: string;
  readonly quantityMismatchError: string;
}): { readonly line: TLine; readonly amount: number } {
  const matching = args.lines.filter((line) => {
    const amount = invoiceLineAmount(line);
    return (
      invoiceLinePriceId(line) === args.priceId && amount !== null && amount > 0
    );
  });
  const line = matching.length === 1 ? matching[0] : undefined;
  const amount = line ? invoiceLineAmount(line) : null;
  if (!line || amount === null || amount <= 0) {
    throw new Error(args.singleLineError);
  }
  if ((line.quantity ?? 1) !== args.expectedQuantity) {
    throw new Error(args.quantityMismatchError);
  }
  return { line, amount };
}

export function pgReturning(columns: Readonly<Record<string, PgColumn>>) {
  return Object.entries(columns).map(([name, field]) => {
    return { path: [name], field };
  });
}

export function pgInsertConflictWinner(
  table: PgTable,
  selection: SQL,
  conflict: PgColumn,
  columns: Readonly<Record<string, PgColumn>> = getTableColumns(table),
) {
  return new PgDialect().buildInsertQuery({
    table,
    values: selection,
    select: true,
    onConflict: sql`(${sql.identifier(conflict.name)}) DO UPDATE SET ${sql.identifier(conflict.name)} = ${conflict}`,
    returning: pgReturning(columns),
  });
}

export function usagePackAllocationChangeIdentityWhere(
  change: UsagePackAllocationChangeRow,
) {
  return and(
    eq(usagePackAllocationChanges.orgId, change.orgId),
    eq(
      usagePackAllocationChanges.usagePackSubscriptionId,
      change.usagePackSubscriptionId,
    ),
    eq(usagePackAllocationChanges.kind, change.kind),
    sql`${usagePackAllocationChanges.subscriptionChangeId} IS NOT DISTINCT FROM ${change.subscriptionChangeId}`,
    sql`${usagePackAllocationChanges.userId} IS NOT DISTINCT FROM ${change.userId}`,
    sql`${usagePackAllocationChanges.sourceAllocationId} IS NOT DISTINCT FROM ${change.sourceAllocationId}`,
    sql`${usagePackAllocationChanges.replacementAllocationId} IS NOT DISTINCT FROM ${change.replacementAllocationId}`,
    sql`${usagePackAllocationChanges.sourceStripePriceId} IS NOT DISTINCT FROM ${change.sourceStripePriceId}`,
    sql`${usagePackAllocationChanges.targetStripePriceId} IS NOT DISTINCT FROM ${change.targetStripePriceId}`,
    sql`${usagePackAllocationChanges.sourceUsagePackUsd} IS NOT DISTINCT FROM ${change.sourceUsagePackUsd}`,
    sql`${usagePackAllocationChanges.targetUsagePackUsd} IS NOT DISTINCT FROM ${change.targetUsagePackUsd}`,
  );
}

export function packageQuantitiesFromAllocations(
  allocations: readonly UsagePackAllocationRow[],
): ReadonlyMap<string, number> {
  const quantities = new Map<string, number>();
  for (const allocation of allocations) {
    if (!isProjectedUsagePackAllocation(allocation)) {
      continue;
    }
    quantities.set(
      allocation.stripePriceId,
      (quantities.get(allocation.stripePriceId) ?? 0) + 1,
    );
  }
  return quantities;
}

export function packageQuantitiesFromSubscription(
  subscription: UsagePackPeriodSubscriptionInput,
): ReadonlyMap<string, number> {
  const quantities = new Map<string, number>();
  for (const item of subscription.items.data) {
    if (usagePackUsdForKnownPriceId(item.price.id) === null) {
      continue;
    }
    const quantity = item.quantity ?? 1;
    if (!Number.isSafeInteger(quantity) || quantity <= 0) {
      throw new Error(
        `Usage pack subscription item ${item.price.id} has an invalid quantity`,
      );
    }
    quantities.set(
      item.price.id,
      (quantities.get(item.price.id) ?? 0) + quantity,
    );
  }
  return quantities;
}

export function packageQuantitiesMatch(
  left: ReadonlyMap<string, number>,
  right: ReadonlyMap<string, number>,
): boolean {
  return (
    left.size === right.size &&
    [...left].every(([priceId, quantity]) => {
      return right.get(priceId) === quantity;
    })
  );
}

export function usagePackItemPeriod(
  subscription: UsagePackPeriodSubscriptionInput,
): { readonly start: number; readonly end: number } {
  const usagePackItems = subscription.items.data.filter((item) => {
    return (
      isUsagePackPlanPriceId(item.price.id) ||
      usagePackUsdForKnownPriceId(item.price.id) !== null
    );
  });
  const first = usagePackItems[0];
  const start = first?.current_period_start;
  const end = first?.current_period_end;
  if (
    typeof start !== "number" ||
    typeof end !== "number" ||
    !Number.isSafeInteger(start) ||
    !Number.isSafeInteger(end) ||
    end <= start ||
    usagePackItems.some((item) => {
      return (
        item.current_period_start !== start || item.current_period_end !== end
      );
    })
  ) {
    throw new Error("Usage pack subscription has an invalid billing period");
  }
  return { start, end };
}

export function subscriptionUsagePackRecurringDuration(
  subscription: UsagePackPeriodSubscriptionInput,
  errorMessage = "Usage pack subscription is missing billing recurrence",
): StripePriceRecurring {
  const recurring = subscription.items.data.find((item) => {
    return (
      isUsagePackPlanPriceId(item.price.id) ||
      usagePackUsdForKnownPriceId(item.price.id) !== null
    );
  })?.price.recurring;
  return recurringPriceDuration(recurring, errorMessage);
}

export function usagePackSubscriptionPlanItem(
  subscription: StripeSubscription,
): StripeSubscriptionItem {
  const planItems = subscription.items.data.filter((item) => {
    return isUsagePackPlanPriceId(item.price.id);
  });
  const planItem = planItems[0];
  if (planItems.length !== 1 || !planItem || (planItem.quantity ?? 1) !== 1) {
    throw new Error("Stripe usage pack subscription has an invalid base plan");
  }
  return planItem;
}

export function usagePackSubscriptionPlanTier(
  subscription: StripeSubscription,
): UsagePackTier {
  const tier = tierForKnownPriceId(
    usagePackSubscriptionPlanItem(subscription).price.id,
  );
  if (!tier) {
    throw new Error("Stripe usage pack subscription has an invalid base plan");
  }
  return tier;
}

export function usagePackSubscriptionIdFromMetadata(
  metadata: Readonly<Record<string, string>> | null | undefined,
  options?: { readonly validateUuid?: boolean },
): string | null {
  if (metadata?.purpose !== USAGE_PACK_SUBSCRIPTION_PURPOSE) {
    return null;
  }
  const id = metadata[USAGE_PACK_SUBSCRIPTION_ID_METADATA_KEY];
  if (!id) {
    return null;
  }
  if (options?.validateUuid && !UUID_PATTERN.test(id)) {
    throw new Error(`Invalid usage pack subscription ID: ${id}`);
  }
  return id;
}

export function activeOrgUsagePackSubscriptionWhere(orgId: string) {
  return and(
    eq(usagePackSubscriptions.orgId, orgId),
    isNotNull(usagePackSubscriptions.stripeSubscriptionId),
    notInArray(usagePackSubscriptions.subscriptionStatus, [
      ...TERMINAL_USAGE_PACK_SUBSCRIPTION_STATUSES,
    ]),
  );
}

function nonTerminalUsagePackSubscriptionWhere() {
  return notInArray(usagePackSubscriptions.subscriptionStatus, [
    ...TERMINAL_USAGE_PACK_SUBSCRIPTION_STATUSES,
  ]);
}

export function usagePackSubscriptionUpdateItems(
  subscription: UsagePackPeriodSubscriptionInput,
  targetQuantities: ReadonlyMap<string, number>,
  options?: {
    readonly planUpdate?: {
      readonly item: {
        readonly id: string;
        readonly price: { readonly id: string };
      };
      readonly targetPriceId: string;
    };
    readonly skipUnchanged?: boolean;
  },
): StripeSubscriptionUpdateItemParam[] {
  const items: StripeSubscriptionUpdateItemParam[] = [];
  if (
    options?.planUpdate &&
    options.planUpdate.item.price.id !== options.planUpdate.targetPriceId
  ) {
    items.push({
      id: options.planUpdate.item.id,
      price: options.planUpdate.targetPriceId,
      quantity: 1,
    });
  }
  const remaining = new Map(targetQuantities);
  for (const item of subscription.items.data) {
    if (usagePackUsdForKnownPriceId(item.price.id) === null) {
      continue;
    }
    if (!item.id) {
      throw new Error(
        `Stripe subscription item ${item.price.id} is missing an ID`,
      );
    }
    const targetQuantity = remaining.get(item.price.id) ?? 0;
    remaining.delete(item.price.id);
    if (options?.skipUnchanged && targetQuantity === (item.quantity ?? 1)) {
      continue;
    }
    items.push(
      targetQuantity > 0
        ? { id: item.id, quantity: targetQuantity }
        : { id: item.id, deleted: true },
    );
  }
  return [
    ...items,
    ...[...remaining].map(([price, quantity]) => {
      return { price, quantity };
    }),
  ];
}

export function usagePackScheduleTargetItems(
  subscription: UsagePackPeriodSubscriptionInput,
  quantities: ReadonlyMap<string, number>,
  options?: {
    readonly targetPlanPriceId?: string;
    readonly dropLegacyPlanPrices?: boolean;
  },
): StripeSchedulePhaseItemParam[] {
  const preserved = subscription.items.data
    .filter((item) => {
      if (usagePackUsdForKnownPriceId(item.price.id) !== null) {
        return false;
      }
      if (options?.dropLegacyPlanPrices) {
        return tierForKnownPriceId(item.price.id) === null;
      }
      return options?.targetPlanPriceId
        ? !isUsagePackPlanPriceId(item.price.id)
        : true;
    })
    .map(subscriptionPhaseItem);
  return [
    ...preserved,
    ...(options?.targetPlanPriceId
      ? [{ price: options.targetPlanPriceId, quantity: 1 }]
      : []),
    ...[...quantities].map(([price, quantity]) => {
      return { price, quantity };
    }),
  ];
}

export function pgInvalidInputGuardMessage(error: unknown): string | null {
  if (
    error instanceof DrizzleQueryError &&
    typeof error.cause === "object" &&
    error.cause !== null &&
    "code" in error.cause &&
    error.cause.code === "22P02" &&
    "message" in error.cause &&
    typeof error.cause.message === "string"
  ) {
    return error.cause.message;
  }
  return null;
}

export async function usagePackInvoiceFulfillmentExists(
  db: ReadonlyDb,
  invoiceId: string,
  usagePackSubscriptionId: string,
  conflictMessage = `Invoice ${invoiceId} is already bound to another usage pack subscription`,
): Promise<boolean> {
  const [existing] = await db
    .select({
      usagePackSubscriptionId:
        usagePackInvoiceFulfillments.usagePackSubscriptionId,
    })
    .from(usagePackInvoiceFulfillments)
    .where(eq(usagePackInvoiceFulfillments.stripeInvoiceId, invoiceId))
    .limit(1);
  if (!existing) {
    return false;
  }
  if (existing.usagePackSubscriptionId !== usagePackSubscriptionId) {
    throw new Error(conflictMessage);
  }
  return true;
}

function tableJsonRowsQuery(
  db: ReadonlyDb,
  table: PgTable,
  where: SQL | undefined,
  columns: Readonly<Record<string, Column>>,
) {
  const schema = contextProjectionSchema(columns);
  const rows = db
    .select({
      payload: contextJsonProjection(columns)
        .mapWith(zodDriverValueDecoder(schema))
        .as("payload"),
    })
    .from(table)
    .where(where);
  return contextJsonRows(rows);
}

export function tableJsonRowsExpression<T extends PgTable>(
  db: ReadonlyDb,
  table: T,
  where: SQL | undefined,
) {
  const columns = getTableColumns(table);
  const schema = contextProjectionSchema(columns);
  return tableJsonRowsQuery(db, table, where, columns).mapWith(
    zodDriverValueDecoder(schema.array()),
  );
}

export async function loadUsagePackChangeContextByWhere(
  db: ReadonlyDb,
  where: SQL | undefined,
  options?: { readonly orderByUpdatedAtDesc?: boolean },
): Promise<{
  readonly subscription: UsagePackSubscriptionRow;
  readonly allocations: readonly UsagePackAllocationRow[];
  readonly changes: readonly UsagePackAllocationChangeRow[];
} | null> {
  const baseQuery = db
    .select({
      subscription: usagePackSubscriptions,
      allocations: tableJsonRowsExpression(
        db,
        usagePackAllocations,
        eq(
          usagePackAllocations.usagePackSubscriptionId,
          usagePackSubscriptions.id,
        ),
      ),
      changes: tableJsonRowsExpression(
        db,
        usagePackAllocationChanges,
        and(
          eq(
            usagePackAllocationChanges.usagePackSubscriptionId,
            usagePackSubscriptions.id,
          ),
          inArray(usagePackAllocationChanges.status, [
            ...OPEN_USAGE_PACK_ALLOCATION_CHANGE_STATUSES,
          ]),
        ),
      ),
    })
    .from(usagePackSubscriptions)
    .where(where);
  const [context] = options?.orderByUpdatedAtDesc
    ? await baseQuery.orderBy(desc(usagePackSubscriptions.updatedAt)).limit(1)
    : await baseQuery.limit(1);
  return context ?? null;
}

export async function loadUsagePackSubscriptionsWithAllocations(
  db: ReadonlyDb,
  where: SQL | undefined,
  options?: {
    readonly orderByUpdatedAtDesc?: boolean;
    readonly limit?: number;
  },
): Promise<
  readonly {
    readonly subscription: UsagePackSubscriptionRow;
    readonly allocations: readonly UsagePackAllocationRow[];
  }[]
> {
  const baseQuery = db
    .select({
      subscription: usagePackSubscriptions,
      allocations: tableJsonRowsExpression(
        db,
        usagePackAllocations,
        eq(
          usagePackAllocations.usagePackSubscriptionId,
          usagePackSubscriptions.id,
        ),
      ),
    })
    .from(usagePackSubscriptions)
    .where(where);
  const ordered = options?.orderByUpdatedAtDesc
    ? baseQuery.orderBy(desc(usagePackSubscriptions.updatedAt))
    : baseQuery;
  return options?.limit !== undefined
    ? await ordered.limit(options.limit)
    : await ordered;
}

function parseMetadataSubscriptionCandidate(
  metadataCandidates: readonly (
    Readonly<Record<string, string>> | null | undefined
  )[],
  options: {
    readonly validateUuid: boolean;
    readonly conflictMessage: string;
  },
):
  | { readonly ok: true; readonly id: string | null }
  | { readonly ok: false; readonly error: Error } {
  const ids = new Set<string>();
  for (const metadata of metadataCandidates) {
    const id = usagePackSubscriptionIdFromMetadata(metadata);
    if (!id) {
      continue;
    }
    if (options.validateUuid && !UUID_PATTERN.test(id)) {
      return {
        ok: false,
        error: new Error(`Invalid usage pack subscription ID: ${id}`),
      };
    }
    ids.add(id);
  }
  if (ids.size > 1) {
    return { ok: false, error: new Error(options.conflictMessage) };
  }
  return { ok: true, id: ids.values().next().value ?? null };
}

/**
 * Resolves a local usage pack subscription ID by Stripe subscription binding
 * first, falling back to non-terminal metadata ID in one SQL statement when
 * both inputs are valid. Metadata validation/conflict errors are only raised
 * when no Stripe subscription binding matches.
 */
export async function resolveUsagePackSubscriptionId(
  db: ReadonlyDb,
  args: {
    readonly stripeSubscriptionId: string | null;
    readonly metadata: readonly (
      Readonly<Record<string, string>> | null | undefined
    )[];
    readonly includeTerminalBinding?: boolean;
    readonly validateMetadataUuid?: boolean;
    readonly conflictMessage: string;
  },
): Promise<string | null> {
  const includeTerminal = args.includeTerminalBinding ?? false;
  const parsedMetadata = parseMetadataSubscriptionCandidate(args.metadata, {
    validateUuid: args.validateMetadataUuid ?? false,
    conflictMessage: args.conflictMessage,
  });
  const stripeMatch = args.stripeSubscriptionId
    ? eq(usagePackSubscriptions.stripeSubscriptionId, args.stripeSubscriptionId)
    : undefined;
  const boundWhere = stripeMatch
    ? includeTerminal
      ? stripeMatch
      : and(stripeMatch, nonTerminalUsagePackSubscriptionWhere())
    : undefined;
  const metadataId =
    parsedMetadata.ok &&
    parsedMetadata.id !== null &&
    UUID_PATTERN.test(parsedMetadata.id)
      ? parsedMetadata.id
      : null;
  const metadataWhere = metadataId
    ? and(
        eq(usagePackSubscriptions.id, metadataId),
        nonTerminalUsagePackSubscriptionWhere(),
      )
    : undefined;
  if (!boundWhere && !metadataWhere) {
    if (!parsedMetadata.ok) {
      throw parsedMetadata.error;
    }
    return null;
  }
  const where =
    boundWhere && metadataWhere
      ? or(boundWhere, metadataWhere)
      : (boundWhere ?? metadataWhere);
  const query = db
    .select({ id: usagePackSubscriptions.id })
    .from(usagePackSubscriptions)
    .where(where);
  const [matched] =
    args.stripeSubscriptionId && metadataWhere
      ? await query
          .orderBy(
            sql`CASE WHEN ${eq(usagePackSubscriptions.stripeSubscriptionId, args.stripeSubscriptionId)} THEN 0 ELSE 1 END`,
          )
          .limit(1)
      : await query.limit(1);
  if (matched) {
    return matched.id;
  }
  if (!parsedMetadata.ok) {
    throw parsedMetadata.error;
  }
  return null;
}

type TableColumns<T extends PgTable> = T["_"]["columns"];

type NullableColumnKeys<T extends PgTable> = {
  [K in keyof TableColumns<T>]: null extends GetColumnData<TableColumns<T>[K]>
    ? K
    : never;
}[keyof TableColumns<T>];

type RequiredColumnKeys<
  T extends PgTable,
  R extends keyof TableColumns<T> = never,
> = Exclude<keyof TableColumns<T>, NullableColumnKeys<T> | R>;

type InsertSelectProjection<T extends PgTable> = {
  [K in keyof TableColumns<T>]: SQL.Aliased;
};

type TableInsertSelectValues<
  T extends PgTable,
  R extends keyof TableColumns<T> = never,
> = {
  readonly [K in RequiredColumnKeys<T, R>]:
    GetColumnData<TableColumns<T>[K]> | SQL;
} & {
  readonly [K in NullableColumnKeys<T> | R]?:
    GetColumnData<TableColumns<T>[K]> | SQL;
};

/**
 * Builds the full column projection required by PostgreSQL `INSERT ... SELECT`,
 * preserving each column's Drizzle parameter encoder and driver decoder while
 * defaulting omitted nullable columns to SQL `NULL`.
 */
export function tableInsertSelectProjection<
  T extends PgTable,
  R extends keyof TableColumns<T> & string = never,
>(
  table: T,
  values: TableInsertSelectValues<T, R>,
  options?: {
    readonly useColumnNames?: boolean;
    readonly recordset?: {
      readonly alias: string;
      readonly fields: readonly R[];
      readonly useColumnNames?: boolean;
    };
  },
): InsertSelectProjection<T>;
export function tableInsertSelectProjection(
  table: PgTable,
  values: Readonly<Record<string, unknown>>,
  options?: {
    readonly useColumnNames?: boolean;
    readonly recordset?: {
      readonly alias: string;
      readonly fields: readonly string[];
      readonly useColumnNames?: boolean;
    };
  },
): Record<string, SQL.Aliased> {
  const columns: Readonly<Record<string, Column>> = getTableColumns(table);
  const recordsetFields = new Set(options?.recordset?.fields ?? []);
  return Object.fromEntries(
    Object.entries(columns).map(([key, column]) => {
      const alias = options?.useColumnNames ? column.name : key;
      const decoder = column.notNull
        ? column
        : nullableDriverValueDecoder(column);
      let expr: SQL;
      if (Object.hasOwn(values, key)) {
        const value = values[key];
        expr = is(value, SQL)
          ? value
          : value === null
            ? sql`NULL`
            : sql`${sql.param(value, column)}`;
      } else if (options?.recordset && recordsetFields.has(key)) {
        const recordsetField = options.recordset.useColumnNames
          ? column.name
          : key;
        expr = sql`${sql.identifier(options.recordset.alias)}.${sql.identifier(recordsetField)}`;
      } else {
        expr = sql`NULL`;
      }
      return [key, expr.mapWith(decoder).as(alias)];
    }),
  );
}
