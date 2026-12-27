import type {
  ProjectFirstInput,
  ProjectFirstInputDestination,
} from "@okouai/api-contracts/contracts/chat-event-send";
import { createErrorResponse } from "@okouai/api-contracts/contracts/errors";
import { lastProjectSortOrder } from "@okouai/core/project-sort-order";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { chatThreadEvents } from "@okouai/db/schema/chat-thread-event";
import { projects } from "@okouai/db/schema/project";
import { projectEvents } from "@okouai/db/schema/project-event";
import { command, computed } from "ccstate";
import { and, eq, isNull, sql } from "drizzle-orm";
import { conflict } from "../../lib/error";
import { db$ } from "../external/db";
import {
  captureProjectOrder,
  projectConnectionGate$,
  reserveProjectEventsSql,
  type ProjectOwner,
} from "./project.service";
import { normalChatInputInsertSql } from "./normal-chat-input-publication-sql";

export const projectDestinationUnavailable = createErrorResponse(
  "PROJECT_DESTINATION_UNAVAILABLE",
  "The selected Project is unavailable",
);
const projectOrderChanged = createErrorResponse(
  "PROJECT_ORDER_CHANGED",
  "Project ordering changed. Retry this submission.",
);
const projectIdentityConflict = conflict("Project identity is already in use");

function namedProjectFirstInput(
  owner: ProjectOwner,
  destination: Extract<ProjectFirstInputDestination, { kind: "new_project" }>,
  threadId: string,
) {
  const order$ = captureProjectOrder(owner);
  return computed(async (get) => {
    const order = await get(order$);
    const { projectId, name, connectionId, path } = destination;
    const { userId, orgId } = owner;
    const sortOrder = lastProjectSortOrder(order.projects);
    return {
      sequence: reserveProjectEventsSql(owner, order.seq, 1),
      row: normalChatInputInsertSql(
        projects,
        { userId, orgId, id: projectId, name, sortOrder, connectionId, path },
        sql`EXISTS (SELECT 1 FROM normal_send_project_sequence)`,
        sql`DO NOTHING`,
      ),
      event: normalChatInputInsertSql(
        projectEvents,
        {
          userId,
          orgId,
          id: projectId,
          seqId: sql`(SELECT last_seq_id FROM normal_send_project_sequence)`,
          projectId,
          kind: "created",
          name,
          connectionId,
          path,
          sortOrder,
          fromThreadId: threadId,
        },
        sql`EXISTS (SELECT 1 FROM normal_send_project)`,
        sql`(id) DO NOTHING`,
      ),
    };
  });
}

function projectFirstInputEligibility(
  owner: ProjectOwner,
  destination: ProjectFirstInputDestination,
) {
  if (destination.kind === "new_project") {
    const sequence = sql`EXISTS (SELECT 1 FROM normal_send_project_sequence)`;
    const event = sql`EXISTS (SELECT 1 FROM normal_send_project_event)`;
    return {
      gate: event,
      failures: [
        {
          suffix: "PROJECT_SEQUENCE",
          condition: sql`NOT ${sequence}`,
          response: projectOrderChanged,
        },
        {
          suffix: "PROJECT_ID",
          condition: sql`NOT ${event}`,
          response: projectIdentityConflict,
        },
      ],
    };
  }
  if (destination.kind === "project") {
    const gate = sql`EXISTS (
      SELECT 1 FROM ${projects}
      WHERE ${projects.id} = ${destination.projectId}::uuid
        AND ${projects.userId} = ${owner.userId}
        AND ${projects.orgId} = ${owner.orgId}
        AND NOT ${projects.archived}
    )`;
    return {
      gate,
      failures: [
        {
          suffix: "PROJECT_UNAVAILABLE",
          condition: sql`NOT ${gate}`,
          response: projectDestinationUnavailable,
        },
      ],
    };
  }
  return { gate: sql`true`, failures: [] };
}

export const projectFirstInputPublication$ = command(
  async (
    { get, set },
    owner: ProjectOwner,
    destination: ProjectFirstInputDestination,
    threadId: string,
    signal: AbortSignal,
  ) => {
    const { gate, failures } = projectFirstInputEligibility(owner, destination);
    const creating = destination.kind === "new_project";
    // First-input destinations require a session. A failed guard rolls back
    // the entire publication, including the project and list event sequences.
    if (creating && destination.connectionId) {
      const access = await set(
        projectConnectionGate$,
        owner,
        destination.connectionId,
        true,
        signal,
      );
      failures.unshift({
        suffix: "PROJECT_CONNECTION",
        condition: sql`NOT ${access}`,
        response: projectDestinationUnavailable,
      });
    }
    return {
      newProject: creating
        ? await get(namedProjectFirstInput(owner, destination, threadId))
        : undefined,
      gate,
      failures: [
        ...failures,
        {
          condition: sql`EXISTS (SELECT 1 FROM normal_send_thread) AND NOT EXISTS (SELECT 1 FROM normal_send_list_events)`,
          suffix: "LIST_EVENT_ID",
          response: conflict("chatThreadEventId is already in use"),
        },
      ],
    };
  },
);

/** Match immutable acceptance against the original destination, even after a move or rename. */
export const readProjectFirstInputReceipt$ = command(
  async (
    { get },
    owner: ProjectOwner,
    {
      clientThreadId,
      clientEventId,
      chatThreadEventId,
      destination,
    }: ProjectFirstInput,
    signal: AbortSignal,
  ) => {
    const [receipt] = await get(db$)
      .select({
        createdAt: chatEvents.createdAt,
        projectOrigin: projectEvents.fromThreadId,
        projectName: projectEvents.name,
        connectionId: projectEvents.connectionId,
        path: projectEvents.path,
      })
      .from(chatThreadEvents)
      .innerJoin(chatThreads, eq(chatThreadEvents.chatThreadId, chatThreads.id))
      .innerJoin(
        chatEvents,
        and(
          eq(chatEvents.chatThreadId, chatThreads.id),
          eq(chatEvents.id, clientEventId),
          eq(chatEvents.eventType, "input.prompt"),
          eq(chatEvents.seqId, 1),
        ),
      )
      .leftJoin(
        projectEvents,
        and(
          eq(projectEvents.id, chatThreadEvents.projectId),
          eq(projectEvents.projectId, chatThreadEvents.projectId),
          eq(projectEvents.userId, owner.userId),
          eq(projectEvents.orgId, owner.orgId),
          eq(projectEvents.kind, "created"),
        ),
      )
      .where(
        and(
          eq(chatThreadEvents.id, chatThreadEventId),
          eq(chatThreadEvents.kind, "created"),
          eq(chatThreadEvents.userId, owner.userId),
          eq(chatThreadEvents.orgId, owner.orgId),
          eq(chatThreads.id, clientThreadId),
          eq(chatThreads.userId, owner.userId),
          eq(chatThreads.orgId, owner.orgId),
          destination.kind === "outside"
            ? isNull(chatThreadEvents.projectId)
            : eq(chatThreadEvents.projectId, destination.projectId),
        ),
      );
    signal.throwIfAborted();
    if (!receipt) {
      return undefined;
    }
    const createdWithChat = receipt.projectOrigin === clientThreadId;
    const matches =
      destination.kind === "new_project"
        ? createdWithChat &&
          receipt.projectName === destination.name &&
          receipt.connectionId === (destination.connectionId ?? null) &&
          receipt.path === (destination.path ?? null)
        : !createdWithChat;
    if (!matches) {
      return undefined;
    }
    return {
      status: 201 as const,
      body: {
        threadId: clientThreadId,
        createdAt: receipt.createdAt.toISOString(),
      },
    };
  },
);
