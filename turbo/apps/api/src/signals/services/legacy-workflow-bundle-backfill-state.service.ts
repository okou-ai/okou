import { randomUUID } from "node:crypto";
import type { ContentBundle } from "@okouai/api-contracts/contracts/content-bundle";
import { legacyWorkflowBundleBackfill as work } from "@okouai/db/schema/legacy-workflow-bundle-backfill";
import { workflows } from "@okouai/db/schema/workflow";
import { command } from "ccstate";
import {
  and,
  asc,
  count,
  eq,
  exists,
  gt,
  inArray,
  isNull,
  lte,
  max,
  notExists,
  or,
  sql,
} from "drizzle-orm";
import {
  pgBooleanDecoder,
  pgInt8ToSafeIntegerDecoder,
  pgTextDecoder,
} from "../../lib/db-structured-result";
import { db$, writeDb$ } from "../external/db";
import {
  BACKGROUND_JOB_LEASE_MS,
  backgroundJobDatabaseNow as databaseNow,
} from "./background-job.service";
import {
  BACKFILL_ATTACHMENT_CLEANUP_KIND,
  consumeWorkflowAttachmentCandidateSql,
  restoreWorkflowAttachmentCandidateSql,
} from "./workflow-attachment-cleanup.service";
import type { PreparedWorkflowAttachments } from "./workflow-attachments.service";

const DISCOVERY_LIMIT = 24;
const MAX_FAILURES = 5;
const retryAt = sql`${databaseNow} + interval '1 minute'`;

export interface WorkflowBundleClaim {
  readonly workflowId: string;
  readonly leaseId: string;
}

function candidateWorkflows() {
  return and(
    isNull(workflows.officialDefinitionName),
    sql`(
      strpos(${workflows.name}, '--wf-') > 0
      OR right(${workflows.name}, length('--instruction')) = '--instruction'
      OR (
        ${workflows.attachments}->>'kind' = 'bundle' AND (
          split_part(${workflows.attachments}->>'objectKey', '/', 2) IS DISTINCT FROM ${workflows.orgId}
          OR split_part(${workflows.attachments}->>'objectKey', '/', 3) IS DISTINCT FROM ${workflows.id}::text
        )
      )
    )`,
  );
}

export const discoverWorkflowBundleWork$ = command(
  async ({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const db = set(writeDb$);
    await db.execute(sql`
    INSERT INTO ${work} (workflow_id)
    SELECT ${workflows.id} FROM ${workflows}
    WHERE ${candidateWorkflows()}
      AND NOT EXISTS (SELECT 1 FROM ${work} WHERE ${work.workflowId} = ${workflows.id})
    ORDER BY ${workflows.id}
    LIMIT ${DISCOVERY_LIMIT}
    ON CONFLICT (workflow_id) DO NOTHING
  `);
    signal.throwIfAborted();
  },
);

export const claimWorkflowBundleWork$ = command(
  async ({ set }, signal: AbortSignal): Promise<WorkflowBundleClaim | null> => {
    signal.throwIfAborted();
    const db = set(writeDb$);
    const candidate = db.$with("legacy_workflow_claim_candidate").as(
      db
        .select({ workflowId: work.workflowId })
        .from(work)
        .where(
          and(
            lte(work.availableAt, databaseNow),
            or(
              inArray(work.status, ["pending", "retryable"]),
              and(
                eq(work.status, "running"),
                lte(work.leaseExpiresAt, databaseNow),
              ),
            ),
          ),
        )
        .orderBy(asc(work.availableAt), asc(work.workflowId))
        .limit(1)
        .for("update", { skipLocked: true }),
    );
    const leaseId = randomUUID();
    const [result] = await db
      .with(candidate)
      .update(work)
      .set({
        status: "running",
        leaseId,
        leaseExpiresAt: sql`${databaseNow} + ${BACKGROUND_JOB_LEASE_MS} * interval '1 millisecond'`,
        updatedAt: databaseNow,
      })
      .where(
        inArray(
          work.workflowId,
          db.select({ workflowId: candidate.workflowId }).from(candidate),
        ),
      )
      .returning({ workflowId: work.workflowId });
    signal.throwIfAborted();
    return result ? { workflowId: result.workflowId, leaseId } : null;
  },
);

function activeLease(claim: WorkflowBundleClaim) {
  return and(
    eq(work.workflowId, claim.workflowId),
    eq(work.status, "running"),
    eq(work.leaseId, claim.leaseId),
    gt(work.leaseExpiresAt, databaseNow),
  );
}

export const failWorkflowBundleWork$ = command(
  async ({ set }, claim: WorkflowBundleClaim, signal: AbortSignal) => {
    signal.throwIfAborted();
    await set(writeDb$)
      .update(work)
      .set({
        status: sql`CASE WHEN ${work.failureCount} + 1 >= ${MAX_FAILURES} THEN 'failed' ELSE 'retryable' END`,
        failureCount: sql`${work.failureCount} + 1`,
        availableAt: retryAt,
        leaseId: null,
        leaseExpiresAt: null,
        updatedAt: databaseNow,
      })
      .where(activeLease(claim));
    signal.throwIfAborted();
  },
);

export const readWorkflowForBundleBackfill$ = command(
  async ({ get }, workflowId: string, signal: AbortSignal) => {
    signal.throwIfAborted();
    const [row] = await get(db$)
      .select({
        id: workflows.id,
        orgId: workflows.orgId,
        ownerUserId: workflows.ownerUserId,
        name: workflows.name,
        description: workflows.description,
        instruction: workflows.instruction,
        attachments: workflows.attachments,
        bundle: workflows.contentBundle,
        officialDefinitionName: workflows.officialDefinitionName,
        revision: sql`${workflows}.xmin::text`.mapWith(pgTextDecoder),
      })
      .from(workflows)
      .where(eq(workflows.id, workflowId))
      .limit(1);
    signal.throwIfAborted();
    return row;
  },
);

type Completion =
  | { readonly status: "deleted" }
  | {
      readonly status: "canonical";
      readonly revision: string;
      readonly hash: string;
    }
  | {
      readonly status: "migrated";
      readonly revision: string;
      readonly bundle: ContentBundle;
      readonly prepared: PreparedWorkflowAttachments | null;
    };

export const completeWorkflowBundleWork$ = command(
  async (
    { set },
    {
      claim,
      completion,
    }: { readonly claim: WorkflowBundleClaim; readonly completion: Completion },
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const db = set(writeDb$);
    const row = db
      .select({ id: workflows.id })
      .from(workflows)
      .where(eq(workflows.id, claim.workflowId));
    const lease = db
      .$with("legacy_workflow_active_lease")
      .as(
        db
          .select({ workflowId: work.workflowId })
          .from(work)
          .where(activeLease(claim))
          .for("update"),
      );
    const leased = db.select({ workflowId: lease.workflowId }).from(lease);
    const released = {
      leaseId: null,
      leaseExpiresAt: null,
      updatedAt: databaseNow,
    };
    if (completion.status === "deleted") {
      await db
        .update(work)
        .set({ ...released, status: "deleted" })
        .where(and(activeLease(claim), notExists(row)));
      signal.throwIfAborted();
      return;
    }

    const current = and(
      eq(workflows.id, claim.workflowId),
      isNull(workflows.officialDefinitionName),
      sql`${workflows}.xmin::text = ${completion.revision}`,
    );
    if (completion.status === "canonical") {
      const matched = db.$with("verified_canonical_workflow").as(
        db
          .select({ id: workflows.id })
          .from(workflows)
          .where(and(current, exists(leased)))
          .for("update"),
      );
      const verified = exists(db.select({ id: matched.id }).from(matched));
      await db
        .with(lease, matched)
        .update(work)
        .set({
          ...released,
          status: sql`CASE WHEN ${verified} THEN 'canonical' ELSE 'retryable' END`,
          verifiedTargetHash: sql`CASE WHEN ${verified} THEN ${completion.hash} ELSE NULL END`,
          availableAt: retryAt,
        })
        .where(inArray(work.workflowId, leased));
      signal.throwIfAborted();
      return;
    }

    const candidateId = completion.prepared?.cleanupJobId ?? null;
    const consumed = db
      .$with("consumed_attachment_candidate", {})
      .as(
        consumeWorkflowAttachmentCandidateSql(
          candidateId,
          exists(leased),
          BACKFILL_ATTACHMENT_CLEANUP_KIND,
        ),
      );
    const updated = db.$with("updated_legacy_workflow").as(
      db
        .update(workflows)
        .set({
          contentBundle: completion.bundle,
          ...(completion.prepared && {
            attachments: completion.prepared.attachments,
          }),
        })
        .where(
          and(
            current,
            exists(leased),
            exists(
              db
                .select({ consumed: sql`true`.mapWith(pgBooleanDecoder) })
                .from(sql`${consumed}`),
            ),
          ),
        )
        .returning({ id: workflows.id }),
    );
    const publication = db.select({ id: updated.id }).from(updated);
    const restored = db
      .$with("restored_attachment_candidate", {})
      .as(
        restoreWorkflowAttachmentCandidateSql(
          candidateId,
          publication.getSQL(),
        ),
      );
    const published = exists(publication);
    await db
      .with(lease, consumed, updated, restored)
      .update(work)
      .set({
        ...released,
        status: sql`CASE WHEN ${published} THEN 'migrated' ELSE 'retryable' END`,
        verifiedTargetHash: sql`CASE WHEN ${published} THEN ${completion.bundle.sha256} ELSE NULL END`,
        availableAt: retryAt,
      })
      .where(inArray(work.workflowId, leased));
    signal.throwIfAborted();
  },
);

export const readWorkflowBundleBackfillProgress$ = command(
  async ({ get }, signal: AbortSignal) => {
    const db = get(db$);
    const undiscovered = db
      .select({ total: count() })
      .from(workflows)
      .where(
        and(
          candidateWorkflows(),
          notExists(
            db
              .select({ id: work.workflowId })
              .from(work)
              .where(eq(work.workflowId, workflows.id)),
          ),
        ),
      );
    const [row] = await db
      .select({
        undiscovered: sql`(${undiscovered})`.mapWith(
          pgInt8ToSafeIntegerDecoder,
        ),
        pending:
          sql`count(*) FILTER (WHERE ${work.status} = 'pending')`.mapWith(
            pgInt8ToSafeIntegerDecoder,
          ),
        running:
          sql`count(*) FILTER (WHERE ${work.status} = 'running')`.mapWith(
            pgInt8ToSafeIntegerDecoder,
          ),
        migrated:
          sql`count(*) FILTER (WHERE ${work.status} = 'migrated')`.mapWith(
            pgInt8ToSafeIntegerDecoder,
          ),
        canonical:
          sql`count(*) FILTER (WHERE ${work.status} = 'canonical')`.mapWith(
            pgInt8ToSafeIntegerDecoder,
          ),
        deleted:
          sql`count(*) FILTER (WHERE ${work.status} = 'deleted')`.mapWith(
            pgInt8ToSafeIntegerDecoder,
          ),
        retryable:
          sql`count(*) FILTER (WHERE ${work.status} = 'retryable')`.mapWith(
            pgInt8ToSafeIntegerDecoder,
          ),
        failed: sql`count(*) FILTER (WHERE ${work.status} = 'failed')`.mapWith(
          pgInt8ToSafeIntegerDecoder,
        ),
        lastActivity: max(work.updatedAt),
      })
      .from(work);
    signal.throwIfAborted();
    if (!row) {
      throw new Error("Missing legacy Workflow bundle backfill aggregate");
    }
    return {
      ...row,
      discoveryComplete: row.undiscovered === 0,
      lastActivity: row.lastActivity?.toISOString() ?? null,
    };
  },
);
