import { googleMeetTranscriptGeneratedEventConfigSchema } from "@okouai/api-contracts/contracts/workflows";
import {
  googleWorkspaceEventSubscriptionStates,
  googleWorkspaceProcessedEvents,
} from "@okouai/db/schema/google-workspace-event";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";

import { Buffer } from "node:buffer";
import { object, string, record as zRecord, type infer as zInfer } from "zod";

import {
  loadDistinctWatchOwners$,
  loadGoogleEventAutomationRows$,
  resolveEventAutomationThread$,
  verifyGooglePubSubPush,
  type GooglePubSubResult,
  type WatchOwnerScope,
} from "./google-pubsub.service";
import { now, nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { safeJsonParse, settle } from "../utils";
import { AutomationEventSourceTiming } from "./automation-event-source-timing.service";
import type { WorkflowAutomationContext } from "./workflow-automation-context.service";
import type { AutomationRow } from "./workflow-automation-enqueue.service";
import { runWorkflowAutomationNow$ } from "./workflow-automation-run.service";
import { GoogleMeetAutomationSourceChangedError } from "./workflow-google-meet-queue.service";
import {
  GOOGLE_MEET_TRANSCRIPT_GENERATED_EVENT_TYPE,
  GOOGLE_MEET_TRANSCRIPT_FILE_GENERATED_EVENT_TYPE,
  type GoogleWorkspaceSubscriptionStateRow,
  googleWorkspaceEventsTopicName,
  repairGoogleMeetAutomationAccountProjectionsForOwner$,
  reconcileGoogleMeetSubscriptionInventory$,
} from "./google-meet-automation-watch.service";

const pubSubPushSchema = object({
  message: object({
    data: string().optional(),
    messageId: string().optional(),
    message_id: string().optional(),
    attributes: zRecord(string(), string()).optional(),
  }).passthrough(),
  subscription: string().optional(),
});

const cloudEventNamedResourceSchema = object({
  name: string().optional(),
}).passthrough();

const workspaceCloudEventDataSchema = object({
  subscription: cloudEventNamedResourceSchema
    .extend({
      expire_time: string().optional(),
      state: string().optional(),
    })
    .optional(),
  transcript: cloudEventNamedResourceSchema.optional(),
  conferenceRecord: cloudEventNamedResourceSchema
    .extend({
      transcript: cloudEventNamedResourceSchema.optional(),
    })
    .optional(),
}).passthrough();

const workspaceCloudEventSchema = object({
  id: string(),
  source: string(),
  subject: string().optional(),
  type: string(),
  time: string().optional(),
  specversion: string().optional(),
  spec_version: string().optional(),
  datacontenttype: string().optional(),
  data: workspaceCloudEventDataSchema.optional(),
}).passthrough();

interface DecodedWorkspacePubSubPush {
  readonly messageId: string;
  readonly subscription: string | null;
  readonly cloudEvent: zInfer<typeof workspaceCloudEventSchema>;
}

interface GoogleMeetTranscriptEventContext {
  readonly cloudEventId: string;
  readonly cloudEventType: string;
  readonly cloudEventSource: string;
  readonly cloudEventSubject: string | null;
  readonly cloudEventTime: string | null;
  readonly subscriptionName: string;
  readonly conferenceRecordName: string | null;
  readonly transcriptName: string;
}

interface GoogleMeetEventAutomationRow {
  readonly automation: AutomationRow;
  readonly workflowName: string;
  readonly workflowTitle: string;
  readonly chatThreadId: string;
}

function decodeBase64Json(input: string | undefined): unknown {
  if (!input) {
    return undefined;
  }
  const decoded = Buffer.from(input, "base64").toString("utf8");
  return safeJsonParse(decoded);
}

function cloudEventFromPubSubPush(
  rawPush: zInfer<typeof pubSubPushSchema>,
):
  | DecodedWorkspacePubSubPush
  | { readonly kind: "bad_request"; readonly message: string } {
  const messageId = rawPush.message.messageId ?? rawPush.message.message_id;
  if (!messageId) {
    return {
      kind: "bad_request",
      message: "Invalid Google Workspace Events Pub/Sub message id",
    };
  }

  const attributes = rawPush.message.attributes ?? {};
  const decodedData = decodeBase64Json(rawPush.message.data);
  const hasCloudEventAttributes = Boolean(attributes["ce-type"]);
  const parsed = workspaceCloudEventSchema.safeParse(
    hasCloudEventAttributes
      ? {
          id: attributes["ce-id"],
          source: attributes["ce-source"],
          subject: attributes["ce-subject"],
          type: attributes["ce-type"],
          time: attributes["ce-time"],
          specversion: attributes["ce-specversion"],
          datacontenttype: attributes["content-type"],
          data: decodedData,
        }
      : decodedData,
  );
  if (!parsed.success) {
    return {
      kind: "bad_request",
      message: hasCloudEventAttributes
        ? "Invalid Google Workspace Events CloudEvent attributes"
        : "Invalid Google Workspace Events CloudEvent payload",
    };
  }
  return {
    messageId,
    subscription: rawPush.subscription ?? null,
    cloudEvent: parsed.data,
  };
}

function decodeWorkspacePubSubPush(
  rawBody: string,
):
  | DecodedWorkspacePubSubPush
  | { readonly kind: "bad_request"; readonly message: string } {
  const push = pubSubPushSchema.safeParse(safeJsonParse(rawBody));
  if (!push.success) {
    return {
      kind: "bad_request",
      message: "Invalid Google Workspace Events Pub/Sub push payload",
    };
  }
  return cloudEventFromPubSubPush(push.data);
}

function subscriptionNameFromCloudEvent(
  cloudEvent: zInfer<typeof workspaceCloudEventSchema>,
): string | null {
  const match = cloudEvent.source.match(
    /^\/\/workspaceevents\.googleapis\.com\/(subscriptions\/[^/]+)$/,
  );
  return match?.[1] ?? cloudEvent.data?.subscription?.name ?? null;
}

function conferenceRecordNameFromTranscriptName(
  transcriptName: string,
): string | null {
  const index = transcriptName.indexOf("/transcripts/");
  return index > 0 ? transcriptName.slice(0, index) : null;
}

function googleMeetTranscriptEventContext(
  decoded: DecodedWorkspacePubSubPush,
):
  | { readonly kind: "ok"; readonly context: GoogleMeetTranscriptEventContext }
  | { readonly kind: "bad_request"; readonly message: string }
  | { readonly kind: "ignored" } {
  const { cloudEvent } = decoded;
  if (cloudEvent.type !== GOOGLE_MEET_TRANSCRIPT_FILE_GENERATED_EVENT_TYPE) {
    return { kind: "ignored" };
  }
  const subscriptionName = subscriptionNameFromCloudEvent(cloudEvent);
  if (!subscriptionName) {
    return {
      kind: "bad_request",
      message: "Google Workspace Events CloudEvent missing subscription source",
    };
  }
  const transcriptName =
    cloudEvent.data?.transcript?.name ??
    cloudEvent.data?.conferenceRecord?.transcript?.name ??
    null;
  if (!transcriptName) {
    return {
      kind: "bad_request",
      message: "Google Meet transcript event missing transcript resource name",
    };
  }
  return {
    kind: "ok",
    context: {
      cloudEventId: cloudEvent.id,
      cloudEventType: cloudEvent.type,
      cloudEventSource: cloudEvent.source,
      cloudEventSubject: cloudEvent.subject ?? null,
      cloudEventTime: cloudEvent.time ?? null,
      subscriptionName,
      transcriptName,
      conferenceRecordName:
        conferenceRecordNameFromTranscriptName(transcriptName),
    },
  };
}

const loadWorkspaceSubscriptionStateByName$ = command(
  async (
    { get },
    args: {
      readonly subscriptionName: string;
    },
    signal: AbortSignal,
  ): Promise<GoogleWorkspaceSubscriptionStateRow | null> => {
    const db = get(db$);
    const [state] = await db
      .select()
      .from(googleWorkspaceEventSubscriptionStates)
      .where(
        eq(
          googleWorkspaceEventSubscriptionStates.subscriptionName,
          args.subscriptionName,
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return state ?? null;
  },
);

const handleWorkspaceLifecycleEvent$ = command(
  async (
    { set },
    args: {
      readonly decoded: DecodedWorkspacePubSubPush;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const db = set(writeDb$);
    const subscriptionName = subscriptionNameFromCloudEvent(
      args.decoded.cloudEvent,
    );
    if (!subscriptionName) {
      return;
    }
    const currentTime = nowDate();
    const rawExpireTime =
      args.decoded.cloudEvent.data?.subscription?.expire_time;
    const expireTime = rawExpireTime ? new Date(rawExpireTime) : null;
    const lifecycleState =
      args.decoded.cloudEvent.type ===
      "google.workspace.events.subscription.v1.suspended"
        ? "SUSPENDED"
        : args.decoded.cloudEvent.type ===
            "google.workspace.events.subscription.v1.expired"
          ? "DELETED"
          : undefined;
    const update = {
      needsRepair:
        args.decoded.cloudEvent.type !==
        "google.workspace.events.subscription.v1.expirationReminder",
      updatedAt: currentTime,
      ...(lifecycleState === undefined ? {} : { state: lifecycleState }),
      ...(expireTime && !Number.isNaN(expireTime.getTime())
        ? { expireTime }
        : {}),
    };

    await db
      .update(googleWorkspaceEventSubscriptionStates)
      .set(update)
      .where(
        eq(
          googleWorkspaceEventSubscriptionStates.subscriptionName,
          subscriptionName,
        ),
      );
    signal.throwIfAborted();
  },
);

const loadGoogleMeetEventAutomations$ = command(
  async (
    { set },
    args: {
      readonly state: GoogleWorkspaceSubscriptionStateRow;
    },
    signal: AbortSignal,
  ): Promise<GoogleMeetEventAutomationRow[]> => {
    const automationRows = await set(
      loadGoogleEventAutomationRows$,
      {
        useReadDb: true,
        where: and(
          eq(workflowAutomations.orgId, args.state.orgId),
          eq(workflowAutomations.ownerUserId, args.state.userId),
          eq(workflowAutomations.enabled, true),
          eq(workflowAutomations.kind, "event"),
          eq(
            workflowAutomations.eventType,
            GOOGLE_MEET_TRANSCRIPT_GENERATED_EVENT_TYPE,
          ),
          eq(workflowAutomations.eventConnectorId, args.state.connectorId),
        ),
      },
      signal,
    );

    const currentTime = nowDate();
    const automations: GoogleMeetEventAutomationRow[] = [];
    for (const row of automationRows) {
      const config = googleMeetTranscriptGeneratedEventConfigSchema.safeParse(
        row.automation.eventConfig,
      );
      if (!config.success || config.data.scope.type !== "organizer_user") {
        continue;
      }
      const chatThreadId = await set(
        resolveEventAutomationThread$,
        { row, currentTime, checkCanFire: false },
        signal,
      );
      if (chatThreadId === null) {
        continue;
      }
      automations.push({
        automation: row.automation,
        workflowName: row.workflowName,
        workflowTitle: row.workflowDisplayName ?? row.workflowName,
        chatThreadId,
      });
    }
    return automations;
  },
);

const insertWorkspaceProcessedEvent$ = command(
  async (
    { set },
    args: {
      readonly state: GoogleWorkspaceSubscriptionStateRow;
      readonly automation: GoogleMeetEventAutomationRow;
      readonly decoded: DecodedWorkspacePubSubPush;
      readonly event: GoogleMeetTranscriptEventContext;
    },
    signal: AbortSignal,
  ): Promise<string | null> => {
    const db = set(writeDb$);
    const [processed] = await db
      .insert(googleWorkspaceProcessedEvents)
      .values({
        subscriptionStateId: args.state.id,
        automationId: args.automation.automation.id,
        pubsubMessageId: args.decoded.messageId,
        cloudEventId: args.event.cloudEventId,
        cloudEventType: args.event.cloudEventType,
        conferenceRecordName: args.event.conferenceRecordName,
        transcriptName: args.event.transcriptName,
        createdAt: nowDate(),
      })
      .onConflictDoNothing()
      .returning({ id: googleWorkspaceProcessedEvents.id });
    signal.throwIfAborted();
    return processed?.id ?? null;
  },
);

function buildGoogleMeetWorkflowAutomationBrief(
  event: GoogleMeetTranscriptEventContext,
): string {
  return `Google Meet transcript ready: ${event.transcriptName}`;
}

function googleMeetTriggerContext(args: {
  readonly workflowName: string;
  readonly automationId: string;
  readonly event: GoogleMeetTranscriptEventContext;
}): WorkflowAutomationContext {
  return {
    workflowName: args.workflowName,
    eventType: "google-meet-transcript-generated",
    event: {
      automationId: args.automationId,
      eventType: GOOGLE_MEET_TRANSCRIPT_GENERATED_EVENT_TYPE,
      googleWorkspaceEventType: args.event.cloudEventType,
      cloudEventId: args.event.cloudEventId,
      cloudEventSource: args.event.cloudEventSource,
      cloudEventSubject: args.event.cloudEventSubject,
      cloudEventTime: args.event.cloudEventTime,
      subscriptionName: args.event.subscriptionName,
      conferenceRecordName: args.event.conferenceRecordName,
      transcriptName: args.event.transcriptName,
    },
  };
}

interface GoogleMeetEventDispatchInput {
  readonly state: GoogleWorkspaceSubscriptionStateRow;
  readonly decoded: DecodedWorkspacePubSubPush;
  readonly event: GoogleMeetTranscriptEventContext;
  readonly apiStartTime: number;
  readonly sourceReadStartedAt: number;
  readonly sourceReadFinishedAt: number;
}

const deleteWorkspaceProcessedEvent$ = command(
  async ({ set }, processedId: string, signal: AbortSignal): Promise<void> => {
    const db = set(writeDb$);
    await db
      .delete(googleWorkspaceProcessedEvents)
      .where(eq(googleWorkspaceProcessedEvents.id, processedId));
    signal.throwIfAborted();
  },
);

const dispatchGoogleMeetTranscriptEventForAutomation$ = command(
  async (
    { set },
    args: GoogleMeetEventDispatchInput & {
      readonly automation: GoogleMeetEventAutomationRow;
    },
    signal: AbortSignal,
  ): Promise<"dispatched" | "duplicate" | "superseded"> => {
    const sourceTiming = new AutomationEventSourceTiming(
      "google_meet",
      args.apiStartTime,
      [
        {
          actionType:
            "api_dispatch_pre_create_agent_automation_event_load_source_state",
          startedAt: args.sourceReadStartedAt,
          finishedAt: args.sourceReadFinishedAt,
        },
      ],
    );
    const runTiming = sourceTiming.createRunTiming();
    const receiptStartedAt = now();
    const processedId = await set(insertWorkspaceProcessedEvent$, args, signal);
    runTiming.recordElapsed(
      "api_dispatch_pre_create_agent_automation_event_record_processed_event",
      receiptStartedAt,
    );
    if (!processedId) {
      return "duplicate";
    }
    const inputStartedAt = now();
    const context = googleMeetTriggerContext({
      workflowName: args.automation.workflowName,
      automationId: args.automation.automation.id,
      event: args.event,
    });
    const triggerBrief = buildGoogleMeetWorkflowAutomationBrief(args.event);
    runTiming.recordElapsed(
      "api_dispatch_pre_create_agent_automation_event_build_run_input",
      inputStartedAt,
    );
    const started = await settle(
      set(
        runWorkflowAutomationNow$,
        {
          automation: args.automation.automation,
          chatThreadId: args.automation.chatThreadId,
          automationContext: context,
          connectorSourceId: args.state.connectorId,
          apiStartTime: args.apiStartTime,
          triggerSource: "automation-event",
          triggerBrief,
          sourcePlan: {
            kind: "google-meet",
            source: {
              automationId: args.automation.automation.id,
              orgId: args.automation.automation.orgId,
              userId: args.automation.automation.ownerUserId,
              connectorSourceId: args.state.connectorId,
              subscriptionStateId: args.state.id,
              subscriptionName: args.state.subscriptionName,
            },
          },
          timing: runTiming.collectorForRunStart(),
        },
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (!started.ok) {
      if (started.error instanceof GoogleMeetAutomationSourceChangedError) {
        await set(deleteWorkspaceProcessedEvent$, processedId, signal);
        return "superseded";
      }
      throw started.error;
    }
    return "dispatched";
  },
);

type GoogleMeetTranscriptDispatchResult = {
  readonly kind: "ok";
  readonly dispatched: number;
  readonly duplicates: number;
};

const dispatchGoogleMeetTranscriptEventForState$ = command(
  async (
    { set },
    args: GoogleMeetEventDispatchInput & {
      readonly automations: readonly GoogleMeetEventAutomationRow[];
    },
    signal: AbortSignal,
  ): Promise<GoogleMeetTranscriptDispatchResult> => {
    let dispatched = 0;
    let duplicates = 0;
    for (const automation of args.automations) {
      const result = await set(
        dispatchGoogleMeetTranscriptEventForAutomation$,
        { ...args, automation },
        signal,
      );
      dispatched += result === "dispatched" ? 1 : 0;
      duplicates += result === "duplicate" ? 1 : 0;
    }
    return { kind: "ok", dispatched, duplicates };
  },
);

async function authenticateAndDecodeGoogleWorkspacePush(
  args: {
    readonly authorization: string | null;
    readonly rawBody: string;
  },
  signal: AbortSignal,
): Promise<DecodedWorkspacePubSubPush | GooglePubSubResult> {
  const auth = await verifyGooglePubSubPush(
    "workspace",
    args.authorization,
    signal,
  );
  signal.throwIfAborted();
  if (auth.kind !== "ok") {
    return auth;
  }
  return decodeWorkspacePubSubPush(args.rawBody);
}

const loadCurrentGoogleMeetSubscriptionState$ = command(
  async (
    { set },
    subscriptionName: string,
    signal: AbortSignal,
  ): Promise<{
    readonly state: GoogleWorkspaceSubscriptionStateRow;
    readonly sourceReadStartedAt: number;
    readonly sourceReadFinishedAt: number;
  } | null> => {
    const sourceReadStartedAt = now();
    const state = await set(
      loadWorkspaceSubscriptionStateByName$,
      { subscriptionName },
      signal,
    );
    const sourceReadFinishedAt = now();
    if (!state || state.provider !== "google-meet") {
      return null;
    }
    await set(
      repairGoogleMeetAutomationAccountProjectionsForOwner$,
      { orgId: state.orgId, userId: state.userId },
      signal,
    );
    return { state, sourceReadStartedAt, sourceReadFinishedAt };
  },
);

export const dispatchGoogleWorkspaceEventsPubSubPush$ = command(
  async (
    { set },
    args: {
      readonly authorization: string | null;
      readonly rawBody: string;
      readonly apiStartTime: number;
    },
    signal: AbortSignal,
  ): Promise<GooglePubSubResult> => {
    const decoded = await authenticateAndDecodeGoogleWorkspacePush(
      args,
      signal,
    );
    if ("kind" in decoded) {
      return decoded;
    }

    if (
      decoded.cloudEvent.type.startsWith(
        "google.workspace.events.subscription.v1.",
      )
    ) {
      await set(handleWorkspaceLifecycleEvent$, { decoded }, signal);
      return { kind: "ok", watchStates: 0, dispatched: 0, duplicates: 0 };
    }

    const event = googleMeetTranscriptEventContext(decoded);
    if (event.kind === "ignored") {
      return { kind: "ok", watchStates: 0, dispatched: 0, duplicates: 0 };
    }
    if (event.kind !== "ok") {
      return event;
    }

    const source = await set(
      loadCurrentGoogleMeetSubscriptionState$,
      event.context.subscriptionName,
      signal,
    );
    if (!source) {
      return { kind: "ok", watchStates: 0, dispatched: 0, duplicates: 0 };
    }
    const automations = await set(
      loadGoogleMeetEventAutomations$,
      { state: source.state },
      signal,
    );
    const result = await set(
      dispatchGoogleMeetTranscriptEventForState$,
      {
        ...source,
        automations,
        decoded,
        event: event.context,
        apiStartTime: args.apiStartTime,
      },
      signal,
    );
    return {
      kind: "ok",
      watchStates: 1,
      dispatched: result.dispatched,
      duplicates: result.duplicates,
    };
  },
);

interface GoogleMeetSubscriptionRenewalSummary {
  readonly renewed: number;
  readonly repaired: number;
  readonly failed: number;
}

const renewGoogleMeetSubscriptionScopes$ = command(
  async (
    { set },
    args: {
      readonly scopes: readonly WatchOwnerScope[];
    },
    signal: AbortSignal,
  ): Promise<GoogleMeetSubscriptionRenewalSummary> => {
    let renewed = 0;
    let repaired = 0;
    let failed = 0;
    for (const scope of args.scopes) {
      const results = await set(
        reconcileGoogleMeetSubscriptionInventory$,
        { orgId: scope.orgId, userId: scope.userId },
        signal,
      );
      signal.throwIfAborted();
      for (const result of results) {
        if (result.kind !== "ok") {
          failed++;
          continue;
        }
        renewed += result.action === "renewed" ? 1 : 0;
        repaired += result.action === "created" ? 1 : 0;
      }
    }
    return { renewed, repaired, failed };
  },
);

export const renewGoogleWorkspaceEventSubscriptions$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const topicResult = googleWorkspaceEventsTopicName();
    if (topicResult.kind !== "ok") {
      return { renewed: 0, repaired: 0, failed: 0 };
    }

    const db = get(db$);
    const scopes = await set(
      loadDistinctWatchOwners$,
      {
        useReadDb: true,
        automationWhere: and(
          eq(workflowAutomations.enabled, true),
          eq(workflowAutomations.kind, "event"),
          eq(
            workflowAutomations.eventType,
            GOOGLE_MEET_TRANSCRIPT_GENERATED_EVENT_TYPE,
          ),
        ),
        loadStateOwners: async () => {
          return await db
            .selectDistinct({
              orgId: googleWorkspaceEventSubscriptionStates.orgId,
              userId: googleWorkspaceEventSubscriptionStates.userId,
            })
            .from(googleWorkspaceEventSubscriptionStates)
            .where(
              and(
                eq(
                  googleWorkspaceEventSubscriptionStates.provider,
                  "google-meet",
                ),
                eq(
                  googleWorkspaceEventSubscriptionStates.pubsubTopic,
                  topicResult.topicName,
                ),
              ),
            );
        },
      },
      signal,
    );

    return await set(renewGoogleMeetSubscriptionScopes$, { scopes }, signal);
  },
);
