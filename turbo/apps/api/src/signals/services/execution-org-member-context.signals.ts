import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { computed } from "ccstate";
import { and, eq, sql } from "drizzle-orm";
import { array, object, unknown as zUnknown } from "zod";
import {
  pgBooleanDecoder,
  pgNullDecoder,
  zodDriverValueDecoder,
} from "../../lib/db-structured-result";
import {
  withPgPoolAcquisitionCapture,
  withPgQueryExecutionCapture,
  type PgPoolAcquisitionCapture,
  type PgQueryExecutionCapture,
} from "../../lib/db-instrumentation";
import { monotonicNow, nowDate } from "../../lib/time";
import { db$ } from "../external/db";
import { safeSync } from "../utils";
import {
  createGlobalModelContext,
  type ExecutionSnapshotTimingObserver,
  globalModelSnapshotFields,
} from "./execution-global-model-context.service";
import { chatThreadOrganizationCondition } from "./chat-thread-organization.service";
import {
  executionMemberDisabledPaidTools,
  executionMemberMetadata,
  executionMemberModels,
  executionMemberOverrides,
  executionMemberPackCredits,
  executionMemberQuery,
} from "./execution-member-context.service";
import type { ExecutionMemberIdentity } from "./execution-member-metadata.service";
import {
  executionOrgQuery,
  type ExecutionOrgRows,
} from "./execution-org-context.service";
import { memberModelSourcesAggregate } from "./model-source-context.service";
import { platformTaskThreadCondition } from "./platform-task-thread.service";
import {
  threadWarmRunnerHintSql,
  type WarmRunnerHint,
} from "./runner-reuse-preference";

const rawDecoder = zodDriverValueDecoder(zUnknown());
const orgRowSchema = object({
  metadata: zUnknown(),
  presetPricingCategories: zUnknown(),
  plan: zUnknown(),
  slots: zUnknown(),
  expired: zUnknown(),
});
const memberRowsDecoder = zodDriverValueDecoder(
  array(object({ kind: zUnknown(), payload: zUnknown() })),
);
const existingSendThreadColumns = Object.freeze({
  id: chatThreads.id,
  selectedModel: chatThreads.selectedModel,
  modelSettings: chatThreads.modelSettings,
  codexServiceTier: chatThreads.codexServiceTier,
});
export type ExistingSendThreadRow = Pick<
  typeof chatThreads.$inferSelect,
  keyof typeof existingSendThreadColumns
> & {
  readonly isPlatformTaskThread: boolean;
};

async function readObservedExecutionSnapshot<T>(
  statement: PromiseLike<T>,
  observe: ExecutionSnapshotTimingObserver,
): Promise<T> {
  const pool: PgPoolAcquisitionCapture = { acquisitions: [] };
  const client: PgQueryExecutionCapture = { executions: [] };
  const startedAt = monotonicNow();
  const rows = await withPgPoolAcquisitionCapture(pool, () => {
    return withPgQueryExecutionCapture(client, async () => {
      return await statement;
    });
  });
  const durationMs = monotonicNow() - startedAt;
  safeSync(() => {
    const { acquisitions } = pool;
    const { executions } = client;
    const checkout = acquisitions.length === 1 ? acquisitions[0] : undefined;
    const query = executions.length === 1 ? executions[0] : undefined;
    observe({
      context_execution_snapshot_read_ms: durationMs,
      context_execution_snapshot_pool_acquire_count: acquisitions.length,
      context_execution_snapshot_client_call_count: executions.length,
      ...(checkout
        ? {
            context_execution_snapshot_pool_acquire_ms: checkout.durationMs,
            context_execution_snapshot_pool_acquire_path: checkout.path,
          }
        : {}),
      ...(query
        ? { context_execution_snapshot_client_call_ms: query.durationMs }
        : {}),
      ...(checkout && query
        ? {
            // Client wall time includes network and driver parsing.
            context_execution_snapshot_read_remainder_ms: Math.max(
              0,
              durationMs - checkout.durationMs - query.durationMs,
            ),
          }
        : {}),
    });
  });
  return rows;
}

/**
 * Own one preparation statement for a new organization/member identity. A
 * different member of a shared organization reads only that member's sources;
 * the caller retains the already-owned organization nodes. Existing Chat sends
 * capture their thread settings here. The first graph also owns the global
 * model rowsets; subsequent scopes reuse its model projections.
 */
export function createExecutionOrgMemberContext(
  owner: ExecutionMemberIdentity,
  options: {
    readonly includeOrg: boolean;
    readonly sharedGlobalModels?: ReturnType<typeof createGlobalModelContext>;
    readonly existingThreadId?: string;
    readonly warmRunnerGroup?: string;
    readonly requireVisibleThread?: boolean;
    readonly observeTiming?: ExecutionSnapshotTimingObserver;
  },
) {
  const {
    includeOrg,
    sharedGlobalModels,
    existingThreadId,
    requireVisibleThread,
    observeTiming,
  } = options;
  const sources = memberModelSourcesAggregate(owner.orgId, owner.userId);
  const snapshot$ = computed(async (get) => {
    const at = nowDate();
    const memberQuery = executionMemberQuery(owner, sources, at);
    const memberRows = sql`(SELECT COALESCE(jsonb_agg(member_snapshot), '[]'::jsonb)
      FROM (${memberQuery}) AS member_snapshot)`;
    const orgRow = includeOrg
      ? sql`(SELECT to_jsonb(org_snapshot)
          FROM (${executionOrgQuery(owner.orgId, at)}) AS org_snapshot)`
      : sql`NULL`;
    const db = get(db$);
    const selection = {
      org: orgRow.mapWith(rawDecoder),
      member: memberRows.mapWith(memberRowsDecoder),
      warmRunnerHint: threadWarmRunnerHintSql(
        options.warmRunnerGroup,
        at,
        existingThreadId === undefined ? "new" : "existing",
      ),
      ...(sharedGlobalModels ? {} : globalModelSnapshotFields()),
    };
    const root = sql`(SELECT 1) AS execution_snapshot`;
    const statement =
      existingThreadId === undefined
        ? db
            .select({
              ...selection,
              existingThread: sql`NULL`.mapWith(pgNullDecoder),
            })
            .from(root)
        : db
            .select({
              ...selection,
              existingThread: {
                ...existingSendThreadColumns,
                isPlatformTaskThread: platformTaskThreadCondition({
                  ...owner,
                  threadId: existingThreadId,
                }).mapWith(pgBooleanDecoder),
              },
            })
            .from(root)
            .leftJoin(
              chatThreads,
              and(
                eq(chatThreads.id, existingThreadId),
                eq(chatThreads.userId, owner.userId),
                chatThreadOrganizationCondition(owner.orgId),
                requireVisibleThread
                  ? eq(chatThreads.hidden, false)
                  : undefined,
              ),
            );
    const [row] = await (observeTiming
      ? readObservedExecutionSnapshot(statement, observeTiming)
      : statement);
    if (!row) {
      throw new Error("Execution organization/member query returned no row");
    }
    return { at, ...row };
  });
  const orgRows$ = computed(async (get): Promise<ExecutionOrgRows> => {
    const snapshot = await get(snapshot$);
    return { at: snapshot.at, rows: [orgRowSchema.parse(snapshot.org)] };
  });
  const metadata$ = computed(async (get) => {
    return executionMemberMetadata((await get(snapshot$)).member);
  });
  const overrides$ = computed(async (get) => {
    return executionMemberOverrides(
      (await get(snapshot$)).member,
      owner.userId,
    );
  });
  const disabledPaidTools$ = computed(async (get) => {
    return executionMemberDisabledPaidTools((await get(snapshot$)).member);
  });
  const packCredits$ = computed(async (get) => {
    return executionMemberPackCredits((await get(snapshot$)).member);
  });
  const memberModels$ = computed(async (get) => {
    return executionMemberModels((await get(snapshot$)).member, sources);
  });
  const existingThread$ = computed(
    async (get): Promise<ExistingSendThreadRow | null> => {
      return (await get(snapshot$)).existingThread;
    },
  );
  const warmRunnerHint$ = computed(
    async (get): Promise<WarmRunnerHint | null> => {
      return (await get(snapshot$)).warmRunnerHint;
    },
  );
  return {
    globalModels:
      sharedGlobalModels ?? createGlobalModelContext(snapshot$, observeTiming),
    orgRows$,
    metadata$,
    overrides$,
    disabledPaidTools$,
    packCredits$,
    memberModels$,
    existingThread$,
    warmRunnerHint$,
  };
}
