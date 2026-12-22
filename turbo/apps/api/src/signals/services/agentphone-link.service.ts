import { getStartedProgressInsert } from "./task-progress";
import { agentphoneConnectionCodes } from "@okouai/db/schema/agentphone-connection-code";
import { whatsappConnectionCodes } from "@okouai/db/schema/whatsapp";
import { randomUUID } from "node:crypto";
import { agentphoneUserLinks } from "@okouai/db/schema/agentphone-user-link";
import { orgMetadataCanonicalWrites } from "@okouai/db/operations/org-metadata-canonical-write";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { orgPlanEntitlements } from "@okouai/db/runtime/org-plan-entitlement";
import { command } from "ccstate";
import {
  and,
  eq,
  exists,
  getTableColumns,
  gt,
  isNull,
  notExists,
  or,
  sql,
  type SQL,
} from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { nowDate } from "../../lib/time";
import { env } from "../../lib/env";
import { isUniqueViolation } from "../../lib/pg-errors";
import { writeDb$ } from "../external/db";
import { settle } from "../utils";
import {
  normalizeAgentPhoneHandle,
  agentPhoneUserLinksForChannel,
  type AgentPhoneChannel,
  type AgentPhoneUserLink,
} from "./agentphone-shared.service";
import { initialWalletEntitlementInsertSql } from "./slack-installation-reward";
import { getStartedTaskLinkEventInsert } from "./get-started-event-publication";

type LinkResult =
  | { readonly kind: "invalid" }
  | {
      readonly kind: "conflict";
      readonly reason: "phone-handle-linked" | "org-linked" | "conflict";
    }
  | {
      readonly kind: "linked";
      readonly userLink: AgentPhoneUserLink;
      readonly getStartedTaskEventId?: string;
    };
type LinkSource =
  | { readonly kind: "direct"; readonly orgId: string; readonly userId: string }
  | { readonly kind: "code"; readonly codeHash: string };

/** Replace only the binding the user confirmed; a failed switch keeps it intact. */
export const switchAgentPhoneIdentity$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly phoneHandle: string;
      readonly replacePhoneHandle: string;
      readonly channel?: AgentPhoneChannel;
    },
    signal: AbortSignal,
  ): Promise<LinkResult | { readonly kind: "stale" }> => {
    const db = set(writeDb$);
    const links = agentPhoneUserLinksForChannel(args.channel ?? "imessage");
    const previous = db.$with("previous_phone_link").as(
      db
        .delete(links)
        .where(
          and(
            eq(links.orgId, args.orgId),
            eq(links.userId, args.userId),
            eq(links.phoneHandle, args.replacePhoneHandle),
          ),
        )
        .returning({
          userId: links.userId,
          orgId: links.orgId,
        }),
    );
    // A fresh link also retires the old sender's routes and contact-card state.
    // Do not ignore an insert conflict: the entire statement must roll back so
    // a competing claim of the requested handle preserves the original link.
    const replacement = db.$with(
      "replacement_phone_link",
      getTableColumns(links),
    ).as(sql`
      INSERT INTO ${links} (phone_handle, user_id, org_id)
      SELECT ${sql.param(args.phoneHandle, links.phoneHandle)},
        ${previous.userId}, ${previous.orgId} FROM ${previous}
      RETURNING *
    `);
    const getStartedTaskEventId = randomUUID();
    const sourceEvent =
      args.channel === undefined || args.channel === "imessage"
        ? db.$with("replacement_phone_source_event", {}).as(
            getStartedTaskLinkEventInsert(
              {
                id: getStartedTaskEventId,
                environment: env("ENV"),
                type: "imessage.identity-linked",
                occurredAt: nowDate().toISOString(),
                orgId: args.orgId,
                userId: args.userId,
              },
              db.select({ id: replacement.id }).from(replacement).getSQL(),
            ),
          )
        : undefined;
    const result = await settle(
      db
        .with(
          previous,
          replacement,
          ...(sourceEvent
            ? [
                sourceEvent,
                db
                  .$with("replacement_progress", {})
                  .as(getStartedProgressInsert(sourceEvent._.alias)),
              ]
            : []),
        )
        .select()
        .from(replacement),
    );
    signal.throwIfAborted();
    if (!result.ok) {
      if (
        isUniqueViolation(
          result.error,
          args.channel === "whatsapp"
            ? "idx_whatsapp_user_links_phone_handle"
            : "idx_agentphone_user_links_phone_handle",
        )
      ) {
        return { kind: "conflict", reason: "phone-handle-linked" };
      }
      throw result.error;
    }
    const [userLink] = result.value;
    if (userLink) {
      return {
        kind: "linked",
        userLink,
        ...(sourceEvent ? { getStartedTaskEventId } : {}),
      };
    }

    // A repeated request after an uncertain response may already have succeeded.
    const [existing] = await db
      .select()
      .from(links)
      .where(
        and(
          eq(links.orgId, args.orgId),
          eq(links.userId, args.userId),
          eq(links.phoneHandle, args.phoneHandle),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return existing
      ? { kind: "linked", userLink: existing }
      : { kind: "stale" };
  },
);

export function existingPhoneLinkResult(
  rows: readonly AgentPhoneUserLink[],
  identity: { readonly orgId: string; readonly userId: string },
  phoneHandle: string,
): LinkResult | null {
  const phone = rows.find((row) => {
    return row.phoneHandle === phoneHandle;
  });
  if (phone) {
    return phone.orgId === identity.orgId && phone.userId === identity.userId
      ? { kind: "linked", userLink: phone }
      : { kind: "conflict", reason: "phone-handle-linked" };
  }
  const member = rows.find((row) => {
    return row.orgId === identity.orgId && row.userId === identity.userId;
  });
  return member ? { kind: "conflict", reason: "org-linked" } : null;
}

type ConnectionCodeTable =
  typeof agentphoneConnectionCodes | typeof whatsappConnectionCodes;

export const findUniqueActiveConnectionCode$ = command(
  async (
    { set },
    args: {
      readonly table: ConnectionCodeTable;
      readonly codeHash: string;
      readonly at: Date;
    },
    signal: AbortSignal,
  ) => {
    const candidates = await set(writeDb$)
      .select({
        id: args.table.id,
        orgId: args.table.orgId,
        userId: args.table.userId,
      })
      .from(args.table)
      .where(
        and(
          eq(args.table.codeHash, args.codeHash),
          isNull(args.table.consumedAt),
          gt(args.table.expiresAt, args.at),
        ),
      )
      .limit(2);
    signal.throwIfAborted();
    return candidates.length === 1 ? (candidates[0] ?? null) : null;
  },
);

export function consumeActiveConnectionCodeSql(args: {
  readonly table: ConnectionCodeTable;
  readonly candidate: {
    readonly id: string;
    readonly orgId: string;
    readonly userId: string;
  };
  readonly codeHash: string;
  readonly phoneHandle: string;
  readonly at: Date;
}): SQL {
  const { table, candidate, codeHash, phoneHandle, at } = args;
  return sql`UPDATE ${table}
    SET consumed_at = ${sql.param(at, table.consumedAt)},
      consumed_phone_handle = ${sql.param(phoneHandle, table.consumedPhoneHandle)},
      updated_at = ${sql.param(at, table.updatedAt)}
    WHERE ${and(
      eq(table.id, candidate.id),
      eq(table.orgId, candidate.orgId),
      eq(table.userId, candidate.userId),
      eq(table.codeHash, codeHash),
      isNull(table.consumedAt),
      gt(table.expiresAt, at),
      sql`(SELECT count(*) FROM (SELECT 1 FROM ${table} AS active_code
        WHERE active_code.code_hash = ${codeHash}
          AND active_code.consumed_at IS NULL
          AND active_code.expires_at > ${sql.param(at, table.expiresAt)}
        LIMIT 2) AS matching) = 1`,
    )}
    RETURNING org_id, user_id`;
}

interface LinkIdentity {
  readonly orgId: string;
  readonly userId: string;
}

function phoneLinkResult(
  rows: readonly {
    readonly existing: AgentPhoneUserLink | null;
    readonly inserted: AgentPhoneUserLink | null;
  }[],
  identity: LinkIdentity,
  phoneHandle: string,
): LinkResult {
  const first = rows[0];
  if (!first) {
    return { kind: "invalid" };
  }
  const existing = existingPhoneLinkResult(
    rows.flatMap((row) => {
      return row.existing ? [row.existing] : [];
    }),
    identity,
    phoneHandle,
  );
  if (existing) {
    return existing;
  }
  return first.inserted
    ? { kind: "linked", userLink: first.inserted }
    : { kind: "conflict", reason: "conflict" };
}

function phoneLinkPublicationPlan(
  identity: LinkIdentity,
  phoneHandle: string,
  at: Date,
  existingRead: SQL,
  consumption: SQL | undefined,
) {
  const builder = new QueryBuilder();
  const identityColumns = {
    orgId: agentphoneUserLinks.orgId,
    userId: agentphoneUserLinks.userId,
  };
  const consumed = consumption
    ? builder.$with("phone_link_code", identityColumns).as(consumption)
    : undefined;
  const admitted = builder.$with("phone_link_identity", identityColumns).as(sql`
    SELECT ${sql.param(identity.orgId, agentphoneUserLinks.orgId)}::text AS org_id,
      ${sql.param(identity.userId, agentphoneUserLinks.userId)}::text AS user_id
    WHERE ${consumed ? exists(builder.select({ orgId: consumed.orgId }).from(consumed)) : sql`true`}
  `);
  const wallet = builder.$with("phone_link_wallet", {
    orgId: orgMetadata.orgId,
  }).as(sql`INSERT INTO ${orgMetadataCanonicalWrites} (org_id)
      SELECT ${admitted.orgId} FROM ${admitted} WHERE true
      ON CONFLICT DO NOTHING RETURNING org_id`);
  const entitlement = builder
    .$with("phone_link_entitlement", { orgId: orgPlanEntitlements.orgId })
    .as(
      initialWalletEntitlementInsertSql(identity.orgId, sql`phone_link_wallet`),
    );
  const columns = getTableColumns(agentphoneUserLinks);
  const existing = builder.$with("phone_link_existing", columns).as(sql`
    SELECT matching.* FROM (${existingRead}) AS matching
    WHERE ${exists(builder.select({ orgId: admitted.orgId }).from(admitted))}
  `);
  const inserted = builder.$with("phone_link_inserted", columns).as(sql`
    INSERT INTO ${agentphoneUserLinks} (phone_handle, user_id, org_id)
    SELECT ${sql.param(phoneHandle, agentphoneUserLinks.phoneHandle)},
      ${admitted.userId}, ${admitted.orgId} FROM ${admitted}
    WHERE ${notExists(builder.select({ id: existing.id }).from(existing))}
    ON CONFLICT DO NOTHING RETURNING *
  `);
  const getStartedTaskEventId = randomUUID();
  const sourceEvent = builder.$with("phone_link_source_event", {}).as(
    getStartedTaskLinkEventInsert(
      {
        id: getStartedTaskEventId,
        environment: env("ENV"),
        type: "imessage.identity-linked",
        occurredAt: at.toISOString(),
        orgId: identity.orgId,
        userId: identity.userId,
      },
      builder.select({ id: inserted.id }).from(inserted).getSQL(),
    ),
  );
  return {
    getStartedTaskEventId,
    ctes: [
      ...(consumed ? [consumed] : []),
      admitted,
      wallet,
      entitlement,
      existing,
      inserted,
      sourceEvent,
      builder
        .$with("link_progress", {})
        .as(getStartedProgressInsert(sourceEvent._.alias)),
    ],
    admitted,
    existing,
    inserted,
  };
}

/** Link, optional one-time code consumption, and its reward are one finite commit. */
export const linkAgentPhoneIdentity$ = command(
  async (
    { set },
    args: {
      readonly phoneHandle: string;
      readonly channel: AgentPhoneChannel;
      readonly source: LinkSource;
    },
    signal: AbortSignal,
  ): Promise<LinkResult> => {
    const db = set(writeDb$);
    const phoneHandle = normalizeAgentPhoneHandle(
      args.phoneHandle,
      args.channel,
    );
    const at = nowDate();
    let identity: LinkIdentity;
    let consumption: SQL | undefined;
    if (args.source.kind === "direct") {
      identity = args.source;
    } else {
      const candidate = await set(
        findUniqueActiveConnectionCode$,
        {
          table: agentphoneConnectionCodes,
          codeHash: args.source.codeHash,
          at,
        },
        signal,
      );
      if (!candidate) {
        return { kind: "invalid" };
      }
      identity = candidate;
      consumption = consumeActiveConnectionCodeSql({
        table: agentphoneConnectionCodes,
        candidate,
        codeHash: args.source.codeHash,
        phoneHandle,
        at,
      });
    }
    const existingRead = db
      .select()
      .from(agentphoneUserLinks)
      .where(
        or(
          eq(agentphoneUserLinks.phoneHandle, phoneHandle),
          and(
            eq(agentphoneUserLinks.userId, identity.userId),
            eq(agentphoneUserLinks.orgId, identity.orgId),
          ),
        ),
      )
      .limit(2)
      .getSQL();
    const plan = phoneLinkPublicationPlan(
      identity,
      phoneHandle,
      at,
      existingRead,
      consumption,
    );
    const rows = await db
      .with(...plan.ctes)
      .select({
        existing: {
          id: plan.existing.id,
          phoneHandle: plan.existing.phoneHandle,
          userId: plan.existing.userId,
          orgId: plan.existing.orgId,
          createdAt: plan.existing.createdAt,
          updatedAt: plan.existing.updatedAt,
        },
        inserted: {
          id: plan.inserted.id,
          phoneHandle: plan.inserted.phoneHandle,
          userId: plan.inserted.userId,
          orgId: plan.inserted.orgId,
          createdAt: plan.inserted.createdAt,
          updatedAt: plan.inserted.updatedAt,
        },
      })
      .from(plan.admitted)
      .leftJoin(plan.existing, sql`true`)
      .leftJoin(plan.inserted, sql`true`);
    signal.throwIfAborted();
    const result = phoneLinkResult(rows, identity, phoneHandle);
    return result.kind === "linked" &&
      rows.some((row) => {
        return row.inserted !== null;
      })
      ? { ...result, getStartedTaskEventId: plan.getStartedTaskEventId }
      : result;
  },
);
