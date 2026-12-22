import { SQL, sql, getTableColumns } from "drizzle-orm";
import { PgDialect, type PgUpdateConfig } from "drizzle-orm/pg-core";
import { chatThreads } from "../runtime/chat-thread";
import {
  chatThreadEvents,
  chatThreadEventSequences,
  type ChatThreadEventKind,
} from "../schema/chat-thread-event";

type Thread = typeof chatThreads.$inferInsert;
type Values<T> = { readonly [K in keyof T]: T[K] | SQL };
export type ChatThreadInsertValues = Values<Thread>;
type Update = Pick<PgUpdateConfig, "from"> & { readonly where: SQL };
type ImmutableVisibility = { readonly hidden?: never };
type RuntimeUpdate = Update & {
  readonly kind: "runtime";
  readonly set: Values<Pick<Thread, "lastReadAt" | "lastTerminalAt">> &
    ImmutableVisibility;
};
interface Deletion {
  readonly kind: "delete";
  readonly threadId: string;
  readonly userId: string;
  readonly orgId: string;
  readonly eventId?: string;
  readonly automationUpdatedAt: SQL;
}

export interface ThreadListEvent {
  readonly kind: ChatThreadEventKind;
  readonly eventId?: string;
  readonly modelSettingsPatch?: NonNullable<
    typeof chatThreadEvents.$inferInsert.modelSettingsPatch
  >;
  readonly createdAt?: Date | SQL;
  readonly pinOrder?: string | null;
  readonly muted?: boolean;
  readonly hasDraft?: boolean;
  readonly visibleOnly?: boolean;
  readonly onUnarchive?: boolean;
}

export type ThreadUpdateValues = Values<
  Partial<Omit<Thread, "id" | "userId" | "orgId" | "hidden">>
> &
  ImmutableVisibility;
type Publication = {
  readonly name: string;
  readonly eventName?: string;
  readonly events: readonly ThreadListEvent[];
  readonly beforeEvents?: {
    readonly name: string;
    readonly statement: SQL;
    readonly condition?: SQL;
  };
  readonly extraReturning?: SQL;
  readonly requiredBy?: SQL;
} & (
  | {
      readonly kind: "insert";
      readonly values: Values<Thread>;
      readonly source?: SQL;
      readonly ignoreExisting?: boolean;
    }
  | (Update & {
      readonly kind: "update";
      readonly set: ThreadUpdateValues;
    })
);

function fields(values: Values<Partial<Thread>>) {
  const columns = getTableColumns(chatThreads);
  return (Object.keys(values) as (keyof Thread)[]).flatMap((key) => {
    const value = values[key];
    if (value === undefined) {
      return [];
    }
    const column = columns[key];
    return [
      {
        key,
        column,
        value: value instanceof SQL ? value : sql.param(value, column),
      },
    ];
  });
}

function threadWrite(input: Publication | RuntimeUpdate) {
  if (input.kind === "insert") {
    const entries = fields(input.values);
    const names = entries.map(({ column }) => {
      return sql.identifier(column.name);
    });
    const parameters = entries.map(({ value }) => {
      return value;
    });
    // A concurrent delivery can hit either the PK or (id, user_id). Let
    // both arbitrate the thread insert. Event inserts remain strict.
    return sql`INSERT INTO ${chatThreads} (${sql.join(names, sql`, `)})
      SELECT ${sql.join(parameters, sql`, `)} ${input.source ?? sql.empty()}
      ${input.ignoreExisting ? sql`ON CONFLICT DO NOTHING` : sql.empty()}`;
  }
  return new PgDialect().buildUpdateQuery({
    table: chatThreads,
    set: Object.fromEntries(
      fields(input.set).map(({ key, value }) => {
        return [key, value];
      }),
    ),
    joins: [],
    from: input.from,
    where: input.where,
  });
}

function eventTime(event: ThreadListEvent) {
  if (event.createdAt instanceof Date) {
    return sql.param(event.createdAt, chatThreadEvents.createdAt);
  }
  return (
    event.createdAt ??
    (event.kind === "created" ? sql`t.created_at` : sql`timezone('UTC',now())`)
  );
}

// The returned row, never a caller-supplied identity or a second base-table
// read, determines both the stream and the stored projection values.
function eventRow(event: ThreadListEvent, index: number) {
  const created = event.kind === "created";
  const model = event.kind === "model_selection_updated";
  const tier = event.kind === "service_tier_updated";
  return sql`(
    ${index}::integer, ${event.eventId ?? null}::uuid,
    ${event.kind}::chat_thread_event_kind,
    ${created || event.kind === "project_updated" ? sql`t.project_id` : null}::uuid,
    ${created || event.kind === "renamed" ? sql`t.title` : null}::text,
    ${event.pinOrder === undefined ? null : sql`t.pin_order`}::text,
    ${event.muted === undefined ? null : sql`t.muted`}::boolean,
    ${event.hasDraft === undefined ? null : sql`t.has_draft`}::boolean,
    ${created ? sql`t.hidden` : null}::boolean,
    ${created || model ? sql`t.selected_model` : null}::text,
    ${created ? sql`t.model_settings` : null}::jsonb,
    ${event.modelSettingsPatch === undefined ? null : JSON.stringify(event.modelSettingsPatch)}::jsonb,
    ${created || tier ? sql`CASE WHEN t.codex_service_tier='fast' THEN 'priority' ELSE t.codex_service_tier END` : null}::text,
    ${created || event.kind === "workspace_updated" ? sql`t.workspace` : null}::jsonb,
    ${eventTime(event)}::timestamp,
    ${event.onUnarchive ? sql`t.was_archived AND NOT t.archived AND NOT t.muted` : sql`true`}
    ${event.visibleOnly ? sql`AND NOT t.hidden` : sql.empty()}
  )`;
}

// Keep the batched project write narrow. For other updates avoid copying
// large JSON payloads unless the event needs them.
function returnedColumns(input: Publication) {
  const t = chatThreads;
  const columns = [t.id, t.userId, t.orgId, t.projectId];
  if (
    input.events.every((event) => {
      return event.kind === "project_updated";
    })
  ) {
    return sql.join(columns, sql`, `);
  }
  const metadata =
    input.kind === "insert"
      ? [t.modelSettings, t.workspace]
      : input.set.workspace !== undefined
        ? [t.workspace]
        : [];
  return sql.join(
    [
      ...columns,
      t.title,
      t.pinOrder,
      t.muted,
      t.hasDraft,
      t.hidden,
      t.archived,
      t.selectedModel,
      t.codexServiceTier,
      t.createdAt,
      t.lastMessageAt,
      t.lastReadAt,
      ...metadata,
    ],
    sql`, `,
  );
}

function publication(input: Publication) {
  if (
    !input.events.length ||
    input.events.every((event) => {
      return event.onUnarchive;
    })
  ) {
    throw new Error("Missing thread list event");
  }
  if (
    input.kind === "insert" &&
    (input.events.length !== 1 || input.events[0]?.kind !== "created")
  ) {
    throw new Error("A new thread requires one created event");
  }
  if (
    input.events.some((event) => {
      return event.visibleOnly;
    }) &&
    (input.kind !== "update" || input.set.lastMessageAt === undefined)
  ) {
    throw new Error("Only activity touches may skip hidden threads");
  }
  const changed = sql.identifier(input.name);
  const eventName = input.eventName ?? "thread_published";
  const extra = input.extraReturning
    ? sql`, ${input.extraReturning}`
    : sql.empty();
  const binding = input.beforeEvents;
  const source = input.requiredBy
    ? sql`(SELECT 1 WHERE ${input.requiredBy}) AS required FULL JOIN ${changed} AS t ON true`
    : sql`${changed} AS t`;
  // A missing prerequisite must fail the NOT NULL stream key, never
  // silently filter a mutation that already returned a row.
  const userId = binding?.condition
    ? sql`CASE WHEN ${binding.condition} THEN t.user_id END`
    : sql`t.user_id`;
  const clauses = [
    {
      name: input.name,
      statement: sql`${threadWrite(input)} RETURNING ${returnedColumns(input)}${extra}`,
    },
    ...(binding ? [binding] : []),
    {
      name: "thread_pending",
      statement: sql`SELECT ${userId} AS user_id,t.org_id,t.id AS chat_thread_id,e.*
      FROM ${source} CROSS JOIN LATERAL (VALUES ${sql.join(input.events.map(eventRow), sql`, `)})
        AS e(ordinal,id,kind,project_id,title,pin_order,muted,has_draft,hidden,selected_model,
          model_settings,model_settings_patch,service_tier,workspace,created_at,emit)
      WHERE e.emit`,
    },
    {
      name: "thread_reserved",
      statement: sql`INSERT INTO ${chatThreadEventSequences} (user_id,org_id,last_seq_id)
      SELECT user_id,org_id,count(*) FROM thread_pending GROUP BY user_id,org_id ORDER BY user_id,org_id
      ON CONFLICT (user_id,org_id) DO UPDATE
      SET last_seq_id=${chatThreadEventSequences.lastSeqId}+EXCLUDED.last_seq_id
      RETURNING user_id,org_id,last_seq_id`,
    },
    {
      // Generate server IDs in the final SELECT, once per changed thread.
      // An uncorrelated VALUES list can be evaluated once per batch.
      name: eventName,
      statement: sql`INSERT INTO ${chatThreadEvents}
      (id,user_id,org_id,seq_id,chat_thread_id,kind,project_id,title,pin_order,muted,has_draft,hidden,
       selected_model,model_settings,model_settings_patch,service_tier,workspace,created_at)
      SELECT COALESCE(p.id,gen_random_uuid()),p.user_id,p.org_id,
        r.last_seq_id - (row_number() OVER (PARTITION BY p.user_id,p.org_id ORDER BY p.chat_thread_id DESC,p.ordinal DESC) - 1),
        p.chat_thread_id,p.kind,p.project_id,p.title,p.pin_order,p.muted,p.has_draft,p.hidden,
        p.selected_model,p.model_settings,p.model_settings_patch,p.service_tier,p.workspace,p.created_at
      FROM thread_pending p JOIN thread_reserved r USING(user_id,org_id)
      ORDER BY p.user_id,p.org_id,p.chat_thread_id,p.ordinal RETURNING id,chat_thread_id`,
    },
  ];
  return {
    clauses,
    sql: sql.join(
      clauses.map(({ name, statement }) => {
        return sql`${sql.identifier(name)} AS (${statement})`;
      }),
      sql`, `,
    ),
  };
}

/**
 * Pure write plans for the owning statement. Runtime state never changes the
 * sidebar. Deletion must finish FK work before the routine takes the sequence.
 * All other writes publish exactly the RETURNING rows. A duplicate event ID
 * aborts the whole statement, including its sequence reservation.
 */
export function chatThreadMutation(input: RuntimeUpdate | Deletion): SQL;
export function chatThreadMutation(
  input: Publication,
): ReturnType<typeof publication>;
export function chatThreadMutation(
  input: Publication | RuntimeUpdate | Deletion,
) {
  if (input.kind === "delete") {
    return sql`SELECT public.delete_chat_thread_content(
      ${input.threadId}::uuid, ${input.userId}, ${input.orgId},
      ${input.eventId ?? null}, ${input.automationUpdatedAt}
    ) AS result`;
  }
  if (input.kind !== "insert" && "hidden" in input.set) {
    throw new Error("Chat thread visibility can only be set at creation");
  }
  if (input.kind === "runtime") {
    const { lastReadAt, lastTerminalAt } = input.set;
    // Project the allowlist explicitly. A widened object cannot smuggle a
    // sidebar column through a structurally compatible TypeScript type.
    const set = {
      lastReadAt,
      lastTerminalAt,
    };
    return sql`${threadWrite({ ...input, set })} RETURNING ${chatThreads.id}`;
  }
  return publication(input);
}
