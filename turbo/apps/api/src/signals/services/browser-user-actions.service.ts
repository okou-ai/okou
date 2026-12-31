import { createHash, randomBytes, randomUUID } from "node:crypto";

import {
  BROWSER_USER_ACTION_MAX_FILE_BYTES,
  BROWSER_USER_ACTION_MAX_FILES,
  browserUserActionDisplayFieldSchema,
  browserUserActionFieldKindSchema,
  type BrowserUserActionApplyRequest,
  type BrowserUserActionCreateRequest,
  type BrowserUserActionResponse,
  type BrowserUserActionState,
  type BrowserUserActionPrepareFileUploadRequest,
} from "@okouai/api-contracts/contracts/browser-user-actions";
import {
  BROWSER_IDLE_LEASE_MINUTES,
  type BrowserWindowContext,
} from "@okouai/api-contracts/contracts/browser";
import { browserOwnerProfiles } from "@okouai/db/schema/browser-owner";
import { browserChatSessions } from "@okouai/db/schema/browser-chat-session";
import {
  browserUserActionFieldSupportsTarget,
  browserUserActionGroupSupportsTarget,
  parseBrowserUserActionPayload,
  type BrowserUserActionCallbackIds,
  type BrowserUserActionInputField,
  type BrowserUserActionPayload,
} from "@okouai/db/jsonb-contracts/browser-user-action";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { browserUserActionRequests } from "@okouai/db/schema/browser-user-action-request";
import {
  and,
  type SQL,
  type SQLWrapper,
  asc,
  eq,
  exists,
  gt,
  inArray,
  isNotNull,
  lt,
  lte,
  not,
  sql,
} from "drizzle-orm";
import { command } from "ccstate";
import { QueryBuilder } from "drizzle-orm/pg-core";

import { env } from "../../lib/env";
import { nullableDriverValueDecoder } from "../../lib/db-structured-result";
import { logger } from "../../lib/log";
import { nowDate, nowDateSql } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { publishBrowserUserActionChangedSafely$ } from "../external/realtime";
import {
  deleteS3Objects,
  downloadS3BufferWithMaxBytes$,
  generatePresignedPutUrl,
} from "../external/s3";
import { safeSync, settle, settleIncludingAbort } from "../utils";
import {
  applyBrowserUseUserAction,
  BrowserUseProviderError,
  type BrowserUseControlInspection,
  type BrowserUseUserActionExactTarget,
  type BrowserUseUserActionValidation,
  BrowserUseUserActionValidationError,
  BrowserUseUserActionMutationError,
  getBrowserUseSession,
  preflightBrowserUseUserAction,
  validateBrowserUseUserAction,
} from "./browser-use.service";

const REQUEST_TOKEN_PREFIX = "vm0_browser_user_action";
const APPLY_STUCK_AFTER_MS = 60_000;
const IDLE_LEASE_MS = BROWSER_IDLE_LEASE_MINUTES * 60_000;
const CALLBACK_RECOVERY_RETENTION_MS = 7 * 24 * 60 * 60 * 1000;
const L = logger("BrowserUserActions");
const TERMINAL_STATES: readonly BrowserUserActionState[] = [
  "succeeded",
  "cancelled",
  "stale",
  "uncertain",
];

type RequestRow = typeof browserUserActionRequests.$inferSelect;

function inputWindowCondition(
  owner: {
    readonly orgId: string;
    readonly userId: string;
    readonly chatThreadId: string;
    readonly providerSessionId: string;
  },
  window: BrowserWindowContext,
  at: Date | SQLWrapper,
) {
  return and(
    eq(browserChatSessions.chatThreadId, owner.chatThreadId),
    eq(browserChatSessions.instanceId, window.instanceId),
    eq(browserChatSessions.primaryWindowId, window.primaryWindowId),
    eq(browserChatSessions.state, "active"),
    gt(browserChatSessions.expiresAt, at),
    exists(
      new QueryBuilder()
        .select({ id: browserOwnerProfiles.id })
        .from(browserOwnerProfiles)
        .where(
          and(
            eq(browserOwnerProfiles.orgId, owner.orgId),
            eq(browserOwnerProfiles.userId, owner.userId),
            eq(browserOwnerProfiles.instanceId, window.instanceId),
            eq(browserOwnerProfiles.providerSessionId, owner.providerSessionId),
            eq(browserOwnerProfiles.status, "active"),
            gt(browserOwnerProfiles.timeoutAt, at),
          ),
        ),
    ),
  );
}

function extendedLeaseExpiresAtSql(instanceId: string, nextExpiresAt: SQL) {
  return sql`least(greatest(${browserChatSessions.expiresAt}, ${nextExpiresAt}), (${new QueryBuilder().select({ timeoutAt: browserOwnerProfiles.timeoutAt }).from(browserOwnerProfiles).where(eq(browserOwnerProfiles.instanceId, instanceId))}))`;
}

const storedInputWindow = sql`${browserUserActionRequests.payload}->'target'->'window'`;

function storedInputIsLive(at: Date) {
  return exists(
    new QueryBuilder()
      .select({ id: browserChatSessions.chatThreadId })
      .from(browserChatSessions)
      .innerJoin(
        browserOwnerProfiles,
        eq(browserOwnerProfiles.instanceId, browserChatSessions.instanceId),
      )
      .where(
        and(
          eq(
            browserChatSessions.chatThreadId,
            browserUserActionRequests.chatThreadId,
          ),
          eq(browserOwnerProfiles.orgId, browserUserActionRequests.orgId),
          eq(browserOwnerProfiles.userId, browserUserActionRequests.userId),
          eq(
            browserOwnerProfiles.providerSessionId,
            browserUserActionRequests.providerSessionId,
          ),
          sql`${browserOwnerProfiles.instanceId}::text = ${storedInputWindow}->>'instanceId'`,
          sql`${browserChatSessions.primaryWindowId}::text = ${storedInputWindow}->>'primaryWindowId'`,
          eq(browserChatSessions.state, "active"),
          gt(browserChatSessions.expiresAt, at),
          eq(browserOwnerProfiles.status, "active"),
          gt(browserOwnerProfiles.timeoutAt, at),
        ),
      ),
  );
}

export interface BrowserUserActionServiceError {
  readonly kind: "error";
  readonly status: 400 | 404 | 409 | 410 | 502 | 503;
  readonly code: string;
  readonly message: string;
}

type ServiceResult<T> =
  { readonly kind: "ok"; readonly value: T } | BrowserUserActionServiceError;

function failure(
  status: BrowserUserActionServiceError["status"],
  code: string,
  message: string,
): BrowserUserActionServiceError {
  return { kind: "error", status, code, message };
}

const notFound = () => {
  return failure(
    404,
    "BROWSER_USER_ACTION_NOT_FOUND",
    "Browser user-action request not found",
  );
};
const expired = () => {
  return failure(
    410,
    "BROWSER_USER_ACTION_EXPIRED",
    "Browser user-action request expired",
  );
};
/**
 * Expiry is derived from the browser lease, not persisted. A write that finds
 * it notifies the thread so every open card reads the expired state.
 */
const expiredAfterNotify$ = command(async ({ set }, row: RequestRow) => {
  await set(publishBrowserUserActionChangedSafely$, row, row.chatThreadId);
  return expired();
});
const conflict = (message: string, code = "BROWSER_USER_ACTION_CONFLICT") => {
  return failure(409, code, message);
};

function providerFailure(error: unknown): BrowserUserActionServiceError {
  return error instanceof BrowserUseProviderError
    ? failure(error.status, error.code, error.message)
    : failure(
        502,
        "BROWSER_USER_ACTION_PROVIDER_ERROR",
        "Managed Browser operation failed",
      );
}

function hash(value: string): string {
  return createHash("sha256").update(value).digest("hex");
}

const FILE_UPLOAD_PREFIX = "browser-native-input/";
const FILE_UPLOAD_CONTENT_TYPE = "application/octet-stream";

function temporaryFileKey(
  row: Pick<RequestRow, "requestTokenHash">,
  index: number,
): string {
  return `${FILE_UPLOAD_PREFIX}${row.requestTokenHash}/${index.toString()}`;
}

export function temporaryBrowserFileKeys(
  requestTokenHash: string,
): readonly string[] {
  const row = { requestTokenHash };
  return Array.from({ length: BROWSER_USER_ACTION_MAX_FILES }, (_, index) => {
    return temporaryFileKey(row, index);
  });
}

export const prepareBrowserUserFileUpload$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly requestToken: string;
      readonly input: BrowserUserActionPrepareFileUploadRequest;
    },
    signal: AbortSignal,
  ): Promise<ServiceResult<{ readonly uploadUrl: string }>> => {
    const owned = await set(loadOwnedAction$, args, signal);
    if (owned.kind === "error") {
      return owned;
    }
    const { row, payload } = owned.value;
    if (
      row.status !== "pending" ||
      payload.kind !== "input" ||
      payload.target.fields.length !== 1 ||
      payload.target.fields[0]?.fieldKind !== "file" ||
      payload.target.fields[0].key !== args.input.key
    ) {
      return conflict("Browser file upload is not available");
    }
    if (!(await set(requestHasLiveBrowser$, row))) {
      return await set(expiredAfterNotify$, row);
    }
    const uploadUrl = await get(
      generatePresignedPutUrl(
        env("R2_USER_STORAGES_BUCKET_NAME"),
        temporaryFileKey(row, args.input.index),
        FILE_UPLOAD_CONTENT_TYPE,
        {
          contentLength: args.input.size,
          expiresInSeconds: BROWSER_IDLE_LEASE_MINUTES * 60,
        },
        signal,
      ),
    );
    signal.throwIfAborted();
    // The signed PUT and the provider's idle lease use the same duration.
    // Its absolute timeout and request state still gate the subsequent apply.
    if (!(await set(touchExactProvider$, row, signal))) {
      return await set(expiredAfterNotify$, row);
    }
    signal.throwIfAborted();
    return { kind: "ok", value: { uploadUrl } };
  },
);

function generateToken(): string {
  return `${REQUEST_TOKEN_PREFIX}_${randomBytes(32).toString("base64url")}`;
}

function actionUrl(args: {
  readonly requestToken: string;
  readonly threadId: string;
  readonly callbackPrompt: string;
}): string {
  const url = new URL(
    `/browser/actions/${encodeURIComponent(args.requestToken)}`,
    env("APP_URL"),
  );
  url.searchParams.set("callbackPrompt", args.callbackPrompt);
  // End in the UUID so chat autolinking preserves prompt punctuation.
  url.searchParams.set("threadId", args.threadId);
  return url.toString();
}

function decodePayload(row: RequestRow): BrowserUserActionPayload | null {
  const parsed = safeSync(() => {
    return parseBrowserUserActionPayload(row.payload);
  });
  return "ok" in parsed ? parsed.ok : null;
}

function publicObservedControl(
  observed: BrowserUseControlInspection | undefined,
) {
  if (!observed) {
    return {};
  }
  const {
    tagName: _tagName,
    inputType: _inputType,
    connected: _connected,
    mainDocument: _mainDocument,
    writable: _writable,
    options,
    ...rest
  } = observed;
  return {
    ...rest,
    ...(options === undefined
      ? {}
      : {
          options: options.map(({ value: _value, ...option }) => {
            return option;
          }),
        }),
  };
}

function publicRequest(
  row: RequestRow,
  requestToken: string,
  payload: BrowserUserActionPayload,
  controls?: readonly BrowserUseControlInspection[],
): BrowserUserActionResponse {
  let offset = 0;
  return {
    requestToken,
    state: row.status,
    completedAt: row.completedAt?.toISOString() ?? null,
    threadId: row.chatThreadId,
    callbackIds: payload.callbackIds,
    kind: payload.kind,
    title: payload.title,
    reason: payload.reason,
    siteOrigin: payload.target.siteOrigin,
    fields: payload.target.fields.map((field) => {
      const start = offset;
      offset += "targets" in field ? field.targets.length : 1;
      const control =
        "targets" in field
          ? {
              tagName: "INPUT",
              inputType: "text",
              minLength: field.targets.length,
              maxLength: field.targets.length,
              siteRequired: controls?.slice(start, offset).some((item) => {
                return item.siteRequired;
              }),
            }
          : {
              ...field.fingerprint,
              ...publicObservedControl(controls?.[start]),
            };
      return {
        key: field.key,
        label: field.label,
        ...(field.description === undefined
          ? {}
          : { description: field.description }),
        fieldKind: field.fieldKind,
        required: field.required,
        control:
          browserUserActionDisplayFieldSchema.shape.control.parse(control),
      };
    }),
  };
}

const loadOwnedAction$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly requestToken: string;
    },
    signal: AbortSignal,
  ): Promise<
    ServiceResult<{
      readonly row: RequestRow;
      readonly payload: BrowserUserActionPayload;
    }>
  > => {
    const row = await set(loadOwnedBrowserUserActionRequest$, args, signal);
    signal.throwIfAborted();
    if (!row) {
      return notFound();
    }
    const payload = decodePayload(row);
    if (!payload) {
      return conflict(
        "Browser user-action request payload is unavailable",
        "BROWSER_USER_ACTION_UNAVAILABLE",
      );
    }
    return { kind: "ok", value: { row, payload } };
  },
);

const loadOwnedBrowserUserActionRequest$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly requestToken: string;
    },
    signal: AbortSignal,
  ): Promise<RequestRow | null> => {
    const [row] = await get(db$)
      .select()
      .from(browserUserActionRequests)
      .where(
        and(
          eq(
            browserUserActionRequests.requestTokenHash,
            hash(args.requestToken),
          ),
          eq(browserUserActionRequests.orgId, args.orgId),
          eq(browserUserActionRequests.userId, args.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return row ?? null;
  },
);

const loadExactBrowserUserActionRequest$ = command(
  async ({ get }, row: RequestRow): Promise<RequestRow | null> => {
    const [current] = await get(db$)
      .select()
      .from(browserUserActionRequests)
      .where(
        and(
          eq(browserUserActionRequests.requestTokenHash, row.requestTokenHash),
          eq(browserUserActionRequests.orgId, row.orgId),
          eq(browserUserActionRequests.userId, row.userId),
          eq(browserUserActionRequests.chatThreadId, row.chatThreadId),
        ),
      )
      .limit(1);
    return current ?? null;
  },
);

const requestHasLiveBrowser$ = command(
  async ({ get }, row: RequestRow): Promise<boolean> => {
    const db = get(db$);
    const now = nowDate();
    const payload = decodePayload(row);
    if (!payload) {
      return false;
    }
    const [live] = await db
      .select({ id: browserChatSessions.chatThreadId })
      .from(browserChatSessions)
      .where(inputWindowCondition(row, payload.target.window, now));
    return live !== undefined;
  },
);

const touchExactProvider$ = command(
  async ({ set }, row: RequestRow, signal: AbortSignal): Promise<boolean> => {
    const db = set(writeDb$);
    const payload = decodePayload(row);
    if (!payload) {
      return false;
    }
    const leaseTime = nowDate();
    const touched = await db
      .update(browserChatSessions)
      .set({
        expiresAt: extendedLeaseExpiresAtSql(
          payload.target.window.instanceId,
          sql`${sql.param(new Date(leaseTime.getTime() + IDLE_LEASE_MS), browserChatSessions.expiresAt)}::timestamp`,
        ),
        updatedAt: leaseTime,
      })
      .where(inputWindowCondition(row, payload.target.window, leaseTime));
    signal.throwIfAborted();
    return Boolean(touched.rowCount);
  },
);

const transitionBrowserUserAction$ = command(
  async (
    { set },
    args: {
      readonly requestTokenHash: string;
      readonly fromStatus: RequestRow["status"];
      readonly extraWhere?: SQL;
      readonly next: Partial<
        Pick<RequestRow, "status" | "applyStartedAt" | "completedAt">
      >;
    },
    signal?: AbortSignal,
  ): Promise<RequestRow | null> => {
    const [updated] = await set(writeDb$)
      .update(browserUserActionRequests)
      .set(args.next)
      .where(
        and(
          eq(browserUserActionRequests.requestTokenHash, args.requestTokenHash),
          eq(browserUserActionRequests.status, args.fromStatus),
          args.extraWhere,
        ),
      )
      .returning();
    signal?.throwIfAborted();
    if (updated) {
      await set(
        publishBrowserUserActionChangedSafely$,
        updated,
        updated.chatThreadId,
      );
      signal?.throwIfAborted();
    }
    return updated ?? null;
  },
);

const cleanupTemporaryBrowserFiles$ = command(
  async (
    { get },
    requestTokenHash: string,
    payload: BrowserUserActionPayload,
    signal?: AbortSignal,
  ): Promise<boolean> => {
    if (payload.target.fields[0]?.fieldKind !== "file") {
      return true;
    }
    const cleanup = await settle(
      get(
        deleteS3Objects(
          env("R2_USER_STORAGES_BUCKET_NAME"),
          temporaryBrowserFileKeys(requestTokenHash),
          signal,
        ),
      ),
    );
    signal?.throwIfAborted();
    if (!cleanup.ok) {
      L.warn("Temporary Browser file cleanup failed");
      return false;
    }
    return true;
  },
);

const convertClosedBrowserUserActions$ = command(
  async ({ set }, maintenanceSignal: AbortSignal): Promise<number> => {
    const db = set(writeDb$);
    const now = nowDate();
    const candidates = await db
      .select({
        requestTokenHash: browserUserActionRequests.requestTokenHash,
        payload: browserUserActionRequests.payload,
        providerSessionId: browserUserActionRequests.providerSessionId,
        status: browserUserActionRequests.status,
      })
      .from(browserUserActionRequests)
      .where(
        and(
          inArray(browserUserActionRequests.status, ["pending", "applying"]),
          not(storedInputIsLive(now)),
        ),
      )
      .orderBy(asc(browserUserActionRequests.requestTokenHash))
      .limit(20);
    maintenanceSignal.throwIfAborted();

    for (const candidate of candidates) {
      if (candidate.status !== "pending" && candidate.status !== "applying") {
        throw new Error("Expected a closed Browser user-action candidate");
      }
      const updated = await set(
        transitionBrowserUserAction$,
        {
          requestTokenHash: candidate.requestTokenHash,
          fromStatus: candidate.status,
          extraWhere: eq(
            browserUserActionRequests.providerSessionId,
            candidate.providerSessionId,
          ),
          next: {
            status: candidate.status === "pending" ? "stale" : "uncertain",
            completedAt: now,
          },
        },
        maintenanceSignal,
      );
      if (updated) {
        await set(
          cleanupTemporaryBrowserFiles$,
          candidate.requestTokenHash,
          candidate.payload,
          maintenanceSignal,
        );
      }
      maintenanceSignal.throwIfAborted();
    }
    return candidates.length;
  },
);

const deleteExpiredBrowserUserActions$ = command(
  async ({ set }, maintenanceSignal: AbortSignal): Promise<number> => {
    const db = set(writeDb$);
    const cutoff = new Date(
      nowDate().getTime() - CALLBACK_RECOVERY_RETENTION_MS,
    );
    const candidates = await db
      .select({
        requestTokenHash: browserUserActionRequests.requestTokenHash,
        payload: browserUserActionRequests.payload,
        providerSessionId: browserUserActionRequests.providerSessionId,
        status: browserUserActionRequests.status,
        completedAt: browserUserActionRequests.completedAt,
      })
      .from(browserUserActionRequests)
      .where(
        and(
          inArray(browserUserActionRequests.status, [...TERMINAL_STATES]),
          isNotNull(browserUserActionRequests.completedAt),
          lte(browserUserActionRequests.completedAt, cutoff),
          not(storedInputIsLive(nowDate())),
        ),
      )
      .orderBy(asc(browserUserActionRequests.requestTokenHash))
      .limit(20);
    maintenanceSignal.throwIfAborted();

    for (const candidate of candidates) {
      if (
        candidate.completedAt === null ||
        !TERMINAL_STATES.includes(candidate.status)
      ) {
        throw new Error("Expected a retained Browser user-action candidate");
      }
      if (
        !(await set(
          cleanupTemporaryBrowserFiles$,
          candidate.requestTokenHash,
          candidate.payload,
          maintenanceSignal,
        ))
      ) {
        continue;
      }
      await db
        .delete(browserUserActionRequests)
        .where(
          and(
            eq(
              browserUserActionRequests.requestTokenHash,
              candidate.requestTokenHash,
            ),
            eq(
              browserUserActionRequests.providerSessionId,
              candidate.providerSessionId,
            ),
            eq(browserUserActionRequests.status, candidate.status),
            eq(browserUserActionRequests.completedAt, candidate.completedAt),
          ),
        );
      maintenanceSignal.throwIfAborted();
    }
    return candidates.length;
  },
);

export const reconcileBrowserUserActions$ = command(
  async ({ set }, signal: AbortSignal): Promise<number> => {
    const checkedForConversion = await set(
      convertClosedBrowserUserActions$,
      signal,
    );
    const checkedForCleanup = await set(
      deleteExpiredBrowserUserActions$,
      signal,
    );
    return checkedForConversion + checkedForCleanup;
  },
);

interface CreateBrowserUserActionArgs {
  readonly orgId: string;
  readonly userId: string;
  readonly runId: string;
  readonly input: BrowserUserActionCreateRequest;
}

type ValidatedBrowserInput = Omit<BrowserUseUserActionValidation, "fields"> & {
  readonly fields: readonly BrowserUserActionInputField[];
};

interface PreparedBrowserUserAction {
  readonly chatThreadId: string;
  readonly providerSessionId: string;
  readonly window: BrowserWindowContext;
  readonly validation: ValidatedBrowserInput;
}

const VALIDATION_ERROR_MESSAGES: Readonly<
  Record<BrowserUseUserActionValidationError["code"], (field: string) => string>
> = {
  page_target_not_found: () => {
    return "The selected Browser page no longer exists; inspect the active tab and recapture the controls";
  },
  unsupported_page: () => {
    return "The selected Browser page is not an HTTP or HTTPS page";
  },
  backend_node_not_found: (field) => {
    return `${field}the selected Browser control no longer exists; inspect the page and recapture it`;
  },
  unsupported_control: (field) => {
    return `${field}the selected Browser control is not a writable top-level input, textarea, or select`;
  },
};

function browserCreationValidationMessage(
  error: BrowserUseUserActionValidationError,
  nodes: readonly { fieldPosition: number; continuesField: boolean }[],
): string {
  const node = error.fieldPosition ? nodes[error.fieldPosition - 1] : undefined;
  const field = node ? `--field ${node.fieldPosition}: ` : "";
  if (node?.continuesField && error.code === "unsupported_control") {
    return `${field}use writable inputs from one form in document order`;
  }
  return VALIDATION_ERROR_MESSAGES[error.code](field);
}

const KNOWN_INPUT_TYPES: ReadonlySet<string> = Object.freeze(
  new Set([
    "text",
    "password",
    "email",
    "tel",
    "url",
    "search",
    "number",
    "range",
    "date",
    "time",
    "datetime-local",
    "month",
    "week",
    "checkbox",
    "radio",
    "file",
  ]),
);

function browserCreationControlType(
  fingerprint: BrowserUseUserActionValidation["fields"][number]["fingerprint"],
): string {
  if (fingerprint.tagName === "TEXTAREA") {
    return "textarea";
  }
  if (fingerprint.tagName === "SELECT") {
    return fingerprint.inputType === "select-multiple"
      ? "multiple select"
      : "single select";
  }
  return KNOWN_INPUT_TYPES.has(fingerprint.inputType)
    ? `input type '${fingerprint.inputType}'`
    : "input control";
}

function validateBrowserFields(
  input: BrowserUserActionCreateRequest,
  validation: BrowserUseUserActionValidation,
): ServiceResult<ValidatedBrowserInput> {
  if (
    input.fields.length !== 1 &&
    input.fields.some((field) => {
      return field.fieldKind === "file";
    })
  ) {
    return conflict(
      "File input must be requested on its own",
      "BROWSER_USER_ACTION_UNSUPPORTED_CONTROL",
    );
  }
  const fields: BrowserUserActionInputField[] = [];
  let offset = 0;
  for (const [index, field] of input.fields.entries()) {
    const { key, label, description, required } = field;
    const metadata = { key, label, description, required };
    if ("backendNodeIds" in field) {
      const targets = validation.fields.slice(
        offset,
        offset + field.backendNodeIds.length,
      );
      if (
        targets.length !== field.backendNodeIds.length ||
        targets.some((target) => {
          return !browserUserActionGroupSupportsTarget(
            field.fieldKind,
            target.fingerprint,
          );
        })
      ) {
        return conflict(
          `--field ${index + 1}: use compatible single-character inputs for ${field.fieldKind}`,
          "BROWSER_USER_ACTION_UNSUPPORTED_CONTROL",
        );
      }
      fields.push({ ...metadata, fieldKind: field.fieldKind, targets });
      offset += targets.length;
      continue;
    }
    const target = validation.fields[offset++];
    if (
      !target ||
      !browserUserActionFieldSupportsTarget(field.fieldKind, target.fingerprint)
    ) {
      const compatibleKinds = target
        ? browserUserActionFieldKindSchema.options.filter((kind) => {
            return browserUserActionFieldSupportsTarget(
              kind,
              target.fingerprint,
            );
          })
        : [];
      return conflict(
        target
          ? `--field ${index + 1}: fieldKind '${field.fieldKind}' does not match the observed ${browserCreationControlType(target.fingerprint)}; use ${compatibleKinds.join(" or ")}`
          : "The requested Browser fields do not match the observed controls",
        "BROWSER_USER_ACTION_UNSUPPORTED_CONTROL",
      );
    }
    fields.push({ ...metadata, fieldKind: field.fieldKind, ...target });
  }
  return { kind: "ok", value: { ...validation, fields } };
}

async function validateLiveBrowserActionTargets(
  live: {
    readonly providerSessionId: string;
    readonly window: BrowserWindowContext;
  },
  input: BrowserUserActionCreateRequest,
  signal: AbortSignal,
): Promise<ServiceResult<ValidatedBrowserInput>> {
  const providerResult = await settle(
    getBrowserUseSession(live.providerSessionId, signal),
  );
  signal.throwIfAborted();
  if (!providerResult.ok) {
    return providerFailure(providerResult.error);
  }
  if (
    providerResult.value.status !== "active" ||
    !providerResult.value.cdpUrl
  ) {
    return conflict(
      "The managed Browser is no longer live",
      "BROWSER_USER_ACTION_BROWSER_NOT_LIVE",
    );
  }
  const nodes = input.fields.flatMap((field, index) => {
    const ids =
      "backendNodeIds" in field ? field.backendNodeIds : [field.backendNodeId];
    return ids.map((backendNodeId, slot) => {
      return {
        backendNodeId,
        fieldPosition: index + 1,
        continuesField: slot > 0,
      };
    });
  });
  const validationResult = await settle(
    validateBrowserUseUserAction(
      providerResult.value.cdpUrl,
      {
        pageTargetId: input.pageTargetId,
        primaryWindowId: live.window.primaryWindowId,
        nodes,
      },
      signal,
    ),
  );
  signal.throwIfAborted();
  if (!validationResult.ok) {
    return validationResult.error instanceof BrowserUseUserActionValidationError
      ? conflict(
          browserCreationValidationMessage(validationResult.error, nodes),
          `BROWSER_USER_ACTION_${validationResult.error.code.toUpperCase()}`,
        )
      : providerFailure(validationResult.error);
  }
  return validateBrowserFields(input, validationResult.value);
}

const prepareBrowserUserAction$ = command(
  async (
    { get },
    args: CreateBrowserUserActionArgs,
    signal: AbortSignal,
  ): Promise<ServiceResult<PreparedBrowserUserAction>> => {
    const db = get(db$);
    const [run] = await db
      .select({
        chatThreadId: activeAgentRuns.chatThreadId,
      })
      .from(activeAgentRuns)
      .where(
        and(
          eq(activeAgentRuns.runId, args.runId),
          eq(activeAgentRuns.orgId, args.orgId),
          eq(activeAgentRuns.userId, args.userId),
          inArray(activeAgentRuns.status, ["pending", "running"]),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!run?.chatThreadId) {
      return conflict(
        "Browser user actions require an active chat run",
        "BROWSER_USER_ACTION_RUN_REQUIRED",
      );
    }
    const now = nowDate();
    const [browser] = await db
      .select({
        instanceId: browserOwnerProfiles.instanceId,
        providerSessionId: browserOwnerProfiles.providerSessionId,
        status: browserOwnerProfiles.status,
        timeoutAt: browserOwnerProfiles.timeoutAt,
        window: {
          primaryWindowId: browserChatSessions.primaryWindowId,
          state: browserChatSessions.state,
          expiresAt: browserChatSessions.expiresAt,
        },
      })
      .from(browserOwnerProfiles)
      .leftJoin(
        browserChatSessions,
        and(
          eq(browserChatSessions.instanceId, browserOwnerProfiles.instanceId),
          eq(browserChatSessions.chatThreadId, run.chatThreadId),
        ),
      )
      .where(
        and(
          eq(browserOwnerProfiles.orgId, args.orgId),
          eq(browserOwnerProfiles.userId, args.userId),
        ),
      );
    signal.throwIfAborted();
    if (
      !browser ||
      browser.status !== "active" ||
      !browser.providerSessionId ||
      browser.timeoutAt <= now ||
      !browser.window ||
      browser.window.state !== "active" ||
      browser.window.primaryWindowId === null ||
      browser.window.expiresAt === null ||
      browser.window.expiresAt <= now
    ) {
      return conflict(
        "The current chat has no live shared Browser window",
        "BROWSER_USER_ACTION_BROWSER_NOT_LIVE",
      );
    }
    const live = {
      providerSessionId: browser.providerSessionId,
      window: {
        instanceId: browser.instanceId,
        primaryWindowId: browser.window.primaryWindowId,
      },
    };
    const validated = await validateLiveBrowserActionTargets(
      live,
      args.input,
      signal,
    );
    if (validated.kind === "error") {
      return validated;
    }
    return {
      kind: "ok",
      value: {
        chatThreadId: run.chatThreadId,
        providerSessionId: live.providerSessionId,
        window: live.window,
        validation: validated.value,
      },
    };
  },
);

function buildBrowserUserActionPayload(
  input: BrowserUserActionCreateRequest,
  validation: ValidatedBrowserInput,
  callbackIds: BrowserUserActionCallbackIds,
  window: BrowserWindowContext,
): BrowserUserActionPayload {
  return {
    version: 1,
    kind: input.kind,
    title: input.title,
    reason: input.reason,
    callbackIds,
    target: {
      window,
      pageTargetId: validation.pageTargetId,
      documentLoaderId: validation.documentLoaderId,
      siteOrigin: validation.siteOrigin,
      pageUrlHash: hash(validation.pageUrl),
      fields: validation.fields,
    },
  };
}

/** Read descriptions only. The request owner executes the dependent writes. */
function browserUserActionCreationPlan(args: {
  readonly runId: string;
  readonly orgId: string;
  readonly userId: string;
  readonly chatThreadId: string;
  readonly providerSessionId: string;
  readonly window: BrowserWindowContext;
}) {
  const query = new QueryBuilder();
  const runQuery = query
    .select({ id: chatThreads.id })
    .from(activeAgentRuns)
    .innerJoin(chatThreads, eq(chatThreads.id, activeAgentRuns.chatThreadId))
    .where(
      and(
        eq(activeAgentRuns.runId, args.runId),
        eq(activeAgentRuns.orgId, args.orgId),
        eq(activeAgentRuns.userId, args.userId),
        eq(activeAgentRuns.chatThreadId, args.chatThreadId),
        inArray(activeAgentRuns.status, ["pending", "running"]),
        eq(chatThreads.userId, args.userId),
        eq(chatThreads.orgId, args.orgId),
      ),
    )
    .limit(1);
  const run = query.$with("action_run").as(runQuery);
  const liveClock = query.$with("action_live_clock").as(
    query
      .select({
        at: nowDateSql().mapWith(browserChatSessions.updatedAt).as("at"),
      })
      .from(run),
  );
  const browser = query.$with("action_browser").as(
    query
      .select({
        providerSessionId: sql`${browserOwnerProfiles.providerSessionId}`
          .mapWith(browserUserActionRequests.providerSessionId)
          .as("input_provider_session_id"),
      })
      .from(browserChatSessions)
      .innerJoin(
        browserOwnerProfiles,
        eq(browserOwnerProfiles.instanceId, browserChatSessions.instanceId),
      )
      .innerJoin(liveClock, gt(browserOwnerProfiles.timeoutAt, liveClock.at))
      .where(
        and(
          eq(browserOwnerProfiles.orgId, args.orgId),
          eq(browserOwnerProfiles.userId, args.userId),
          eq(browserOwnerProfiles.instanceId, args.window.instanceId),
          eq(browserOwnerProfiles.providerSessionId, args.providerSessionId),
          eq(browserOwnerProfiles.status, "active"),
          eq(browserChatSessions.chatThreadId, args.chatThreadId),
          eq(browserChatSessions.primaryWindowId, args.window.primaryWindowId),
          eq(browserChatSessions.state, "active"),
          gt(browserChatSessions.expiresAt, liveClock.at),
        ),
      ),
  );
  const leaseClock = query.$with("action_lease_clock").as(
    query
      .select({
        at: nowDateSql().mapWith(browserChatSessions.updatedAt).as("at"),
        providerSessionId: browser.providerSessionId,
      })
      .from(browser),
  );
  return { run, liveClock, browser, leaseClock };
}

function browserUserActionRequestProjection(
  input: {
    readonly args: CreateBrowserUserActionArgs;
    readonly prepared: PreparedBrowserUserAction;
    readonly requestToken: string;
    readonly payload: BrowserUserActionPayload;
  },
  providerSessionId: SQLWrapper,
) {
  const { args, prepared, requestToken, payload } = input;
  const t = browserUserActionRequests;
  return {
    requestTokenHash: sql`${sql.param(hash(requestToken), t.requestTokenHash)}`
      .mapWith(t.requestTokenHash)
      .as("request_token_hash"),
    orgId: sql`${sql.param(args.orgId, t.orgId)}`.mapWith(t.orgId).as("org_id"),
    userId: sql`${sql.param(args.userId, t.userId)}`
      .mapWith(t.userId)
      .as("user_id"),
    chatThreadId: sql`${sql.param(prepared.chatThreadId, t.chatThreadId)}::uuid`
      .mapWith(t.chatThreadId)
      .as("chat_thread_id"),
    status: sql`'pending'`.mapWith(t.status).as("status"),
    providerSessionId: sql`${providerSessionId}`
      .mapWith(t.providerSessionId)
      .as("provider_session_id"),
    payload: sql`${sql.param(payload, t.payload)}::jsonb`
      .mapWith(t.payload)
      .as("payload"),
    applyStartedAt: sql`NULL`
      .mapWith(nullableDriverValueDecoder(t.applyStartedAt))
      .as("apply_started_at"),
    completedAt: sql`NULL`
      .mapWith(nullableDriverValueDecoder(t.completedAt))
      .as("completed_at"),
  };
}

const persistBrowserUserAction = command(
  async (
    { set },
    input: {
      readonly args: CreateBrowserUserActionArgs;
      readonly prepared: PreparedBrowserUserAction;
      readonly requestToken: string;
      readonly payload: BrowserUserActionPayload;
    },
  ): Promise<RequestRow | null> => {
    const db = set(writeDb$);
    const { args, prepared } = input;
    const plan = browserUserActionCreationPlan({ ...args, ...prepared });
    const leased = db.$with("action_leased_browser").as(
      db
        .update(browserChatSessions)
        .set({
          expiresAt: extendedLeaseExpiresAtSql(
            prepared.window.instanceId,
            sql`${plan.leaseClock.at} + ${IDLE_LEASE_MS} * interval '1 millisecond'`,
          ),
          updatedAt: sql`${plan.leaseClock.at}`,
        })
        .from(plan.leaseClock)
        .where(
          and(
            eq(plan.leaseClock.providerSessionId, prepared.providerSessionId),
            inputWindowCondition(
              { ...args, ...prepared },
              prepared.window,
              plan.leaseClock.at,
            ),
          ),
        )
        .returning({
          providerSessionId: sql`${plan.leaseClock.providerSessionId}`
            .mapWith(browserUserActionRequests.providerSessionId)
            .as("provider_session_id"),
        }),
    );
    const source = new QueryBuilder()
      .select(
        browserUserActionRequestProjection(input, leased.providerSessionId),
      )
      .from(leased);
    const [created] = await db
      .with(plan.run, plan.liveClock, plan.browser, plan.leaseClock, leased)
      .insert(browserUserActionRequests)
      .select(source)
      .returning();
    return created ?? null;
  },
);

export const createBrowserUserAction$ = command(
  async (
    { set },
    args: CreateBrowserUserActionArgs,
    signal: AbortSignal,
  ): Promise<
    ServiceResult<{
      readonly actionUrl: string;
      readonly action: BrowserUserActionResponse;
    }>
  > => {
    set(writeDb$);
    const prepared = await set(prepareBrowserUserAction$, args, signal);
    if (prepared.kind === "error") {
      return prepared;
    }
    const requestToken = generateToken();
    const callbackIds: BrowserUserActionCallbackIds = {
      success: {
        clientEventId: randomUUID(),
        chatThreadSortEventId: randomUUID(),
      },
      cancellation: {
        clientEventId: randomUUID(),
        chatThreadSortEventId: randomUUID(),
      },
    };
    const payload = buildBrowserUserActionPayload(
      args.input,
      prepared.value.validation,
      callbackIds,
      prepared.value.window,
    );
    const created = await set(persistBrowserUserAction, {
      args,
      prepared: prepared.value,
      requestToken,
      payload,
    });
    signal.throwIfAborted();
    if (!created) {
      return notFound();
    }
    const decoded = decodePayload(created);
    if (!decoded) {
      return conflict(
        "Browser user-action request payload is unavailable",
        "BROWSER_USER_ACTION_UNAVAILABLE",
      );
    }
    return {
      kind: "ok",
      value: {
        actionUrl: actionUrl({
          requestToken,
          threadId: created.chatThreadId,
          callbackPrompt: args.input.callbackPrompt,
        }),
        action: publicRequest(created, requestToken, decoded),
      },
    };
  },
);

export const readBrowserUserAction$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly requestToken: string;
    },
    signal: AbortSignal,
  ): Promise<ServiceResult<BrowserUserActionResponse>> => {
    const db = set(writeDb$);
    let row = await set(loadOwnedBrowserUserActionRequest$, args, signal);
    signal.throwIfAborted();
    if (!row) {
      return notFound();
    }
    if (
      row.status === "applying" &&
      row.applyStartedAt &&
      row.applyStartedAt.getTime() <= nowDate().getTime() - APPLY_STUCK_AFTER_MS
    ) {
      const now = nowDate();
      const uncertain = await set(
        transitionBrowserUserAction$,
        {
          requestTokenHash: row.requestTokenHash,
          fromStatus: "applying",
          extraWhere: lt(
            browserUserActionRequests.applyStartedAt,
            new Date(now.getTime() - APPLY_STUCK_AFTER_MS),
          ),
          next: { status: "uncertain", completedAt: now },
        },
        signal,
      );
      row = uncertain ?? (await set(loadExactBrowserUserActionRequest$, row));
      signal.throwIfAborted();
    }
    signal.throwIfAborted();
    if (!row) {
      return notFound();
    }
    const payload = decodePayload(row);
    const callbackId =
      row.status === "succeeded"
        ? payload?.callbackIds.success.clientEventId
        : row.status === "cancelled"
          ? payload?.callbackIds.cancellation.clientEventId
          : undefined;
    let callbackDelivered = false;
    if (callbackId) {
      const [callbackEvent] = await db
        .select({ id: chatEvents.id })
        .from(chatEvents)
        .where(
          and(
            eq(chatEvents.id, callbackId),
            eq(chatEvents.chatThreadId, row.chatThreadId),
            eq(chatEvents.eventType, "input.prompt"),
          ),
        )
        .limit(1);
      signal.throwIfAborted();
      callbackDelivered = callbackEvent !== undefined;
    }
    if (
      (row.status === "pending" || row.status === "applying") &&
      !(await set(requestHasLiveBrowser$, row))
    ) {
      return expired();
    }
    signal.throwIfAborted();
    return payload
      ? {
          kind: "ok",
          value: {
            ...publicRequest(row, args.requestToken, payload),
            callbackDelivered,
          },
        }
      : conflict(
          "Browser user-action request payload is unavailable",
          "BROWSER_USER_ACTION_UNAVAILABLE",
        );
  },
);

type SubmittedBrowserValue = BrowserUserActionApplyRequest["values"][number];

function validBrowserFileName(name: string): boolean {
  return ![...name].some((character) => {
    const code = character.codePointAt(0) ?? 0;
    return (
      code <= 31 || code === 127 || character === "/" || character === "\\"
    );
  });
}

function validSubmittedFiles(
  entry: Extract<SubmittedBrowserValue, { files: unknown }>,
): boolean {
  let total = 0;
  for (const file of entry.files) {
    if (
      !validBrowserFileName(file.name) ||
      /[^\x20-\x7e]/u.test(file.type) ||
      file.type !== file.type.toLowerCase()
    ) {
      return false;
    }
    total += file.size;
    if (total > BROWSER_USER_ACTION_MAX_FILE_BYTES) {
      return false;
    }
  }
  return entry.files.length <= BROWSER_USER_ACTION_MAX_FILES;
}

const materializeBrowserFileChoice$ = command(
  async (
    { set },
    row: RequestRow,
    entry: Extract<SubmittedBrowserValue, { files: unknown }>,
    signal: AbortSignal,
  ): Promise<
    BrowserUseUserActionExactTarget["fields"][number]["fileChoice"] | null
  > => {
    const files: {
      name: string;
      type: string;
      size: number;
      contentBase64: string;
    }[] = [];
    for (const [index, file] of entry.files.entries()) {
      const buffer = await set(
        downloadS3BufferWithMaxBytes$,
        {
          bucket: env("R2_USER_STORAGES_BUCKET_NAME"),
          key: temporaryFileKey(row, index),
          maxBytes: BROWSER_USER_ACTION_MAX_FILE_BYTES,
        },
        signal,
      );
      signal.throwIfAborted();
      if (buffer.length !== file.size) {
        return null;
      }
      files.push({
        name: file.name,
        type: file.type,
        size: file.size,
        contentBase64: buffer.toString("base64"),
      });
    }
    return {
      observedFingerprint: entry.observedFingerprint,
      operation: entry.operation,
      files,
    };
  },
);

const FIELD_ENTRY_KEYS: Readonly<
  Partial<Record<BrowserUserActionInputField["fieldKind"], string>>
> = {
  range: "observedValue",
  color: "observedColor",
  select: "optionIndexes",
  checkbox: "checked",
  radio: "memberIndex",
  file: "files",
};

function submittedValueMatchesField(
  field: BrowserUserActionInputField,
  entry: SubmittedBrowserValue,
): boolean {
  const expectedKey = FIELD_ENTRY_KEYS[field.fieldKind];
  if (expectedKey === "files") {
    return "files" in entry && validSubmittedFiles(entry);
  }
  if (expectedKey) {
    return expectedKey in entry;
  }
  return (
    "value" in entry &&
    !("observedValue" in entry) &&
    !("observedColor" in entry)
  );
}

function submittedValues(
  payload: BrowserUserActionPayload,
  input: BrowserUserActionApplyRequest,
): ServiceResult<Map<string, SubmittedBrowserValue>> {
  const allowed = new Map(
    payload.target.fields.map((field) => {
      return [field.key, field];
    }),
  );
  const values = new Map(
    input.values.map((entry) => {
      return [entry.key, entry];
    }),
  );
  for (const entry of input.values) {
    const field = allowed.get(entry.key);
    if (!field || !submittedValueMatchesField(field, entry)) {
      return failure(
        400,
        "BROWSER_USER_ACTION_INVALID_VALUES",
        "Submitted values do not match the requested fields",
      );
    }
    if (
      "targets" in field &&
      "value" in entry &&
      entry.value !== "" &&
      Array.from(entry.value).length !== field.targets.length
    ) {
      return conflict(
        `Enter exactly ${field.targets.length} characters for this field.`,
        "BROWSER_USER_ACTION_INVALID_VALUE",
      );
    }
  }
  if (
    payload.target.fields.some((field) => {
      if (!field.required) {
        return false;
      }
      const entry = values.get(field.key);
      return (
        !entry ||
        ("optionIndexes" in entry
          ? entry.optionIndexes.length === 0
          : "checked" in entry
            ? entry.checked !== true
            : "memberIndex" in entry
              ? entry.memberIndex < 0
              : "files" in entry
                ? entry.operation === "clear"
                : entry.value.length === 0)
      );
    })
  ) {
    return failure(
      400,
      "BROWSER_USER_ACTION_REQUIRED_VALUE_MISSING",
      "A required Browser input value is missing",
    );
  }
  return {
    kind: "ok",
    value: new Map(
      input.values.flatMap((entry) => {
        return "value" in entry &&
          entry.value.length === 0 &&
          !["number", "date_time"].includes(
            allowed.get(entry.key)?.fieldKind ?? "",
          )
          ? []
          : [[entry.key, entry]];
      }),
    ),
  };
}

function exactInputTarget(payload: BrowserUserActionPayload): {
  readonly primaryWindowId: number;
  readonly pageTargetId: string;
  readonly documentLoaderId: string;
  readonly pageUrlHash: string;
} {
  return {
    primaryWindowId: payload.target.window.primaryWindowId,
    pageTargetId: payload.target.pageTargetId,
    documentLoaderId: payload.target.documentLoaderId,
    pageUrlHash: payload.target.pageUrlHash,
  };
}

type BrowserInputInspection =
  | { readonly kind: "stale" }
  | {
      readonly kind: "valid";
      readonly controls: readonly BrowserUseControlInspection[];
    };

async function inspectPendingBrowserUserAction(
  row: RequestRow,
  payload: BrowserUserActionPayload,
  signal: AbortSignal,
): Promise<ServiceResult<BrowserInputInspection>> {
  const attemptId = randomUUID();
  const provider = await settle(
    getBrowserUseSession(row.providerSessionId, signal),
  );
  signal.throwIfAborted();
  if (!provider.ok) {
    return providerFailure(provider.error);
  }
  if (provider.value.status === "stopped") {
    return { kind: "ok", value: { kind: "stale" } };
  }
  if (!provider.value.cdpUrl) {
    return providerFailure(new Error("Browser provider is not active"));
  }
  const checked = await settle(
    preflightBrowserUseUserAction(
      provider.value.cdpUrl,
      {
        ...exactInputTarget(payload),
        fields: payload.target.fields.flatMap((field) => {
          return browserApplyFields(field);
        }),
      },
      signal,
      attemptId,
    ),
  );
  signal.throwIfAborted();
  return checked.ok
    ? { kind: "ok", value: checked.value }
    : providerFailure(checked.error);
}

export const preflightBrowserUserAction$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly requestToken: string;
    },
    signal: AbortSignal,
  ): Promise<ServiceResult<BrowserUserActionResponse>> => {
    const owned = await set(loadOwnedAction$, args, signal);
    if (owned.kind === "error") {
      return owned;
    }
    const { row: located, payload } = owned.value;
    if (located.status !== "pending") {
      return conflict("Browser input is no longer pending");
    }
    const leased = await set(touchExactProvider$, located, signal);
    signal.throwIfAborted();
    if (!leased) {
      return await set(expiredAfterNotify$, located);
    }
    const inspected = await inspectPendingBrowserUserAction(
      located,
      payload,
      signal,
    );
    if (inspected.kind === "error") {
      return inspected;
    }
    const inspection = inspected.value;
    // Apply or cancellation may have consumed the request while the check was
    // running.
    const current = await set(loadExactBrowserUserActionRequest$, located);
    signal.throwIfAborted();
    if (!current) {
      return notFound();
    }
    if (current.status !== "pending") {
      return conflict("Browser input state changed during preflight");
    }
    if (!(await set(requestHasLiveBrowser$, current))) {
      return await set(expiredAfterNotify$, current);
    }
    if (inspection.kind === "stale") {
      const stale = await set(
        transitionBrowserUserAction$,
        {
          requestTokenHash: current.requestTokenHash,
          fromStatus: "pending",
          next: { status: "stale", completedAt: nowDate() },
        },
        signal,
      );
      if (!stale) {
        return conflict("Browser input state changed during preflight");
      }
      await set(cleanupTemporaryBrowserFiles$, stale.requestTokenHash, payload);
      signal.throwIfAborted();
      return {
        kind: "ok",
        value: publicRequest(stale, args.requestToken, payload),
      };
    }
    return {
      kind: "ok",
      value: publicRequest(
        current,
        args.requestToken,
        payload,
        inspection.controls,
      ),
    };
  },
);

function browserApplyFields(
  field: BrowserUserActionInputField,
  entry?: SubmittedBrowserValue,
  fileContents?: BrowserUseUserActionExactTarget["fields"][number]["fileChoice"],
): BrowserUseUserActionExactTarget["fields"] {
  if ("targets" in field) {
    const characters =
      entry && "value" in entry ? Array.from(entry.value) : undefined;
    return field.targets.map((target, index) => {
      return {
        ...target,
        required: field.required,
        continuesField: index > 0,
        value: characters?.[index],
      };
    });
  }
  const { backendNodeId, fingerprint, radioMemberNodeIds, required } = field;
  const base = { backendNodeId, fingerprint, radioMemberNodeIds, required };
  if (!entry) {
    return [base];
  }
  if ("observedValue" in entry) {
    return [{ ...base, rangeChoice: entry }];
  }
  if ("observedColor" in entry) {
    return [{ ...base, colorChoice: entry }];
  }
  if ("value" in entry) {
    return [{ ...base, value: entry.value }];
  }
  if ("checked" in entry) {
    return [{ ...base, checkbox: entry }];
  }
  if ("files" in entry) {
    return [fileContents ? { ...base, fileChoice: fileContents } : base];
  }
  if ("memberIndex" in entry) {
    return [{ ...base, radioChoice: entry }];
  }
  return [{ ...base, selection: entry }];
}

const applyClaimedBrowserUserAction$ = command(
  async (
    { set },
    claimed: RequestRow,
    payload: BrowserUserActionPayload,
    submission: {
      readonly values: ReadonlyMap<string, SubmittedBrowserValue>;
      readonly fileContents:
        | BrowserUseUserActionExactTarget["fields"][number]["fileChoice"]
        | undefined;
    },
    providerSignal: AbortSignal,
  ): Promise<ServiceResult<RequestRow>> => {
    // Once claimed, every exit settles the request: a terminal state or a
    // restored pending state, each conditional on the claim still applying.
    // Provider work is cancellable; the guarded compensation writes below
    // must settle at their existing exits before cancellation propagates.
    const restorePending = () => {
      return set(transitionBrowserUserAction$, {
        requestTokenHash: claimed.requestTokenHash,
        fromStatus: "applying",
        next: { status: "pending", applyStartedAt: null },
      });
    };
    const finish = async (
      status: "succeeded" | "stale" | "uncertain",
    ): Promise<ServiceResult<RequestRow>> => {
      const terminal = await set(transitionBrowserUserAction$, {
        requestTokenHash: claimed.requestTokenHash,
        fromStatus: "applying",
        next: { status, completedAt: nowDate() },
      });
      return terminal
        ? { kind: "ok", value: terminal }
        : conflict("Browser input state changed during application");
    };
    const leased = await settleIncludingAbort(
      set(touchExactProvider$, claimed, providerSignal),
    );
    if (!leased.ok) {
      await restorePending();
      throw leased.error;
    }
    if (!leased.value) {
      return await finish("stale");
    }
    const provider = await settleIncludingAbort(
      getBrowserUseSession(claimed.providerSessionId, providerSignal),
    );
    if (
      !provider.ok ||
      provider.value.status !== "active" ||
      !provider.value.cdpUrl
    ) {
      await restorePending();
      return providerFailure(
        provider.ok
          ? new Error("Browser provider is not active")
          : provider.error,
      );
    }
    if (!(await set(requestHasLiveBrowser$, claimed))) {
      return await finish("stale");
    }
    const operation = await settle(
      applyBrowserUseUserAction(
        provider.value.cdpUrl,
        {
          ...exactInputTarget(payload),
          fields: payload.target.fields.flatMap((field) => {
            return browserApplyFields(
              field,
              submission.values.get(field.key),
              submission.fileContents,
            );
          }),
        },
        providerSignal,
      ),
    );
    if (!operation.ok) {
      if (
        operation.error instanceof BrowserUseUserActionMutationError &&
        operation.error.writeStarted
      ) {
        return await finish("uncertain");
      }
      await restorePending();
      return providerFailure(operation.error);
    }
    if (operation.value === "invalid") {
      await restorePending();
      return conflict(
        "Browser input does not meet the website control constraints",
        "BROWSER_USER_ACTION_INVALID_VALUE",
      );
    }
    const result = await finish(
      operation.value === "succeeded" &&
        !(await set(requestHasLiveBrowser$, claimed))
        ? "uncertain"
        : operation.value,
    );
    providerSignal.throwIfAborted();
    return result;
  },
);

export const applyBrowserUserAction$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly requestToken: string;
      readonly input: BrowserUserActionApplyRequest;
    },
    signal: AbortSignal,
  ): Promise<ServiceResult<BrowserUserActionResponse>> => {
    const db = set(writeDb$);
    const owned = await set(loadOwnedAction$, args, signal);
    if (owned.kind === "error") {
      return owned;
    }
    const { row: located, payload } = owned.value;
    if (located.status !== "pending") {
      return conflict("Browser input has already been claimed");
    }
    const valuesResult = submittedValues(payload, args.input);
    if (valuesResult.kind === "error") {
      return valuesResult;
    }

    const submittedFile =
      payload.target.fields.length === 1
        ? valuesResult.value.get(payload.target.fields[0]!.key)
        : undefined;
    let fileContents:
      | BrowserUseUserActionExactTarget["fields"][number]["fileChoice"]
      | undefined;
    if (submittedFile && "files" in submittedFile) {
      const materialized = await settle(
        set(materializeBrowserFileChoice$, located, submittedFile, signal),
      );
      signal.throwIfAborted();
      if (!materialized.ok || !materialized.value) {
        return conflict(
          "Temporary Browser file is missing or invalid",
          "BROWSER_USER_ACTION_INVALID_VALUE",
        );
      }
      fileContents = materialized.value;
    }

    const live = await set(requestHasLiveBrowser$, located);
    signal.throwIfAborted();
    if (!live) {
      return await set(expiredAfterNotify$, located);
    }
    const [claimed] = await db
      .update(browserUserActionRequests)
      .set({
        status: "applying",
        applyStartedAt: nowDate(),
      })
      .where(
        and(
          eq(
            browserUserActionRequests.requestTokenHash,
            located.requestTokenHash,
          ),
          eq(browserUserActionRequests.status, "pending"),
        ),
      )
      .returning();
    // A committed claim must be settled before cancellation propagates.
    if (signal.aborted) {
      if (claimed) {
        await set(transitionBrowserUserAction$, {
          requestTokenHash: claimed.requestTokenHash,
          fromStatus: "applying",
          next: { status: "pending", applyStartedAt: null },
        });
      }
      signal.throwIfAborted();
    }
    if (!claimed) {
      return conflict("Browser input has already been claimed");
    }
    const applied = await set(
      applyClaimedBrowserUserAction$,
      claimed,
      payload,
      { values: valuesResult.value, fileContents },
      signal,
    );
    if (applied.kind === "error") {
      signal.throwIfAborted();
      return applied;
    }
    await set(
      cleanupTemporaryBrowserFiles$,
      applied.value.requestTokenHash,
      payload,
    );
    signal.throwIfAborted();
    return {
      kind: "ok",
      value: publicRequest(applied.value, args.requestToken, payload),
    };
  },
);

export const cancelBrowserUserAction$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly requestToken: string;
    },
    signal: AbortSignal,
  ): Promise<ServiceResult<BrowserUserActionResponse>> => {
    const owned = await set(loadOwnedAction$, args, signal);
    if (owned.kind === "error") {
      return owned;
    }
    const { row, payload } = owned.value;
    let current = row;
    if (current.status !== "cancelled") {
      if (!(await set(requestHasLiveBrowser$, current))) {
        return await set(expiredAfterNotify$, current);
      }
      if (current.status !== "pending") {
        return conflict(
          "Browser user-action state no longer permits this action",
        );
      }
      const updated = await set(
        transitionBrowserUserAction$,
        {
          requestTokenHash: current.requestTokenHash,
          fromStatus: "pending",
          next: { status: "cancelled", completedAt: nowDate() },
        },
        signal,
      );
      if (!updated) {
        return conflict("Browser user-action state changed");
      }
      current = updated;
    }
    await set(cleanupTemporaryBrowserFiles$, row.requestTokenHash, payload);
    signal.throwIfAborted();
    return {
      kind: "ok",
      value: publicRequest(current, args.requestToken, payload),
    };
  },
);
