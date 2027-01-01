import { chatThreadMutation } from "@okouai/db/operations/chat-thread-mutation";
import type { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { RETIRED_WORKFLOW_RUN_MESSAGE } from "./official-workflow-constants";
import {
  loadNewChatThreadDefaults$,
  type NewChatThreadDefaults,
} from "./chat-thread-defaults.service";
import {
  workflowUserAutomationThreads,
  workflows,
} from "@okouai/db/schema/workflow";
import { and, eq, isNull, sql } from "drizzle-orm";
import { object, uuid } from "zod";
import { parseRawRows } from "../../lib/db-raw-rows";
import { logger } from "../../lib/log";

import { explicitModelSettings } from "@okouai/core/auto-run-model";
import { command } from "ccstate";
import { randomUUID } from "node:crypto";
import { db$, writeDb$ } from "../external/db";

const log = logger("WorkflowAutomationThread");

export interface NewWorkflowThread {
  readonly existingThreadId: null;
  readonly title: string;
  readonly initialModel: NewChatThreadDefaults;
}
export type WorkflowThreadPreparation =
  { readonly existingThreadId: string } | NewWorkflowThread;

type WorkflowThreadDefaults = WorkflowUserAutomationThreadOwner & {
  readonly workflowTitle: string;
};

interface WorkflowUserAutomationThreadOwner {
  readonly orgId: string;
  readonly userId: string;
  readonly workflowId: string;
}

/** The one binding row a workflow's automations share for this owner. */
export function workflowUserAutomationThreadOwnerCondition(
  owner: WorkflowUserAutomationThreadOwner,
) {
  return and(
    eq(workflowUserAutomationThreads.orgId, owner.orgId),
    eq(workflowUserAutomationThreads.userId, owner.userId),
    eq(workflowUserAutomationThreads.workflowId, owner.workflowId),
  );
}

export const loadWorkflowUserAutomationThreadId$ = command(
  async (
    { get },
    args: WorkflowUserAutomationThreadOwner,
    signal: AbortSignal,
  ): Promise<string | null> => {
    const [binding] = await get(db$)
      .select({ chatThreadId: workflowUserAutomationThreads.chatThreadId })
      .from(workflowUserAutomationThreads)
      .where(workflowUserAutomationThreadOwnerCondition(args))
      .limit(1);
    signal.throwIfAborted();
    return binding?.chatThreadId ?? null;
  },
);

/** Only a new binding needs a usable default. An existing thread owns its selection. */
export const prepareWorkflowUserAutomationThread$ = command(
  async (
    { set },
    args: WorkflowThreadDefaults,
    signal: AbortSignal,
  ): Promise<
    | WorkflowThreadPreparation
    | { readonly kind: "conflict"; readonly message: string }
  > => {
    const db = set(writeDb$);
    const [context] = await db
      .select({
        officialDefinitionName: workflows.officialDefinitionName,
        chatThreadId: workflowUserAutomationThreads.chatThreadId,
      })
      .from(workflows)
      .leftJoin(
        workflowUserAutomationThreads,
        workflowUserAutomationThreadOwnerCondition(args),
      )
      .where(
        and(eq(workflows.orgId, args.orgId), eq(workflows.id, args.workflowId)),
      )
      .limit(1);
    signal.throwIfAborted();
    if (context && context.officialDefinitionName !== null) {
      throw new Error(RETIRED_WORKFLOW_RUN_MESSAGE);
    }
    if (context?.chatThreadId) {
      return { existingThreadId: context.chatThreadId };
    }
    return await set(prepareNewWorkflowThread$, args, signal);
  },
);

/** A copied workflow has no binding to look up. */
export const prepareNewWorkflowThread$ = command(
  async (
    { set },
    args: Pick<WorkflowThreadDefaults, "orgId" | "userId" | "workflowTitle">,
    signal: AbortSignal,
  ): Promise<
    NewWorkflowThread | { readonly kind: "conflict"; readonly message: string }
  > => {
    const { defaults: initialModel } = await set(
      loadNewChatThreadDefaults$,
      args,
      signal,
    );
    signal.throwIfAborted();
    if ("status" in initialModel) {
      return {
        kind: "conflict",
        message:
          "Your default subscription model is unavailable. Select an available model before starting a new workflow chat.",
      };
    }
    return {
      title: args.workflowTitle,
      initialModel,
      existingThreadId: null,
    };
  },
);

interface WorkflowThreadOwner extends WorkflowThreadDefaults {
  readonly currentTime: Date;
}

export function preparedWorkflowThreadValues(
  args: Pick<WorkflowThreadOwner, "orgId" | "userId" | "currentTime">,
  preparation: NewWorkflowThread,
  threadId: string,
) {
  const pin = preparation.initialModel;
  return {
    id: threadId,
    hidden: false,
    userId: args.userId,
    orgId: args.orgId,
    title: preparation.title,
    selectedModel: pin.selectedModel,
    codexServiceTier: pin.codexServiceTier,
    modelSettings: explicitModelSettings(pin.modelSettings),
    lastMessageAt: args.currentTime,
    createdAt: args.currentTime,
    updatedAt: args.currentTime,
  };
}

const createdWorkflowThreadRowSchema = object({ id: uuid() });

/** Publish a first binding only after its default passes the same check as automation creation. */
export const ensureWorkflowUserAutomationThread$ = command(
  async ({ set }, args: WorkflowThreadOwner, signal: AbortSignal) => {
    const preparation = await set(
      prepareWorkflowUserAutomationThread$,
      args,
      signal,
    );
    if ("kind" in preparation) {
      return preparation;
    }
    if (preparation.existingThreadId !== null) {
      return preparation.existingThreadId;
    }
    const db = set(writeDb$);
    const values = preparedWorkflowThreadValues(
      args,
      preparation,
      randomUUID(),
    );
    const binding = db
      .insert(workflowUserAutomationThreads)
      .values({
        orgId: args.orgId,
        userId: args.userId,
        workflowId: args.workflowId,
        chatThreadId: values.id,
        createdAt: args.currentTime,
        updatedAt: args.currentTime,
      })
      .onConflictDoUpdate({
        target: [
          workflowUserAutomationThreads.orgId,
          workflowUserAutomationThreads.userId,
          workflowUserAutomationThreads.workflowId,
        ],
        set: { chatThreadId: values.id, updatedAt: args.currentTime },
        setWhere: isNull(workflowUserAutomationThreads.chatThreadId),
      })
      .returning({ chatThreadId: workflowUserAutomationThreads.chatThreadId });
    // One binding mutation owns the publication. Its forward thread FK is
    // satisfied at statement end; RETURNING gates every dependent write.
    const mutation = chatThreadMutation({
      kind: "insert",
      name: "inserted_thread",
      values: { ...values, id: sql`accepted_binding.chat_thread_id` },
      source: sql`FROM accepted_binding`,
      events: [{ kind: "created" }],
    });
    const publication = sql`WITH accepted_binding AS (${binding.getSQL()}), ${mutation.sql} SELECT id FROM inserted_thread`;
    signal.throwIfAborted();
    const rows = parseRawRows(
      createdWorkflowThreadRowSchema,
      await db.execute(publication),
    );
    signal.throwIfAborted();
    if (rows.length > 1) {
      throw new Error("Workflow thread publication returned multiple threads");
    }
    const created = rows[0];
    if (created) {
      return created.id;
    }
    // A conflict can wait for a winner absent from the statement's initial
    // snapshot. Read that committed binding once, after the statement ends.
    const [winner] = await db
      .select({ chatThreadId: workflowUserAutomationThreads.chatThreadId })
      .from(workflowUserAutomationThreads)
      .where(workflowUserAutomationThreadOwnerCondition(args))
      .limit(1);
    signal.throwIfAborted();
    if (!winner?.chatThreadId) {
      throw new Error("Workflow thread publication has no bound winner");
    }
    return winner.chatThreadId;
  },
);

export interface WorkflowEventTarget {
  readonly automation: typeof workflowAutomations.$inferSelect;
  readonly chatThreadId: string | null;
  readonly workflowName: string;
  readonly workflowDisplayName: string | null;
}

/** An event without a usable destination cannot be admitted. Do not consume
 * a delivery receipt or leave a new binding that would prevent recovery. */
export const resolveWorkflowEventThread$ = command(
  async (
    { set },
    row: WorkflowEventTarget,
    currentTime: Date,
    signal: AbortSignal,
  ): Promise<string | null> => {
    if (row.chatThreadId) {
      return row.chatThreadId;
    }
    const { automation } = row;
    const thread = await set(
      ensureWorkflowUserAutomationThread$,
      {
        orgId: automation.orgId,
        userId: automation.ownerUserId,
        workflowId: automation.workflowId,
        workflowTitle: row.workflowDisplayName ?? row.workflowName,
        currentTime,
      },
      signal,
    );
    if (typeof thread !== "string") {
      log.warn(
        "Workflow event skipped because the default model is unavailable",
        {
          automationId: automation.id,
          workflowId: automation.workflowId,
        },
      );
      return null;
    }
    return thread;
  },
);
