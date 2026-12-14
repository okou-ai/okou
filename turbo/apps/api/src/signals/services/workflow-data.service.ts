import {
  userWorkflowCondition,
  visibleWorkflowCondition,
} from "./workflow-visibility";
import { command, computed, type Computed } from "ccstate";
import type { WorkflowAttachments } from "@okouai/db/jsonb-contracts/workflow";
import type {
  WorkflowImportSource,
  WorkflowSummary,
} from "@okouai/api-contracts/contracts/workflows";
import { workflows } from "@okouai/db/schema/workflow";
import { and, asc, desc, eq, sql, type SQL } from "drizzle-orm";

import { db$ } from "../external/db";
import { pgTextDecoder } from "../../lib/db-structured-result";

export interface WorkflowMember {
  readonly userId: string;
  readonly role: string;
}

export interface WorkflowRow {
  readonly id: string;
  readonly orgId: string;
  readonly name: string;
  readonly visibility: "public" | "private";
  readonly organizationRole: "viewer" | "editor";
  readonly instruction: string | null;
  readonly recap: (typeof workflows.$inferSelect)["recap"];
  readonly attachments: WorkflowAttachments | null;
  readonly contentBundle: (typeof workflows.$inferSelect)["contentBundle"];
  readonly ownerUserId: string;
  readonly displayName: string | null;
  readonly description: string | null;
  readonly officialDefinitionName: string | null;
  readonly archivedOfficialSnapshot: (typeof workflows.$inferSelect)["archivedOfficialSnapshot"];
  readonly importSource: WorkflowImportSource | null;
  readonly createdBy: string;
  readonly updatedBy: string;
  readonly createdAt: Date;
  readonly updatedAt: Date;
}

type WorkflowSummaryRow = Pick<
  WorkflowRow,
  | "id"
  | "name"
  | "visibility"
  | "ownerUserId"
  | "displayName"
  | "description"
  | "officialDefinitionName"
  | "importSource"
  | "createdAt"
>;

interface WorkflowShadow {
  readonly id: string;
  readonly name: string;
  readonly displayName: string | null;
}

export type WorkflowSharingRow = WorkflowSummaryRow &
  Pick<WorkflowRow, "orgId" | "organizationRole">;
export function workflowSummaryColumns() {
  return {
    id: workflows.id,
    name: workflows.name,
    visibility: workflows.visibility,
    ownerUserId: workflows.ownerUserId,
    displayName: workflows.displayName,
    description: workflows.description,
    officialDefinitionName: workflows.officialDefinitionName,
    importSource: workflows.importSource,
    createdAt: workflows.createdAt,
  };
}

export function canManageWorkflow(
  workflow: WorkflowSummaryRow,
  member: WorkflowMember,
): boolean {
  return (
    workflow.officialDefinitionName === null &&
    workflow.ownerUserId === member.userId
  );
}

export function requireWorkflowPermission(
  workflow: WorkflowSummaryRow,
  member: WorkflowMember,
  action: string,
) {
  if (canManageWorkflow(workflow, member)) {
    return null;
  }
  return {
    status: 403 as const,
    body: {
      error: {
        message: `Only the workflow owner can ${action}`,
        code: "FORBIDDEN" as const,
      },
    },
  };
}

export function canEditWorkflow(
  workflow: WorkflowSharingRow,
  member: WorkflowMember,
) {
  return (
    workflow.officialDefinitionName === null &&
    (workflow.ownerUserId === member.userId ||
      (workflow.visibility === "public" &&
        workflow.organizationRole === "editor"))
  );
}

export interface VisibleWorkflow {
  readonly workflow: WorkflowRow;
}

export const loadVisibleWorkflowById$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly member: WorkflowMember;
      readonly workflowId: string;
    },
    signal: AbortSignal,
  ): Promise<(VisibleWorkflow & { readonly observedXmin: string }) | null> => {
    const [row] = await get(db$)
      .select({
        workflow: workflows,
        observedXmin: sql`${workflows}.xmin::text`.mapWith(pgTextDecoder),
      })
      .from(workflows)
      .where(
        and(
          eq(workflows.orgId, args.orgId),
          eq(workflows.id, args.workflowId),
          visibleWorkflowCondition(args.member.userId),
        ),
      )
      .limit(1);

    signal.throwIfAborted();

    if (!row) {
      return null;
    }
    return {
      workflow: row.workflow,
      observedXmin: row.observedXmin,
    };
  },
);

export function workflowSummary(args: {
  readonly workflow: WorkflowSummaryRow;
  readonly member: WorkflowMember;
  readonly shadowedBy?: WorkflowShadow | null;
  readonly officialDefinitionLifecycle?: "active" | "retired" | "unavailable";
}): WorkflowSummary {
  const canManage = canManageWorkflow(args.workflow, args.member);
  return {
    id: args.workflow.id,
    name: args.workflow.name,
    displayName: args.workflow.displayName,
    description: args.workflow.description,
    visibility: args.workflow.visibility,
    ownerUserId: args.workflow.ownerUserId,
    createdAt: args.workflow.createdAt.toISOString(),
    canManage,
    canPublish: canManage && args.workflow.visibility === "private",
    official:
      args.workflow.officialDefinitionName === null
        ? null
        : {
            definitionName: args.workflow.officialDefinitionName,
            installationState: "installed",
            definitionLifecycle:
              args.officialDefinitionLifecycle ?? "unavailable",
            readOnly: true,
          },
    shadowedBy: args.shadowedBy ?? null,
    importSource: args.workflow.importSource,
  };
}

function workflowRunPrioritySort(userId: string): SQL[] {
  return [
    desc(
      and(
        eq(workflows.visibility, "private"),
        eq(workflows.ownerUserId, userId),
      ) as SQL,
    ),
    asc(workflows.createdAt),
  ];
}

export const readWorkflowShadowWinner$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly member: WorkflowMember;
      readonly workflow: WorkflowRow;
    },
    signal: AbortSignal,
  ): Promise<WorkflowShadow | null> => {
    const db = get(db$);
    const [winner] = await db
      .select({
        id: workflows.id,
        name: workflows.name,
        displayName: workflows.displayName,
      })
      .from(workflows)
      .where(
        and(
          eq(workflows.orgId, args.orgId),
          eq(workflows.name, args.workflow.name),
          userWorkflowCondition(args.member.userId),
        ),
      )
      .orderBy(...workflowRunPrioritySort(args.member.userId))
      .limit(1);

    signal.throwIfAborted();
    if (!winner || winner.id === args.workflow.id) {
      return null;
    }
    return winner;
  },
);

export function workflowList(
  auth$: Computed<{ readonly orgId: string; readonly userId: string }>,
) {
  return computed(async (get) => {
    const auth = get(auth$);
    const rows = await get(db$)
      .select(workflowSummaryColumns())
      .from(workflows)
      .where(
        and(
          eq(workflows.orgId, auth.orgId),
          userWorkflowCondition(auth.userId),
        ),
      )
      .orderBy(asc(workflows.name));

    // Scope and the two slug indexes leave at most one private and one
    // public row per name. Only the caller's private row can shadow another.
    const privateByName = new Map<string, WorkflowShadow>();
    for (const { id, name, visibility, displayName } of rows) {
      if (visibility === "private") {
        privateByName.set(name, { id, name, displayName });
      }
    }
    return rows.map((workflow) => {
      return {
        workflow,
        shadowedBy:
          workflow.visibility === "public"
            ? privateByName.get(workflow.name)
            : undefined,
      };
    });
  });
}
