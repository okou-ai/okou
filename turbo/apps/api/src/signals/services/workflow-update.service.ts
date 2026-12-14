import type { WorkflowUpdateRequest } from "@okouai/api-contracts/contracts/workflows";
import { workflows } from "@okouai/db/schema/workflow";
import { command } from "ccstate";
import { and, eq, exists, isNull, or, sql } from "drizzle-orm";
import { nowDate } from "../../lib/time";
import { pgBooleanDecoder } from "../../lib/db-structured-result";
import { writeDb$ } from "../external/db";
import { OFFICIAL_WORKFLOW_READ_ONLY_MESSAGE } from "./official-workflow-constants";
import type { WorkflowRow, WorkflowMember } from "./workflow-data.service";
import {
  prepareWorkflowAttachments$,
  publishWorkflowContentBundle$,
  type PreparedWorkflowAttachments,
} from "./workflow-attachments.service";
import {
  consumeWorkflowAttachmentCandidateSql,
  restoreWorkflowAttachmentCandidateSql,
  retireWorkflowAttachmentSql,
} from "./workflow-attachment-cleanup.service";

import { publishChatThreadMessageCreated$ } from "./chat-event-publication.service";
import {
  recapWriteCtes,
  recapNotSent,
  type RecapDestination,
} from "./workflow-recap.service";

interface UpdateWorkflowInput {
  readonly recapTarget?: RecapDestination;
  readonly workflow: WorkflowRow;
  readonly observedXmin: string;
  readonly body: WorkflowUpdateRequest;
  readonly updatedByUserId: string;
  readonly member: WorkflowMember;
}

const prepareWorkflowUpdateContent$ = command(
  async (
    { set },
    args: Pick<UpdateWorkflowInput, "workflow" | "body" | "updatedByUserId">,
    signal: AbortSignal,
  ) => {
    const { workflow, body } = args;
    const prepared =
      body.files === undefined
        ? null
        : await set(
            prepareWorkflowAttachments$,
            {
              orgId: workflow.orgId,
              workflowId: workflow.id,
              userId: args.updatedByUserId,
              files: body.files,
              current: workflow.attachments,
            },
            signal,
          );
    signal.throwIfAborted();
    const attachments = prepared?.attachments ?? workflow.attachments;
    if (attachments === null) {
      throw new Error("Workflow attachments have not been migrated");
    }
    const contentBundle = await set(
      publishWorkflowContentBundle$,
      {
        orgId: workflow.orgId,
        workflowId: workflow.id,
        name: body.name ?? workflow.name,
        description:
          body.description === undefined
            ? workflow.description
            : body.description,
        instruction:
          body.instruction === undefined
            ? workflow.instruction
            : body.instruction,
        attachments,
        ...(body.files === undefined ? {} : { files: body.files }),
      },
      signal,
    );
    return { prepared, contentBundle };
  },
);

function recapForUpdate(
  args: UpdateWorkflowInput,
  prepared: PreparedWorkflowAttachments | null,
) {
  const { body, workflow } = args;
  const filesChanged =
    prepared !== null &&
    JSON.stringify(prepared.attachments) !==
      JSON.stringify(workflow.attachments);
  const changed =
    (body.instruction !== undefined &&
      body.instruction !== workflow.instruction) ||
    filesChanged;
  const recap = changed ? (body.recap ?? null) : workflow.recap;
  const target = changed && recap ? (args.recapTarget ?? null) : null;
  return {
    recap,
    target,
    retiredAttachments: filesChanged ? workflow.attachments : null,
  };
}

export const updateWorkflow$ = command(
  async (
    { set },
    args: UpdateWorkflowInput,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const { workflow, body } = args;
    if (workflow.officialDefinitionName !== null) {
      throw new Error(OFFICIAL_WORKFLOW_READ_ONLY_MESSAGE);
    }
    if (workflow.attachments === null && body.files === undefined) {
      throw new Error("Workflow attachments have not been migrated");
    }
    const { prepared, contentBundle } = await set(
      prepareWorkflowUpdateContent$,
      args,
      signal,
    );
    const { recap, target, retiredAttachments } = recapForUpdate(
      args,
      prepared,
    );
    const db = set(writeDb$);
    const candidateId = prepared?.cleanupJobId ?? null;
    const candidate = db
      .$with("consumed_attachment_candidate", {})
      .as(consumeWorkflowAttachmentCandidateSql(candidateId));
    const updated = db.$with("updated_workflow").as(
      db
        .update(workflows)
        .set({
          recap,
          ...(body.name !== undefined && { name: body.name }),
          ...(body.displayName !== undefined && {
            displayName: body.displayName,
          }),
          ...(body.description !== undefined && {
            description: body.description,
          }),
          ...(body.instruction !== undefined && {
            instruction: body.instruction,
          }),
          ...(prepared !== null && { attachments: prepared.attachments }),
          contentBundle,
          updatedBy: args.updatedByUserId,
          updatedAt: nowDate(),
        })
        .where(
          and(
            eq(workflows.id, workflow.id),
            recapNotSent(target),
            eq(workflows.orgId, workflow.orgId),
            eq(workflows.ownerUserId, workflow.ownerUserId),
            eq(workflows.visibility, workflow.visibility),
            isNull(workflows.officialDefinitionName),
            // Reject a concurrent edit even when its values or clock timestamp
            // match the observed row.
            sql`${workflows}.xmin::text = ${args.observedXmin}`,
            or(
              eq(workflows.ownerUserId, args.member.userId),
              and(
                eq(workflows.visibility, "public"),
                eq(workflows.organizationRole, "editor"),
              ),
            ),
            exists(
              db
                .select({ consumed: sql`true`.mapWith(pgBooleanDecoder) })
                .from(sql`${candidate}`),
            ),
          ),
        )
        .returning({ id: workflows.id }),
    );
    const retired = db.$with("retired_attachments", {}).as(
      retireWorkflowAttachmentSql(
        {
          orgId: workflow.orgId,
          userId: workflow.ownerUserId,
          workflowId: workflow.id,
        },
        retiredAttachments,
        exists(db.select({ id: updated.id }).from(updated)),
      ),
    );
    const restored = db
      .$with("restored_attachment_candidate", {})
      .as(
        restoreWorkflowAttachmentCandidateSql(
          candidateId,
          db.select({ id: updated.id }).from(updated).getSQL(),
        ),
      );
    const rows = await db
      .with(
        candidate,
        updated,
        retired,
        restored,
        ...recapWriteCtes(db, target, sql`${updated}`, {
          id: workflow.id,
          name: body.name ?? workflow.name,
          displayName:
            body.displayName === undefined
              ? workflow.displayName
              : body.displayName,
          recap,
        }),
      )
      .select({ id: updated.id })
      .from(updated);
    signal.throwIfAborted();
    if (rows.length && target) {
      await set(publishChatThreadMessageCreated$, target, signal);
    }
    return rows.length === 1;
  },
);
