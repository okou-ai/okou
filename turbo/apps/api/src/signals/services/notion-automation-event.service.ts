import {
  configuredProjectionColumns,
  ownerProjectionSelection,
  ownerProjectionCondition,
} from "./workflow-automation-account-projection.service";
import { automationWorkflowJoinCondition } from "./workflow-visibility";
import {
  notionChildPageCreatedEventConfigSchema,
  notionDatabaseItemCreatedEventConfigSchema,
  notionPageContentUpdatedEventConfigSchema,
  type NotionChildPageCreatedEventConfig,
  type NotionDatabaseItemCreatedEventConfig,
  type NotionDataSourceReference,
  type NotionPageContentUpdatedEventConfig,
  type NotionPageContentUpdatedScope,
  type NotionPageReference,
} from "@okouai/api-contracts/contracts/workflows";
import { connectors } from "@okouai/db/runtime/connector";
import {
  notionWebhookEvents,
  notionWebhookSecrets,
  notionWorkflowPendingEvents,
  type NotionWorkflowPendingEventContext,
} from "@okouai/db/schema/notion-event";
import {
  workflows,
  workflowUserAutomationThreads,
} from "@okouai/db/schema/workflow";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { command } from "ccstate";
import {
  and,
  asc,
  count,
  desc,
  eq,
  exists,
  getTableColumns,
  inArray,
  isNull,
  lte,
  notExists,
  or,
  sql,
} from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { Buffer } from "node:buffer";
import { createHmac, timingSafeEqual } from "node:crypto";
import {
  array,
  iso,
  number,
  object,
  string,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

import {
  pgBooleanDecoder,
  zodDriverValueDecoder,
} from "../../lib/db-structured-result";
import { logger } from "../../lib/log";
import { isForeignKeyViolation } from "../../lib/pg-errors";
import { now, nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import { safeJsonParse, settle } from "../utils";
import { resolveNotionCredentialAccess$ } from "./automation-connector-access.service";
import { workflowAutomationColumns } from "./autonomy-budget-schema.service";
import {
  decryptStoredSecretValue,
  encryptStoredSecretValue,
} from "./crypto.utils";
import {
  readWorkflowAutomationConnectorAccount$,
  workflowAutomationBoundConnectorEligibleSql,
  workflowAutomationConnectorSelectionSql,
} from "./workflow-automation-account.service";
import type {
  AutomationRow,
  RunWorkflowAutomationResult,
} from "./workflow-automation-enqueue.service";
import { runWorkflowAutomationNow$ } from "./workflow-automation-run.service";
import { NotionAutomationSourceChangedError } from "./workflow-notion-queue.service";
import {
  NOTION_ACCOUNT_CHANGED_SKIP_REASON,
  notionPendingEventsSkipWrite,
  notionAutomationProjectionValues,
  notionConfigConnectorId,
} from "./notion-automation-account.service";
import type { WorkflowAutomationContext } from "./workflow-automation-context.service";
import {
  type NotionPageResponse,
  type NotionAutomationEventType,
  normalizeNotionUuid,
  notionTitleFromProperties,
  notionPageReference,
  notionPageParentDataSourceId,
  notionDataSourceReference,
  pageIsUsable,
  retrieveNotionPage,
  retrieveNotionDataSource,
  validateNotionEventConfigForConnector$,
} from "./notion-automation-preparation.service";

const log = logger("api:notion-automation-event");

const NOTION_CHILD_PAGE_SETTLE_MS = 15 * 60 * 1000;

const NOTION_PENDING_RETRY_MS = 5 * 60 * 1000;

const NOTION_PENDING_MAX_ATTEMPTS = 8;

const NOTION_PENDING_BATCH_SIZE = 25;

const NOTION_VALIDATION_ISSUE_LOG_LIMIT = 10;

const NOTION_CHILD_PAGE_MOVED_SKIP_REASON =
  "Notion page is no longer a direct child of the configured parent";

const NOTION_DATABASE_ITEM_MOVED_SKIP_REASON =
  "Notion page is no longer inside the configured data source";

const NOTION_PAGE_CONTENT_UPDATED_MOVED_SKIP_REASON =
  "Notion page is no longer inside the configured content update scope";

const notionAuthorSchema = object({
  id: string(),
  type: zEnum(["person", "bot", "agent"]),
}).passthrough();

const notionEntitySchema = object({
  id: uuid(),
  type: string(),
}).passthrough();

const notionParentDataSchema = object({
  id: string().optional(),
  type: string().optional(),
  data_source_id: string().optional(),
}).passthrough();

const notionWebhookVerificationSchema = object({
  verification_token: string().min(1),
}).passthrough();

const notionWebhookEventTypeSchema = zEnum([
  "page.created",
  "page.content_updated",
  "page.properties_updated",
]);

const notionWebhookLogMetadataSchema = object({
  id: string().optional(),
  type: string().optional(),
  subscription_id: string().optional(),
  api_version: string().optional(),
  attempt_number: number().optional(),
})
  .passthrough()
  .transform((value) => {
    return {
      notionEventId: value.id,
      notionEventType: value.type,
      notionSubscriptionId: value.subscription_id,
      notionApiVersion: value.api_version,
      attemptNumber: value.attempt_number,
    };
  });

const notionWebhookEventSchema = object({
  id: uuid(),
  timestamp: iso.datetime(),
  workspace_id: uuid(),
  workspace_name: string().optional(),
  subscription_id: uuid(),
  integration_id: uuid(),
  type: notionWebhookEventTypeSchema,
  authors: array(notionAuthorSchema).default([]),
  accessible_by: array(notionAuthorSchema).optional(),
  attempt_number: number().int().positive().optional(),
  entity: notionEntitySchema,
  data: object({
    parent: notionParentDataSchema.optional(),
  })
    .passthrough()
    .default({}),
}).passthrough();

type NotionWebhookEvent = zInfer<typeof notionWebhookEventSchema>;

type NotionPendingRow = typeof notionWorkflowPendingEvents.$inferSelect;

type NotionWebhookDispatchResult =
  | {
      readonly kind: "ok";
      readonly webhookKind: "verification" | "event";
      readonly pending: number;
      readonly refreshed: number;
      readonly duplicates: number;
    }
  | { readonly kind: "unauthorized" }
  | { readonly kind: "bad_request"; readonly message: string }
  | { readonly kind: "config_error"; readonly message: string }
  | { readonly kind: "provider_unavailable"; readonly message: string };

const ACKNOWLEDGED_NOTION_EVENT_RESULT = {
  kind: "ok",
  webhookKind: "event",
  pending: 0,
  refreshed: 0,
  duplicates: 0,
} as const satisfies NotionWebhookDispatchResult;

const DUPLICATE_NOTION_EVENT_RESULT = {
  ...ACKNOWLEDGED_NOTION_EVENT_RESULT,
  duplicates: 1,
} as const satisfies NotionWebhookDispatchResult;

type ExecuteDueNotionEventsResult = {
  readonly executed: number;
  readonly skipped: number;
};

type DueNotionAutomationRow = {
  readonly automation: AutomationRow;
  readonly workflowName: string;
  readonly chatThreadId: string | null;
};

function notionPageParentPageId(page: NotionPageResponse): string | null {
  return page.parent.type === "page_id" ? page.parent.page_id : null;
}

function notionEventContext(
  event: NotionWebhookEvent,
): NotionWorkflowPendingEventContext {
  return {
    workspaceId: event.workspace_id,
    workspaceName: event.workspace_name ?? null,
    authors: event.authors.map((author) => {
      return {
        id: author.id,
        type: author.type,
      };
    }),
    attemptNumber: event.attempt_number ?? null,
  };
}

const storeVerificationToken$ = command(
  async (
    { set },
    args: {
      readonly token: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const db = set(writeDb$);
    const currentTime = nowDate();
    const encryptedVerificationToken = await encryptStoredSecretValue(
      args.token,
    );
    signal.throwIfAborted();
    const retiredSecrets = db
      .$with("retired_secrets")
      .as(
        db
          .update(notionWebhookSecrets)
          .set({ active: false, updatedAt: currentTime })
          .where(eq(notionWebhookSecrets.active, true))
          .returning({ id: notionWebhookSecrets.id }),
      );
    await db
      .with(retiredSecrets)
      .insert(notionWebhookSecrets)
      .values({
        // Consume the retirement before checking the single-active unique index.
        // The aggregate yields one value even when there is no previous secret.
        encryptedVerificationToken: sql`(
        SELECT ${encryptedVerificationToken}
        FROM (SELECT ${count()} FROM ${retiredSecrets}) AS retirement
      )`,
        active: true,
        createdAt: currentTime,
        updatedAt: currentTime,
      });
    signal.throwIfAborted();
  },
);

const activeVerificationTokenExists$ = command(
  async ({ set }, signal: AbortSignal): Promise<boolean> => {
    const db = set(writeDb$);
    const rows = await db
      .select({ id: notionWebhookSecrets.id })
      .from(notionWebhookSecrets)
      .where(eq(notionWebhookSecrets.active, true))
      .limit(1);
    signal.throwIfAborted();
    return rows.length > 0;
  },
);

const loadActiveVerificationTokens$ = command(
  async ({ set }, signal: AbortSignal): Promise<readonly string[]> => {
    const db = set(writeDb$);
    const rows = await db
      .select({
        encryptedVerificationToken:
          notionWebhookSecrets.encryptedVerificationToken,
      })
      .from(notionWebhookSecrets)
      .where(eq(notionWebhookSecrets.active, true))
      .orderBy(desc(notionWebhookSecrets.createdAt));
    signal.throwIfAborted();
    return await Promise.all(
      rows.map((row) => {
        return decryptStoredSecretValue(row.encryptedVerificationToken);
      }),
    );
  },
);

function signatureMatches(args: {
  readonly rawBody: string;
  readonly signature: string;
  readonly token: string;
}): boolean {
  const calculated = `sha256=${createHmac("sha256", args.token)
    .update(args.rawBody)
    .digest("hex")}`;
  const calculatedBuffer = Buffer.from(calculated);
  const signatureBuffer = Buffer.from(args.signature);
  return (
    calculatedBuffer.byteLength === signatureBuffer.byteLength &&
    timingSafeEqual(calculatedBuffer, signatureBuffer)
  );
}

function verifyNotionSignature(args: {
  readonly rawBody: string;
  readonly signature: string | null;
  readonly tokens: readonly string[];
}): boolean {
  const signature = args.signature;
  if (!signature) {
    return false;
  }
  return args.tokens.some((token) => {
    return signatureMatches({
      rawBody: args.rawBody,
      signature,
      token,
    });
  });
}

function eventPageParentId(event: NotionWebhookEvent): string | null {
  const parent = event.data.parent;
  if (!parent || parent.data_source_id) {
    return null;
  }
  if (parent.type && parent.type !== "page" && parent.type !== "page_id") {
    return null;
  }
  return parent.id ? normalizeNotionUuid(parent.id) : null;
}

function eventDataSourceParentId(event: NotionWebhookEvent): string | null {
  const parent = event.data.parent;
  if (!parent) {
    return null;
  }
  if (parent.data_source_id) {
    return normalizeNotionUuid(parent.data_source_id);
  }
  if (parent.type !== "data_source" && parent.type !== "data_source_id") {
    return null;
  }
  return parent.id ? normalizeNotionUuid(parent.id) : null;
}

function eventPageId(event: NotionWebhookEvent): string | null {
  return event.entity.type === "page"
    ? normalizeNotionUuid(event.entity.id)
    : null;
}

function eventTimestamp(event: NotionWebhookEvent): Date {
  return new Date(event.timestamp);
}

function runAfterForEvent(event: NotionWebhookEvent): Date {
  return new Date(
    eventTimestamp(event).getTime() + NOTION_CHILD_PAGE_SETTLE_MS,
  );
}

const insertNotionWebhookEvent$ = command(
  async (
    { set },
    args: {
      readonly event: NotionWebhookEvent;
      readonly pageId: string | null;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const db = set(writeDb$);
    const [inserted] = await db
      .insert(notionWebhookEvents)
      .values({
        notionEventId: args.event.id,
        eventType: args.event.type,
        pageId: args.pageId,
        receivedAt: nowDate(),
        createdAt: nowDate(),
      })
      .onConflictDoNothing()
      .returning({ id: notionWebhookEvents.id });
    signal.throwIfAborted();
    return inserted !== undefined;
  },
);

function notionWebhookSourceMatchesSql(event: NotionWebhookEvent) {
  if (event.accessible_by === undefined) {
    return sql`true`;
  }
  const accessibleUsers = event.accessible_by
    .filter((entry) => {
      return entry.type === "person";
    })
    .map((entry) => {
      return entry.id;
    });
  // Notion OAuth stores the authorizing user's ID as the connector external ID.
  return exists(
    new QueryBuilder()
      .select({ id: connectors.id })
      .from(connectors)
      .where(
        and(
          eq(connectors.id, workflowAutomations.eventConnectorId),
          inArray(connectors.externalId, accessibleUsers),
        ),
      ),
  );
}

interface NotionWebhookAutomation {
  readonly automation: AutomationRow;
  readonly eligible: boolean;
  readonly sourceMatches: boolean;
}

const queryNotionAutomations$ = command(
  async (
    { set },
    args: {
      readonly eventType: NotionAutomationEventType;
      readonly event: NotionWebhookEvent;
      readonly beforeReceipt?: boolean;
    },
    signal: AbortSignal,
  ): Promise<readonly NotionWebhookAutomation[]> => {
    const db = set(writeDb$);
    const existingReceipt = db
      .select({ id: notionWebhookEvents.id })
      .from(notionWebhookEvents)
      .where(eq(notionWebhookEvents.notionEventId, args.event.id));
    const rows = await db
      .select({
        automation: workflowAutomationColumns(),
        eligible:
          workflowAutomationBoundConnectorEligibleSql("notion").mapWith(
            pgBooleanDecoder,
          ),
        sourceMatches: notionWebhookSourceMatchesSql(args.event).mapWith(
          pgBooleanDecoder,
        ),
      })
      .from(workflowAutomations)
      .where(
        and(
          eq(workflowAutomations.kind, "event"),
          eq(workflowAutomations.enabled, true),
          eq(workflowAutomations.eventType, args.eventType),
          notionWebhookScopeCondition(args.eventType, args.event),
          args.beforeReceipt ? notExists(existingReceipt) : undefined,
        ),
      );
    signal.throwIfAborted();
    return rows;
  },
);

type NotionProjectionObservation = Pick<
  AutomationRow,
  | "id"
  | "orgId"
  | "ownerUserId"
  | "workflowId"
  | "eventType"
  | "eventConfig"
  | "eventConnectorId"
>;

interface NotionProjectionUpdate {
  readonly automation: NotionProjectionObservation;
  readonly selectedConnectorId: string | null;
  readonly values: NonNullable<
    ReturnType<typeof notionAutomationProjectionValues>
  >;
}

function notionProjectionScope(automation: NotionProjectionObservation) {
  return {
    orgId: automation.orgId,
    userId: automation.ownerUserId,
    workflowId: automation.workflowId,
    connectorSlug: "notion" as const,
  };
}

const selectNotionProjectionUpdate$ = command(
  async (
    { set },
    automation: NotionProjectionObservation,
    signal: AbortSignal,
  ): Promise<NotionProjectionUpdate | null> => {
    const selectedConnectorId = await set(
      readWorkflowAutomationConnectorAccount$,
      notionProjectionScope(automation),
      signal,
    );
    const values = notionAutomationProjectionValues(
      automation,
      selectedConnectorId,
    );
    return values === null ? null : { automation, selectedConnectorId, values };
  },
);

const publishNotionProjectionUpdate$ = command(
  async (
    { set },
    update: NotionProjectionUpdate,
    requireEnabled: boolean,
    signal: AbortSignal,
  ): Promise<void> => {
    const db = set(writeDb$);
    const { automation, selectedConnectorId, values } = update;
    const scope = notionProjectionScope(automation);
    const selectionSql = workflowAutomationConnectorSelectionSql({
      ...scope,
      workflowId: sql`${scope.workflowId}`,
    });
    // Only retarget the observed resource if the selection still resolves to
    // the prepared account. A concurrent reconfiguration owns its new scope.
    const retargeted = db.$with("retargeted_notion_automation").as(
      db
        .update(workflowAutomations)
        .set(values)
        .where(
          and(
            eq(workflowAutomations.id, automation.id),
            ownerProjectionCondition(scope, "notion"),
            eq(workflowAutomations.workflowId, automation.workflowId),
            sql`${workflowAutomations.eventType} IS NOT DISTINCT FROM ${automation.eventType}`,
            requireEnabled ? eq(workflowAutomations.enabled, true) : undefined,
            sql`${workflowAutomations.eventConnectorId} IS NOT DISTINCT FROM ${automation.eventConnectorId}::uuid`,
            automation.eventConfig === null
              ? isNull(workflowAutomations.eventConfig)
              : eq(workflowAutomations.eventConfig, automation.eventConfig),
            sql`(${selectionSql}) IS NOT DISTINCT FROM ${selectedConnectorId}::uuid`,
          ),
        )
        .returning({ id: workflowAutomations.id }),
    );
    const pending = notionPendingEventsSkipWrite(
      inArray(
        notionWorkflowPendingEvents.automationId,
        db.select({ id: retargeted.id }).from(retargeted),
      ),
      NOTION_ACCOUNT_CHANGED_SKIP_REASON,
    );
    await db
      .with(retargeted)
      .update(pending.table)
      .set(pending.values)
      .where(pending.where);
    signal.throwIfAborted();
  },
);

export const repairNotionAutomationAccountProjectionsForOwner$ = command(
  async (
    { set },
    owner: { readonly orgId: string; readonly userId: string },
    signal: AbortSignal,
  ): Promise<void> => {
    const rows = await set(writeDb$)
      .select({
        ...configuredProjectionColumns(),
        orgId: workflowAutomations.orgId,
        ownerUserId: workflowAutomations.ownerUserId,
        selectedConnectorId: ownerProjectionSelection(owner, "notion").mapWith(
          zodDriverValueDecoder(uuid().nullable()),
        ),
      })
      .from(workflowAutomations)
      .where(ownerProjectionCondition(owner, "notion"))
      .orderBy(asc(workflowAutomations.id));
    signal.throwIfAborted();
    for (const automation of rows) {
      const { selectedConnectorId } = automation;
      const values = notionAutomationProjectionValues(
        automation,
        selectedConnectorId,
      );
      if (values !== null) {
        await set(
          publishNotionProjectionUpdate$,
          { automation, selectedConnectorId, values },
          false,
          signal,
        );
      }
    }
  },
);

function notionWebhookScopeCondition(
  eventType: NotionAutomationEventType,
  event: NotionWebhookEvent,
) {
  const config = workflowAutomations.eventConfig;
  switch (eventType) {
    case "notion-child-page-created": {
      return eq(sql`${config}->'parentPage'->>'id'`, eventPageParentId(event));
    }
    case "notion-database-item-created": {
      return eq(
        sql`${config}->'dataSource'->>'id'`,
        eventDataSourceParentId(event),
      );
    }
    case "notion-page-content-updated": {
      const dataSourceId = eventDataSourceParentId(event);
      // Without a data-source identity, retain the provider's current parent
      // lookup, including when a delayed event still names a page parent.
      return or(
        eq(sql`${config}->'scope'->'page'->>'id'`, eventPageId(event)),
        and(
          eq(sql`${config}->'scope'->>'type'`, "data_source"),
          dataSourceId === null
            ? undefined
            : eq(sql`${config}->'scope'->'dataSource'->>'id'`, dataSourceId),
        ),
      );
    }
  }
}

interface VerifiedNotionDataSource {
  readonly connectorId: string;
  readonly dataSourceId: string;
}

interface PreparedNotionWebhookAutomations {
  readonly kind: "prepared";
  readonly observations: readonly NotionWebhookAutomation[];
  readonly updates: readonly NotionProjectionUpdate[];
  readonly verifiedDataSources: ReadonlyMap<string, VerifiedNotionDataSource>;
  readonly reload: boolean;
}

type NotionWebhookRepairUnavailable = Extract<
  NotionWebhookDispatchResult,
  { kind: "provider_unavailable" }
>;

const prepareNotionWebhookAutomations$ = command(
  async (
    { set },
    args: {
      readonly eventType: NotionAutomationEventType;
      readonly event: NotionWebhookEvent;
    },
    signal: AbortSignal,
  ): Promise<
    PreparedNotionWebhookAutomations | NotionWebhookRepairUnavailable
  > => {
    const observations = await set(
      queryNotionAutomations$,
      { ...args, beforeReceipt: true },
      signal,
    );
    const stale = observations
      .filter(({ automation, eligible }) => {
        return (
          !eligible ||
          notionConfigConnectorId(
            automation.eventType,
            automation.eventConfig,
          ) !== automation.eventConnectorId
        );
      })
      .sort((left, right) => {
        return left.automation.id.localeCompare(right.automation.id);
      });
    // Finish provider checks before recording the delivery or retargeting any
    // binding, so transient failures can be retried without partial changes.
    const updates: NotionProjectionUpdate[] = [];
    const verifiedDataSources = new Map<string, VerifiedNotionDataSource>();
    const pageWithoutDataSource =
      args.eventType === "notion-page-content-updated" &&
      eventDataSourceParentId(args.event) === null
        ? eventPageId(args.event)
        : null;
    for (const { automation } of stale) {
      const contentConfig =
        pageWithoutDataSource === null
          ? null
          : notionPageContentUpdatedEventConfigSchema.safeParse(
              automation.eventConfig,
            );
      const dataSource =
        contentConfig?.success &&
        contentConfig.data.scope.type === "data_source"
          ? contentConfig.data.scope.dataSource
          : null;
      const update = await set(
        selectNotionProjectionUpdate$,
        automation,
        signal,
      );
      if (update === null) {
        continue;
      }
      if (update.selectedConnectorId === null) {
        if (dataSource === null) {
          updates.push(update);
        }
        continue;
      }
      const validation = await set(
        validateNotionEventConfigForConnector$,
        {
          orgId: automation.orgId,
          userId: automation.ownerUserId,
          connectorId: update.selectedConnectorId,
          eventType: args.eventType,
          eventConfig: update.values.eventConfig,
          dataSourcePageId:
            dataSource === null
              ? undefined
              : (pageWithoutDataSource ?? undefined),
        },
        signal,
      );
      if (validation.kind === "provider-unavailable") {
        return { kind: "provider_unavailable", message: validation.message };
      }
      if (validation.kind === "scope-mismatch") {
        continue;
      }
      if (validation.kind === "ok" && dataSource !== null) {
        verifiedDataSources.set(automation.id, {
          connectorId: update.selectedConnectorId,
          dataSourceId: dataSource.id,
        });
      }
      const values =
        validation.kind === "ok"
          ? update.values
          : notionAutomationProjectionValues(automation, null);
      if (values !== null) {
        updates.push({ ...update, values });
      }
    }
    return {
      kind: "prepared",
      observations,
      updates,
      verifiedDataSources,
      reload: stale.length > 0,
    };
  },
);

const publishNotionWebhookAutomations$ = command(
  async (
    { set },
    args: {
      readonly eventType: NotionAutomationEventType;
      readonly event: NotionWebhookEvent;
      readonly prepared: PreparedNotionWebhookAutomations;
    },
    signal: AbortSignal,
  ): Promise<readonly AutomationRow[]> => {
    const { observations, updates, reload } = args.prepared;
    for (const update of updates) {
      await set(publishNotionProjectionUpdate$, update, true, signal);
    }
    const current = reload
      ? await set(
          queryNotionAutomations$,
          { eventType: args.eventType, event: args.event },
          signal,
        )
      : observations;
    const originalSources =
      reload && args.event.accessible_by === undefined
        ? new Map(
            observations.map(({ automation }) => {
              return [automation.id, automation.eventConnectorId] as const;
            }),
          )
        : undefined;
    return current
      .filter(({ automation, eligible, sourceMatches }) => {
        // A delivery without a provider account list keeps its original binding.
        return (
          eligible &&
          sourceMatches &&
          (originalSources === undefined ||
            originalSources.get(automation.id) === automation.eventConnectorId)
        );
      })
      .map(({ automation }) => {
        return automation;
      });
  },
);

function pageContentUpdatedScopeType(
  scope: NotionPageContentUpdatedScope,
): "page" | "data_source" {
  return scope.type === "page" ? "page" : "data_source";
}

function pageContentUpdatedScopeId(
  scope: NotionPageContentUpdatedScope,
): string {
  return scope.type === "page" ? scope.page.id : scope.dataSource.id;
}

function pageContentUpdatedScopeParent(scope: NotionPageContentUpdatedScope): {
  readonly title: string | null;
  readonly url: string;
} {
  return scope.type === "page"
    ? { title: scope.page.title, url: scope.page.url }
    : { title: scope.dataSource.title, url: scope.dataSource.url };
}

type NotionPendingPublication = "inserted" | "refreshed" | "none" | null;

const publishNotionPendingEvent$ = command(
  async (
    { set },
    args: {
      readonly automation: AutomationRow;
      readonly connectorId: string;
      readonly eventType: NotionAutomationEventType;
      readonly event: NotionWebhookEvent;
      readonly pendingEvent: typeof notionWorkflowPendingEvents.$inferInsert;
      readonly refreshExisting?: boolean;
    },
    signal: AbortSignal,
  ): Promise<NotionPendingPublication> => {
    const db = set(writeDb$);
    // No row lock: the consumer is checked with a plain read, the refresh is
    // conditional on that consumer still being current, and the insert relies
    // on its automation/connector FK checks. A disable racing this write can
    // still publish one pending row; queue admission re-checks the consumer.
    // A FK violation (automation or account deleted concurrently) maps to the
    // same "no current consumer" result.
    const automationCondition = and(
      eq(workflowAutomations.id, args.automation.id),
      eq(workflowAutomations.enabled, true),
      eq(workflowAutomations.eventType, args.eventType),
      eq(workflowAutomations.eventConnectorId, args.connectorId),
      workflowAutomationBoundConnectorEligibleSql("notion"),
      notionWebhookSourceMatchesSql(args.event),
    );
    const published = await settle(
      (async (): Promise<NotionPendingPublication> => {
        const [current] = await db
          .select({
            eventType: workflowAutomations.eventType,
            eventConfig: workflowAutomations.eventConfig,
          })
          .from(workflowAutomations)
          .where(automationCondition)
          .limit(1);
        signal.throwIfAborted();
        if (
          !current ||
          notionConfigConnectorId(current.eventType, current.eventConfig) !==
            args.connectorId
        ) {
          return null;
        }
        if (args.refreshExisting) {
          const [updated] = await db
            .update(notionWorkflowPendingEvents)
            .set({
              latestNotionEventId: args.pendingEvent.latestNotionEventId,
              latestEventAt: args.pendingEvent.latestEventAt,
              latestEventContext: args.pendingEvent.latestEventContext,
              runAfter: args.pendingEvent.runAfter,
              lastError: null,
              updatedAt: args.pendingEvent.updatedAt,
            })
            .where(
              and(
                eq(
                  notionWorkflowPendingEvents.automationId,
                  args.automation.id,
                ),
                eq(
                  notionWorkflowPendingEvents.pageId,
                  args.pendingEvent.pageId,
                ),
                eq(
                  notionWorkflowPendingEvents.eventFamily,
                  "page_content_updated",
                ),
                eq(notionWorkflowPendingEvents.status, "pending"),
                eq(notionWorkflowPendingEvents.connectorId, args.connectorId),
                exists(
                  db
                    .select({ id: workflowAutomations.id })
                    .from(workflowAutomations)
                    .where(automationCondition),
                ),
              ),
            )
            .returning({ id: notionWorkflowPendingEvents.id });
          signal.throwIfAborted();
          if (updated) {
            return "refreshed";
          }
        }
        const [inserted] = await db
          .insert(notionWorkflowPendingEvents)
          .values(args.pendingEvent)
          .onConflictDoNothing()
          .returning({ id: notionWorkflowPendingEvents.id });
        signal.throwIfAborted();
        return inserted ? "inserted" : "none";
      })(),
      signal,
    );
    if (published.ok) {
      return published.value;
    }
    if (isForeignKeyViolation(published.error)) {
      return null;
    }
    throw published.error;
  },
);

const dataSourceIdForContentUpdatedEvent$ = command(
  async (
    { set },
    args: {
      readonly automation: AutomationRow;
      readonly config: NotionPageContentUpdatedEventConfig;
      readonly event: NotionWebhookEvent;
      readonly pageId: string;
    },
    signal: AbortSignal,
  ): Promise<string | null> => {
    const eventDataSourceId = eventDataSourceParentId(args.event);
    if (eventDataSourceId) {
      return eventDataSourceId;
    }

    const accessResult = await set(
      resolveNotionCredentialAccess$,
      {
        orgId: args.automation.orgId,
        userId: args.automation.ownerUserId,
        connectorId: args.config.connectorId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (accessResult.kind !== "ok") {
      return null;
    }
    const pageResult = await retrieveNotionPage(
      {
        accessToken: accessResult.access.accessToken,
        pageId: args.pageId,
      },
      signal,
    );
    signal.throwIfAborted();
    return pageResult.kind === "ok"
      ? notionPageParentDataSourceId(pageResult.value)
      : null;
  },
);

const contentUpdatedAutomationMatchesEvent$ = command(
  async (
    { set },
    args: {
      readonly automation: AutomationRow;
      readonly config: NotionPageContentUpdatedEventConfig;
      readonly event: NotionWebhookEvent;
      readonly pageId: string;
      readonly verifiedDataSource: VerifiedNotionDataSource | undefined;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    if (args.config.scope.type === "page") {
      return args.config.scope.page.id === args.pageId;
    }
    if (
      args.verifiedDataSource?.connectorId === args.config.connectorId &&
      args.verifiedDataSource.dataSourceId === args.config.scope.dataSource.id
    ) {
      return true;
    }
    const dataSourceId = await set(
      dataSourceIdForContentUpdatedEvent$,
      args,
      signal,
    );
    return dataSourceId === args.config.scope.dataSource.id;
  },
);

type NotionWebhookEventTarget = NonNullable<
  ReturnType<typeof notionWebhookEventTarget>
>;

interface MatchedNotionPendingDescriptor {
  readonly connectorId: string;
  readonly scopeType: "page" | "data_source";
  readonly scopeId: string;
  readonly eventFamily:
    "new_child_page" | "new_database_item" | "page_content_updated";
  readonly parentTitle: string | null;
  readonly parentUrl: string;
  readonly refreshExisting: boolean;
}

const matchNotionAutomationForTarget$ = command(
  async (
    { set },
    args: {
      readonly automation: AutomationRow;
      readonly target: NotionWebhookEventTarget;
      readonly event: NotionWebhookEvent;
      readonly pageId: string;
      readonly verifiedDataSources: ReadonlyMap<
        string,
        VerifiedNotionDataSource
      >;
    },
    signal: AbortSignal,
  ): Promise<MatchedNotionPendingDescriptor | null> => {
    const { automation, target } = args;
    const connectorId = automation.eventConnectorId;
    if (connectorId === null) {
      return null;
    }
    if (target.eventType === "notion-child-page-created") {
      const config = notionChildPageCreatedEventConfigSchema.safeParse(
        automation.eventConfig,
      );
      if (
        !config.success ||
        config.data.connectorId !== connectorId ||
        config.data.parentPage.id !== target.parentPageId
      ) {
        return null;
      }
      return {
        connectorId,
        scopeType: "page",
        scopeId: target.parentPageId,
        eventFamily: "new_child_page",
        parentTitle: config.data.parentPage.title,
        parentUrl: config.data.parentPage.url,
        refreshExisting: false,
      };
    }
    if (target.eventType === "notion-database-item-created") {
      const config = notionDatabaseItemCreatedEventConfigSchema.safeParse(
        automation.eventConfig,
      );
      if (
        !config.success ||
        config.data.connectorId !== connectorId ||
        config.data.dataSource.id !== target.dataSourceId
      ) {
        return null;
      }
      return {
        connectorId,
        scopeType: "data_source",
        scopeId: target.dataSourceId,
        eventFamily: "new_database_item",
        parentTitle: config.data.dataSource.title,
        parentUrl: config.data.dataSource.url,
        refreshExisting: false,
      };
    }
    const config = notionPageContentUpdatedEventConfigSchema.safeParse(
      automation.eventConfig,
    );
    if (!config.success || config.data.connectorId !== connectorId) {
      return null;
    }
    if (
      !(await set(
        contentUpdatedAutomationMatchesEvent$,
        {
          automation,
          config: config.data,
          event: args.event,
          pageId: args.pageId,
          verifiedDataSource: args.verifiedDataSources.get(automation.id),
        },
        signal,
      ))
    ) {
      return null;
    }
    const parent = pageContentUpdatedScopeParent(config.data.scope);
    return {
      connectorId,
      scopeType: pageContentUpdatedScopeType(config.data.scope),
      scopeId: pageContentUpdatedScopeId(config.data.scope),
      eventFamily: "page_content_updated",
      parentTitle: parent.title,
      parentUrl: parent.url,
      refreshExisting: true,
    };
  },
);

const enqueueNotionPendingEvents$ = command(
  async (
    { set },
    args: {
      readonly automations: readonly AutomationRow[];
      readonly target: NotionWebhookEventTarget;
      readonly event: NotionWebhookEvent;
      readonly pageId: string;
      readonly verifiedDataSources: ReadonlyMap<
        string,
        VerifiedNotionDataSource
      >;
    },
    signal: AbortSignal,
  ): Promise<{ readonly pending: number; readonly refreshed: number }> => {
    let pending = 0;
    let refreshed = 0;
    for (const automation of args.automations) {
      const matched = await set(
        matchNotionAutomationForTarget$,
        {
          automation,
          target: args.target,
          event: args.event,
          pageId: args.pageId,
          verifiedDataSources: args.verifiedDataSources,
        },
        signal,
      );
      if (matched === null) {
        continue;
      }
      const currentTime = nowDate();
      const persistence = await set(
        publishNotionPendingEvent$,
        {
          automation,
          connectorId: matched.connectorId,
          eventType: args.target.eventType,
          event: args.event,
          refreshExisting: matched.refreshExisting,
          pendingEvent: {
            automationId: automation.id,
            connectorId: matched.connectorId,
            pageId: args.pageId,
            scopeType: matched.scopeType,
            scopeId: matched.scopeId,
            eventFamily: matched.eventFamily,
            status: "pending",
            firstNotionEventId: args.event.id,
            latestNotionEventId: args.event.id,
            firstEventAt: eventTimestamp(args.event),
            latestEventAt: eventTimestamp(args.event),
            latestEventContext: notionEventContext(args.event),
            runAfter: runAfterForEvent(args.event),
            parentTitle: matched.parentTitle,
            parentUrl: matched.parentUrl,
            createdAt: currentTime,
            updatedAt: currentTime,
          },
        },
        signal,
      );
      signal.throwIfAborted();
      if (persistence === "refreshed") {
        refreshed += 1;
      } else if (persistence === "inserted") {
        pending += 1;
      }
    }
    return { pending, refreshed };
  },
);

function activeNotionCreatedEventCondition(
  event: NotionWebhookEvent,
  pageId: string,
) {
  const consumer = new QueryBuilder()
    .select({ id: workflowAutomations.id })
    .from(workflowAutomations)
    .where(
      and(
        eq(workflowAutomations.id, notionWorkflowPendingEvents.automationId),
        eq(workflowAutomations.enabled, true),
        eq(
          workflowAutomations.eventConnectorId,
          notionWorkflowPendingEvents.connectorId,
        ),
        workflowAutomationBoundConnectorEligibleSql("notion"),
        notionWebhookSourceMatchesSql(event),
      ),
    );
  return and(
    eq(notionWorkflowPendingEvents.pageId, pageId),
    inArray(notionWorkflowPendingEvents.eventFamily, [
      "new_child_page",
      "new_database_item",
    ]),
    or(
      isNull(notionWorkflowPendingEvents.latestEventContext),
      eq(
        sql`${notionWorkflowPendingEvents.latestEventContext}->>'workspaceId'`,
        event.workspace_id,
      ),
    ),
    exists(consumer),
  );
}

type NotionPageUpdateReceipt =
  | { readonly kind: "unmatched" | "duplicate" }
  | {
      readonly kind: "accepted";
      readonly coalesced: boolean;
      readonly refreshed: number;
    };

const claimNotionPageUpdate$ = command(
  async (
    { set },
    args: {
      readonly event: NotionWebhookEvent;
      readonly pageId: string;
      readonly coalesceOnly: boolean;
    },
    signal: AbortSignal,
  ): Promise<NotionPageUpdateReceipt> => {
    const db = set(writeDb$);
    const { event, pageId } = args;
    const currentTime = nowDate();
    const active = db.$with("active_notion_created_events").as(
      db
        .select({ id: notionWorkflowPendingEvents.id })
        .from(notionWorkflowPendingEvents)
        .where(
          and(
            activeNotionCreatedEventCondition(event, pageId),
            inArray(notionWorkflowPendingEvents.status, ["pending", "running"]),
          ),
        ),
    );
    const activeIds = db.select({ id: active.id }).from(active);
    const hasActive = exists(activeIds);
    const receipt = db.$with("received_notion_page_update").as(
      db
        .insert(notionWebhookEvents)
        .select(
          sql`SELECT gen_random_uuid(), ${event.id}, ${event.type}, ${pageId},
            ${sql.param(currentTime, notionWebhookEvents.receivedAt)},
            ${sql.param(currentTime, notionWebhookEvents.createdAt)}
          WHERE ${args.coalesceOnly ? hasActive : sql`true`}`,
        )
        .onConflictDoNothing()
        .returning({ id: notionWebhookEvents.id }),
    );
    const claimed = exists(db.select({ id: receipt.id }).from(receipt));
    const refreshed = db.$with("refreshed_notion_created_events").as(
      db
        .update(notionWorkflowPendingEvents)
        .set({
          latestNotionEventId: event.id,
          latestEventAt: eventTimestamp(event),
          latestEventContext: notionEventContext(event),
          runAfter: runAfterForEvent(event),
          updatedAt: currentTime,
        })
        .where(
          and(
            claimed,
            inArray(notionWorkflowPendingEvents.id, activeIds),
            eq(notionWorkflowPendingEvents.status, "pending"),
          ),
        )
        .returning({ id: notionWorkflowPendingEvents.id }),
    );
    const previouslyReceived = exists(
      db
        .select({ id: notionWebhookEvents.id })
        .from(notionWebhookEvents)
        .where(eq(notionWebhookEvents.notionEventId, event.id)),
    );
    const [result] = await db
      .with(active, receipt, refreshed)
      .select({
        claimed: claimed.mapWith(pgBooleanDecoder),
        coalesced: hasActive.mapWith(pgBooleanDecoder),
        previouslyReceived: previouslyReceived.mapWith(pgBooleanDecoder),
        refreshed: count(),
      })
      .from(refreshed);
    signal.throwIfAborted();
    if (!result) {
      throw new Error("Notion page update receipt returned no outcome");
    }
    if (result.claimed) {
      return {
        kind: "accepted",
        coalesced: result.coalesced,
        refreshed: result.refreshed,
      };
    }
    return {
      kind:
        args.coalesceOnly && !result.coalesced && !result.previouslyReceived
          ? "unmatched"
          : "duplicate",
    };
  },
);

function notionWebhookEventTarget(event: NotionWebhookEvent) {
  if (event.type === "page.content_updated") {
    return { eventType: "notion-page-content-updated" } as const;
  }
  if (event.type !== "page.created") {
    return null;
  }
  const parentPageId = eventPageParentId(event);
  if (parentPageId !== null) {
    return { eventType: "notion-child-page-created", parentPageId } as const;
  }
  const dataSourceId = eventDataSourceParentId(event);
  return dataSourceId === null
    ? null
    : ({ eventType: "notion-database-item-created", dataSourceId } as const);
}

const dispatchNotionEvent$ = command(
  async (
    { set },
    args: {
      readonly event: NotionWebhookEvent;
    },
    signal: AbortSignal,
  ): Promise<NotionWebhookDispatchResult> => {
    const { event } = args;
    const pageId = eventPageId(event);
    if (!pageId) {
      return ACKNOWLEDGED_NOTION_EVENT_RESULT;
    }

    if (event.type !== "page.created") {
      const receipt = await set(
        claimNotionPageUpdate$,
        { event, pageId, coalesceOnly: event.type === "page.content_updated" },
        signal,
      );
      if (receipt.kind === "duplicate") {
        return DUPLICATE_NOTION_EVENT_RESULT;
      }
      if (receipt.kind === "accepted") {
        return {
          ...ACKNOWLEDGED_NOTION_EVENT_RESULT,
          refreshed: receipt.refreshed,
        };
      }
    }

    const target = notionWebhookEventTarget(event);
    if (target === null) {
      return (await set(insertNotionWebhookEvent$, { event, pageId }, signal))
        ? ACKNOWLEDGED_NOTION_EVENT_RESULT
        : DUPLICATE_NOTION_EVENT_RESULT;
    }
    const prepared = await set(
      prepareNotionWebhookAutomations$,
      { eventType: target.eventType, event },
      signal,
    );
    if (prepared.kind === "provider_unavailable") {
      return prepared;
    }

    if (target.eventType === "notion-page-content-updated") {
      const receipt = await set(
        claimNotionPageUpdate$,
        { event, pageId, coalesceOnly: false },
        signal,
      );
      if (receipt.kind === "duplicate") {
        return DUPLICATE_NOTION_EVENT_RESULT;
      }
      if (receipt.kind !== "accepted") {
        throw new Error("Notion content update was not accepted");
      }
      if (receipt.coalesced) {
        return {
          ...ACKNOWLEDGED_NOTION_EVENT_RESULT,
          refreshed: receipt.refreshed,
        };
      }
    } else if (
      !(await set(insertNotionWebhookEvent$, { event, pageId }, signal))
    ) {
      return DUPLICATE_NOTION_EVENT_RESULT;
    }

    const automations = await set(
      publishNotionWebhookAutomations$,
      { eventType: target.eventType, event, prepared },
      signal,
    );
    const outcome = await set(
      enqueueNotionPendingEvents$,
      {
        automations,
        target,
        event,
        pageId,
        verifiedDataSources: prepared.verifiedDataSources,
      },
      signal,
    );
    return { ...ACKNOWLEDGED_NOTION_EVENT_RESULT, ...outcome };
  },
);

export const dispatchNotionWebhook$ = command(
  async (
    { set },
    args: {
      readonly rawBody: string;
      readonly signature: string | null;
    },
    signal: AbortSignal,
  ): Promise<NotionWebhookDispatchResult> => {
    const rawJson = safeJsonParse(args.rawBody);
    if (rawJson === undefined) {
      return { kind: "bad_request", message: "Invalid Notion webhook payload" };
    }

    const verification = notionWebhookVerificationSchema.safeParse(rawJson);
    if (verification.success) {
      if (await set(activeVerificationTokenExists$, signal)) {
        return { kind: "unauthorized" };
      }
      await set(
        storeVerificationToken$,
        {
          token: verification.data.verification_token,
        },
        signal,
      );
      return {
        kind: "ok",
        webhookKind: "verification",
        pending: 0,
        refreshed: 0,
        duplicates: 0,
      };
    }

    const tokens = await set(loadActiveVerificationTokens$, signal);
    if (tokens.length === 0) {
      return {
        kind: "config_error",
        message: "Notion webhook verification token is not configured",
      };
    }
    if (
      !verifyNotionSignature({
        rawBody: args.rawBody,
        signature: args.signature,
        tokens,
      })
    ) {
      return { kind: "unauthorized" };
    }

    const metadataResult = notionWebhookLogMetadataSchema.safeParse(rawJson);
    const metadata = metadataResult.success ? metadataResult.data : null;
    if (
      metadata?.notionEventType !== undefined &&
      !notionWebhookEventTypeSchema.safeParse(metadata.notionEventType).success
    ) {
      log.error("Notion webhook event type is unsupported", {
        type: "notion_webhook_unsupported_event_type",
        ...metadata,
      });
      return ACKNOWLEDGED_NOTION_EVENT_RESULT;
    }

    const event = notionWebhookEventSchema.safeParse(rawJson);
    if (!event.success) {
      log.error("Notion webhook event schema validation failed", {
        type: "notion_webhook_schema_validation_failed",
        ...metadata,
        validationIssueCount: event.error.issues.length,
        validationIssues: event.error.issues
          .slice(0, NOTION_VALIDATION_ISSUE_LOG_LIMIT)
          .map((issue) => {
            return {
              path:
                issue.path.length === 0
                  ? "<root>"
                  : issue.path.map(String).join("."),
              code: issue.code,
            };
          }),
        validationIssuesOmitted: Math.max(
          0,
          event.error.issues.length - NOTION_VALIDATION_ISSUE_LOG_LIMIT,
        ),
      });
      return ACKNOWLEDGED_NOTION_EVENT_RESULT;
    }

    return await set(
      dispatchNotionEvent$,
      {
        event: event.data,
      },
      signal,
    );
  },
);

const loadDueNotionPendingEvents$ = command(
  async (
    { set },
    args: {
      readonly currentTime: Date;
    },
    signal: AbortSignal,
  ): Promise<readonly NotionPendingRow[]> => {
    const db = set(writeDb$);
    const rows = await db
      .select(getTableColumns(notionWorkflowPendingEvents))
      .from(notionWorkflowPendingEvents)
      .where(
        and(
          eq(notionWorkflowPendingEvents.status, "pending"),
          lte(notionWorkflowPendingEvents.runAfter, args.currentTime),
        ),
      )
      .orderBy(asc(notionWorkflowPendingEvents.runAfter))
      .limit(NOTION_PENDING_BATCH_SIZE);
    signal.throwIfAborted();
    return rows;
  },
);

const executeDueNotionAutomationEventsBatch$ = command(
  async (
    { set },
    signal: AbortSignal,
  ): Promise<ExecuteDueNotionEventsResult> => {
    const dueEvents = await set(
      loadDueNotionPendingEvents$,
      {
        currentTime: nowDate(),
      },
      signal,
    );
    let executed = 0;
    let skipped = 0;
    for (const pending of dueEvents) {
      const claimed = await set(
        claimNotionPendingEvent$,
        {
          pending,
          currentTime: nowDate(),
        },
        signal,
      );
      if (!claimed) {
        continue;
      }
      const outcome = await set(
        processClaimedNotionPendingEvent$,
        {
          pending: claimed,
        },
        signal,
      );
      if (outcome === "executed") {
        executed += 1;
      } else {
        skipped += 1;
      }
    }
    return { executed, skipped };
  },
);

const claimNotionPendingEvent$ = command(
  async (
    { set },
    args: {
      readonly pending: NotionPendingRow;
      readonly currentTime: Date;
    },
    signal: AbortSignal,
  ): Promise<NotionPendingRow | null> => {
    const db = set(writeDb$);
    const [claimed] = await db
      .update(notionWorkflowPendingEvents)
      .set({
        status: "running",
        attempts: sql`${notionWorkflowPendingEvents.attempts} + 1`,
        updatedAt: args.currentTime,
      })
      .where(
        and(
          eq(notionWorkflowPendingEvents.id, args.pending.id),
          eq(notionWorkflowPendingEvents.status, "pending"),
          lte(notionWorkflowPendingEvents.runAfter, args.currentTime),
        ),
      )
      .returning(getTableColumns(notionWorkflowPendingEvents));
    signal.throwIfAborted();
    return claimed ?? null;
  },
);

const loadDueNotionAutomationRow$ = command(
  async (
    { set },
    args: {
      readonly automationId: string;
    },
    signal: AbortSignal,
  ): Promise<DueNotionAutomationRow | null> => {
    const db = set(writeDb$);
    const [row] = await db
      .select({
        automation: workflowAutomationColumns(),
        workflowName: workflows.name,
        chatThreadId: workflowUserAutomationThreads.chatThreadId,
      })
      .from(workflowAutomations)
      .innerJoin(workflows, automationWorkflowJoinCondition())
      .leftJoin(
        workflowUserAutomationThreads,
        and(
          eq(workflowUserAutomationThreads.orgId, workflowAutomations.orgId),
          eq(
            workflowUserAutomationThreads.userId,
            workflowAutomations.ownerUserId,
          ),
          eq(
            workflowUserAutomationThreads.workflowId,
            workflowAutomations.workflowId,
          ),
        ),
      )
      .where(
        and(
          eq(workflowAutomations.id, args.automationId),
          workflowAutomationBoundConnectorEligibleSql("notion"),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return row ?? null;
  },
);

const skipPendingEvent$ = command(
  async (
    { set },
    args: {
      readonly pendingId: string;
      readonly reason: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const db = set(writeDb$);
    await db
      .update(notionWorkflowPendingEvents)
      .set({
        status: "skipped",
        skipReason: args.reason,
        processedAt: nowDate(),
        updatedAt: nowDate(),
      })
      .where(eq(notionWorkflowPendingEvents.id, args.pendingId));
    signal.throwIfAborted();
  },
);

const retryPendingEvent$ = command(
  async (
    { set },
    args: {
      readonly pending: NotionPendingRow;
      readonly message: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const db = set(writeDb$);
    if (args.pending.attempts >= NOTION_PENDING_MAX_ATTEMPTS) {
      await set(
        skipPendingEvent$,
        {
          pendingId: args.pending.id,
          reason: args.message,
        },
        signal,
      );
      return;
    }
    await db
      .update(notionWorkflowPendingEvents)
      .set({
        status: "pending",
        lastError: args.message,
        runAfter: new Date(now() + NOTION_PENDING_RETRY_MS),
        updatedAt: nowDate(),
      })
      .where(
        and(
          eq(notionWorkflowPendingEvents.id, args.pending.id),
          eq(notionWorkflowPendingEvents.status, "running"),
        ),
      );
    signal.throwIfAborted();
  },
);

function notionPageTriggerPayload(page: NotionPageResponse) {
  return {
    id: page.id,
    title: notionTitleFromProperties(page.properties),
    url: page.url ?? null,
    createdTime: page.created_time ?? null,
    lastEditedTime: page.last_edited_time ?? null,
  };
}

function notionReferencePayload(
  ref: NotionPageReference | NotionDataSourceReference,
) {
  return {
    id: ref.id,
    title: ref.title,
    url: ref.url,
  };
}

function formatNotionTriggerBrief(
  prefix: string,
  page: NotionPageResponse,
  preposition: "under" | "in",
  scopeTitle: string,
): string {
  const pageTitle = notionTitleFromProperties(page.properties);
  return `${prefix}${pageTitle ? ` "${pageTitle}"` : ""} ${preposition} ${scopeTitle}`;
}

async function resolveCurrentParentReference(
  args: {
    readonly accessToken: string;
    readonly config: NotionChildPageCreatedEventConfig;
  },
  signal: AbortSignal,
): Promise<NotionPageReference> {
  const parentResult = await retrieveNotionPage(
    {
      accessToken: args.accessToken,
      pageId: args.config.parentPage.id,
    },
    signal,
  );
  signal.throwIfAborted();
  if (parentResult.kind !== "ok") {
    return args.config.parentPage;
  }
  return notionPageReference(parentResult.value, args.config.parentPage.rawUrl);
}

async function resolveCurrentDataSourceReference(
  args: {
    readonly accessToken: string;
    readonly config: {
      readonly dataSource: NotionDataSourceReference;
    };
  },
  signal: AbortSignal,
): Promise<NotionDataSourceReference> {
  const dataSourceResult = await retrieveNotionDataSource(
    {
      accessToken: args.accessToken,
      dataSourceId: args.config.dataSource.id,
    },
    signal,
  );
  signal.throwIfAborted();
  if (dataSourceResult.kind !== "ok") {
    return args.config.dataSource;
  }
  return notionDataSourceReference({
    dataSource: dataSourceResult.value,
    title: dataSourceResult.value.name ?? args.config.dataSource.title,
    rawUrl: args.config.dataSource.rawUrl,
  });
}

async function resolveCurrentPageContentUpdatedScope(
  args: {
    readonly accessToken: string;
    readonly page: NotionPageResponse;
    readonly scope: NotionPageContentUpdatedScope;
  },
  signal: AbortSignal,
): Promise<NotionPageContentUpdatedScope> {
  if (args.scope.type === "page") {
    return {
      type: "page",
      page: notionPageReference(args.page, args.scope.page.rawUrl),
    };
  }
  return {
    type: "data_source",
    dataSource: await resolveCurrentDataSourceReference(
      {
        accessToken: args.accessToken,
        config: { dataSource: args.scope.dataSource },
      },
      signal,
    ),
  };
}

function pageContentUpdatedScopeStillMatches(args: {
  readonly page: NotionPageResponse;
  readonly scope: NotionPageContentUpdatedScope;
}): boolean {
  return args.scope.type === "page"
    ? args.page.id === args.scope.page.id
    : notionPageParentDataSourceId(args.page) === args.scope.dataSource.id;
}

type NotionWorkflowRunStartResult =
  | { readonly kind: "source-changed" }
  | {
      readonly kind: "result";
      readonly result: RunWorkflowAutomationResult;
    };

const startNotionWorkflowRun$ = command(
  async (
    { set },
    args: {
      readonly row: DueNotionAutomationRow;
      readonly chatThreadId: string;
      readonly connectorSourceId: string;
      readonly pending: NotionPendingRow;
      readonly page: NotionPageResponse;
      readonly parent: {
        readonly title: string | null;
        readonly url: string;
      };
      readonly context: WorkflowAutomationContext;
      readonly triggerBrief: string;
    },
    signal: AbortSignal,
  ): Promise<NotionWorkflowRunStartResult> => {
    const result = await settle(
      set(
        runWorkflowAutomationNow$,
        {
          automation: args.row.automation,
          chatThreadId: args.chatThreadId,
          automationContext: args.context,
          connectorSourceId: args.connectorSourceId,
          apiStartTime: now(),
          triggerSource: "automation-event",
          triggerBrief: args.triggerBrief,
          sourcePlan: {
            kind: "notion",
            source: {
              automationId: args.row.automation.id,
              orgId: args.row.automation.orgId,
              userId: args.row.automation.ownerUserId,
              pending: args.pending,
              pageTitle: notionTitleFromProperties(args.page.properties),
              pageUrl: args.page.url ?? null,
              parentTitle: args.parent.title,
              parentUrl: args.parent.url,
            },
          },
        },
        signal,
      ),
      signal,
    );
    if (result.ok) {
      return {
        kind: "result",
        result: result.value,
      };
    }
    if (result.error instanceof NotionAutomationSourceChangedError) {
      return { kind: "source-changed" };
    }
    throw result.error;
  },
);

const retrieveUsablePendingNotionPage$ = command(
  async (
    { set },
    args: {
      readonly pending: NotionPendingRow;
      readonly accessToken: string;
    },
    signal: AbortSignal,
  ): Promise<NotionPageResponse | null> => {
    const pageResult = await retrieveNotionPage(
      {
        accessToken: args.accessToken,
        pageId: args.pending.pageId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (pageResult.kind === "transient_error") {
      await set(
        retryPendingEvent$,
        {
          pending: args.pending,
          message: pageResult.message,
        },
        signal,
      );
      return null;
    }
    if (pageResult.kind !== "ok" || !pageIsUsable(pageResult.value)) {
      await set(
        skipPendingEvent$,
        {
          pendingId: args.pending.id,
          reason: "Notion page is no longer accessible",
        },
        signal,
      );
      return null;
    }
    return pageResult.value;
  },
);

type MatchedNotionClaimedConfig =
  | {
      readonly family: "new_child_page";
      readonly config: NotionChildPageCreatedEventConfig;
      readonly movedSkipReason: string;
    }
  | {
      readonly family: "new_database_item";
      readonly config: NotionDatabaseItemCreatedEventConfig;
      readonly movedSkipReason: string;
    }
  | {
      readonly family: "page_content_updated";
      readonly config: NotionPageContentUpdatedEventConfig;
      readonly movedSkipReason: string;
    };

function expectedNotionEventTypeForFamily(
  eventFamily: NotionPendingRow["eventFamily"],
): NotionAutomationEventType {
  if (eventFamily === "new_database_item") {
    return "notion-database-item-created";
  }
  if (eventFamily === "page_content_updated") {
    return "notion-page-content-updated";
  }
  return "notion-child-page-created";
}

function matchClaimedNotionConfig(
  row: DueNotionAutomationRow,
  pending: NotionPendingRow,
): MatchedNotionClaimedConfig | null {
  if (
    pending.connectorId === null ||
    row.automation.eventConnectorId !== pending.connectorId
  ) {
    return null;
  }
  if (pending.eventFamily === "new_database_item") {
    const config = notionDatabaseItemCreatedEventConfigSchema.safeParse(
      row.automation.eventConfig,
    );
    if (
      !config.success ||
      config.data.connectorId !== pending.connectorId ||
      pending.scopeType !== "data_source" ||
      config.data.dataSource.id !== pending.scopeId
    ) {
      return null;
    }
    return {
      family: "new_database_item",
      config: config.data,
      movedSkipReason: NOTION_DATABASE_ITEM_MOVED_SKIP_REASON,
    };
  }
  if (pending.eventFamily === "page_content_updated") {
    const config = notionPageContentUpdatedEventConfigSchema.safeParse(
      row.automation.eventConfig,
    );
    if (
      !config.success ||
      config.data.connectorId !== pending.connectorId ||
      pending.scopeType !== pageContentUpdatedScopeType(config.data.scope) ||
      pending.scopeId !== pageContentUpdatedScopeId(config.data.scope)
    ) {
      return null;
    }
    return {
      family: "page_content_updated",
      config: config.data,
      movedSkipReason: NOTION_PAGE_CONTENT_UPDATED_MOVED_SKIP_REASON,
    };
  }
  const config = notionChildPageCreatedEventConfigSchema.safeParse(
    row.automation.eventConfig,
  );
  if (
    !config.success ||
    config.data.connectorId !== pending.connectorId ||
    pending.scopeType !== "page" ||
    config.data.parentPage.id !== pending.scopeId
  ) {
    return null;
  }
  return {
    family: "new_child_page",
    config: config.data,
    movedSkipReason: NOTION_CHILD_PAGE_MOVED_SKIP_REASON,
  };
}

function claimedNotionPageMatchesScope(
  matched: MatchedNotionClaimedConfig,
  page: NotionPageResponse,
): boolean {
  if (matched.family === "new_child_page") {
    return notionPageParentPageId(page) === matched.config.parentPage.id;
  }
  if (matched.family === "new_database_item") {
    return notionPageParentDataSourceId(page) === matched.config.dataSource.id;
  }
  return pageContentUpdatedScopeStillMatches({
    page,
    scope: matched.config.scope,
  });
}

async function resolveNotionRunPayload(
  args: {
    readonly matched: MatchedNotionClaimedConfig;
    readonly accessToken: string;
    readonly page: NotionPageResponse;
    readonly row: DueNotionAutomationRow;
    readonly pending: NotionPendingRow;
  },
  signal: AbortSignal,
): Promise<{
  readonly parent: { readonly title: string | null; readonly url: string };
  readonly context: WorkflowAutomationContext;
  readonly triggerBrief: string;
}> {
  const { matched, accessToken, page, row, pending } = args;
  const pagePayload = notionPageTriggerPayload(page);
  const timestamps = {
    firstEventAt: pending.firstEventAt.toISOString(),
    latestEventAt: pending.latestEventAt.toISOString(),
  };
  if (matched.family === "new_child_page") {
    const parent = await resolveCurrentParentReference(
      { accessToken, config: matched.config },
      signal,
    );
    return {
      parent,
      context: {
        workflowName: row.workflowName,
        eventType: "notion-child-page-created",
        event: {
          automationId: row.automation.id,
          event: matched.config.event,
          connectorId: matched.config.connectorId,
          page: pagePayload,
          parent: notionReferencePayload(parent),
          ...timestamps,
        },
      },
      triggerBrief: formatNotionTriggerBrief(
        "New Notion child page",
        page,
        "under",
        parent.title ?? "configured parent",
      ),
    };
  }
  if (matched.family === "new_database_item") {
    const dataSource = await resolveCurrentDataSourceReference(
      { accessToken, config: matched.config },
      signal,
    );
    return {
      parent: dataSource,
      context: {
        workflowName: row.workflowName,
        eventType: "notion-database-item-created",
        event: {
          automationId: row.automation.id,
          event: matched.config.event,
          connectorId: matched.config.connectorId,
          page: { ...pagePayload, properties: page.properties ?? {} },
          dataSource: notionReferencePayload(dataSource),
          ...timestamps,
        },
      },
      triggerBrief: formatNotionTriggerBrief(
        "New Notion database item",
        page,
        "in",
        dataSource.title ?? "configured database",
      ),
    };
  }
  const scope = await resolveCurrentPageContentUpdatedScope(
    { accessToken, page, scope: matched.config.scope },
    signal,
  );
  const scopePayload =
    scope.type === "page"
      ? { type: "page" as const, page: notionReferencePayload(scope.page) }
      : {
          type: "database" as const,
          dataSource: notionReferencePayload(scope.dataSource),
        };
  const scopeTitle =
    scope.type === "page"
      ? (scope.page.title ?? "configured page")
      : (scope.dataSource.title ?? "configured database");
  return {
    parent: pageContentUpdatedScopeParent(scope),
    context: {
      workflowName: row.workflowName,
      eventType: "notion-page-content-updated",
      event: {
        automationId: row.automation.id,
        event: matched.config.event,
        connectorId: matched.config.connectorId,
        page: { ...pagePayload, properties: page.properties ?? {} },
        scope: scopePayload,
        ...timestamps,
        latestEventContext: pending.latestEventContext ?? null,
      },
    },
    triggerBrief: formatNotionTriggerBrief(
      "Notion page content updated",
      page,
      "in",
      scopeTitle,
    ),
  };
}

const processClaimedNotionPendingEvent$ = command(
  async (
    { set },
    args: {
      readonly pending: NotionPendingRow;
    },
    signal: AbortSignal,
  ): Promise<"executed" | "skipped"> => {
    const skip = async (reason: string): Promise<"skipped"> => {
      await set(
        skipPendingEvent$,
        { pendingId: args.pending.id, reason },
        signal,
      );
      return "skipped";
    };
    const row = await set(
      loadDueNotionAutomationRow$,
      { automationId: args.pending.automationId },
      signal,
    );
    if (!row) {
      return await skip(NOTION_ACCOUNT_CHANGED_SKIP_REASON);
    }
    const expectedEventType = expectedNotionEventTypeForFamily(
      args.pending.eventFamily,
    );
    if (
      row.automation.kind !== "event" ||
      row.automation.eventType !== expectedEventType ||
      !row.automation.enabled ||
      !row.chatThreadId
    ) {
      return await skip("Automation is no longer active");
    }
    const matched = matchClaimedNotionConfig(row, args.pending);
    if (matched === null || args.pending.connectorId === null) {
      return await skip("Automation config no longer matches");
    }
    const accessResult = await set(
      resolveNotionCredentialAccess$,
      {
        orgId: row.automation.orgId,
        userId: row.automation.ownerUserId,
        connectorId: matched.config.connectorId,
      },
      signal,
    );
    signal.throwIfAborted();
    if (accessResult.kind !== "ok") {
      return await skip(accessResult.message);
    }
    const page = await set(
      retrieveUsablePendingNotionPage$,
      { pending: args.pending, accessToken: accessResult.access.accessToken },
      signal,
    );
    if (!page) {
      return "skipped";
    }
    if (!claimedNotionPageMatchesScope(matched, page)) {
      return await skip(matched.movedSkipReason);
    }
    const payload = await resolveNotionRunPayload(
      {
        matched,
        accessToken: accessResult.access.accessToken,
        page,
        row,
        pending: args.pending,
      },
      signal,
    );
    const result = await set(
      startNotionWorkflowRun$,
      {
        row,
        chatThreadId: row.chatThreadId,
        connectorSourceId: args.pending.connectorId,
        pending: args.pending,
        page,
        ...payload,
      },
      signal,
    );
    signal.throwIfAborted();
    if (result.kind === "source-changed") {
      return await skip(NOTION_ACCOUNT_CHANGED_SKIP_REASON);
    }
    return "executed";
  },
);

export const executeDueNotionAutomationEvents$ = command(
  async (
    { set },
    signal: AbortSignal,
  ): Promise<ExecuteDueNotionEventsResult> => {
    return await set(executeDueNotionAutomationEventsBatch$, signal);
  },
);
