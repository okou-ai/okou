import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { agentRuns } from "@okouai/db/runtime/agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatEventSequences } from "@okouai/db/schema/chat-event-sequence";
import { chatNetworkBodyCaptures } from "@okouai/db/schema/chat-network-body-capture";
import {
  memberMemories,
  memoryVersions,
} from "@okouai/db/schema/member-memory";
import { phoneUseDevices, phoneUseGrants } from "@okouai/db/schema/phone-use";
import { projects } from "@okouai/db/schema/project";
import { remoteDevices } from "@okouai/db/schema/remote-device";
import { systemStoragePresignedUrlCache } from "@okouai/db/runtime/system-storage-presigned-url-cache";
import { computed } from "ccstate";
import {
  and,
  asc,
  count,
  eq,
  exists,
  inArray,
  isNotNull,
  isNull,
  lt,
  ne,
  notExists,
  notInArray,
  or,
  sql,
  type SQL,
} from "drizzle-orm";
import { alias, QueryBuilder } from "drizzle-orm/pg-core";
import { performance } from "node:perf_hooks";
import {
  array,
  boolean,
  enum as zEnum,
  object,
  string,
  unknown as zUnknown,
  uuid,
  type infer as zInfer,
} from "zod";

import {
  withPgPoolAcquisitionCapture,
  withPgQueryExecutionCapture,
  type PgPoolAcquisitionCapture,
  type PgQueryExecutionCapture,
} from "../../lib/db-instrumentation";
import { pgInt8ToSafeIntegerSchema } from "../../lib/db-raw-rows";
import {
  nullableDriverValueDecoder,
  pgBooleanDecoder,
  zodDriverValueDecoder,
  zodEnumDriverValueDecoder,
} from "../../lib/db-structured-result";
import { db$, type ReadonlyDb } from "../external/db";
import type { AgentRunContextSignals } from "./agent-run-context.signals";
import {
  canonicalChatEventUserMessage,
  canonicalChatInputModelSelection,
} from "./canonical-chat-event-read.service";
import { queuedThreadInputCondition } from "./chat-queued-event.service";
import { runOwnedChatEventCondition } from "./chat-event-type.service";
import { visibleChatEventCondition } from "./chat-event-visibility.service";
import {
  contextJsonProjection,
  contextJsonRows,
  contextProjectionSchema,
} from "./context-rowset";
import {
  pickedThreadColumns,
  type EnqueuedChatInputFacts,
  type ProjectReferenceRow,
} from "./chat-run-preparation-facts";
import { platformTaskThreadCondition } from "./platform-task-thread.service";
import {
  memberMemoryArchiveCondition,
  memberMemoryHeadFields,
  memberMemoryOwnerCondition,
  memberMemoryRevisionCondition,
} from "./member-memory-head.service";
import type { PickedThreadInputEvent } from "./thread-run-prompt/types";

/** The final publication can check a finite limit without reading a row back. */
export function chatRunBelowCapacity(orgId: string, capacity: number) {
  return notExists(
    new QueryBuilder()
      .select({ runId: activeAgentRuns.runId })
      .from(activeAgentRuns)
      .where(eq(activeAgentRuns.orgId, orgId))
      .offset(capacity - 1)
      .limit(1),
  );
}

function buildPreparationTables(
  claim: { readonly orgId: string; readonly chatThreadId: string },
  capacity: number,
  requestInput: EnqueuedChatInputFacts | undefined,
) {
  const requestInputId = requestInput?.id;
  const builder = new QueryBuilder();
  const occupancy = builder.$with("preparation_occupancy").as(
    builder
      .select({ activeCount: count().as("active_count") })
      .from(activeAgentRuns)
      // An unlimited context needs no active-table scan. The aggregate still
      // supplies the single envelope row when this predicate is constant false.
      .where(
        capacity === 0 ? sql`false` : eq(activeAgentRuns.orgId, claim.orgId),
      ),
  );
  // This request already validated and committed its canonical input facts.
  // Other FIFO heads still read and strictly decode their stored payload.
  const payload =
    requestInputId === undefined
      ? chatEvents.payload
      : sql`CASE WHEN ${eq(chatEvents.id, requestInputId)} THEN NULL
          ELSE ${chatEvents.payload} END`;
  const modelSelection =
    requestInputId === undefined
      ? chatEvents.modelSelection
      : sql`CASE WHEN ${eq(chatEvents.id, requestInputId)} THEN NULL
          ELSE ${chatEvents.modelSelection} END`;
  const requiredOfficialWorkflowIds =
    requestInputId === undefined
      ? chatEvents.requiredOfficialWorkflowIds
      : sql`CASE WHEN ${eq(chatEvents.id, requestInputId)} THEN NULL
          ELSE ${chatEvents.requiredOfficialWorkflowIds} END`;
  const head = builder.$with("preparation_head").as(
    builder
      .select({
        id: chatEvents.id,
        chatThreadId: chatEvents.chatThreadId,
        createdAt: chatEvents.createdAt,
        eventType: chatEvents.eventType,
        contextType: chatEvents.contextType,
        contextId: chatEvents.contextId,
        userMessage: canonicalChatEventUserMessage(payload).as("user_message"),
        requiredOfficialWorkflowIds: sql`${requiredOfficialWorkflowIds}`
          .mapWith(
            nullableDriverValueDecoder(chatEvents.requiredOfficialWorkflowIds),
          )
          .as("required_official_workflow_ids"),
        modelSelection:
          canonicalChatInputModelSelection(modelSelection).as(
            "model_selection",
          ),
        autonomyBudget: sql`${chatEvents.autonomyBudget}`
          .mapWith(nullableDriverValueDecoder(chatEvents.autonomyBudget))
          .as("event_autonomy_budget"),
        sourceAutonomyBudget: sql`${agentRuns.autonomyBudget}`
          .mapWith(nullableDriverValueDecoder(agentRuns.autonomyBudget))
          .as("source_autonomy_budget"),
      })
      .from(chatEvents)
      .leftJoin(
        agentRuns,
        and(
          eq(chatEvents.contextType, "agent_run"),
          eq(agentRuns.id, chatEvents.contextId),
          requestInput?.sourceAutonomyBudget === undefined
            ? undefined
            : ne(chatEvents.id, requestInput.id),
        ),
      )
      .where(queuedThreadInputCondition(claim.chatThreadId))
      .orderBy(asc(chatEvents.seqId))
      .limit(1),
  );
  return { occupancy, head };
}

function pickedPromptColumns(
  head: ReturnType<typeof buildPreparationTables>["head"],
  hasCapacity: SQL,
  owner: Parameters<typeof platformTaskThreadCondition>[0],
  requestInput?: EnqueuedChatInputFacts,
) {
  // These policies apply only to prompts with capacity to launch.
  const hasPromptCapacity = and(
    hasCapacity,
    eq(head.eventType, "input.prompt"),
  );
  const storedCapture = exists(
    new QueryBuilder()
      .select({ id: chatNetworkBodyCaptures.chatEventId })
      .from(chatNetworkBodyCaptures)
      .where(eq(chatNetworkBodyCaptures.chatEventId, head.id)),
  );
  const capture = requestInput
    ? sql`CASE WHEN ${eq(head.id, requestInput.id)}
        THEN ${requestInput.captureNetworkBodies} ELSE ${storedCapture} END`
    : storedCapture;
  return {
    promptHistory: pickedPromptHistory(head, hasCapacity),
    isPlatformTaskThread:
      sql`CASE WHEN ${hasPromptCapacity} THEN ${platformTaskThreadCondition(owner)}
        ELSE false END`.mapWith(pgBooleanDecoder),
    captureNetworkBodies:
      sql`CASE WHEN ${hasPromptCapacity} THEN ${capture} ELSE false END`.mapWith(
        pgBooleanDecoder,
      ),
  };
}

const promptHistorySchema = zEnum([
  "completed_predecessor",
  "no_run_events",
  "read",
]);

const predecessorImageModelSchema = object({
  selectedImageModel: string().nullable(),
});

function predecessorImageModelSql() {
  const predecessor = new QueryBuilder()
    .select({
      imageModel: contextJsonProjection({
        selectedImageModel: agentRuns.selectedImageModel,
      }),
    })
    .from(agentRuns)
    .where(
      and(
        eq(agentRuns.id, chatThreads.frameworkSessionRunId),
        eq(agentRuns.orgId, chatThreads.orgId),
        eq(agentRuns.userId, chatThreads.userId),
        eq(agentRuns.chatThreadId, chatThreads.id),
      ),
    );
  return sql`CASE WHEN ${eq(chatThreads.framework, "codex")} THEN (${predecessor}) END`.mapWith(
    nullableDriverValueDecoder(
      zodDriverValueDecoder(predecessorImageModelSchema),
    ),
  );
}

function threadPromptHistorySql() {
  const query = new QueryBuilder();
  const predecessor = exists(
    query
      .select({ id: agentRuns.id })
      .from(agentRuns)
      .where(
        and(
          eq(agentRuns.id, chatThreads.frameworkSessionRunId),
          eq(agentRuns.chatThreadId, chatThreads.id),
          eq(agentRuns.userId, chatThreads.userId),
          eq(agentRuns.status, "completed"),
          exists(
            query
              .select({ id: chatEvents.id })
              .from(chatEvents)
              .where(
                and(
                  eq(chatEvents.chatThreadId, agentRuns.chatThreadId),
                  eq(chatEvents.runId, agentRuns.id),
                  runOwnedChatEventCondition(),
                  visibleChatEventCondition(),
                ),
              ),
          ),
        ),
      ),
  );
  // Incomplete recovery needs an event in this Chat that can anchor a Run.
  // Leave visibility and status checks to recovery when such an event exists.
  const hasRunEvents = exists(
    query
      .select({ id: chatEvents.id })
      .from(chatEvents)
      .where(
        and(
          eq(chatEvents.chatThreadId, chatThreads.id),
          isNotNull(chatEvents.runId),
          runOwnedChatEventCondition(),
        ),
      ),
  );
  return sql`CASE
    WHEN ${isNotNull(chatThreads.frameworkSessionRunId)} AND ${predecessor}
      THEN 'completed_predecessor'
    WHEN NOT ${hasRunEvents} THEN 'no_run_events'
    ELSE 'read'
  END`;
}

function pickedPromptHistory(
  head: ReturnType<typeof buildPreparationTables>["head"],
  hasCapacity: SQL,
) {
  return sql`CASE WHEN ${hasCapacity}
    AND ${inArray(head.contextType, ["web", "agent_run"])}
    THEN ${threadPromptHistorySql()}
    ELSE 'read' END`.mapWith(zodEnumDriverValueDecoder(promptHistorySchema));
}

function pickedPhoneUseGrant(hasCapacity: SQL) {
  return new QueryBuilder()
    .select({ deviceId: phoneUseGrants.deviceId, grantId: phoneUseGrants.id })
    .from(phoneUseGrants)
    .innerJoin(
      phoneUseDevices,
      and(
        eq(phoneUseDevices.id, phoneUseGrants.deviceId),
        eq(phoneUseDevices.orgId, phoneUseGrants.orgId),
        eq(phoneUseDevices.userId, phoneUseGrants.userId),
        eq(phoneUseDevices.generation, phoneUseGrants.deviceGeneration),
      ),
    )
    .where(
      and(
        hasCapacity,
        eq(phoneUseGrants.orgId, chatThreads.orgId),
        eq(phoneUseGrants.userId, chatThreads.userId),
        eq(phoneUseGrants.threadId, chatThreads.id),
      ),
    )
    .as("preparation_phone_use_grant");
}

function pickedProjectJoin(
  head: ReturnType<typeof buildPreparationTables>["head"],
  hasCapacity: SQL,
  requestInput: EnqueuedChatInputFacts | undefined,
) {
  const uncaptured = currentProjectNotCaptured(requestInput?.projectReferences);
  const needsCurrentProject =
    requestInput && uncaptured
      ? or(ne(head.id, requestInput.id), uncaptured)
      : undefined;
  return and(
    hasCapacity,
    inArray(head.contextType, ["web", "agent_run"]),
    currentProjectOwner(),
    needsCurrentProject,
  );
}

function currentProjectNotCaptured(
  references: EnqueuedChatInputFacts["projectReferences"],
) {
  return references?.length
    ? notInArray(
        chatThreads.projectId,
        references.map(({ id }) => {
          return id;
        }),
      )
    : undefined;
}

function currentProjectOwner(needed?: SQL) {
  return and(
    eq(projects.id, chatThreads.projectId),
    eq(projects.userId, chatThreads.userId),
    eq(projects.orgId, chatThreads.orgId),
    needed,
  );
}

const computerUseHostGrantColumns = Object.freeze({
  hostId: computerUseHosts.id,
  displayName: computerUseHosts.displayName,
});

function computerUseHostGrantJoin(needed?: SQL) {
  return and(
    needed,
    eq(computerUseHosts.id, chatThreads.computerUseHostId),
    eq(computerUseHosts.orgId, chatThreads.orgId),
    eq(computerUseHosts.userId, chatThreads.userId),
    isNull(computerUseHosts.revokedAt),
  );
}

const workspaceHost = alias(computerUseHosts, "workspace_host");
const workspaceDevice = alias(remoteDevices, "workspace_device");

const threadWorkspaceHostColumns = Object.freeze({
  connectionId: workspaceHost.id,
});

const threadWorkspaceDeviceColumns = Object.freeze({
  deviceId: workspaceDevice.id,
  computerName: workspaceDevice.displayName,
});

function threadWorkspaceHostJoin(needed?: SQL) {
  return and(
    needed,
    isNotNull(chatThreads.workspacePath),
    eq(workspaceHost.id, chatThreads.workspaceConnectionId),
    eq(workspaceHost.orgId, chatThreads.orgId),
    eq(workspaceHost.userId, chatThreads.userId),
    isNull(workspaceHost.revokedAt),
  );
}

function threadWorkspaceDeviceJoin(needed?: SQL) {
  return and(
    needed,
    eq(workspaceDevice.id, workspaceHost.remoteDeviceId),
    eq(workspaceDevice.orgId, workspaceHost.orgId),
    eq(workspaceDevice.userId, workspaceHost.userId),
  );
}

const currentProjectColumns = Object.freeze({
  id: projects.id,
  name: projects.name,
});
const threadTitled =
  sql`CASE WHEN ${isNotNull(chatThreads.title)} THEN true ELSE ${isNotNull(chatThreads.renamedAt)} END`.mapWith(
    pgBooleanDecoder,
  );

function pickedProjectFacts(
  projectId: string | null,
  current: ProjectReferenceRow | null,
  capturedReferences: readonly ProjectReferenceRow[],
  owned: EnqueuedChatInputFacts | undefined,
) {
  const references = owned?.projectReferences;
  return {
    currentProject:
      references?.find(({ id }) => {
        return id === projectId;
      }) ?? current,
    projectReferences: references ?? capturedReferences,
  };
}

const projectReferenceRowsDecoder = zodDriverValueDecoder(
  array(object({ id: uuid(), name: string() })),
);

function pickedProjectReferences(
  head: ReturnType<typeof buildPreparationTables>["head"],
  hasCapacity: SQL,
) {
  const referenced = alias(projects, "referenced_project");
  // Stored documents also carry Project links inside feedback notes.
  const referenceIds = sql`jsonb_path_query_array(${head.userMessage},
    '$.parts[*] ? (@.type == "project").projectId')
    || jsonb_path_query_array(${head.userMessage},
    '$.parts[*] ? (@.type == "feedback").note[*] ? (@.type == "project").projectId')`;
  const rows = new QueryBuilder()
    .select({
      payload:
        sql`jsonb_build_object('id', ${referenced.id}, 'name', ${referenced.name})`
          .mapWith(zodDriverValueDecoder(zUnknown()))
          .as("payload"),
    })
    .from(referenced)
    .where(
      and(
        eq(referenced.orgId, chatThreads.orgId),
        eq(referenced.userId, chatThreads.userId),
        sql`${referenced.id} IS DISTINCT FROM ${chatThreads.projectId}`,
        inArray(
          referenced.id,
          sql`(SELECT CASE WHEN pg_input_is_valid(project_id, 'uuid')
            THEN project_id::uuid END
            FROM jsonb_array_elements_text(${referenceIds}) AS ids(project_id))`,
        ),
      ),
    );
  // The head's payload is NULL when this request already owns its references.
  return sql`CASE WHEN ${hasCapacity}
    AND ${inArray(head.contextType, ["web", "agent_run"])}
    AND ${isNotNull(head.userMessage)}
    THEN ${contextJsonRows(rows)} ELSE '[]'::jsonb END`.mapWith(
    projectReferenceRowsDecoder,
  );
}

function preparationSnapshotQuery(
  db: ReadonlyDb,
  claim: { readonly orgId: string; readonly chatThreadId: string },
  owner: Pick<AgentRunContextSignals, "orgId" | "userId">,
  capacity: number,
  requestInput?: EnqueuedChatInputFacts,
) {
  const { occupancy, head } = buildPreparationTables(
    claim,
    capacity,
    requestInput,
  );
  const hasCapacity =
    capacity === 0 ? sql`true` : lt(occupancy.activeCount, capacity);
  const phoneGrant = pickedPhoneUseGrant(hasCapacity);
  const { chatThreadId, ...headFields } = head._.selectedFields;
  return db
    .with(occupancy, head)
    .select({
      hasCapacity: sql`${hasCapacity}`.mapWith(pgBooleanDecoder),
      threadHasActiveRun: exists(
        new QueryBuilder()
          .select({ runId: activeAgentRuns.runId })
          .from(activeAgentRuns)
          .where(eq(activeAgentRuns.chatThreadId, claim.chatThreadId)),
      ).mapWith(pgBooleanDecoder),
      memory: memberMemoryHeadFields.memory,
      revision: memberMemoryHeadFields.revision,
      archiveCache: memberMemoryHeadFields.archiveCache,
      thread: pickedThreadColumns,
      predecessorImageModel: predecessorImageModelSql(),
      titled: threadTitled,
      computerUseHostGrant: computerUseHostGrantColumns,
      threadWorkspaceHost: threadWorkspaceHostColumns,
      threadWorkspaceDevice: threadWorkspaceDeviceColumns,
      threadWorkspacePath: chatThreads.workspacePath,
      phoneUseGrant: {
        deviceId: phoneGrant.deviceId,
        grantId: phoneGrant.grantId,
      },
      currentProject: currentProjectColumns,
      projectReferences: pickedProjectReferences(head, hasCapacity),
      head: headFields,
      ...pickedPromptColumns(
        head,
        hasCapacity,
        {
          threadId: claim.chatThreadId,
          orgId: claim.orgId,
          userId: owner.userId,
        },
        requestInput,
      ),
    })
    .from(occupancy)
    .leftJoin(head, sql`true`)
    .leftJoin(
      chatThreads,
      and(
        eq(chatThreads.id, chatThreadId),
        eq(chatThreads.userId, owner.userId),
        eq(chatThreads.orgId, owner.orgId),
      ),
    )
    .leftJoin(computerUseHosts, computerUseHostGrantJoin(hasCapacity))
    .leftJoin(workspaceHost, threadWorkspaceHostJoin(hasCapacity))
    .leftJoin(workspaceDevice, threadWorkspaceDeviceJoin(hasCapacity))
    .leftJoinLateral(phoneGrant, sql`true`)
    .leftJoin(projects, pickedProjectJoin(head, hasCapacity, requestInput))
    .leftJoin(
      memberMemories,
      and(
        isNotNull(chatThreads.id),
        hasCapacity,
        memberMemoryOwnerCondition(owner),
      ),
    )
    .leftJoin(memoryVersions, memberMemoryRevisionCondition)
    .leftJoin(systemStoragePresignedUrlCache, memberMemoryArchiveCondition());
}

function materializePreparationSnapshot(
  row: Awaited<ReturnType<typeof preparationSnapshotQuery>>[number],
  chatThreadId: string,
  userId: string,
  requestInput?: EnqueuedChatInputFacts,
) {
  const snapshot = {
    hasCapacity: row.hasCapacity,
    threadHasActiveRun: row.threadHasActiveRun,
    memoryHead: {
      memory: row.memory,
      revision: row.revision,
      archiveCache: row.archiveCache,
    },
  };
  const { thread: joinedThread, head: picked, promptHistory } = row;
  if (!joinedThread || !picked) {
    return { ...snapshot, pickedEvent: null };
  }
  const thread = {
    ...joinedThread,
    // A published lease can retain the casing of the client-supplied UUID.
    id: chatThreadId.toLowerCase(),
    userId,
    titled: row.titled,
    predecessorImageModel: row.predecessorImageModel,
  };
  // Only this request's actual FIFO head may use its canonical input facts.
  const owned = requestInput?.id === picked.id ? requestInput : undefined;
  const pickedEvent: PickedThreadInputEvent = {
    ...picked,
    chatThreadId: thread.id,
    sourceAutonomyBudget:
      owned?.sourceAutonomyBudget ?? picked.sourceAutonomyBudget,
    autonomyBudget: owned
      ? (owned.sourceAutonomyBudget ?? null)
      : picked.autonomyBudget,
    userMessage: owned ? owned.userMessage : picked.userMessage,
    modelSelection: owned ? owned.modelSelection : picked.modelSelection,
    requiredOfficialWorkflowIds: owned
      ? (owned.requiredOfficialWorkflowIds ?? null)
      : picked.requiredOfficialWorkflowIds,
    userId: thread.userId,
    thread,
    preparation: {
      promptHistory,
      isPlatformTaskThread: row.isPlatformTaskThread,
      captureNetworkBodies: row.captureNetworkBodies,
      computerUseHostGrant: row.computerUseHostGrant,
      threadWorkspace:
        row.threadWorkspaceHost &&
        row.threadWorkspaceDevice &&
        row.threadWorkspacePath !== null
          ? {
              ...row.threadWorkspaceHost,
              ...row.threadWorkspaceDevice,
              path: row.threadWorkspacePath,
            }
          : null,
      phoneUseGrant: row.phoneUseGrant,
      ...pickedProjectFacts(
        thread.projectId,
        row.currentProject,
        row.projectReferences,
        owned,
      ),
    },
  };
  return { ...snapshot, pickedEvent };
}

const memoryRevisionColumns = Object.freeze({
  versionId: memberMemoryHeadFields.revision.versionId,
  s3Key: memberMemoryHeadFields.revision.s3Key,
  archiveSize: memberMemoryHeadFields.revision.archiveSize,
});

export const enqueuedChatPreparationSchema = object({
  activeCount: pgInt8ToSafeIntegerSchema,
  thread: contextProjectionSchema(pickedThreadColumns),
  predecessorImageModel: predecessorImageModelSchema.nullable(),
  titled: boolean(),
  promptHistory: promptHistorySchema,
  isPlatformTaskThread: boolean(),
  computerUseHostGrant: contextProjectionSchema(
    computerUseHostGrantColumns,
  ).nullable(),
  threadWorkspaceHost: contextProjectionSchema(
    threadWorkspaceHostColumns,
  ).nullable(),
  threadWorkspaceDevice: contextProjectionSchema(
    threadWorkspaceDeviceColumns,
  ).nullable(),
  threadWorkspacePath: string().nullable(),
  phoneUseGrant: object({ deviceId: uuid(), grantId: uuid() }).nullable(),
  currentProject: contextProjectionSchema(currentProjectColumns).nullable(),
  memory: object({ storageId: uuid(), hasHead: boolean() }).nullable(),
  revision: contextProjectionSchema(memoryRevisionColumns)
    .and(object({ isEmpty: boolean() }))
    .nullable(),
  archiveCache: contextProjectionSchema(
    memberMemoryHeadFields.archiveCache,
  ).nullable(),
});

/** Scalar read owned by normal input publication, whose CTEs share one snapshot. */
export function enqueuedChatPreparationSql(
  input: EnqueuedChatInputFacts,
  claimId: string,
) {
  const query = new QueryBuilder();
  const activeCount = query
    .select({ count: count() })
    .from(activeAgentRuns)
    .where(eq(activeAgentRuns.orgId, input.orgId));
  const activeRun = query
    .select({ runId: activeAgentRuns.runId })
    .from(activeAgentRuns)
    .where(eq(activeAgentRuns.chatThreadId, input.chatThreadId));
  const earlierQueuedInputs = query
    .select({ id: chatEvents.id })
    .from(chatEvents)
    .where(queuedThreadInputCondition(input.chatThreadId));
  const snapshotLastSeqId = query
    .select({ lastSeqId: chatEventSequences.lastSeqId })
    .from(chatEventSequences)
    .where(eq(chatEventSequences.chatThreadId, input.chatThreadId));
  const phoneGrant = pickedPhoneUseGrant(sql`true`);
  const { memory, revision, archiveCache } = memberMemoryHeadFields;
  const facts = query
    .select({
      preparation: sql`jsonb_build_object(
        'activeCount', (${activeCount})::text,
        'thread', ${contextJsonProjection(pickedThreadColumns)},
        'predecessorImageModel', ${predecessorImageModelSql()},
        'titled', ${threadTitled},
        'promptHistory', ${threadPromptHistorySql()},
        'isPlatformTaskThread', ${platformTaskThreadCondition({
          ...input,
          threadId: input.chatThreadId,
        })},
        'computerUseHostGrant', CASE WHEN ${isNotNull(computerUseHosts.id)} THEN
          ${contextJsonProjection(computerUseHostGrantColumns)} END,
        'threadWorkspaceHost', CASE WHEN ${isNotNull(workspaceHost.id)} THEN
          ${contextJsonProjection(threadWorkspaceHostColumns)} END,
        'threadWorkspaceDevice', CASE WHEN ${isNotNull(workspaceDevice.id)} THEN
          ${contextJsonProjection(threadWorkspaceDeviceColumns)} END,
        'threadWorkspacePath', ${chatThreads.workspacePath},
        'phoneUseGrant', CASE WHEN ${isNotNull(phoneGrant.grantId)} THEN
          jsonb_build_object('deviceId', ${phoneGrant.deviceId}, 'grantId', ${phoneGrant.grantId}) END,
        'currentProject', CASE WHEN ${isNotNull(projects.id)} THEN ${contextJsonProjection(currentProjectColumns)} END,
        'memory', CASE WHEN ${isNotNull(memory.storageId)} THEN jsonb_build_object(
          'storageId', ${memory.storageId}, 'hasHead', ${memory.hasHead}) END,
        'revision', CASE WHEN ${isNotNull(revision.versionId)} THEN
          ${contextJsonProjection(memoryRevisionColumns)} || jsonb_build_object('isEmpty', ${revision.isEmpty}) END,
        'archiveCache', CASE WHEN ${isNotNull(archiveCache.cacheKey)} THEN
          ${contextJsonProjection(archiveCache)} END
      )`.mapWith(zodDriverValueDecoder(enqueuedChatPreparationSchema)),
    })
    .from(chatThreads)
    .leftJoin(computerUseHosts, computerUseHostGrantJoin())
    .leftJoin(workspaceHost, threadWorkspaceHostJoin())
    .leftJoin(workspaceDevice, threadWorkspaceDeviceJoin())
    .leftJoinLateral(phoneGrant, sql`true`)
    .leftJoin(
      projects,
      currentProjectOwner(currentProjectNotCaptured(input.projectReferences)),
    )
    .leftJoin(memberMemories, memberMemoryOwnerCondition(input))
    .leftJoin(memoryVersions, memberMemoryRevisionCondition)
    .leftJoin(systemStoragePresignedUrlCache, memberMemoryArchiveCondition())
    .where(
      and(
        eq(chatThreads.id, input.chatThreadId),
        eq(chatThreads.orgId, input.orgId),
        eq(chatThreads.userId, input.userId),
        notExists(activeRun),
        notExists(earlierQueuedInputs),
      ),
    );
  // The sequence reservation observes concurrent appends even when this
  // statement's snapshot cannot see them. Winning the idle lease and matching
  // snapshot last_seq_id + 1 proves no concurrent append or earlier head was
  // hidden by that snapshot.
  return sql`CASE WHEN (SELECT claim_id FROM normal_send_queue) = ${claimId}::uuid
    AND COALESCE((${snapshotLastSeqId}), 0) + 1 = (SELECT seq_id FROM inserted)
    THEN (${facts}) END`;
}

export type EnqueuedChatPreparation = ReturnType<
  typeof materializeEnqueuedChatPreparation
>;

export function materializeEnqueuedChatPreparation(
  row: zInfer<typeof enqueuedChatPreparationSchema>,
  input: EnqueuedChatInputFacts,
  event: {
    readonly contextType: "web" | "agent_run";
    readonly contextId: string | null;
    readonly createdAt: Date;
  },
) {
  const { activeCount, ...facts } = row;
  return {
    activeCount,
    snapshot: materializePreparationSnapshot(
      {
        ...facts,
        hasCapacity: true,
        threadHasActiveRun: false,
        head: {
          ...event,
          id: input.id,
          eventType: "input.prompt",
          autonomyBudget: input.sourceAutonomyBudget ?? null,
          sourceAutonomyBudget: null,
          userMessage: null,
          modelSelection: null,
          requiredOfficialWorkflowIds: null,
        },
        captureNetworkBodies: input.captureNetworkBodies,
        projectReferences: [],
      },
      input.chatThreadId,
      input.userId,
      input,
    ),
  };
}

/** Capture availability and launch facts for the actual FIFO head together. */
export function createChatRunPreparationSnapshot(
  claim: { readonly orgId: string; readonly chatThreadId: string },
  bootstrap: AgentRunContextSignals,
  requestInput?: EnqueuedChatInputFacts,
  enqueued?: EnqueuedChatPreparation,
) {
  return computed(async (get) => {
    const startedAt = performance.now();
    // The identity context supplies the limit for either occupancy snapshot.
    const capacity = await get(bootstrap.concurrencyCapacity$);
    const capacityReadyAt = performance.now();
    if (
      enqueued &&
      requestInput &&
      enqueued.snapshot.pickedEvent?.id === requestInput.id &&
      (capacity === 0 || enqueued.activeCount < capacity)
    ) {
      return {
        ...enqueued.snapshot,
        enqueueCapacityLimit: capacity === 0 ? null : capacity,
        timing: {
          snapshot_source: "enqueue_receipt",
          capacity_ready_ms: capacityReadyAt - startedAt,
          db_pool_acquire_count: 0,
          db_client_call_count: 0,
        },
      };
    }
    const database = get(db$);
    const pool: PgPoolAcquisitionCapture = { acquisitions: [] };
    const client: PgQueryExecutionCapture = { executions: [] };
    const [row] = await withPgPoolAcquisitionCapture(pool, () => {
      return withPgQueryExecutionCapture(client, async () => {
        return await preparationSnapshotQuery(
          database,
          claim,
          bootstrap,
          capacity,
          requestInput,
        );
      });
    });
    if (!row) {
      throw new Error("Chat preparation occupancy returned no row");
    }
    const snapshot = materializePreparationSnapshot(
      row,
      claim.chatThreadId,
      bootstrap.userId,
      requestInput,
    );
    const remainderMs = performance.now() - capacityReadyAt;
    const { acquisitions } = pool;
    const { executions } = client;
    const checkout = acquisitions.length === 1 ? acquisitions[0] : undefined;
    const query = executions.length === 1 ? executions[0] : undefined;
    return {
      ...snapshot,
      enqueueCapacityLimit: null,
      timing: {
        snapshot_source: "query",
        capacity_ready_ms: capacityReadyAt - startedAt,
        db_pool_acquire_count: acquisitions.length,
        db_client_call_count: executions.length,
        ...(checkout
          ? {
              db_pool_acquire_ms: checkout.durationMs,
              db_pool_acquire_path: checkout.path,
            }
          : {}),
        ...(query ? { db_client_call_ms: query.durationMs } : {}),
        ...(checkout && query
          ? {
              // The driver call includes network and decoding. The remaining
              // wall time includes query construction and result assembly.
              snapshot_api_remainder_ms: Math.max(
                0,
                remainderMs - checkout.durationMs - query.durationMs,
              ),
            }
          : {}),
      },
    };
  });
}
