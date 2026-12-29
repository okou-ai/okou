import type { WorkflowAttachments } from "@okouai/db/jsonb-contracts/workflow";
import { and, eq } from "drizzle-orm";
import { command } from "ccstate";
import type {
  WorkflowFileEntry,
  WorkflowFileMetadata,
  WorkflowDetailResponse,
} from "@okouai/api-contracts/contracts/workflows";

import { db$ } from "../external/db";
import {
  workflowSummary,
  type WorkflowMember,
  readWorkflowShadowWinner$,
} from "./workflow-data.service";
import {
  readableWorkflows,
  visibleWorkflowCondition,
} from "./workflow-visibility";
import { workflowAttachmentFiles } from "./workflow-attachments.service";
import { loadWorkflowAutomations$ } from "./workflow-automation.service";
import { installedOfficialWorkflow } from "./builtin-workflows";

function detailFileMetadata(
  workflow: {
    readonly officialDefinitionName: string | null;
    readonly attachments: WorkflowAttachments | null;
  },
  volumeFiles:
    readonly (WorkflowFileEntry & { readonly size: number })[] | null,
) {
  const files: WorkflowFileMetadata[] | null =
    (workflow.officialDefinitionName === null
      ? workflow.attachments?.kind === "bundle"
        ? workflow.attachments.files
        : []
      : volumeFiles
    )?.map((file) => {
      return { path: file.path, size: file.size };
    }) ?? null;
  const fileContents =
    volumeFiles?.map((file) => {
      return { path: file.path, content: file.content };
    }) ?? null;
  return { files, fileContents };
}

export function workflowFilesVersion(attachments: WorkflowAttachments | null) {
  return attachments?.kind === "bundle" ? attachments.contentHash : "empty";
}

export const workflowDetail$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly member: WorkflowMember;
      readonly workflowId: string;
      readonly includeFileContents?: boolean;
    },
    signal: AbortSignal,
  ): Promise<WorkflowDetailResponse | null> => {
    const db = get(db$);
    const [workflow] = await db
      .select()
      .from(readableWorkflows)
      .where(
        and(
          eq(readableWorkflows.orgId, args.orgId),
          eq(readableWorkflows.id, args.workflowId),
          visibleWorkflowCondition(args.member.userId, readableWorkflows),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!workflow) {
      return null;
    }

    const shadowedBy = await set(
      readWorkflowShadowWinner$,
      { orgId: args.orgId, member: args.member, workflow },
      signal,
    );
    signal.throwIfAborted();

    const official = installedOfficialWorkflow(workflow);

    const baseSummary = workflowSummary({
      workflow,
      member: args.member,
      shadowedBy,
      officialDefinitionLifecycle: workflow.archived
        ? "retired"
        : official?.lifecycle,
    });
    const summary = official
      ? {
          ...baseSummary,
          displayName: official.workflow.displayName,
          description: official.workflow.description,
        }
      : baseSummary;

    const loadedVolume =
      workflow.officialDefinitionName === null &&
      args.includeFileContents !== false
        ? await get(
            workflowAttachmentFiles({
              orgId: args.orgId,
              workflowId: workflow.id,
              attachments: workflow.attachments,
            }),
          )
        : null;
    signal.throwIfAborted();
    const volumeFiles = official
      ? official.workflow.files.map((file) => {
          return {
            ...file,
            size: new TextEncoder().encode(file.content).length,
          };
        })
      : loadedVolume;

    const { files, fileContents } = detailFileMetadata(workflow, volumeFiles);

    const automations = await set(
      loadWorkflowAutomations$,
      {
        orgId: args.orgId,
        workflowId: workflow.id,
        officialDefinitionName: workflow.officialDefinitionName,
        userId: args.member.userId,
      },
      signal,
    );
    signal.throwIfAborted();

    return {
      ...summary,
      createdByUserId: workflow.createdBy,
      updatedByUserId: workflow.updatedBy,
      createdAt: workflow.createdAt.toISOString(),
      updatedAt: workflow.updatedAt.toISOString(),
      instruction: official?.workflow.instruction ?? workflow.instruction,
      recap: workflow.recap,
      files,
      fileContents,
      filesVersion: workflowFilesVersion(workflow.attachments),
      automations: [...automations],
    };
  },
);
