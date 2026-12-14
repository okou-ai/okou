import { reconcileAccountBoundAutomationWatches$ } from "../services/automation-event-watch-lifecycle.service";
import { visibleWorkflowCondition } from "../services/workflow-visibility";
import { workflowRecencyRoutes } from "./workflow-recency";
import type { ContentBundle } from "@okouai/api-contracts/contracts/content-bundle";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import {
  readWorkflowCopySnapshot$,
  commitWorkflowCopy$,
} from "./workflow-copy-publication";
import {
  workflowCopyVisibleQuery,
  type WorkflowCopySource,
  type WorkflowCopyInput,
} from "./workflow-copy-source";
import {
  workflowCopySlugQuery,
  copySlugConflict,
  type PreparedCopiedWebhook,
} from "./workflow-copy-publication-plans";
import { randomUUID } from "node:crypto";

import { command, computed } from "ccstate";
import {
  workflowsCollectionContract,
  workflowsDetailContract,
  workflowVisibilityContract,
  type WorkflowCreateRequest,
  type WorkflowImportSource,
} from "@okouai/api-contracts/contracts/workflows";
import { BUILT_IN_SKILLS } from "@okouai/core/built-in-skills";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import {
  workflowUserAutomationThreads,
  workflows,
} from "@okouai/db/schema/workflow";
import {
  and,
  eq,
  isNull,
  isNotNull,
  ne,
  exists,
  notExists,
  sql,
  type SQL,
} from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import {
  pgBooleanDecoder,
  nullableDriverValueDecoder,
} from "../../lib/db-structured-result";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { waitUntil } from "../context/wait-until";
import { publishChatThreadMessageCreated$ } from "../services/chat-event-publication.service";
import { regenerateWorkflowRecap$ } from "../services/workflow-recap-generation.service";
import {
  workflowRecapEnabled$,
  prepareRecapWrite$,
  recapWriteCtes,
  recapNotSent,
  type RecapDestination,
} from "../services/workflow-recap.service";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { db$, writeDb$ } from "../external/db";
import { publishChatThreadWorkflowsChangedSafely } from "../external/realtime";
import { publishSkillImportAfterCommit } from "../services/skill-import-telemetry";
import { ApiDispatchTimingCollector } from "../services/api-dispatch-timing.service";
import {
  autonomyBudgetExhausted,
  conflict,
  notFound,
  providerUnavailable,
} from "../../lib/error";
import { now, nowDate } from "../../lib/time";
import { isOrdinaryWorkflowNameConflict } from "./workflow-name-conflicts";
import { deleteWorkflow$ } from "../services/workflow-delete.service";
import { clerkRateLimit, clerkReadUnavailable } from "../external/clerk";
import { loadWorkflowOwnerProfile$ } from "../services/workflow-owner-profile.service";
import { workflowDetail$ } from "../services/workflow-detail.service";
import {
  ensureWorkflowUserAutomationThread$,
  prepareWorkflowUserAutomationThread$,
  loadWorkflowUserAutomationThreadId$,
} from "../services/workflow-user-automation-thread.service";
import { updateWorkflow$ } from "../services/workflow-update.service";
import { createUserMessageDocument } from "../services/chat-user-message.service";
import {
  prepareWorkflowAttachments$,
  WorkflowAttachmentError,
  publishWorkflowContentBundle$,
  workflowAttachmentFiles,
  type PreparedWorkflowAttachments,
} from "../services/workflow-attachments.service";
import {
  consumeWorkflowAttachmentCandidateSql,
  restoreWorkflowAttachmentCandidateSql,
} from "../services/workflow-attachment-cleanup.service";
import {
  encryptWorkflowWebhookSecret,
  encryptWorkflowWebhookToken,
  hashWorkflowWebhookToken,
  mintWorkflowWebhookSecret,
  mintWorkflowWebhookToken,
} from "../services/workflow-webhook-automation-config.service";
import { childAutonomyBudget } from "../services/autonomy-budget.service";
import { settle } from "../utils";
import {
  loadVisibleWorkflowById$,
  type VisibleWorkflow,
  requireWorkflowPermission,
  canEditWorkflow,
  canManageWorkflow,
  workflowSummaryColumns,
  type WorkflowSharingRow,
  workflowSummary,
  workflowList,
  type WorkflowMember,
  type WorkflowRow,
} from "../services/workflow-data.service";
import type { RouteEntry } from "../route-entry";
import { sendNormalEvent$ } from "../services/chat-events.command";
import {
  RETIRED_WORKFLOW_RUN_MESSAGE,
  OFFICIAL_WORKFLOW_READ_ONLY_MESSAGE,
} from "../services/official-workflow-constants";

const workflowReadAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  requiredCapability: "agent:read",
} as const;

const workflowWriteAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  requiredCapability: "agent:write",
} as const;

function memberFromAuth(auth: {
  readonly userId: string;
  readonly orgRole?: string | null;
}): WorkflowMember {
  return { userId: auth.userId, role: auth.orgRole ?? "member" };
}

function forbidden(message: string) {
  return {
    status: 403 as const,
    body: { error: { message, code: "FORBIDDEN" as const } },
  };
}

function workflowNotFound(workflowId: string) {
  return notFound(`Workflow not found: ${workflowId}`);
}

interface WorkflowSlugScope {
  readonly orgId: string;
  readonly ownerUserId: string;
  readonly name: string;
  readonly visibility: "public" | "private";
  readonly excludeWorkflowId?: string;
}

function workflowSlugCondition(args: WorkflowSlugScope) {
  return and(
    eq(workflows.orgId, args.orgId),
    args.visibility === "private"
      ? eq(workflows.ownerUserId, args.ownerUserId)
      : undefined,
    eq(workflows.name, args.name),
    eq(workflows.visibility, args.visibility),
    isNull(workflows.officialDefinitionName),
    args.excludeWorkflowId
      ? ne(workflows.id, args.excludeWorkflowId)
      : undefined,
  );
}

function workflowSlugConflict(visibility: "public" | "private", name: string) {
  return conflict(
    visibility === "public"
      ? `A public workflow named "/${name}" already exists in this workspace. Rename this workflow or keep it private.`
      : `You already have a private workflow named "/${name}" in this workspace. Rename the existing workflow or choose a different name.`,
  );
}

const requireWorkflowSlugAvailable$ = command(
  async ({ get }, args: WorkflowSlugScope, signal: AbortSignal) => {
    const [existing] = await get(db$)
      .select({ id: workflows.id })
      .from(workflows)
      .where(workflowSlugCondition(args))
      .limit(1);
    signal.throwIfAborted();
    return existing ? workflowSlugConflict(args.visibility, args.name) : null;
  },
);

async function publishCreatedWorkflow(
  userId: string,
  chatThreadId: string | null,
  signal: AbortSignal,
): Promise<void> {
  if (chatThreadId) {
    await publishChatThreadWorkflowsChangedSafely(userId, chatThreadId);
    signal.throwIfAborted();
  }
}

const createWorkflowBody$ = bodyResultOf(workflowsCollectionContract.create);
const updateWorkflowBody$ = bodyResultOf(workflowsDetailContract.update);
const copyWorkflowBody$ = bodyResultOf(workflowsDetailContract.copy);

const listedWorkflows$ = workflowList(organizationAuthContext$);
const listWorkflowsInner$ = computed(async (get) => {
  const member = memberFromAuth(get(organizationAuthContext$));
  const rows = await get(listedWorkflows$);
  return {
    status: 200 as const,
    body: rows.map((row) => {
      return workflowSummary({ ...row, member });
    }),
  };
});
const listComposerWorkflowsInner$ = computed(async (get) => {
  const workflows = await get(listedWorkflows$);
  return {
    status: 200 as const,
    body: workflows.flatMap(({ workflow, shadowedBy }) => {
      // A private override shadows the public workflow of the same name, so
      // only the override is a command the composer can offer.
      return shadowedBy
        ? []
        : [
            {
              id: workflow.id,
              name: workflow.name,
              displayName: workflow.displayName,
              description: workflow.description,
            },
          ];
    }),
  };
});

export interface WorkflowCreationInput {
  readonly orgId: string;
  readonly member: WorkflowMember;
  readonly body: WorkflowCreateRequest;
  readonly recapTarget?: RecapDestination;
  readonly visibility: "public" | "private";
  /** Set only by the skill import, for the tool the skill came from. */
  readonly importSource?: WorkflowImportSource | null;
  readonly importSessionId?: string | null;
}

function workflowCreationRowValues(
  args: WorkflowCreationInput & { readonly workflowId: string },
  currentTime: Date,
) {
  const { body, member, visibility } = args;
  return {
    id: args.workflowId,
    orgId: args.orgId,
    name: body.name,
    visibility,
    instruction: body.instruction ?? null,
    recap: body.recap ?? null,
    ownerUserId: member.userId,
    displayName: body.displayName ?? null,
    description: body.description ?? null,
    importSource: args.importSource ?? null,
    importSessionId: args.importSessionId ?? null,
    createdBy: member.userId,
    updatedBy: member.userId,
    createdAt: currentTime,
    updatedAt: currentTime,
  };
}

const validateWorkflowCreation$ = command(
  async ({ set }, args: WorkflowCreationInput, signal: AbortSignal) => {
    return await set(
      requireWorkflowSlugAvailable$,
      {
        orgId: args.orgId,
        ownerUserId: args.member.userId,
        name: args.body.name,
        visibility: args.visibility,
      },
      signal,
    );
  },
);

interface PreparedWorkflowCreation
  extends WorkflowCreationInput, PreparedWorkflowAttachments {
  readonly workflowId: string;
  readonly contentBundle: ContentBundle;
}

/** Statement data only; execution and every write belong to the creation owner. */
function workflowCreationAdmissionPlan(args: PreparedWorkflowCreation) {
  const query = new QueryBuilder();
  const { body, member } = args;
  const slug = query.$with("creation_slug").as(
    query
      .select({ id: workflows.id })
      .from(workflows)
      .where(
        workflowSlugCondition({
          orgId: args.orgId,
          ownerUserId: member.userId,
          name: body.name,
          visibility: args.visibility,
        }),
      )
      .limit(1),
  );
  const thread = query.$with("creation_thread").as(
    query
      .select({ id: chatThreads.id })
      .from(chatThreads)
      .where(
        and(
          body.chatThreadId
            ? eq(chatThreads.id, body.chatThreadId)
            : sql`false`,
          eq(chatThreads.userId, member.userId),
          eq(chatThreads.orgId, args.orgId),
        ),
      )
      .limit(1)
      .for("update", { of: chatThreads }),
  );
  return { slug, thread };
}

interface WorkflowCreationOutcomeRow {
  readonly slugExists: boolean;
  readonly workflowId: string | null;
  readonly chatThreadId: string | null;
}

function workflowCreationOutcome(
  args: PreparedWorkflowCreation,
  result: WorkflowCreationOutcomeRow | undefined,
) {
  const { body } = args;
  if (!result) {
    throw new Error("Expected one workflow creation outcome");
  }
  if (result.slugExists) {
    return {
      kind: "error" as const,
      response: workflowSlugConflict(args.visibility, body.name),
    };
  }
  if (result.workflowId === null) {
    return {
      kind: "error" as const,
      response: conflict(
        "Workflow attachment preparation changed; retry creation",
      ),
    };
  }
  return {
    kind: "created" as const,
    workflow: { id: result.workflowId },
    chatThreadId: result.chatThreadId,
  };
}

function workflowCreationSource(
  args: PreparedWorkflowCreation,
  at: Date,
  published: SQL,
) {
  const v = workflowCreationRowValues(args, at);
  return new QueryBuilder()
    .select({
      id: sql`${sql.param(v.id, workflows.id)}`.mapWith(workflows.id).as("id"),
      orgId: sql`${sql.param(v.orgId, workflows.orgId)}`
        .mapWith(workflows.orgId)
        .as("org_id"),
      name: sql`${sql.param(v.name, workflows.name)}`
        .mapWith(workflows.name)
        .as("name"),
      visibility: sql`${sql.param(v.visibility, workflows.visibility)}`
        .mapWith(workflows.visibility)
        .as("visibility"),
      organizationRole: sql`'viewer'`
        .mapWith(workflows.organizationRole)
        .as("organization_role"),
      instruction: sql`${sql.param(v.instruction, workflows.instruction)}`
        .mapWith(nullableDriverValueDecoder(workflows.instruction))
        .as("instruction"),
      recap: sql`${sql.param(v.recap, workflows.recap)}`
        .mapWith(nullableDriverValueDecoder(workflows.recap))
        .as("recap"),
      attachments: sql`${sql.param(args.attachments, workflows.attachments)}`
        .mapWith(nullableDriverValueDecoder(workflows.attachments))
        .as("attachments"),
      contentBundle:
        sql`${sql.param(args.contentBundle, workflows.contentBundle)}`
          .mapWith(nullableDriverValueDecoder(workflows.contentBundle))
          .as("content_bundle"),
      ownerUserId: sql`${sql.param(v.ownerUserId, workflows.ownerUserId)}`
        .mapWith(workflows.ownerUserId)
        .as("owner_user_id"),
      displayName: sql`${sql.param(v.displayName, workflows.displayName)}`
        .mapWith(nullableDriverValueDecoder(workflows.displayName))
        .as("display_name"),
      description: sql`${sql.param(v.description, workflows.description)}`
        .mapWith(nullableDriverValueDecoder(workflows.description))
        .as("description"),
      archivedOfficialSnapshot: sql`NULL::jsonb`
        .mapWith(nullableDriverValueDecoder(workflows.archivedOfficialSnapshot))
        .as("archived_official_snapshot"),
      officialDefinitionName: sql`NULL`
        .mapWith(nullableDriverValueDecoder(workflows.officialDefinitionName))
        .as("official_definition_name"),
      importSource: sql`${sql.param(v.importSource, workflows.importSource)}`
        .mapWith(nullableDriverValueDecoder(workflows.importSource))
        .as("import_source"),
      importSessionId:
        sql`${sql.param(v.importSessionId, workflows.importSessionId)}`
          .mapWith(nullableDriverValueDecoder(workflows.importSessionId))
          .as("import_session_id"),
      createdBy: sql`${sql.param(v.createdBy, workflows.createdBy)}`
        .mapWith(workflows.createdBy)
        .as("created_by"),
      updatedBy: sql`${sql.param(v.updatedBy, workflows.updatedBy)}`
        .mapWith(workflows.updatedBy)
        .as("updated_by"),
      createdAt: sql`${sql.param(v.createdAt, workflows.createdAt)}`
        .mapWith(workflows.createdAt)
        .as("created_at"),
      updatedAt: sql`${sql.param(v.updatedAt, workflows.updatedAt)}`
        .mapWith(workflows.updatedAt)
        .as("updated_at"),
    })
    .from(published);
}

const commitPreparedWorkflow$ = command(
  async ({ set }, args: PreparedWorkflowCreation, signal: AbortSignal) => {
    const db = set(writeDb$);
    const { member } = args;
    const { slug, thread } = workflowCreationAdmissionPlan(args);
    const currentTime = nowDate();
    const candidate = db
      .$with("consumed_attachment_candidate", {})
      .as(consumeWorkflowAttachmentCandidateSql(args.cleanupJobId));
    const created = db.$with("created_workflow").as(
      db
        .insert(workflows)
        .select(
          workflowCreationSource(args, currentTime, sql`${candidate}`).where(
            and(
              notExists(db.select({ id: slug.id }).from(slug)),
              recapNotSent(args.recapTarget ?? null),
            ),
          ),
        )
        .returning({ id: workflows.id }),
    );
    const linked = db.$with("creation_link").as(
      db
        .insert(workflowUserAutomationThreads)
        .select(
          db
            .select({
              id: sql`gen_random_uuid()`
                .mapWith(workflowUserAutomationThreads.id)
                .as("id"),
              orgId:
                sql`${sql.param(args.orgId, workflowUserAutomationThreads.orgId)}`
                  .mapWith(workflowUserAutomationThreads.orgId)
                  .as("org_id"),
              userId:
                sql`${sql.param(member.userId, workflowUserAutomationThreads.userId)}`
                  .mapWith(workflowUserAutomationThreads.userId)
                  .as("user_id"),
              workflowId: created.id,
              chatThreadId: thread.id,
              createdAt:
                sql`${sql.param(currentTime, workflowUserAutomationThreads.createdAt)}`
                  .mapWith(workflowUserAutomationThreads.createdAt)
                  .as("created_at"),
              updatedAt:
                sql`${sql.param(currentTime, workflowUserAutomationThreads.updatedAt)}`
                  .mapWith(workflowUserAutomationThreads.updatedAt)
                  .as("updated_at"),
            })
            .from(created)
            .crossJoin(thread),
        )
        .returning({
          chatThreadId: workflowUserAutomationThreads.chatThreadId,
        }),
    );
    const restored = db
      .$with("restored_attachment_candidate", {})
      .as(
        restoreWorkflowAttachmentCandidateSql(
          args.cleanupJobId,
          sql`SELECT 1 FROM ${created}`,
        ),
      );
    signal.throwIfAborted();
    const [result] = await db
      .with(
        slug,
        thread,
        candidate,
        created,
        restored,
        linked,
        ...recapWriteCtes(
          db,
          args.recapTarget ?? null,
          sql`${created}`,
          workflowCreationRowValues(args, currentTime),
        ),
      )
      .select({
        slugExists: exists(db.select({ id: slug.id }).from(slug)).mapWith(
          pgBooleanDecoder,
        ),
        workflowId: created.id,
        chatThreadId: linked.chatThreadId,
      })
      .from(sql`(SELECT true) AS result`)
      .leftJoin(created, sql`true`)
      .leftJoin(linked, sql`true`);
    signal.throwIfAborted();
    return workflowCreationOutcome(args, result);
  },
);

const prepareAndCreateWorkflow$ = command(
  async ({ set }, args: WorkflowCreationInput, signal: AbortSignal) => {
    const workflowId = randomUUID();
    const prepared = await set(
      prepareWorkflowAttachments$,
      {
        orgId: args.orgId,
        workflowId,
        userId: args.member.userId,
        files: args.body.files ?? [],
      },
      signal,
    );
    const publicationPreparation = await settle(
      set(
        publishWorkflowContentBundle$,
        {
          orgId: args.orgId,
          workflowId,
          name: args.body.name,
          description: args.body.description ?? null,
          instruction: args.body.instruction ?? null,
          attachments: prepared.attachments,
          files: args.body.files ?? [],
        },
        signal,
      ),
      signal,
    );
    if (!publicationPreparation.ok) {
      if (args.importSource && args.body.files?.length) {
        throw new WorkflowAttachmentError(publicationPreparation.error);
      }
      throw publicationPreparation.error;
    }
    const contentBundle = publicationPreparation.value;
    const pendingPublication = set(
      commitPreparedWorkflow$,
      { ...args, workflowId, ...prepared, contentBundle },
      signal,
    );
    // Import observation follows the committed outcome even after request abort.
    if (args.importSource) {
      waitUntil(
        publishSkillImportAfterCommit(pendingPublication, {
          userId: args.member.userId,
          orgId: args.orgId,
          sessionId: args.importSessionId ?? null,
          provider: args.importSource,
        }),
      );
    }
    const publication = await settle(pendingPublication, signal);
    if (!publication.ok) {
      if (!isOrdinaryWorkflowNameConflict(publication.error, args.visibility)) {
        throw publication.error;
      }
      return {
        kind: "error" as const,
        response: workflowSlugConflict(args.visibility, args.body.name),
      };
    }
    signal.throwIfAborted();
    return publication.value;
  },
);
export interface WorkflowCreationFailure {
  readonly status: 403 | 404 | 409;
  readonly body: {
    readonly error: {
      readonly message: string;
      readonly code: string;
    };
  };
}
type WorkflowCreationOutcome =
  | {
      readonly kind: "created";
      readonly workflowId: string;
      readonly chatThreadId: string | null;
    }
  | {
      readonly kind: "error";
      readonly response: WorkflowCreationFailure;
    };

/**
 * Shared creation path for a validated workflow body: the built-in name guard,
 * workspace slug validation, volume preparation, and the publication
 * statement. Callers own request parsing, their own admission rules, and how
 * they render the created workflow.
 */
export const createWorkflowRecord$ = command(
  async (
    { set },
    args: WorkflowCreationInput,
    signal: AbortSignal,
  ): Promise<WorkflowCreationOutcome> => {
    if (BUILT_IN_SKILLS.includes(args.body.name)) {
      return {
        kind: "error",
        response: conflict(
          `Workflow name "${args.body.name}" conflicts with a built-in workflow`,
        ),
      };
    }
    const error = await set(validateWorkflowCreation$, args, signal);
    if (error) {
      return { kind: "error", response: error };
    }
    const inserted = await set(prepareAndCreateWorkflow$, args, signal);
    // Publication has committed. Notification, response or cancellation failures
    // from this point must leave the valid Workflow and its volume intact.
    signal.throwIfAborted();
    if (inserted.kind === "error") {
      return { kind: "error", response: inserted.response };
    }
    return {
      kind: "created",
      workflowId: inserted.workflow.id,
      chatThreadId: inserted.chatThreadId,
    };
  },
);

const createWorkflowInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const member = memberFromAuth(auth);
    const bodyResult = await get(createWorkflowBody$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    const { recap, recapTarget } = await set(
      prepareRecapWrite$,
      bodyResult.data,
      signal,
    );
    const inserted = await set(
      createWorkflowRecord$,
      {
        orgId: auth.orgId,
        member,
        body: { ...bodyResult.data, recap },
        recapTarget,
        visibility: bodyResult.data.visibility ?? "private",
      },
      signal,
    );
    if (inserted.kind === "error") {
      return inserted.response;
    }
    const visible = await set(
      loadVisibleWorkflowById$,
      {
        orgId: auth.orgId,
        member,
        workflowId: inserted.workflowId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!visible) {
      throw new Error(`Created workflow not found: ${inserted.workflowId}`);
    }
    const summary = workflowSummary({
      workflow: visible.workflow,
      member,
    });
    if (recapTarget) {
      await set(publishChatThreadMessageCreated$, recapTarget, signal);
    }
    await publishCreatedWorkflow(auth.userId, inserted.chatThreadId, signal);
    return { status: 201 as const, body: summary };
  },
);

const getWorkflowOwnerProfileInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(workflowsDetailContract.ownerProfile));
    const visible = await set(
      loadVisibleWorkflowById$,
      {
        orgId: auth.orgId,
        member: memberFromAuth(auth),
        workflowId: params.workflowId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!visible) {
      return workflowNotFound(params.workflowId);
    }
    set(setResHeader$, "Cache-Control", "no-store");
    const result = await settle(
      set(loadWorkflowOwnerProfile$, visible.workflow.ownerUserId, signal),
      signal,
    );
    if (!result.ok) {
      const rateLimit = clerkRateLimit(result.error);
      if (rateLimit) {
        set(setResHeader$, "Retry-After", String(rateLimit.retryAfterSeconds));
        return {
          status: 429 as const,
          body: {
            error: {
              code: "TOO_MANY_REQUESTS",
              message: "Workflow owner profile is temporarily rate limited",
            },
          },
        };
      }
      if (clerkReadUnavailable(result.error)) {
        return providerUnavailable(
          "Workflow owner profile is temporarily unavailable",
        );
      }
      throw result.error;
    }
    const profile = result.value;
    if (profile === undefined) {
      return providerUnavailable("Workflow owner profile lookup is busy");
    }
    return {
      status: 200 as const,
      body: profile ?? { displayName: null, imageUrl: null },
    };
  },
);

const getWorkflowDetailInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(workflowsDetailContract.get));
    const result = await set(
      workflowDetail$,
      {
        orgId: auth.orgId,
        member: memberFromAuth(auth),
        workflowId: params.workflowId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!result) {
      return workflowNotFound(params.workflowId);
    }
    return { status: 200 as const, body: result };
  },
);

const regenerateRecapInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const member = memberFromAuth(auth);
    const { workflowId } = get(
      pathParamsOf(workflowsDetailContract.regenerateRecap),
    );
    const body = await get(
      bodyResultOf(workflowsDetailContract.regenerateRecap),
    );
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    if (!(await get(workflowRecapEnabled$))) {
      return workflowNotFound(workflowId);
    }
    const visible = await set(
      loadVisibleWorkflowById$,
      { orgId: auth.orgId, member, workflowId },
      signal,
    );
    signal.throwIfAborted();
    if (!visible) {
      return workflowNotFound(workflowId);
    }
    if (
      visible.workflow.officialDefinitionName !== null ||
      !canEditWorkflow(visible.workflow, member)
    ) {
      return forbidden(
        "Only the owner or a shared editor can regenerate a workflow recap",
      );
    }
    const stale = "The workflow changed. Refresh and try again.";
    if (
      visible.workflow.updatedAt.toISOString() !== body.data.expectedUpdatedAt
    ) {
      return conflict(stale);
    }
    const result = await set(regenerateWorkflowRecap$, visible, signal);
    if (result.kind === "conflict") {
      return conflict(stale);
    }
    if (result.kind === "unavailable") {
      return providerUnavailable("Could not generate the recap. Try again.");
    }
    return { status: 200 as const, body: result.recap };
  },
);

const updateWorkflowInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const member = memberFromAuth(auth);
    const params = get(pathParamsOf(workflowsDetailContract.update));
    const bodyResult = await get(updateWorkflowBody$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }

    const visible = await set(
      loadVisibleWorkflowById$,
      {
        orgId: auth.orgId,
        member,
        workflowId: params.workflowId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!visible) {
      return workflowNotFound(params.workflowId);
    }
    if (visible.workflow.officialDefinitionName !== null) {
      return conflict(OFFICIAL_WORKFLOW_READ_ONLY_MESSAGE);
    }

    if (!canEditWorkflow(visible.workflow, member)) {
      return forbidden(
        "Only the workflow owner or a shared editor can update workflow",
      );
    }

    if (
      bodyResult.data.name !== undefined &&
      bodyResult.data.name !== visible.workflow.name
    ) {
      if (BUILT_IN_SKILLS.includes(bodyResult.data.name)) {
        return conflict(
          `Workflow name "${bodyResult.data.name}" conflicts with a built-in workflow`,
        );
      }

      const slugConflict = await set(
        requireWorkflowSlugAvailable$,
        {
          orgId: auth.orgId,
          ownerUserId: visible.workflow.ownerUserId,
          name: bodyResult.data.name,
          visibility: visible.workflow.visibility,
          excludeWorkflowId: visible.workflow.id,
        },
        signal,
      );
      signal.throwIfAborted();
      if (slugConflict) {
        return slugConflict;
      }
    }

    const { recap, recapTarget } = await set(
      prepareRecapWrite$,
      bodyResult.data,
      signal,
    );
    const update = await settle(
      set(
        updateWorkflow$,
        {
          workflow: visible.workflow,
          observedXmin: visible.observedXmin,
          body: { ...bodyResult.data, recap },
          recapTarget,
          updatedByUserId: auth.userId,
          member,
        },
        signal,
      ),
      signal,
    );
    if (!update.ok) {
      if (
        !isOrdinaryWorkflowNameConflict(
          update.error,
          visible.workflow.visibility,
        )
      ) {
        throw update.error;
      }
      return workflowSlugConflict(
        visible.workflow.visibility,
        bodyResult.data.name ?? visible.workflow.name,
      );
    }
    signal.throwIfAborted();
    if (!update.value) {
      return conflict("Workflow changed during update; retry the request");
    }

    const detail = await set(
      workflowDetail$,
      {
        orgId: auth.orgId,
        member,
        workflowId: params.workflowId,
        includeFileContents: false,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!detail) {
      return workflowNotFound(params.workflowId);
    }
    return { status: 200 as const, body: detail };
  },
);

const deleteWorkflowInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const member = memberFromAuth(auth);
    const params = get(pathParamsOf(workflowsDetailContract.delete));

    const visible = await set(
      loadVisibleWorkflowById$,
      {
        orgId: auth.orgId,
        member,
        workflowId: params.workflowId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!visible) {
      return workflowNotFound(params.workflowId);
    }
    if (visible.workflow.officialDefinitionName !== null) {
      return conflict(OFFICIAL_WORKFLOW_READ_ONLY_MESSAGE);
    }

    const permissionError = requireWorkflowPermission(
      visible.workflow,
      member,
      "delete workflow",
    );
    if (permissionError) {
      return permissionError;
    }

    const deleted = await set(
      deleteWorkflow$,
      { orgId: auth.orgId, workflowId: params.workflowId },
      signal,
    );
    signal.throwIfAborted();

    if (!deleted) {
      return workflowNotFound(params.workflowId);
    }

    return { status: 204 as const, body: undefined };
  },
);

async function prepareCopiedWebhooks(
  args: {
    readonly orgId: string;
    readonly userId: string;
  },
  source: WorkflowCopySource,
  signal: AbortSignal,
): Promise<ReadonlyMap<string, PreparedCopiedWebhook>> {
  const prepared = new Map<string, PreparedCopiedWebhook>();
  for (const automation of source.sourceAutomations) {
    if (
      automation.kind !== "event" ||
      automation.eventType !== "webhook-received"
    ) {
      continue;
    }
    const sourceWebhook = source.webhooks.find((webhook) => {
      return webhook.automationId === automation.id;
    });
    const token = mintWorkflowWebhookToken();
    let encryptedSecret: string;
    let secretLastFour: string;
    if (sourceWebhook) {
      encryptedSecret = sourceWebhook.encryptedSecret;
      secretLastFour = sourceWebhook.secretLastFour;
    } else {
      const secret = mintWorkflowWebhookSecret();
      encryptedSecret = await encryptWorkflowWebhookSecret(secret, args);
      secretLastFour = secret.slice(-4);
    }
    signal.throwIfAborted();
    const encryptedToken = await encryptWorkflowWebhookToken(token, args);
    signal.throwIfAborted();
    prepared.set(automation.id, {
      tokenHash: hashWorkflowWebhookToken(token),
      encryptedToken,
      encryptedSecret,
      secretLastFour,
    });
  }
  return prepared;
}

const prepareCopiedWorkflowContent$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly workflowId: string;
      readonly source: WorkflowCopySource;
    },
    signal: AbortSignal,
  ) => {
    const prepared = await set(
      prepareWorkflowAttachments$,
      {
        orgId: args.orgId,
        userId: args.userId,
        workflowId: args.workflowId,
        files: args.source.files,
      },
      signal,
    );
    const contentBundle = await set(
      publishWorkflowContentBundle$,
      {
        orgId: args.orgId,
        workflowId: args.workflowId,
        name: args.source.sourceWorkflow.name,
        description: args.source.sourceWorkflow.description,
        instruction: args.source.sourceWorkflow.instruction,
        attachments: prepared.attachments,
        files: args.source.files,
      },
      signal,
    );
    return { ...prepared, contentBundle };
  },
);

function copiedWorkflowResponse(
  visible: VisibleWorkflow | null,
  member: WorkflowMember,
  workflowId: string,
) {
  if (!visible) {
    throw new Error(`Copied workflow not found: ${workflowId}`);
  }
  return {
    status: 201 as const,
    body: workflowSummary({
      workflow: visible.workflow,
      member,
    }),
  };
}

interface CopiedWorkflowPublicationInput extends WorkflowCopyInput {
  readonly member: WorkflowMember;
  readonly inheritedAutonomyBudget: number | undefined;
  readonly currentTime: Date;
}

const publishCopiedWorkflow$ = command(
  async (
    { get, set },
    args: CopiedWorkflowPublicationInput,
    signal: AbortSignal,
  ) => {
    // Prepare with ordinary reads before KMS and object storage work. Concurrent
    // source changes may conflict; publication rechecks that exact source.
    const source = await set(readWorkflowCopySnapshot$, args, signal);
    signal.throwIfAborted();
    const preparedWebhooks = await prepareCopiedWebhooks(args, source, signal);
    const targetWorkflowId = randomUUID();
    const threadPreparation = source.sourceAutomations.some((row) => {
      return row.kind === "event";
    })
      ? await set(
          prepareWorkflowUserAutomationThread$,
          {
            orgId: args.orgId,
            userId: args.userId,
            workflowId: targetWorkflowId,
            workflowTitle:
              source.sourceWorkflow.displayName ?? source.sourceWorkflow.name,
          },
          signal,
        )
      : null;
    signal.throwIfAborted();
    return await (async () => {
      const content = await set(
        prepareCopiedWorkflowContent$,
        {
          orgId: args.orgId,
          workflowId: targetWorkflowId,
          userId: args.userId,
          source,
        },
        signal,
      );
      const publication = await settle(
        set(
          commitWorkflowCopy$,
          {
            orgId: args.orgId,
            userId: args.userId,
            targetWorkflowId,
            threadPreparation,
            currentTime: args.currentTime,
            inheritedAutonomyBudget: args.inheritedAutonomyBudget,
            source,
            preparedWebhooks,
            ...content,
          },
          signal,
        ),
        signal,
      );
      if (!publication.ok) {
        if (!isOrdinaryWorkflowNameConflict(publication.error, "private")) {
          throw publication.error;
        }
        // A rolled-back candidate remains durably queued for exact cleanup.
        return workflowSlugConflict("private", source.sourceWorkflow.name);
      }
      const copied = publication.value;
      if (copied.kind === "conflict") {
        return conflict(copied.message);
      }
      for (const connectorSlug of copied.accountConnectorSlugs) {
        await set(
          reconcileAccountBoundAutomationWatches$,
          { orgId: args.orgId, userId: args.userId, connectorSlug },
          signal,
        );
      }
      const [visible] = await get(db$)
        .select({
          workflow: workflows,
        })
        .from(workflows)
        .where(
          and(
            eq(workflows.orgId, args.orgId),
            eq(workflows.id, targetWorkflowId),
            visibleWorkflowCondition(args.member.userId),
          ),
        )
        .limit(1);
      signal.throwIfAborted();
      return copiedWorkflowResponse(
        visible ?? null,
        args.member,
        targetWorkflowId,
      );
    })();
  },
);
const copyWorkflowInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const member = memberFromAuth(auth);
    const params = get(pathParamsOf(workflowsDetailContract.copy));
    const bodyResult = await get(copyWorkflowBody$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }
    const db = get(db$);
    let inheritedAutonomyBudget: number | undefined;
    if (auth.tokenType === "agent") {
      const [run] = await db
        .select({ autonomyBudget: activeAgentRuns.autonomyBudget })
        .from(activeAgentRuns)
        .where(
          and(
            eq(activeAgentRuns.runId, auth.runId),
            eq(activeAgentRuns.orgId, auth.orgId),
            eq(activeAgentRuns.userId, auth.userId),
            isNotNull(activeAgentRuns.triggerSource),
          ),
        )
        .limit(1);
      signal.throwIfAborted();
      const sourceAutonomyBudget = run?.autonomyBudget ?? null;
      if (sourceAutonomyBudget === null) {
        return notFound("Source run not found");
      }
      const derived = childAutonomyBudget(sourceAutonomyBudget);
      if (derived.kind === "exhausted") {
        return autonomyBudgetExhausted();
      }
      inheritedAutonomyBudget = derived.autonomyBudget;
    }
    const [source] = await db.select().from(
      workflowCopyVisibleQuery({
        orgId: auth.orgId,
        userId: auth.userId,
        workflowId: params.workflowId,
      }),
    );
    signal.throwIfAborted();
    if (!source) {
      return workflowNotFound(params.workflowId);
    }
    const sourceWorkflow = source.workflow;
    const [slug] = await db.select().from(
      workflowCopySlugQuery({
        orgId: auth.orgId,
        userId: auth.userId,
        name: sourceWorkflow.name,
      }),
    );
    signal.throwIfAborted();
    const slugError = slug
      ? conflict(copySlugConflict(sourceWorkflow.name))
      : null;
    if (slugError) {
      return slugError;
    }
    const sourceFiles = await get(
      workflowAttachmentFiles({
        orgId: auth.orgId,
        workflowId: sourceWorkflow.id,
        attachments: sourceWorkflow.attachments,
      }),
    );
    signal.throwIfAborted();
    // A copy is a fork owned by the caller: a new private workflow under the
    // target workspace. User-scoped runtime configuration is cloned only for the
    // caller so copies do not leak another user's automations.
    return await set(
      publishCopiedWorkflow$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        member,
        sourceWorkflow,
        workflowXmin: source.observedXmin,
        sourceFiles,
        inheritedAutonomyBudget,
        currentTime: nowDate(),
      },
      signal,
    );
  },
);

function workflowSlashPrompt(workflow: Pick<WorkflowRow, "name">): string {
  return `/${workflow.name}`;
}

const prepareWorkflowChatThreadInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const member = memberFromAuth(auth);
    const params = get(pathParamsOf(workflowsDetailContract.chatThread));

    const visible = await set(
      loadVisibleWorkflowById$,
      {
        orgId: auth.orgId,
        member,
        workflowId: params.workflowId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!visible) {
      return workflowNotFound(params.workflowId);
    }
    const { workflow } = visible;
    if (workflow.officialDefinitionName !== null) {
      return conflict(OFFICIAL_WORKFLOW_READ_ONLY_MESSAGE);
    }

    const currentTime = nowDate();
    const chatThreadId = await set(
      ensureWorkflowUserAutomationThread$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        workflowId: workflow.id,
        workflowTitle: workflow.displayName ?? workflow.name,
        currentTime,
      },
      signal,
    );
    signal.throwIfAborted();

    return {
      status: 200 as const,
      body: {
        chatThreadId,
        prompt: `Help me refine workflow ID ${workflow.id}. Use this exact ID when viewing or editing its definition.`,
      },
    };
  },
);

const runWorkflowInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const member = memberFromAuth(auth);
  const params = get(pathParamsOf(workflowsDetailContract.run));

  const visible = await set(
    loadVisibleWorkflowById$,
    {
      orgId: auth.orgId,
      member,
      workflowId: params.workflowId,
    },
    signal,
  );
  signal.throwIfAborted();
  if (!visible) {
    return workflowNotFound(params.workflowId);
  }
  const { workflow } = visible;
  if (workflow.officialDefinitionName !== null) {
    return conflict(RETIRED_WORKFLOW_RUN_MESSAGE);
  }

  const currentTime = nowDate();
  const apiStartTime = currentTime.getTime();
  const timing = new ApiDispatchTimingCollector();
  const mappedChatThreadId = await (async () => {
    const startedAt = performance.now();
    return await (async () => {
      return await set(
        loadWorkflowUserAutomationThreadId$,
        {
          orgId: auth.orgId,
          userId: auth.userId,
          workflowId: workflow.id,
        },
        signal,
      );
    })().finally(() => {
      timing.recordDuration(
        "api_dispatch_pre_create_agent_workflow_slash_load_thread_mapping",
        "nested",
        performance.now() - startedAt,
        now(),
      );
    });
  })();
  signal.throwIfAborted();
  const chatThreadId =
    mappedChatThreadId ??
    (await (async () => {
      const startedAt = performance.now();
      return await (async () => {
        return await set(
          ensureWorkflowUserAutomationThread$,
          {
            orgId: auth.orgId,
            userId: auth.userId,
            workflowId: workflow.id,
            workflowTitle: workflow.displayName ?? workflow.name,
            currentTime,
          },
          signal,
        );
      })().finally(() => {
        timing.recordDuration(
          "api_dispatch_pre_create_agent_workflow_slash_ensure_thread",
          "nested",
          performance.now() - startedAt,
          now(),
        );
      });
    })());
  signal.throwIfAborted();

  // Invoking a workflow is exactly typing its slash command in chat.
  const prompt = workflowSlashPrompt(workflow);
  const body = {
    prompt,
    userMessage: createUserMessageDocument({ text: prompt }),
    hasTextContent: true,
    threadId: chatThreadId,
  };
  timing.recordElapsed(
    "api_dispatch_pre_create_agent_workflow_slash_prepare_normal_send",
    "nested",
    apiStartTime,
  );
  const result = await set(
    sendNormalEvent$,
    {
      auth,
      body,
      userId: auth.userId,
      orgId: auth.orgId,
      skipThreadSortTouch: true,
      getStartedWorkflowId: workflow.id,
    },
    signal,
  );
  signal.throwIfAborted();

  if (result.status !== 201) {
    return result;
  }

  return {
    status: 200 as const,
    body: { chatThreadId: result.body.threadId, runId: null },
  };
});

const loadWorkflowSharing$ = command(
  async ({ get }, workflowId: string, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const [workflow] = await get(db$)
      .select({
        ...workflowSummaryColumns(),
        orgId: workflows.orgId,
        organizationRole: workflows.organizationRole,
      })
      .from(workflows)
      .where(
        and(
          eq(workflows.orgId, auth.orgId),
          eq(workflows.id, workflowId),
          visibleWorkflowCondition(auth.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return workflow
      ? { workflow, member: memberFromAuth(auth) }
      : workflowNotFound(workflowId);
  },
);

type SharingChange =
  | { readonly action: "publish" | "demotion" }
  | {
      readonly action: "sharing update";
      readonly visibility: "organization" | "private";
      readonly organizationRole: "viewer" | "editor";
    };
const changeWorkflowSharing$ = command(
  async (
    { set },
    workflowId: string,
    change: SharingChange,
    signal: AbortSignal,
  ) => {
    const loaded = await set(loadWorkflowSharing$, workflowId, signal);
    signal.throwIfAborted();
    if ("status" in loaded) {
      return loaded;
    }
    const { workflow, member } = loaded;
    if (workflow.officialDefinitionName !== null) {
      return conflict(OFFICIAL_WORKFLOW_READ_ONLY_MESSAGE);
    }
    const denied = requireWorkflowPermission(
      workflow,
      member,
      {
        publish: "publish this workflow",
        demotion: "demote public workflows",
        "sharing update": "change workflow sharing",
      }[change.action],
    );
    if (denied) {
      return denied;
    }
    if (change.action === "publish" && workflow.visibility === "public") {
      return loaded;
    }
    const visibility =
      change.action === "publish" ||
      (change.action === "sharing update" &&
        change.visibility === "organization")
        ? "public"
        : "private";
    const organizationRole =
      change.action === "sharing update" && visibility === "public"
        ? change.organizationRole
        : "viewer";
    // Legacy demotion checks the private slug even if already private.
    if (change.action === "demotion" || workflow.visibility !== visibility) {
      const slugError = await set(
        requireWorkflowSlugAvailable$,
        {
          orgId: workflow.orgId,
          ownerUserId: workflow.ownerUserId,
          visibility,
          name: workflow.name,
          excludeWorkflowId:
            change.action === "demotion" ? undefined : workflow.id,
        },
        signal,
      );
      signal.throwIfAborted();
      if (slugError) {
        return slugError;
      }
    }
    const db = set(writeDb$);
    const visibilityChanged = await settle(
      db
        .update(workflows)
        .set({
          visibility,
          organizationRole,
          updatedBy: member.userId,
          updatedAt: nowDate(),
        })
        .where(
          and(
            eq(workflows.id, workflow.id),
            eq(workflows.orgId, workflow.orgId),
            eq(workflows.ownerUserId, workflow.ownerUserId),
            eq(workflows.visibility, workflow.visibility),
            eq(workflows.organizationRole, workflow.organizationRole),
            isNull(workflows.officialDefinitionName),
          ),
        )
        .returning({ id: workflows.id }),
      signal,
    );
    if (!visibilityChanged.ok) {
      if (
        !isOrdinaryWorkflowNameConflict(visibilityChanged.error, visibility)
      ) {
        throw visibilityChanged.error;
      }
      return workflowSlugConflict(visibility, workflow.name);
    }
    signal.throwIfAborted();

    if (visibilityChanged.value.length !== 1) {
      return conflict(
        `Workflow changed during ${change.action}; retry the request`,
      );
    }
    const updated: WorkflowSharingRow = {
      ...workflow,
      visibility,
      organizationRole,
    };
    return { workflow: updated, member };
  },
);
function workflowVisibilityRoute(action: "publish" | "demotion") {
  const params$ = pathParamsOf(
    action === "publish"
      ? workflowVisibilityContract.publish
      : workflowVisibilityContract.demote,
  );
  return command(async ({ get, set }, signal: AbortSignal) => {
    const result = await set(
      changeWorkflowSharing$,
      get(params$).workflowId,
      { action },
      signal,
    );
    signal.throwIfAborted();
    if ("status" in result) {
      return result;
    }
    return { status: 200 as const, body: workflowSummary(result) };
  });
}
const publishInner$ = workflowVisibilityRoute("publish");
const demoteInner$ = workflowVisibilityRoute("demotion");

function workflowAccess({
  workflow,
  member,
}: {
  workflow: WorkflowSharingRow;
  member: WorkflowMember;
}) {
  return {
    status: 200 as const,
    body: {
      visibility:
        workflow.visibility === "public"
          ? ("organization" as const)
          : ("private" as const),
      organizationRole: workflow.organizationRole,
      canEdit: canEditWorkflow(workflow, member),
      canManage: canManageWorkflow(workflow, member),
    },
  };
}

const getWorkflowAccessInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const { workflowId } = get(
      pathParamsOf(workflowVisibilityContract.getAccess),
    );
    set(setResHeader$, "Cache-Control", "private, no-store");
    const loaded = await set(loadWorkflowSharing$, workflowId, signal);
    return "status" in loaded ? loaded : workflowAccess(loaded);
  },
);

const updateWorkflowAccessBody$ = bodyResultOf(
  workflowVisibilityContract.updateAccess,
);
const updateWorkflowAccessInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const { workflowId } = get(
      pathParamsOf(workflowVisibilityContract.updateAccess),
    );
    const parsed = await get(updateWorkflowAccessBody$);
    signal.throwIfAborted();
    if (!parsed.ok) {
      return parsed.response;
    }
    set(setResHeader$, "Cache-Control", "private, no-store");
    const updated = await set(
      changeWorkflowSharing$,
      workflowId,
      { action: "sharing update", ...parsed.data },
      signal,
    );
    return "status" in updated ? updated : workflowAccess(updated);
  },
);

export const workflowsRoutes: readonly RouteEntry[] = [
  {
    route: workflowVisibilityContract.getAccess,
    handler: authRoute(workflowReadAuth, getWorkflowAccessInner$),
  },
  {
    route: workflowVisibilityContract.updateAccess,
    handler: authRoute(workflowWriteAuth, updateWorkflowAccessInner$),
  },
  {
    route: workflowsDetailContract.ownerProfile,
    handler: authRoute(workflowReadAuth, getWorkflowOwnerProfileInner$),
  },
  {
    route: workflowsCollectionContract.list,
    handler: authRoute(workflowReadAuth, listWorkflowsInner$),
  },
  // Registered before the `/:workflowId` routes so the static path wins.
  ...workflowRecencyRoutes,
  {
    route: workflowsCollectionContract.composer,
    handler: authRoute(workflowReadAuth, listComposerWorkflowsInner$),
  },
  {
    route: workflowsCollectionContract.create,
    handler: authRoute(workflowWriteAuth, createWorkflowInner$),
  },
  {
    route: workflowsDetailContract.get,
    handler: authRoute(workflowReadAuth, getWorkflowDetailInner$),
  },
  {
    route: workflowsDetailContract.regenerateRecap,
    handler: authRoute(workflowWriteAuth, regenerateRecapInner$),
  },
  {
    route: workflowsDetailContract.update,
    handler: authRoute(workflowWriteAuth, updateWorkflowInner$),
  },
  {
    route: workflowsDetailContract.delete,
    handler: authRoute(workflowWriteAuth, deleteWorkflowInner$),
  },
  {
    route: workflowsDetailContract.copy,
    handler: authRoute(workflowWriteAuth, copyWorkflowInner$),
  },
  {
    route: workflowsDetailContract.chatThread,
    handler: authRoute(workflowReadAuth, prepareWorkflowChatThreadInner$),
  },
  {
    route: workflowsDetailContract.run,
    handler: authRoute(workflowWriteAuth, runWorkflowInner$),
  },
  {
    route: workflowVisibilityContract.publish,
    handler: authRoute(workflowWriteAuth, publishInner$),
  },
  {
    route: workflowVisibilityContract.demote,
    handler: authRoute(workflowWriteAuth, demoteInner$),
  },
];
