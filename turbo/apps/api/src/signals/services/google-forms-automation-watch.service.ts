import {
  observedWorkflowAutomationCondition,
  type WorkflowAutomationSnapshot,
} from "./workflow-automation-snapshot";
import {
  googleFormsResponseSubmittedEventConfigSchema,
  type GoogleFormsResponseSubmittedEventConfig,
  type GoogleFormsResponseSubmittedEventCreateConfig,
} from "@okouai/api-contracts/contracts/workflows";
import {
  googleFormsAutomationCursors,
  googleFormsWatchStates,
} from "@okouai/db/schema/google-forms-event";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { command } from "ccstate";
import {
  and,
  asc,
  eq,
  exists,
  getTableColumns,
  isNull,
  not,
  notExists,
  sql,
} from "drizzle-orm";
import {
  array,
  boolean,
  literal,
  object,
  string,
  type infer as zInfer,
  type ZodType,
} from "zod";

import { pgBooleanDecoder } from "../../lib/db-structured-result";
import { optionalEnv } from "../../lib/env";
import { nowDate } from "../../lib/time";
import {
  googleWatchResponse,
  hasEnabledWorkflowAutomationConsumer$,
} from "./google-watch-http.service";
import { resolveGoogleFormsAccess$ } from "./automation-connector-access.service";
import { db$, writeDb$ } from "../external/db";
import { safeJsonParse, tapError, safeUrlParse } from "../utils";
import { workflowAutomationColumns } from "./autonomy-budget-schema.service";

import { googleFormsAccountProjectionStatement } from "./google-forms-automation-account.service";
import { readWorkflowAutomationConnectorAccount$ } from "./workflow-automation-account.service";
import type { AutomationRow } from "./workflow-automation-enqueue.service";

const GOOGLE_FORMS_API_BASE = "https://forms.googleapis.com/v1/forms";

const GOOGLE_FORMS_RESPONSE_FIELDS =
  "responses(responseId,createTime,lastSubmittedTime,respondentEmail),nextPageToken";

export const PUBSUB_CONFIGURATION_ERROR =
  "Google Forms Pub/Sub push is not configured";

const GOOGLE_TIMESTAMP_PATTERN =
  /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.(\d{1,6}))?Z$/;

export const googleFormResponseSchema = object({
  responseId: string(),
  createTime: string(),
  lastSubmittedTime: string(),
  respondentEmail: string().nullable().optional(),
});

export const googleFormResponsesSchema = object({
  responses: array(googleFormResponseSchema).optional(),
  nextPageToken: string().optional(),
});

const googleFormsWatchSchema = object({
  id: string(),
  createTime: string().optional(),
  expireTime: string(),
  eventType: literal("RESPONSES"),
  target: object({
    topic: object({ topicName: string() }),
  }).optional(),
});

const googleFormsWatchesSchema = object({
  watches: array(googleFormsWatchSchema).optional(),
});

const emptyGoogleFormsResponseSchema = object({});

const googleFormsErrorSchema = object({
  error: object({
    message: string().optional(),
    status: string().optional(),
  }),
});

export type GoogleFormsWatchStateRow =
  typeof googleFormsWatchStates.$inferSelect;

interface GoogleFormsFetchOk<T> {
  readonly kind: "ok";
  readonly value: T;
}

interface GoogleFormsFetchError {
  readonly kind: "error";
  readonly status: number;
  readonly message: string;
  readonly googleStatus?: string;
}

export type GoogleFormsFetchResult<T> =
  GoogleFormsFetchOk<T> | GoogleFormsFetchError;

type EnsureGoogleFormsWatchResult =
  | {
      readonly kind: "ok";
      readonly watchStateId: string | null;
      readonly enabledAutomation?: AutomationRow;
    }
  | { readonly kind: "bad_request" | "superseded"; readonly message: string };

type GoogleFormsWatchReconcileResult =
  | { readonly kind: "unchanged" }
  | { readonly kind: "created" }
  | { readonly kind: "renewed" }
  | { readonly kind: "stopped" }
  | { readonly kind: "failed" };

export async function googleFormsFetchJson<T>(
  args: {
    readonly schema: ZodType<T>;
    readonly accessToken: string;
    readonly url: string;
    readonly init: RequestInit;
  },
  signal: AbortSignal,
): Promise<GoogleFormsFetchResult<T>> {
  const response = await tapError(
    googleWatchResponse(args.accessToken, args.url, args.init, [200, 204]),
  );
  signal.throwIfAborted();
  if (!response) {
    return { kind: "error", status: 0, message: "Google Forms request failed" };
  }
  if (!response.ok) {
    const rawError = await response.text();
    const parsedError = safeJsonParse(rawError);
    const googleError = googleFormsErrorSchema.safeParse(parsedError);
    const message = googleError.success
      ? (googleError.data.error.message ?? rawError)
      : rawError;
    const googleStatus = googleError.success
      ? googleError.data.error.status
      : undefined;
    return {
      kind: "error",
      status: response.status,
      message,
      ...(googleStatus === undefined ? {} : { googleStatus }),
    };
  }
  const body = response.status === 204 ? {} : await response.json();
  return { kind: "ok", value: args.schema.parse(body) };
}

export function formApiUrl(formId: string, suffix = ""): string {
  return `${GOOGLE_FORMS_API_BASE}/${encodeURIComponent(formId)}${suffix}`;
}

export function responsesListUrl(args: {
  readonly formId: string;
  readonly cursor?: string;
  readonly pageToken?: string;
}): string {
  const url = new URL(formApiUrl(args.formId, "/responses"));
  url.searchParams.set("fields", GOOGLE_FORMS_RESPONSE_FIELDS);
  if (args.cursor !== undefined) {
    url.searchParams.set("filter", `timestamp > ${args.cursor}`);
  }
  if (args.pageToken !== undefined) {
    url.searchParams.set("pageToken", args.pageToken);
  }
  return url.toString();
}

export async function paginateGoogleFormResponses(
  args: {
    readonly accessToken: string;
    readonly formId: string;
    readonly cursor?: string;
  },
  signal: AbortSignal,
): Promise<
  GoogleFormsFetchResult<readonly zInfer<typeof googleFormResponseSchema>[]>
> {
  let pageToken: string | undefined;
  const responses: zInfer<typeof googleFormResponseSchema>[] = [];
  do {
    const page = await googleFormsFetchJson(
      {
        schema: googleFormResponsesSchema,
        accessToken: args.accessToken,
        url: responsesListUrl({
          formId: args.formId,
          ...(args.cursor === undefined ? {} : { cursor: args.cursor }),
          ...(pageToken === undefined ? {} : { pageToken }),
        }),
        init: { method: "GET" },
      },
      signal,
    );
    signal.throwIfAborted();
    if (page.kind !== "ok") {
      return page;
    }
    responses.push(...(page.value.responses ?? []));
    pageToken = page.value.nextPageToken;
  } while (pageToken !== undefined);
  return { kind: "ok", value: responses };
}

export async function newestGoogleFormResponseTime(
  args: {
    readonly accessToken: string;
    readonly formId: string;
  },
  signal: AbortSignal,
): Promise<GoogleFormsFetchResult<string>> {
  const responses = await paginateGoogleFormResponses(args, signal);
  if (responses.kind !== "ok") {
    return responses;
  }
  let newest: string | undefined;
  for (const response of responses.value) {
    if (
      newest === undefined ||
      googleFormsTimestampMicros(response.lastSubmittedTime) >
        googleFormsTimestampMicros(newest)
    ) {
      newest = response.lastSubmittedTime;
    }
  }
  return { kind: "ok", value: newest ?? nowDate().toISOString() };
}

function googleFormsPubSubTopicName(): string | null {
  const topicName = optionalEnv("GOOGLE_FORMS_PUBSUB_TOPIC_NAME");
  return topicName &&
    optionalEnv("GOOGLE_FORMS_PUBSUB_PUSH_AUDIENCE") &&
    optionalEnv("GOOGLE_FORMS_PUBSUB_PUSH_SERVICE_ACCOUNT_EMAIL")
    ? topicName
    : null;
}

type GoogleFormsWatchOwner = {
  readonly orgId: string;
  readonly userId: string;
  readonly connectorId: string;
  readonly formId: string;
};
function enabledGoogleFormsConsumerCondition(args: GoogleFormsWatchOwner) {
  return and(
    eq(workflowAutomations.ownerUserId, args.userId),
    eq(workflowAutomations.orgId, args.orgId),
    eq(workflowAutomations.enabled, true),
    eq(workflowAutomations.kind, "event"),
    eq(workflowAutomations.eventType, "google-forms-response-submitted"),
    eq(workflowAutomations.eventConnectorId, args.connectorId),
    sql`${workflowAutomations.eventConfig} ->> 'connectorId' = ${args.connectorId}`,
    sql`${workflowAutomations.eventConfig} -> 'form' ->> 'id' = ${args.formId}`,
  );
}

function googleFormsStateHasEnabledConsumerSql() {
  return sql`EXISTS (
    SELECT 1 FROM ${workflowAutomations}
    WHERE ${workflowAutomations.ownerUserId} = ${googleFormsWatchStates.userId}
      AND ${workflowAutomations.orgId} = ${googleFormsWatchStates.orgId}
      AND ${workflowAutomations.enabled}
      AND ${workflowAutomations.kind} = 'event'
      AND ${workflowAutomations.eventType} = 'google-forms-response-submitted'
      AND ${workflowAutomations.eventConnectorId} = ${googleFormsWatchStates.connectorId}
      AND ${workflowAutomations.eventConfig} ->> 'connectorId' = ${googleFormsWatchStates.connectorId}::text
      AND ${workflowAutomations.eventConfig} -> 'form' ->> 'id' = ${googleFormsWatchStates.formId}
  )`.mapWith(pgBooleanDecoder);
}

export const hasEnabledGoogleFormsConsumer$ = command(
  async (
    { set },
    args: GoogleFormsWatchOwner,
    signal: AbortSignal,
  ): Promise<boolean> => {
    return await set(
      hasEnabledWorkflowAutomationConsumer$,
      enabledGoogleFormsConsumerCondition(args),
      signal,
    );
  },
);

async function createGoogleFormsWatch(
  args: {
    readonly accessToken: string;
    readonly formId: string;
    readonly topicName: string;
  },
  signal: AbortSignal,
): Promise<GoogleFormsFetchResult<zInfer<typeof googleFormsWatchSchema>>> {
  return await googleFormsFetchJson(
    {
      schema: googleFormsWatchSchema,
      accessToken: args.accessToken,
      url: formApiUrl(args.formId, "/watches"),
      init: {
        method: "POST",
        body: JSON.stringify({
          watch: {
            target: { topic: { topicName: args.topicName } },
            eventType: "RESPONSES",
          },
        }),
      },
    },
    signal,
  );
}

async function listGoogleFormsWatches(
  args: {
    readonly accessToken: string;
    readonly formId: string;
  },
  signal: AbortSignal,
): Promise<GoogleFormsFetchResult<zInfer<typeof googleFormsWatchesSchema>>> {
  return await googleFormsFetchJson(
    {
      schema: googleFormsWatchesSchema,
      accessToken: args.accessToken,
      url: formApiUrl(args.formId, "/watches"),
      init: { method: "GET" },
    },
    signal,
  );
}

async function createOrAdoptGoogleFormsWatch(
  args: {
    readonly accessToken: string;
    readonly formId: string;
    readonly topicName: string;
  },
  signal: AbortSignal,
): Promise<GoogleFormsFetchResult<zInfer<typeof googleFormsWatchSchema>>> {
  const created = await createGoogleFormsWatch(args, signal);
  if (created.kind === "ok") {
    return created;
  }
  const duplicate =
    created.status === 400 && created.googleStatus === "FAILED_PRECONDITION";
  if (!duplicate) {
    return created;
  }
  const listed = await listGoogleFormsWatches(args, signal);
  if (listed.kind !== "ok") {
    return listed;
  }
  const adopted = listed.value.watches?.find((watch) => {
    return (
      watch.eventType === "RESPONSES" &&
      watch.target?.topic.topicName === args.topicName
    );
  });
  return adopted
    ? { kind: "ok", value: adopted }
    : {
        kind: "error",
        status: 400,
        message:
          "This form already has the maximum 20 Google Forms watch subscribers",
      };
}

async function renewGoogleFormsWatch(
  args: {
    readonly accessToken: string;
    readonly formId: string;
    readonly watchId: string;
  },
  signal: AbortSignal,
): Promise<GoogleFormsFetchResult<zInfer<typeof googleFormsWatchSchema>>> {
  return await googleFormsFetchJson(
    {
      schema: googleFormsWatchSchema,
      accessToken: args.accessToken,
      url: formApiUrl(
        args.formId,
        `/watches/${encodeURIComponent(args.watchId)}:renew`,
      ),
      init: { method: "POST", body: JSON.stringify({}) },
    },
    signal,
  );
}

export async function deleteGoogleFormsWatch(
  args: {
    readonly accessToken: string;
    readonly formId: string;
    readonly watchId: string;
  },
  signal: AbortSignal,
): Promise<
  GoogleFormsFetchResult<zInfer<typeof emptyGoogleFormsResponseSchema>>
> {
  return await googleFormsFetchJson(
    {
      schema: emptyGoogleFormsResponseSchema,
      accessToken: args.accessToken,
      url: formApiUrl(
        args.formId,
        `/watches/${encodeURIComponent(args.watchId)}`,
      ),
      init: { method: "DELETE" },
    },
    signal,
  );
}

export function missingGoogleFormsWatch(error: GoogleFormsFetchError): boolean {
  return (
    error.status === 403 &&
    error.googleStatus === "PERMISSION_DENIED" &&
    error.message.includes("Watch not found or permission denied.")
  );
}

function watchExpireTime(watch: zInfer<typeof googleFormsWatchSchema>): Date {
  const value = new Date(watch.expireTime);
  if (Number.isNaN(value.getTime())) {
    throw new Error(
      `Invalid Google Forms watch expiration: ${watch.expireTime}`,
    );
  }
  return value;
}

const prepareGoogleFormsWatch$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly connectorId: string;
      readonly formId: string;
      readonly topicName: string;
      readonly accessToken: string;
    },
    signal: AbortSignal,
  ) => {
    const db = get(db$);
    const [existing] = await db
      .select({ needsRewatch: googleFormsWatchStates.needsRewatch })
      .from(googleFormsWatchStates)
      .where(
        and(
          eq(googleFormsWatchStates.formId, args.formId),
          eq(googleFormsWatchStates.connectorId, args.connectorId),
          eq(googleFormsWatchStates.orgId, args.orgId),
          eq(googleFormsWatchStates.userId, args.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return existing && !existing.needsRewatch
      ? null
      : await createOrAdoptGoogleFormsWatch(args, signal);
  },
);

async function prepareGoogleFormsCursor(
  args: {
    readonly accessToken: string;
    readonly formId: string;
    readonly resetAutomationId?: string;
    readonly seedCursor?: string;
  },
  signal: AbortSignal,
): Promise<GoogleFormsFetchResult<string> | null> {
  if (args.resetAutomationId === undefined) {
    return null;
  }
  return args.seedCursor === undefined
    ? await newestGoogleFormResponseTime(args, signal)
    : { kind: "ok", value: args.seedCursor };
}

function missingGoogleFormsConsumer(
  automationId: string | undefined,
): EnsureGoogleFormsWatchResult {
  return automationId === undefined
    ? { kind: "ok", watchStateId: null }
    : {
        kind: "superseded",
        message:
          "Google Forms automation changed during watch setup; retry the request",
      };
}

interface GoogleFormsActivation {
  readonly automationSnapshot: WorkflowAutomationSnapshot;
  readonly automationId: string;
  readonly workflowId: string;
  readonly eventConfig: GoogleFormsResponseSubmittedEventConfig;
  readonly nextRunAt: Date | null;
  readonly inheritedAutonomyBudget?: number;
}

export const ensureGoogleFormsWatchForUser$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly formId: string;
      readonly connectorId: string;
      readonly resetAutomationId?: string;
      readonly seedCursor?: string;
      readonly activation?: GoogleFormsActivation;
    },
    signal: AbortSignal,
  ): Promise<EnsureGoogleFormsWatchResult> => {
    const topicName = googleFormsPubSubTopicName();
    if (!topicName) {
      return { kind: "bad_request", message: PUBSUB_CONFIGURATION_ERROR };
    }
    const access = await set(resolveGoogleFormsAccess$, args, signal);
    signal.throwIfAborted();
    if (access.kind !== "ok") {
      return access;
    }
    const hasConsumer = await set(hasEnabledGoogleFormsConsumer$, args, signal);
    if (!hasConsumer && args.activation === undefined) {
      return missingGoogleFormsConsumer(args.resetAutomationId);
    }
    const prepared = await set(
      prepareGoogleFormsWatch$,
      {
        ...args,
        topicName,
        accessToken: access.access.accessToken,
      },
      signal,
    );
    if (prepared?.kind === "error") {
      return {
        kind: "bad_request",
        message: prepared.message.includes("maximum 20")
          ? prepared.message
          : "Failed to register Google Forms watch for event automation setup",
      };
    }
    // Cursor seeding can paginate remote responses. Finish it before publication.
    const cursor = await prepareGoogleFormsCursor(
      {
        ...args,
        accessToken: access.access.accessToken,
      },
      signal,
    );
    signal.throwIfAborted();
    if (cursor?.kind === "error") {
      return {
        kind: "bad_request",
        message: "Unable to seed the Google Forms response cursor",
      };
    }
    const publication = {
      ...args,
      topicName,
      watch: prepared?.kind === "ok" ? prepared.value : null,
      cursor: cursor?.kind === "ok" ? cursor.value : null,
    };
    return args.activation === undefined
      ? await set(publishGoogleFormsWatch$, publication, signal)
      : await set(
          publishGoogleFormsActivation$,
          { ...publication, activation: args.activation },
          signal,
        );
  },
);

interface GoogleFormsWatchPublication {
  readonly orgId: string;
  readonly userId: string;
  readonly connectorId: string;
  readonly formId: string;
  readonly topicName: string;
  readonly watch: zInfer<typeof googleFormsWatchSchema> | null;
  readonly cursor: string | null;
  readonly resetAutomationId?: string;
  readonly activation?: GoogleFormsActivation;
}

const GOOGLE_FORMS_WATCH_CHANGED = {
  kind: "superseded",
  message: "Google Forms watch changed during setup; retry the request",
} as const;

function googleFormsCursorTargetCondition(args: {
  readonly automationId: string;
  readonly orgId: string;
  readonly userId: string;
  readonly connectorId: string;
  readonly formId: string;
}) {
  return and(
    eq(workflowAutomations.id, args.automationId),
    eq(workflowAutomations.orgId, args.orgId),
    eq(workflowAutomations.ownerUserId, args.userId),
    eq(workflowAutomations.eventType, "google-forms-response-submitted"),
    eq(workflowAutomations.eventConnectorId, args.connectorId),
    sql`${workflowAutomations.eventConfig} ->> 'connectorId' = ${args.connectorId}`,
    sql`${workflowAutomations.eventConfig} -> 'form' ->> 'id' = ${args.formId}`,
    eq(workflowAutomations.enabled, true),
  );
}

/** Reads the watch state for the publication, persisting a prepared watch. */
const upsertPreparedGoogleFormsWatchState$ = command(
  async (
    { set },
    args: GoogleFormsWatchPublication,
    signal: AbortSignal,
  ): Promise<GoogleFormsWatchStateRow | undefined> => {
    const db = set(writeDb$);
    if (args.watch === null) {
      const [current] = await db
        .select()
        .from(googleFormsWatchStates)
        .where(googleFormsWatchIdentityCondition(args))
        .limit(1);
      signal.throwIfAborted();
      return current;
    }
    const currentTime = nowDate();
    const [state] = await db
      .insert(googleFormsWatchStates)
      .values({
        orgId: args.orgId,
        userId: args.userId,
        connectorId: args.connectorId,
        formId: args.formId,
        watchId: args.watch.id,
        topicName: args.topicName,
        expireTime: watchExpireTime(args.watch),
        lastRenewedAt: currentTime,
        needsRewatch: false,
        createdAt: currentTime,
        updatedAt: currentTime,
      })
      .onConflictDoUpdate({
        target: [
          googleFormsWatchStates.connectorId,
          googleFormsWatchStates.formId,
        ],
        set: {
          watchId: args.watch.id,
          topicName: args.topicName,
          expireTime: watchExpireTime(args.watch),
          lastRenewedAt: currentTime,
          needsRewatch: false,
          updatedAt: currentTime,
        },
      })
      .returning();
    signal.throwIfAborted();
    return state;
  },
);

const publishGoogleFormsWatch$ = command(
  async (
    { set },
    args: GoogleFormsWatchPublication,
    signal: AbortSignal,
  ): Promise<EnsureGoogleFormsWatchResult> => {
    const db = set(writeDb$);
    const state = await set(upsertPreparedGoogleFormsWatchState$, args, signal);
    if (!state) {
      return GOOGLE_FORMS_WATCH_CHANGED;
    }
    if (args.resetAutomationId === undefined || args.cursor === null) {
      return { kind: "ok", watchStateId: state.id };
    }
    const timestamp = sql`${nowDate().toISOString()}::timestamp`;
    // Existing progress belongs to delivered responses, not watch preparation.
    // Repair only rebinds; explicit disable/source changes delete the old
    // cursor before a new baseline may be inserted.
    const seeded = (
      await db.execute(sql`INSERT INTO ${googleFormsAutomationCursors} (
        automation_id, watch_state_id, last_seen_submitted_time, created_at, updated_at
      )
      SELECT ${args.resetAutomationId}::uuid, ${state.id}::uuid, ${args.cursor},
        ${timestamp}, ${timestamp}
      WHERE EXISTS (
        SELECT 1 FROM ${workflowAutomations}
        WHERE ${googleFormsCursorTargetCondition({
          ...args,
          automationId: args.resetAutomationId,
        })}
      )
      ON CONFLICT (automation_id) DO UPDATE SET
        watch_state_id = EXCLUDED.watch_state_id,
        updated_at = EXCLUDED.updated_at
      RETURNING automation_id`)
    ).rowCount;
    signal.throwIfAborted();
    return seeded === 0
      ? {
          kind: "superseded",
          message:
            "Google Forms automation changed during watch setup; retry the request",
        }
      : { kind: "ok", watchStateId: state.id };
  },
);

function googleFormsWatchIdentityCondition(args: GoogleFormsWatchPublication) {
  return and(
    eq(googleFormsWatchStates.connectorId, args.connectorId),
    eq(googleFormsWatchStates.formId, args.formId),
    eq(googleFormsWatchStates.orgId, args.orgId),
    eq(googleFormsWatchStates.userId, args.userId),
  );
}

const publishGoogleFormsActivation$ = command(
  async (
    { set },
    args: GoogleFormsWatchPublication & {
      readonly activation: GoogleFormsActivation;
    },
    signal: AbortSignal,
  ): Promise<EnsureGoogleFormsWatchResult> => {
    const db = set(writeDb$);
    const { activation } = args;
    const cursor = args.cursor;
    if (cursor === null) {
      throw new Error("Google Forms activation requires its baseline");
    }
    const state = await set(upsertPreparedGoogleFormsWatchState$, args, signal);
    if (!state) {
      return GOOGLE_FORMS_WATCH_CHANGED;
    }
    const currentTime = nowDate();
    const columns = workflowAutomationColumns();
    const enabled = db.$with("enabled_google_forms_automation").as(
      db
        .update(workflowAutomations)
        .set({
          eventConnectorId: args.connectorId,
          eventConfig: activation.eventConfig,
          updatedAt: currentTime,
          enabled: true,
          nextRunAt: activation.nextRunAt,
          consecutiveFailures: 0,
          ...(activation.inheritedAutonomyBudget === undefined
            ? {}
            : { autonomyBudget: activation.inheritedAutonomyBudget }),
        })
        .where(
          and(
            eq(workflowAutomations.id, activation.automationId),
            eq(workflowAutomations.orgId, args.orgId),
            eq(workflowAutomations.ownerUserId, args.userId),
            eq(workflowAutomations.workflowId, activation.workflowId),
            eq(
              workflowAutomations.eventType,
              "google-forms-response-submitted",
            ),
            isNull(workflowAutomations.officialBlueprintKey),
            observedWorkflowAutomationCondition({
              id: activation.automationId,
              ...activation.automationSnapshot,
            }),
          ),
        )
        .returning({
          ...columns,
          observedUpdatedAt: columns.observedUpdatedAt.as("observedUpdatedAt"),
          observedXmin: columns.observedXmin.as("observedXmin"),
        }),
    );
    // Only the actual UPDATE row starts from the prepared activation baseline.
    const seededCursor = db.$with("seeded_google_forms_cursor").as(
      db
        .insert(googleFormsAutomationCursors)
        .select(
          db
            .select({
              automationId: enabled.id,
              watchStateId:
                sql`${sql.param(state.id, googleFormsAutomationCursors.watchStateId)}`
                  .mapWith(googleFormsAutomationCursors.watchStateId)
                  .as("watch_state_id"),
              lastSeenSubmittedTime:
                sql`${sql.param(cursor, googleFormsAutomationCursors.lastSeenSubmittedTime)}`
                  .mapWith(googleFormsAutomationCursors.lastSeenSubmittedTime)
                  .as("last_seen_submitted_time"),
              createdAt:
                sql`${sql.param(currentTime, googleFormsAutomationCursors.createdAt)}`
                  .mapWith(googleFormsAutomationCursors.createdAt)
                  .as("created_at"),
              updatedAt:
                sql`${sql.param(currentTime, googleFormsAutomationCursors.updatedAt)}`
                  .mapWith(googleFormsAutomationCursors.updatedAt)
                  .as("updated_at"),
            })
            .from(enabled),
        )
        .onConflictDoUpdate({
          target: googleFormsAutomationCursors.automationId,
          set: {
            watchStateId: state.id,
            lastSeenSubmittedTime: cursor,
            updatedAt: currentTime,
          },
        }),
    );
    // The cursor DML completes even though the result selects the enabled row.
    const [enabledAutomation] = await db
      .with(enabled, seededCursor)
      .select()
      .from(enabled);
    signal.throwIfAborted();
    return enabledAutomation
      ? { kind: "ok", watchStateId: state.id, enabledAutomation }
      : {
          kind: "superseded",
          message:
            "Google Forms automation changed during watch setup; retry the request",
        };
  },
);

const markGoogleFormsWatchForRetry$ = command(
  async (
    { set },
    state: GoogleFormsWatchStateRow,
    signal: AbortSignal,
  ): Promise<void> => {
    const db = set(writeDb$);
    await db
      .update(googleFormsWatchStates)
      .set({ needsRewatch: true, updatedAt: nowDate() })
      .where(googleFormsWatchResourceCondition(state));
    signal.throwIfAborted();
  },
);

/** A provider reply owns only the resource and expiration it observed. */
function googleFormsWatchResourceCondition(state: GoogleFormsWatchStateRow) {
  return and(
    eq(googleFormsWatchStates.id, state.id),
    eq(googleFormsWatchStates.orgId, state.orgId),
    eq(googleFormsWatchStates.userId, state.userId),
    eq(googleFormsWatchStates.connectorId, state.connectorId),
    eq(googleFormsWatchStates.formId, state.formId),
    eq(googleFormsWatchStates.watchId, state.watchId),
    eq(googleFormsWatchStates.topicName, state.topicName),
    eq(googleFormsWatchStates.expireTime, state.expireTime),
    eq(googleFormsWatchStates.needsRewatch, state.needsRewatch),
  );
}

function googleFormsWatchProgressIsReferenced(state: GoogleFormsWatchStateRow) {
  return exists(
    sql`(SELECT 1 FROM ${workflowAutomations} WHERE ${enabledGoogleFormsConsumerCondition(state)})`,
  );
}

const stopGoogleFormsWatchState$ = command(
  async (
    { set },
    args: {
      readonly state: GoogleFormsWatchStateRow;
      readonly accessToken: string;
    },
    signal: AbortSignal,
  ): Promise<GoogleFormsWatchReconcileResult> => {
    const db = set(writeDb$);
    const deleted = await deleteGoogleFormsWatch(
      {
        accessToken: args.accessToken,
        formId: args.state.formId,
        watchId: args.state.watchId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (deleted.kind !== "ok" && !missingGoogleFormsWatch(deleted)) {
      await set(markGoogleFormsWatchForRetry$, args.state, signal);
      signal.throwIfAborted();
      return { kind: "failed" };
    }
    // Stopping the provider resource must not cascade away an intended same-source
    // interval. Manual stop/source replacement already discard their cursors.
    // A concurrent recovery may have adopted another provider resource; this
    // reply cannot delete or mark that newer resource by the shared local id.
    const referenced = googleFormsWatchProgressIsReferenced(args.state);
    const deletedState = db.$with("deleted_google_forms_watch").as(
      db
        .delete(googleFormsWatchStates)
        .where(
          and(googleFormsWatchResourceCondition(args.state), not(referenced)),
        )
        .returning({ id: googleFormsWatchStates.id }),
    );
    // Consume the actual deleted identity: only its surviving exact resource
    // can be marked for recreation. Both branches retain the statement snapshot.
    await db
      .with(deletedState)
      .update(googleFormsWatchStates)
      .set({ needsRewatch: true, updatedAt: nowDate() })
      .where(
        and(
          googleFormsWatchResourceCondition(args.state),
          notExists(
            db
              .select({ id: deletedState.id })
              .from(deletedState)
              .where(eq(deletedState.id, googleFormsWatchStates.id)),
          ),
        ),
      );
    signal.throwIfAborted();
    return { kind: "stopped" };
  },
);

export const reconcileGoogleFormsWatchState$ = command(
  async (
    { set },
    args: {
      readonly state: GoogleFormsWatchStateRow;
      readonly renewBefore?: Date;
    },
    signal: AbortSignal,
  ): Promise<GoogleFormsWatchReconcileResult> => {
    const db = set(writeDb$);
    const [loaded] = await db
      .select({
        ...getTableColumns(googleFormsWatchStates),
        hasConsumer: googleFormsStateHasEnabledConsumerSql(),
      })
      .from(googleFormsWatchStates)
      .where(eq(googleFormsWatchStates.id, args.state.id))
      .limit(1);
    signal.throwIfAborted();
    if (!loaded) {
      return { kind: "unchanged" };
    }
    const { hasConsumer, ...state } = loaded;
    const access = await set(resolveGoogleFormsAccess$, state, signal);
    signal.throwIfAborted();
    if (access.kind !== "ok") {
      await set(markGoogleFormsWatchForRetry$, state, signal);
      signal.throwIfAborted();
      return { kind: "failed" };
    }
    if (!hasConsumer) {
      return await set(
        stopGoogleFormsWatchState$,
        { state, accessToken: access.access.accessToken },
        signal,
      );
    }
    if (args.renewBefore === undefined) {
      return { kind: "unchanged" };
    }
    // A successful remote stop followed by a failed/stale local write leaves a
    // healthy-looking row. Inspect provider authority even before local expiry.
    const listed = await listGoogleFormsWatches(
      { accessToken: access.access.accessToken, formId: state.formId },
      signal,
    );
    signal.throwIfAborted();
    if (listed.kind !== "ok") {
      await set(markGoogleFormsWatchForRetry$, state, signal);
      signal.throwIfAborted();
      return { kind: "failed" };
    }
    const remote = listed.value.watches?.find((watch) => {
      return (
        watch.id === state.watchId &&
        watch.target?.topic.topicName === state.topicName
      );
    });
    const renewalDue =
      state.needsRewatch ||
      state.expireTime.getTime() <= args.renewBefore.getTime();
    if (remote && !renewalDue) {
      return { kind: "unchanged" };
    }
    const renewAttempt = remote
      ? await renewGoogleFormsWatch(
          {
            accessToken: access.access.accessToken,
            formId: state.formId,
            watchId: state.watchId,
          },
          signal,
        )
      : null;
    const renewed =
      renewAttempt &&
      (renewAttempt.kind === "ok" || !missingGoogleFormsWatch(renewAttempt))
        ? renewAttempt
        : await createOrAdoptGoogleFormsWatch(
            {
              accessToken: access.access.accessToken,
              formId: state.formId,
              topicName: state.topicName,
            },
            signal,
          );
    signal.throwIfAborted();
    if (renewed.kind !== "ok") {
      await set(markGoogleFormsWatchForRetry$, state, signal);
      signal.throwIfAborted();
      return { kind: "failed" };
    }
    const watch = renewed.value;
    const currentTime = nowDate();
    const updated = await db
      .update(googleFormsWatchStates)
      .set({
        watchId: watch.id,
        expireTime: watchExpireTime(watch),
        lastRenewedAt: currentTime,
        needsRewatch: false,
        updatedAt: currentTime,
      })
      .where(googleFormsWatchResourceCondition(state));
    signal.throwIfAborted();
    if (updated.rowCount === 0) {
      return { kind: "unchanged" };
    }
    return { kind: watch.id === state.watchId ? "renewed" : "created" };
  },
);

export const reprojectGoogleFormsAutomationOwnership$ = command(
  async (
    { set },
    args: { readonly orgId: string; readonly userId: string },
    signal: AbortSignal,
  ): Promise<void> => {
    const db = set(writeDb$);
    // One conditional UPDATE computes each target from the member's current
    // account set and default; an account change committed after its
    // snapshot is picked up by the next repair.
    await db.execute(googleFormsAccountProjectionStatement(args));
    signal.throwIfAborted();
  },
);

export const prepareGoogleFormsWatchesForOwner$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly userId: string;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const db = get(db$);
    await set(reprojectGoogleFormsAutomationOwnership$, args, signal);
    signal.throwIfAborted();

    const automations = await db
      .select({
        id: workflowAutomations.id,
        eventConfig: workflowAutomations.eventConfig,
        connectorId: workflowAutomations.eventConnectorId,
        cursorWatchStateId: googleFormsAutomationCursors.watchStateId,
        watchConnectorId: googleFormsWatchStates.connectorId,
        watchFormId: googleFormsWatchStates.formId,
        watchOrgId: googleFormsWatchStates.orgId,
        watchUserId: googleFormsWatchStates.userId,
      })
      .from(workflowAutomations)
      .leftJoin(
        googleFormsAutomationCursors,
        eq(googleFormsAutomationCursors.automationId, workflowAutomations.id),
      )
      .leftJoin(
        googleFormsWatchStates,
        eq(
          googleFormsWatchStates.id,
          googleFormsAutomationCursors.watchStateId,
        ),
      )
      .where(
        and(
          eq(workflowAutomations.orgId, args.orgId),
          eq(workflowAutomations.ownerUserId, args.userId),
          eq(workflowAutomations.enabled, true),
          eq(workflowAutomations.kind, "event"),
          eq(workflowAutomations.eventType, "google-forms-response-submitted"),
        ),
      );
    signal.throwIfAborted();
    let succeeded = true;
    for (const automation of automations) {
      const config = googleFormsResponseSubmittedEventConfigSchema.parse(
        automation.eventConfig,
      );
      const connectorId = automation.connectorId;
      if (connectorId === null) {
        continue;
      }
      const cursorIsExact =
        automation.cursorWatchStateId !== null &&
        automation.watchConnectorId === automation.connectorId &&
        automation.watchFormId === config.form.id &&
        automation.watchOrgId === args.orgId &&
        automation.watchUserId === args.userId &&
        config.connectorId === automation.connectorId;
      if (cursorIsExact) {
        continue;
      }
      const ensured = await set(
        ensureGoogleFormsWatchForUser$,
        {
          orgId: args.orgId,
          userId: args.userId,
          connectorId,
          formId: config.form.id,
          resetAutomationId: automation.id,
        },
        signal,
      );
      signal.throwIfAborted();
      succeeded &&= ensured.kind === "ok";
    }
    return succeeded;
  },
);

export const reconcileGoogleFormsWatchesForOwner$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly renewBefore?: Date;
    },
    signal: AbortSignal,
  ): Promise<{ readonly renewed: number; readonly failed: number }> => {
    const db = get(db$);
    const prepared = await set(
      prepareGoogleFormsWatchesForOwner$,
      args,
      signal,
    );
    signal.throwIfAborted();
    let renewed = 0;
    let failed = prepared ? 0 : 1;
    const states = await db
      .select()
      .from(googleFormsWatchStates)
      .where(
        and(
          eq(googleFormsWatchStates.orgId, args.orgId),
          eq(googleFormsWatchStates.userId, args.userId),
        ),
      )
      .orderBy(asc(googleFormsWatchStates.expireTime));
    signal.throwIfAborted();
    for (const state of states) {
      const result = await set(
        reconcileGoogleFormsWatchState$,
        {
          state,
          ...(args.renewBefore === undefined
            ? {}
            : { renewBefore: args.renewBefore }),
        },
        signal,
      );
      signal.throwIfAborted();
      renewed += result.kind === "renewed" || result.kind === "created" ? 1 : 0;
      failed += result.kind === "failed" ? 1 : 0;
    }
    return { renewed, failed };
  },
);

export const reconcileGoogleFormsWatchesForUser$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    return (
      (await set(reconcileGoogleFormsWatchesForOwner$, args, signal)).failed ===
      0
    );
  },
);

export function googleFormsTimestampMicros(value: string): bigint {
  const match = GOOGLE_TIMESTAMP_PATTERN.exec(value);
  if (!match) {
    throw new Error(`Invalid Google Forms timestamp: ${value}`);
  }
  const [, year, month, day, hour, minute, second, fraction = ""] = match;
  if (!year || !month || !day || !hour || !minute || !second) {
    throw new Error(`Invalid Google Forms timestamp: ${value}`);
  }
  const wholeSecond = Date.UTC(
    Number(year),
    Number(month) - 1,
    Number(day),
    Number(hour),
    Number(minute),
    Number(second),
  );
  return BigInt(wholeSecond) * 1000n + BigInt(fraction.padEnd(6, "0"));
}

const FORM_EDIT_LINK_GUIDANCE =
  "Please open the form's edit page and copy the link from the address bar";

const UNPUBLISHED_FORM_WARNING =
  "This Google Form is not accepting responses yet. Publish it before expecting response events.";

const googleFormSchema = object({
  formId: string(),
  info: object({ title: string() }),
  publishSettings: object({
    publishState: object({
      isPublished: boolean().optional(),
      isAcceptingResponses: boolean().optional(),
    })
      .passthrough()
      .optional(),
  })
    .passthrough()
    .optional(),
});

function canonicalFormUrl(formId: string): string {
  return `https://docs.google.com/forms/d/${formId}/edit`;
}

function googleFormIdFromUrl(
  value: string,
):
  | { readonly kind: "ok"; readonly formId: string }
  | { readonly kind: "bad_request"; readonly message: string } {
  const trimmed = value.trim();
  if (/^[A-Za-z0-9_-]+$/.test(trimmed)) {
    return { kind: "ok", formId: trimmed };
  }
  const parsed = safeUrlParse(trimmed);
  if (!parsed) {
    return { kind: "bad_request", message: FORM_EDIT_LINK_GUIDANCE };
  }
  if (
    parsed.hostname === "forms.gle" ||
    parsed.hostname !== "docs.google.com"
  ) {
    return { kind: "bad_request", message: FORM_EDIT_LINK_GUIDANCE };
  }
  if (parsed.pathname.startsWith("/forms/d/e/")) {
    return { kind: "bad_request", message: FORM_EDIT_LINK_GUIDANCE };
  }
  const match = /^\/forms\/d\/([A-Za-z0-9_-]+)(?:\/|$)/.exec(parsed.pathname);
  return match?.[1]
    ? { kind: "ok", formId: match[1] }
    : { kind: "bad_request", message: FORM_EDIT_LINK_GUIDANCE };
}

async function fetchGoogleForm(
  args: {
    readonly accessToken: string;
    readonly formId: string;
  },
  signal: AbortSignal,
): Promise<GoogleFormsFetchResult<zInfer<typeof googleFormSchema>>> {
  return await googleFormsFetchJson(
    {
      schema: googleFormSchema,
      accessToken: args.accessToken,
      url: formApiUrl(args.formId),
      init: { method: "GET" },
    },
    signal,
  );
}

function formIsNotAcceptingResponses(
  form: zInfer<typeof googleFormSchema>,
): boolean {
  return (
    form.publishSettings?.publishState?.isPublished !== true ||
    form.publishSettings?.publishState?.isAcceptingResponses !== true
  );
}

export const prepareGoogleFormsResponseEventConfigForPersist$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly connectorId: string;
      readonly eventConfig: GoogleFormsResponseSubmittedEventCreateConfig;
    },
    signal: AbortSignal,
  ): Promise<
    | {
        readonly kind: "ok";
        readonly eventConfig: GoogleFormsResponseSubmittedEventConfig;
        readonly seedCursor: string;
        readonly warning?: string;
      }
    | { readonly kind: "bad-request"; readonly message: string }
  > => {
    const parsedId = googleFormIdFromUrl(args.eventConfig.formUrl);
    if (parsedId.kind !== "ok") {
      return { kind: "bad-request", message: parsedId.message };
    }
    if (!googleFormsPubSubTopicName()) {
      return { kind: "bad-request", message: PUBSUB_CONFIGURATION_ERROR };
    }
    const access = await set(
      resolveGoogleFormsAccess$,
      {
        orgId: args.orgId,
        userId: args.userId,
        connectorId: args.connectorId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (access.kind !== "ok") {
      return { kind: "bad-request", message: access.message };
    }
    const form = await fetchGoogleForm(
      {
        accessToken: access.access.accessToken,
        formId: parsedId.formId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (form.kind !== "ok") {
      return {
        kind: "bad-request",
        message:
          form.status === 403 || form.status === 404
            ? "You do not have access to this form, or it does not exist"
            : "Unable to read that Google Form with the connected account",
      };
    }
    const cursor = await newestGoogleFormResponseTime(
      {
        accessToken: access.access.accessToken,
        formId: parsedId.formId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (cursor.kind !== "ok") {
      return {
        kind: "bad-request",
        message: "Unable to read responses for that Google Form",
      };
    }
    return {
      kind: "ok",
      eventConfig: {
        provider: "google-forms",
        event: "response_submitted",
        connectorId: access.access.connectorId,
        form: {
          id: form.value.formId,
          title: form.value.info.title,
          url: canonicalFormUrl(form.value.formId),
        },
      },
      seedCursor: cursor.value,
      ...(formIsNotAcceptingResponses(form.value)
        ? { warning: UNPUBLISHED_FORM_WARNING }
        : {}),
    };
  },
);

export const readGoogleFormsActivationAccount$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly workflowId: string;
    },
    signal: AbortSignal,
  ): Promise<string | null> => {
    return await set(
      readWorkflowAutomationConnectorAccount$,
      { ...args, connectorSlug: "google-forms" },
      signal,
    );
  },
);

export interface PendingGoogleFormsWatchStop {
  readonly accessToken: string;
  readonly watches: readonly {
    readonly formId: string;
    readonly watchId: string;
  }[];
}

export const prepareGoogleFormsWatchStopForConnector$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly connectorId: string;
    },
    signal: AbortSignal,
  ): Promise<PendingGoogleFormsWatchStop | null> => {
    const access = await set(resolveGoogleFormsAccess$, args, signal);
    signal.throwIfAborted();
    if (access.kind !== "ok") {
      return null;
    }
    const db = get(db$);
    const states = await db
      .select({
        formId: googleFormsWatchStates.formId,
        watchId: googleFormsWatchStates.watchId,
      })
      .from(googleFormsWatchStates)
      .where(eq(googleFormsWatchStates.connectorId, args.connectorId));
    signal.throwIfAborted();
    return { accessToken: access.access.accessToken, watches: states };
  },
);

export async function stopPreparedGoogleFormsWatches(
  pending: PendingGoogleFormsWatchStop,
  signal: AbortSignal,
): Promise<void> {
  let failed = false;
  for (const watch of pending.watches) {
    const deleted = await deleteGoogleFormsWatch(
      {
        accessToken: pending.accessToken,
        formId: watch.formId,
        watchId: watch.watchId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (deleted.kind !== "ok" && !missingGoogleFormsWatch(deleted)) {
      failed = true;
    }
  }
  if (failed) {
    throw new Error("Failed to stop one or more Google Forms watches");
  }
}
