import { db$ } from "../external/db";
import { command } from "ccstate";
import {
  chatThreadSnapshotProjectionSchema,
  type ChatThreadSnapshotProjection,
} from "@okouai/api-contracts/contracts/chat-threads";
import { chatThreadWorkspaceSchema } from "@okouai/api-contracts/validators/chat-threads";
import { modelSettingsSchema } from "@okouai/api-contracts/contracts/model-reasoning-effort";
import {
  and,
  desc,
  eq,
  gt,
  inArray,
  lt,
  lte,
  sql,
  type SQLWrapper,
} from "drizzle-orm";
import { chatThreadOrganizationPredicate } from "./chat-thread-organization.service";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { chatThreadEvents } from "@okouai/db/schema/chat-thread-event";
import {
  nullableDriverValueDecoder,
  pgTextDecoder,
} from "../../lib/db-structured-result";

/** Larger pages reduce round trips when rebuilding a scope's full sidebar. */
const PROJECTION_SCAN_PAGE_SIZE = 1000;

/** A timestamp rendered exactly as `jsonb_build_object` renders it. */
function jsonTimestamp(column: SQLWrapper) {
  return sql`to_jsonb(${column}) #>> '{}'`.mapWith(pgTextDecoder);
}

function nullableJsonTimestamp(column: SQLWrapper) {
  return sql`to_jsonb(${column}) #>> '{}'`.mapWith(
    nullableDriverValueDecoder(pgTextDecoder),
  );
}

interface SnapshotScope {
  readonly userId: string;
  readonly orgId: string;
}

interface SnapshotBase {
  readonly threads: readonly ChatThreadSnapshotProjection[];
  readonly after: number;
  readonly through: number;
}

// PostgreSQL emits ISO timestamps without a zone and canonical UUIDs. Compare
// the strings to retain microseconds that a JS Date would truncate.
function sidebarOrder(
  a: ChatThreadSnapshotProjection,
  b: ChatThreadSnapshotProjection,
) {
  if ((a.pinnedAt === null) !== (b.pinnedAt === null)) {
    return a.pinnedAt === null ? 1 : -1;
  }
  if (a.sortAt !== b.sortAt) {
    return a.sortAt > b.sortAt ? -1 : 1;
  }
  return a.id === b.id ? 0 : a.id > b.id ? -1 : 1;
}

export const loadChatThreadSnapshotProjection$ = command(
  async ({ get }, scope: SnapshotScope, base: SnapshotBase | null) => {
    const db = get(db$);
    const changed = base
      ? await db
          .selectDistinct({ id: chatThreadEvents.chatThreadId })
          .from(chatThreadEvents)
          .where(
            and(
              eq(chatThreadEvents.userId, scope.userId),
              eq(chatThreadEvents.orgId, scope.orgId),
              gt(chatThreadEvents.seqId, base.after),
              lte(chatThreadEvents.seqId, base.through),
            ),
          )
      : null;
    const ids = changed?.map(({ id }) => {
      return id;
    });
    // Drop every touched row before reloading visible survivors. Missing and
    // hidden rows stay out, archived rows are still part of the projection.
    const threads = new Map(
      base?.threads.map((thread) => {
        return [thread.id, thread] as const;
      }),
    );
    for (const id of ids ?? []) {
      threads.delete(id);
    }
    let after: { readonly sortAt: string; readonly id: string } | null = null;
    for (let offset = 0; ; offset += PROJECTION_SCAN_PAGE_SIZE) {
      const batch = ids?.slice(offset, offset + PROJECTION_SCAN_PAGE_SIZE);
      if (batch?.length === 0) {
        break;
      }
      const page = await db
        .select({
          id: chatThreads.id,
          projectId: chatThreads.projectId,
          title: chatThreads.title,
          sortAt: jsonTimestamp(chatThreads.lastMessageAt),
          createdAt: jsonTimestamp(chatThreads.createdAt),
          updatedAt: jsonTimestamp(chatThreads.updatedAt),
          pinnedAt: nullableJsonTimestamp(chatThreads.pinnedAt),
          pinOrder: chatThreads.pinOrder,
          archived: chatThreads.archived,
          hidden: chatThreads.hidden,
          muted: chatThreads.muted,
          hasDraft: chatThreads.hasDraft,
          renamedAt: nullableJsonTimestamp(chatThreads.renamedAt),
          selectedModel: chatThreads.selectedModel,
          modelSettings: chatThreads.modelSettings,
          codexServiceTier: chatThreads.codexServiceTier,
          workspace: chatThreads.workspace,
        })
        .from(chatThreads)
        .where(
          and(
            eq(chatThreads.userId, scope.userId),
            chatThreadOrganizationPredicate(scope.orgId),
            // The snapshot is the sidebar's base, and no list shows a hidden
            // thread. Clients resolve one opened by ID through its metadata.
            eq(chatThreads.hidden, false),
            batch
              ? inArray(chatThreads.id, batch)
              : after === null
                ? undefined
                : lt(
                    sql`(${chatThreads.lastMessageAt}, ${chatThreads.id})`,
                    sql`(${after.sortAt}::timestamp, ${sql.param(after.id, chatThreads.id)})`,
                  ),
          ),
        )
        .orderBy(
          sql`${desc(chatThreads.lastMessageAt)} nulls last`,
          sql`${desc(chatThreads.id)} nulls last`,
        )
        .limit(PROJECTION_SCAN_PAGE_SIZE);
      for (const thread of page) {
        threads.set(
          thread.id,
          chatThreadSnapshotProjectionSchema.parse({
            id: thread.id,
            projectId: thread.projectId,
            title: thread.title,
            sortAt: thread.sortAt,
            createdAt: thread.createdAt,
            updatedAt: thread.updatedAt,
            pinnedAt: thread.pinnedAt,
            pinOrder: thread.pinOrder,
            archived: thread.archived,
            hidden: thread.hidden,
            muted: thread.muted,
            ...(thread.hasDraft ? { hasDraft: true } : {}),
            renamedAt: thread.renamedAt,
            selectedModel: thread.selectedModel,
            modelSettings: modelSettingsSchema.parse(
              thread.modelSettings ?? {},
            ),
            serviceTier:
              thread.codexServiceTier === "fast"
                ? "priority"
                : thread.codexServiceTier,
            workspace: chatThreadWorkspaceSchema
              .nullable()
              .parse(thread.workspace),
            computerUseHostId: null,
            cloudBrowserEnabled: true,
          }),
        );
      }
      if (batch) {
        continue;
      }
      const last = page.at(-1);
      if (!last || page.length < PROJECTION_SCAN_PAGE_SIZE) {
        break;
      }
      after = { sortAt: last.sortAt, id: last.id };
    }
    return [...threads.values()].sort(sidebarOrder);
  },
);
