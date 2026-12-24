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
  prepareRecapWrite$,
} from "./workflow-recap.service";

interface UpdateWorkflowInput {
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
    const definition = {
      name: body.name ?? workflow.name,
      displayName:
        body.displayName === undefined
          ? workflow.displayName
          : body.displayName,
      description:
        body.description === undefined
          ? workflow.description
          : body.description,
      instruction:
        body.instruction === undefined
          ? workflow.instruction
          : body.instruction,
    };
    const { contentBundle, files } = await set(
      publishWorkflowContentBundle$,
      {
        orgId: workflow.orgId,
        workflowId: workflow.id,
        ...definition,
        attachments,
        files: body.files,
      },
      signal,
    );

    const filesChanged =
      prepared !== null &&
      JSON.stringify(prepared.attachments) !==
        JSON.stringify(workflow.attachments);
    const changed =
      definition.instruction !== workflow.instruction || filesChanged;
    const { recap, recapTarget: target } = changed
      ? await set(
          prepareRecapWrite$,
          {
            operation: "update",
            recap: body.recap,
            recapOperationId: body.recapOperationId,
            definition: { ...definition, files, recap: workflow.recap },
          },
          signal,
        )
      : { recap: workflow.recap, recapTarget: null };
    return {
      prepared,
      contentBundle,
      recap,
      target,
      retiredAttachments: filesChanged ? workflow.attachments : null,
      definition,
    };
  },
);

export const updateWorkflow$ = command(
  async (
    { set },
    args: UpdateWorkflowInput,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const { workflow } = args;
    if (workflow.officialDefinitionName !== null) {
      throw new Error(OFFICIAL_WORKFLOW_READ_ONLY_MESSAGE);
    }
    if (workflow.attachments === null && args.body.files === undefined) {
      throw new Error("Workflow attachments have not been migrated");
    }
    const {
      prepared,
      contentBundle,
      recap,
      target,
      retiredAttachments,
      definition,
    } = await set(prepareWorkflowUpdateContent$, args, signal);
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
          ...definition,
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
          name: definition.name,
          displayName: definition.displayName,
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
