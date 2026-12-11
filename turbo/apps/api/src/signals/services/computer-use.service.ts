import {
  auditEventSql,
  auditDetailsSql,
  remoteConnectionAuditSql,
} from "./audit-event-sql";
import { randomUUID } from "node:crypto";
import { publishRemoteConnectionDevice } from "./remote-device-publication";
import {
  remoteDeviceAllowed,
  remoteDeviceMode,
  remoteDeviceRunActive,
} from "./remote-device-access";
import {
  computerUseHostDeviceAllowed,
  computerUseRunCommandAllowed,
} from "./computer-use-device-access";
import { trace } from "@opentelemetry/api";
import { HTTPException } from "hono/http-exception";
import { providerUnavailable } from "../../lib/error";
import { setTimeout as delay } from "node:timers/promises";
import type { DesktopShellRequest } from "@okouai/api-contracts/contracts/desktop-shell";
import { desktopVersionIsSupported } from "../../lib/desktop-version";

import { command, computed, type Computed } from "ccstate";
import { object, uuid } from "zod";
import { parseRawRows } from "../../lib/db-raw-rows";
import { desktopShellAuthorizations } from "@okouai/db/schema/desktop-shell-authorization";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import {
  queuedShellCommandAllowed,
  queuedShellCommandCondition,
  queuedShellAccessDeniedValues,
} from "./desktop-shell-grant";
import {
  and,
  asc,
  desc,
  eq,
  exists,
  getTableColumns,
  gt,
  inArray,
  isNotNull,
  isNull,
  not,
  sql,
} from "drizzle-orm";
import {
  desktopDirectoryKindSchema,
  desktopShellKindSchema,
  isExpiredScreenshotPointer,
  isStoredScreenshotPointer,
  type ClientScreenshotPointer,
  type ComputerUseCommandError,
  type ComputerUseCommandKind,
  type ComputerUseCommandResult,
  type ComputerUseCommandStatus,
  type ComputerUseHost,
  type ComputerUseReadCommandKind,
  type ComputerUseWriteCommandKind,
  type StoredScreenshotPointer,
} from "@okouai/api-contracts/contracts/computer-use";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import {
  computerUseCommandAuditEvents,
  computerUseCommands,
} from "@okouai/db/schema/computer-use-host";

import { pgBooleanDecoder } from "../../lib/db-structured-result";
import {
  desktopMinimumSupportedVersion,
  gatewayMinimumSupportedVersion,
} from "../../lib/desktop-compatibility";
import { isUniqueViolation } from "../../lib/pg-errors";
import { env } from "../../lib/env";
import { logger } from "../../lib/log";
import { nowDate, nowDateSql } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import {
  publishUserSignal,
  computerUseHostIsPresent,
  publishComputerUseAccessRevokedSafely,
  publishComputerUseCommandsChangedSafely,
  publishComputerUseCommandsChanged,
  publishComputerUseResultChangedSafely,
} from "../external/realtime";
import { putS3Object$, signPresignedGetUrl$ } from "../external/s3";
import { joinAll, settle, settleIncludingAbort, tapError } from "../utils";
import {
  clerkRateLimit,
  clerkReadUnavailable,
  verifyClerkComputerUseMembership,
} from "../external/clerk";
import {
  computerUseHostAuthorityCondition,
  gatewayHostSessionId,
  generateGatewayHostCredential,
  isGatewayHostSessionId,
  resolveComputerUseHost$,
  verifyComputerUseHostSession$,
  type ComputerUseHostAuthority,
  type ComputerUseSessionIdentity,
} from "./computer-use-host-auth.service";
import { remoteDevices } from "@okouai/db/schema/remote-device";

const COMPUTER_USE_HOST_CLOSED_AFTER_MS = 90 * 1000;
const COMPUTER_USE_HOSTS_CHANGED_TOPIC = "computerUseHostsChanged";
const L = logger("ComputerUse");

const COMPUTER_USE_READ_COMMANDS = [
  "apps.list",
  "app.state",
] as const satisfies readonly ComputerUseReadCommandKind[];
const COMPUTER_USE_WRITE_COMMANDS = [
  "app.open",
  "element.click",
  "element.scroll",
  "element.set_value",
  "element.perform_action",
  "keyboard.type_text",
  "keyboard.press_key",
] as const satisfies readonly ComputerUseWriteCommandKind[];
const COMPUTER_USE_COMMANDS = [
  ...COMPUTER_USE_READ_COMMANDS,
  ...COMPUTER_USE_WRITE_COMMANDS,
  ...desktopShellKindSchema.options,
  ...desktopDirectoryKindSchema.options,
] as const satisfies readonly ComputerUseCommandKind[];
const DEFAULT_COMPUTER_USE_AUTOMATION_PERMISSIONS = {
  chrome: {
    status: "unknown",
    updatedAt: null,
    reason: null,
  },
  safari: {
    status: "unknown",
    updatedAt: null,
    reason: null,
  },
} as const;

type ComputerUseHostRow = typeof computerUseHosts.$inferSelect;
type ComputerUseHostOwner = Pick<ComputerUseHostRow, "orgId" | "userId">;
type ComputerUseCommandRow = typeof computerUseCommands.$inferSelect;

interface ComputerUseCommandPayload extends Partial<
  Omit<DesktopShellRequest, "kind" | "key">
> {
  readonly app?: string;
  readonly snapshotId?: string;
  readonly elementId?: string;
  readonly elementIndex?: number;
  readonly x?: number;
  readonly y?: number;
  readonly button?: "left" | "right" | "middle";
  readonly clickCount?: number;
  readonly direction?: "up" | "down" | "left" | "right";
  readonly pages?: number;
  readonly value?: string;
  readonly text?: string;
  readonly key?: string;
  readonly action?: string;
  readonly path?: string;
}

type CreateComputerUseCommandResult =
  | {
      readonly status: "created";
      readonly commandId: string;
      readonly commandStatus: "queued";
      readonly notifyHosts: readonly ComputerUseCommandNotificationHost[];
    }
  | { readonly status: "no_host" }
  | { readonly status: "device_access_required" }
  | { readonly status: "host_ambiguous" }
  | { readonly status: "host_offline" }
  | { readonly status: "host_unsupported" }
  | { readonly status: "shell_authorization_required" };

type ComputerUseCommandNotificationHost = Pick<
  ComputerUseHostRow,
  "id" | "userId" | "orgId" | "connectionGeneration" | "livenessMode"
>;

type ResolveComputerUseCommandTargetsResult =
  | {
      readonly status: "resolved";
      readonly targetHostId: string;
      readonly notifyHosts: readonly ComputerUseHostRow[];
    }
  | { readonly status: "host_ambiguous" }
  | { readonly status: "host_offline" }
  | { readonly status: "host_unsupported" };

interface StartComputerUseHostResult {
  readonly status: "started";
  readonly hostId: string;
  readonly connectionGeneration: number;
  readonly livenessMode: "heartbeat" | "presence" | "presence-only";
}

type HeartbeatComputerUseHostResult =
  | {
      readonly status: "ok";
      readonly hostId: string;
      readonly hasPendingCommands: boolean;
    }
  | { readonly status: "invalid_connection" };

type StopComputerUseHostResult =
  | { readonly status: "stopped"; readonly hostId: string }
  | { readonly status: "invalid_connection" };

type DesktopUpgradeRequired = {
  readonly status: "upgrade_required";
  readonly minimumSupportedVersion: string;
};

type ClaimNextComputerUseHostCommandResult =
  | DesktopUpgradeRequired
  | { readonly status: "invalid_connection" }
  | { readonly status: "idle" }
  | {
      readonly status: "command";
      readonly command: ReturnType<typeof serializeCommand>;
    };

type CompleteComputerUseHostCommandParams = ComputerUseHostAuthority &
  (
    | {
        readonly commandId: string;
        readonly status: "succeeded";
        readonly result: ComputerUseCommandResult;
      }
    | {
        readonly commandId: string;
        readonly status: "failed";
        readonly error: ComputerUseCommandError;
      }
  );

type CompleteComputerUseHostCommandResult =
  | { readonly status: "completed" }
  | { readonly status: "invalid_connection" }
  | { readonly status: "not_found" }
  | { readonly status: "not_running" };

function normalizeHostName(hostName: string): string {
  return hostName.trim().slice(0, 253);
}

function normalizeVersion(version: string): string {
  return version.trim().slice(0, 64);
}

function normalizeOsVersion(version: string): string {
  return version.trim().slice(0, 128);
}

function normalizeCapabilities(capabilities: readonly string[]): string[] {
  return [
    ...new Set(
      capabilities.map((capability) => {
        return capability.trim();
      }),
    ),
  ]
    .filter((capability) => {
      return capability.length > 0;
    })
    .slice(0, 50);
}

function sameStringArray(
  left: readonly string[],
  right: readonly string[],
): boolean {
  return (
    left.length === right.length &&
    left.every((value, index) => {
      return value === right[index];
    })
  );
}

function samePermissions(
  left: ComputerUseHostRow["permissions"],
  right: ComputerUseHostRow["permissions"],
): boolean {
  const normalizedLeft = normalizeHostPermissions(left);
  const normalizedRight = normalizeHostPermissions(right);
  return (
    normalizedLeft.accessibility === normalizedRight.accessibility &&
    normalizedLeft.screenRecording === normalizedRight.screenRecording &&
    JSON.stringify(normalizedLeft.automation) ===
      JSON.stringify(normalizedRight.automation)
  );
}

function normalizeHostPermissions(
  permissions: ComputerUseHostRow["permissions"],
): ComputerUseHost["permissions"] {
  return {
    accessibility: permissions.accessibility,
    screenRecording: permissions.screenRecording,
    automation: {
      chrome: {
        ...DEFAULT_COMPUTER_USE_AUTOMATION_PERMISSIONS.chrome,
        ...permissions.automation?.chrome,
      },
      safari: {
        ...DEFAULT_COMPUTER_USE_AUTOMATION_PERMISSIONS.safari,
        ...permissions.automation?.safari,
      },
    },
  };
}

const PIPE_DIRECT_CAPABILITY = "pipe.direct";
const DIRECTORIES_PIPE_CAPABILITY = "directories.pipe";

function hostMinimumSupportedVersion(sessionId: string | null): string | null {
  return sessionId !== null && isGatewayHostSessionId(sessionId)
    ? gatewayMinimumSupportedVersion()
    : desktopMinimumSupportedVersion();
}

function computerUseHostIsOnline(
  host: {
    readonly status: string;
    readonly appVersion: string;
    readonly sessionId: string | null;
    readonly revokedAt: Date | null;
    readonly lastSeenAt: Date;
  },
  now: Date,
): boolean {
  const minimum = hostMinimumSupportedVersion(host.sessionId);
  return (
    host.sessionId !== null &&
    (minimum === null || desktopVersionIsSupported(host.appVersion, minimum)) &&
    host.status === "online" &&
    host.revokedAt === null &&
    now.getTime() - host.lastSeenAt.getTime() <=
      COMPUTER_USE_HOST_CLOSED_AFTER_MS
  );
}

/** Presence replaces only liveness; current server-owned authority is still required. */
export const computerUseHostIsOnline$ = command(
  async (
    { set },
    host: ComputerUseHostRow,
    now: Date,
    signal: AbortSignal,
  ): Promise<boolean> => {
    // Old Desktop -> new API compatibility (#45809). Retire heartbeat-mode
    // registration/selection and its endpoint after a live presence-capable
    // Desktop release and enforced floor exclude old clients, retained hosts
    // are reconciled, and pre-presence API rollback writers are excluded.
    if (host.livenessMode === "heartbeat") {
      return computerUseHostIsOnline(host, now);
    }
    if (
      !computerUseHostIsOnline({ ...host, lastSeenAt: now }, now) ||
      !host.sessionId
    ) {
      return false;
    }
    const authorization = await settle(
      set(
        resolveComputerUseHost$,
        {
          hostId: host.id,
          orgId: host.orgId,
          userId: host.userId,
          sessionId: host.sessionId,
          connectionGeneration: host.connectionGeneration,
        },
        signal,
      ),
      signal,
    );
    if (!authorization.ok) {
      if (
        clerkReadUnavailable(authorization.error) ||
        clerkRateLimit(authorization.error)
      ) {
        const error = providerUnavailable(
          "Authentication provider is temporarily unavailable",
        );
        throw new HTTPException(error.status, {
          res: Response.json(error.body, { status: error.status }),
          cause: authorization.error,
        });
      }
      throw authorization.error;
    }
    const authorized = authorization.value;

    if (authorized === null) {
      return false;
    }
    const span = trace
      .getTracer("computer-use")
      .startSpan("computer_use.host.availability", {
        attributes: {
          "computer_use.host_id": host.id,
          "computer_use.connection_generation": host.connectionGeneration,
          "computer_use.liveness_mode": host.livenessMode,
        },
      });
    const result = await settleIncludingAbort(async () => {
      const presence = await settle(
        computerUseHostIsPresent(host, signal),
        signal,
      );
      span.setAttribute(
        "computer_use.presence.outcome",
        presence.ok ? (presence.value ? "present" : "absent") : "unavailable",
      );
      // A received queue-wait request is independent proof of HTTP reachability.
      // Preserve the previous 90-second recovery window if Ably is unavailable.
      if (
        host.livenessMode === "presence" &&
        computerUseHostIsOnline(host, now)
      ) {
        span.setAttributes({
          "computer_use.availability.source": "legacy_http",
          "computer_use.online": true,
        });
        L.debug("Computer-use host availability evaluated", {
          hostId: host.id,
          connectionGeneration: host.connectionGeneration,
          mode: host.livenessMode,
          source: "legacy_http",
          online: true,
        });
        return true;
      }
      span.setAttribute("computer_use.availability.source", "ably_presence");
      if (!presence.ok) {
        throw presence.error;
      }
      span.setAttribute("computer_use.online", presence.value);
      L.debug("Computer-use host availability evaluated", {
        hostId: host.id,
        connectionGeneration: host.connectionGeneration,
        mode: host.livenessMode,
        source: "ably_presence",
        online: presence.value,
      });
      return presence.value;
    });
    if (signal.aborted) {
      span.end();
      signal.throwIfAborted();
    }
    span.end();
    if (!result.ok) {
      throw result.error;
    }
    return result.value;
  },
);

async function publishComputerUseHostsChanged(userId: string): Promise<void> {
  await publishUserSignal([userId], COMPUTER_USE_HOSTS_CHANGED_TOPIC);
}

function isAuditableComputerUseCommandKind(kind: string): boolean {
  return (
    COMPUTER_USE_WRITE_COMMANDS.includes(kind as ComputerUseWriteCommandKind) ||
    desktopShellKindSchema.options.includes(
      kind as (typeof desktopShellKindSchema.options)[number],
    ) ||
    desktopDirectoryKindSchema.options.includes(
      kind as (typeof desktopDirectoryKindSchema.options)[number],
    )
  );
}

function hostSupportsCommand(params: {
  readonly host: Pick<ComputerUseHostRow, "supportedCapabilities">;
  readonly kind: ComputerUseCommandKind;
}): boolean {
  if (params.kind.startsWith("shell.")) {
    return (
      params.host.supportedCapabilities.includes(params.kind) &&
      shellPermissionId(params.host) !== undefined
    );
  }
  return params.host.supportedCapabilities.includes(params.kind);
}

function shellPermissionId(
  host: Pick<ComputerUseHostRow, "supportedCapabilities">,
): string | undefined {
  return host.supportedCapabilities
    .find((value) => {
      return /^shell\.permission:[0-9a-f-]{36}$/.test(value);
    })
    ?.slice("shell.permission:".length);
}

function commandPayload(
  params: ComputerUseCommandPayload,
): Record<string, unknown> {
  const payload: Record<string, unknown> = {};
  if (params.app) {
    payload.app = params.app.trim();
  }
  if (params.snapshotId) {
    payload.snapshotId = params.snapshotId.trim();
  }
  if (params.elementId) {
    payload.elementId = params.elementId.trim();
  }
  if (params.elementIndex !== undefined) {
    payload.elementIndex = params.elementIndex;
  }
  if (params.x !== undefined) {
    payload.x = params.x;
  }
  if (params.y !== undefined) {
    payload.y = params.y;
  }
  if (params.button) {
    payload.button = params.button;
  }
  if (params.clickCount !== undefined) {
    payload.clickCount = params.clickCount;
  }
  if (params.direction) {
    payload.direction = params.direction;
  }
  if (params.pages !== undefined) {
    payload.pages = params.pages;
  }
  if (params.value !== undefined) {
    payload.value = params.value;
  }
  if (params.text !== undefined) {
    payload.text = params.text;
  }
  if (params.key) {
    payload.key = params.key.trim();
  }
  if (params.action) {
    payload.action = params.action.trim();
  }
  if (params.path) {
    payload.path = params.path.trim();
  }
  for (const key of [
    "sessionId",
    "command",
    "input",
    "newSession",
    "cwd",
    "cursor",
    "waitMs",
    "all",
  ] as const) {
    if (params[key] !== undefined) {
      payload[key] = params[key];
    }
  }
  return payload;
}

const SCREENSHOT_DATA_URL_PATTERN = /^data:([^;,]+);base64,(.*)$/s;

function parseScreenshotDataUrl(
  value: string,
): { readonly mimeType: string; readonly buffer: Buffer } | null {
  const match = SCREENSHOT_DATA_URL_PATTERN.exec(value);
  if (!match) {
    return null;
  }
  const mimeType = match[1] ?? "";
  if (!mimeType.startsWith("image/")) {
    return null;
  }
  return { mimeType, buffer: Buffer.from(match[2] ?? "", "base64") };
}

function extensionForScreenshotMime(mimeType: string): string {
  if (mimeType === "image/png") {
    return "png";
  }
  if (mimeType === "image/jpeg") {
    return "jpg";
  }
  if (mimeType === "image/webp") {
    return "webp";
  }
  return "bin";
}

function numberField(result: ComputerUseCommandResult, key: string): number {
  const value = result[key];
  return typeof value === "number" ? value : 0;
}

interface ComputerUseJsonSanitization<T> {
  readonly value: T;
  readonly nulCharacterCount: number;
  readonly keyCollisionCount: number;
}

/**
 * PostgreSQL JSONB rejects U+0000 in both string values and object keys.
 * Preserve the invalid boundary visibly with U+FFFD before any completion
 * result reaches object storage metadata, command persistence, or audit data.
 */
function sanitizeComputerUseJsonString(
  value: string,
): ComputerUseJsonSanitization<string> {
  if (!value.includes("\0")) {
    return { value, nulCharacterCount: 0, keyCollisionCount: 0 };
  }
  const parts = value.split("\0");
  return {
    value: parts.join("\uFFFD"),
    nulCharacterCount: parts.length - 1,
    keyCollisionCount: 0,
  };
}

function isComputerUseJsonRecord(
  value: unknown,
): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function sanitizeComputerUseJsonRecord(
  value: Record<string, unknown>,
): ComputerUseJsonSanitization<Record<string, unknown>> {
  const entries: [string, unknown][] = [];
  const keys = new Set<string>();
  let nulCharacterCount = 0;
  let keyCollisionCount = 0;
  for (const [key, entry] of Object.entries(value)) {
    const sanitizedKey = sanitizeComputerUseJsonString(key);
    const sanitizedEntry = sanitizeComputerUseJsonValue(entry);
    nulCharacterCount +=
      sanitizedKey.nulCharacterCount + sanitizedEntry.nulCharacterCount;
    keyCollisionCount += sanitizedEntry.keyCollisionCount;
    if (keys.has(sanitizedKey.value)) {
      keyCollisionCount += 1;
    }
    keys.add(sanitizedKey.value);
    // Object.fromEntries keeps the later value when normalized keys collide.
    entries.push([sanitizedKey.value, sanitizedEntry.value]);
  }
  return {
    value: Object.fromEntries(entries),
    nulCharacterCount,
    keyCollisionCount,
  };
}

function sanitizeComputerUseJsonValue(
  value: unknown,
): ComputerUseJsonSanitization<unknown> {
  if (typeof value === "string") {
    return sanitizeComputerUseJsonString(value);
  }
  if (Array.isArray(value)) {
    const sanitized: unknown[] = [];
    let nulCharacterCount = 0;
    let keyCollisionCount = 0;
    for (const entry of value) {
      const sanitizedEntry = sanitizeComputerUseJsonValue(entry);
      sanitized.push(sanitizedEntry.value);
      nulCharacterCount += sanitizedEntry.nulCharacterCount;
      keyCollisionCount += sanitizedEntry.keyCollisionCount;
    }
    return { value: sanitized, nulCharacterCount, keyCollisionCount };
  }
  if (isComputerUseJsonRecord(value)) {
    return sanitizeComputerUseJsonRecord(value);
  }
  return { value, nulCharacterCount: 0, keyCollisionCount: 0 };
}

/**
 * Upload an inline base64 screenshot to private object storage and return a
 * copy of the result with `screenshot` replaced by an object-storage pointer.
 * No database transaction or lock is held across the S3 upload. Returns the
 * result unchanged when there is no inline
 * screenshot (older clients, non-screenshot commands, or already a pointer).
 */
const offloadScreenshotForResult$ = command(
  async (
    { set },
    params: {
      readonly owner: ComputerUseHostOwner;
      readonly commandId: string;
      readonly result: ComputerUseCommandResult;
    },
    signal: AbortSignal,
  ): Promise<ComputerUseCommandResult> => {
    const screenshot = params.result.screenshot;
    if (typeof screenshot !== "string") {
      return params.result;
    }
    const parsed = parseScreenshotDataUrl(screenshot);
    if (!parsed) {
      return params.result;
    }

    const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
    const key = `computer-use/${params.owner.orgId}/${params.owner.userId}/${params.commandId}/screenshot.${extensionForScreenshotMime(parsed.mimeType)}`;
    // Drain an admitted upload before the completion owner's abort checkpoint.
    await set(putS3Object$, {
      bucket,
      key,
      body: parsed.buffer,
      contentType: parsed.mimeType,
    });
    signal.throwIfAborted();
    const pointer: StoredScreenshotPointer = {
      type: "s3",
      bucket,
      key,
      mimeType: parsed.mimeType,
      sizeBytes: parsed.buffer.length,
      width: numberField(params.result, "screenshotWidth"),
      height: numberField(params.result, "screenshotHeight"),
    };
    return { ...params.result, screenshot: pointer };
  },
);

/**
 * Map a stored result's screenshot pointer to its client-facing form, dropping
 * the internal `bucket`/`key` so storage layout never leaves the API.
 * Unrecognized values and pointer-free results pass through unchanged.
 */
function toClientResult(
  result: Record<string, unknown>,
): Record<string, unknown> {
  const screenshot = result.screenshot;
  if (isStoredScreenshotPointer(screenshot)) {
    const clientPointer: ClientScreenshotPointer = {
      type: "s3",
      mimeType: screenshot.mimeType,
      sizeBytes: screenshot.sizeBytes,
      width: screenshot.width,
      height: screenshot.height,
    };
    return { ...result, screenshot: clientPointer };
  }
  if (isExpiredScreenshotPointer(screenshot)) {
    const clientPointer: ClientScreenshotPointer = { type: "expired" };
    return { ...result, screenshot: clientPointer };
  }
  return result;
}

function scalarRecordForAudit(value: unknown): Record<string, unknown> | null {
  if (!value || typeof value !== "object" || Array.isArray(value)) {
    return null;
  }
  const scalars: Record<string, unknown> = {};
  for (const [key, entry] of Object.entries(value)) {
    if (
      typeof entry === "string" ||
      typeof entry === "number" ||
      typeof entry === "boolean"
    ) {
      scalars[key] = entry;
    }
  }
  return Object.keys(scalars).length > 0 ? scalars : null;
}

function redactedResultForAudit(
  result: ComputerUseCommandResult | null | undefined,
): Record<string, unknown> | null {
  if (!result) {
    return null;
  }
  const redacted: Record<string, unknown> = {};
  for (const key of [
    "action",
    "app",
    "button",
    "clickCount",
    "closed",
    "direction",
    "dispatchMode",
    "dispatchTarget",
    "elementId",
    "elementIndex",
    "inputRisk",
    "key",
    "lostBytes",
    "moreAvailable",
    "pages",
    "path",
    "reason",
    "role",
    "summary",
    "x",
    "y",
  ]) {
    const value = result[key];
    if (
      typeof value === "string" ||
      typeof value === "number" ||
      typeof value === "boolean"
    ) {
      redacted[key] = value;
    }
  }
  if (typeof result.outputBase64 === "string") {
    redacted.outputBytes = Buffer.from(result.outputBase64, "base64").length;
  }
  const session = scalarRecordForAudit(result.session);
  if (session) {
    redacted.session = session;
  }
  if (Array.isArray(result.sessions)) {
    redacted.sessionCount = result.sessions.length;
  }
  if (Array.isArray(result.directories)) {
    redacted.directoryCount = result.directories.length;
  }
  if (typeof result.appState === "string") {
    redacted.appStateLength = result.appState.length;
  }
  if (typeof result.truncated === "boolean") {
    redacted.truncated = result.truncated;
  }
  if (Array.isArray(result.truncationReasons)) {
    redacted.truncationReasons = result.truncationReasons.filter((reason) => {
      return typeof reason === "string";
    });
  }
  const metrics = scalarRecordForAudit(result.metrics);
  if (metrics) {
    redacted.metrics = metrics;
  }
  if (
    typeof result.screenshot === "string" ||
    (typeof result.screenshot === "object" && result.screenshot !== null)
  ) {
    redacted.screenshot = "[redacted]";
  }
  const action = scalarRecordForAudit(result.action);
  if (action) {
    redacted.action = action;
  }
  if (Object.keys(redacted).length > 0) {
    return redacted;
  }
  return result;
}

function errorForAudit(
  error: ComputerUseCommandError | null | undefined,
): Record<string, unknown> | null {
  return error ? { code: error.code, message: error.message } : null;
}

function commandErrorFromRow(
  row: ComputerUseCommandRow,
): ComputerUseCommandError {
  const result = row.result as Record<string, unknown> | null;
  const error = result?.error;
  if (
    error &&
    typeof error === "object" &&
    "code" in error &&
    "message" in error &&
    typeof error.code === "string" &&
    typeof error.message === "string"
  ) {
    return {
      code: error.code as ComputerUseCommandError["code"],
      message: error.message,
    };
  }
  return {
    code: "unsupported_command",
    message: row.error ?? "Computer-use command failed",
  };
}

function commandErrorFromResult(
  result: ComputerUseCommandResult | null | undefined,
): ComputerUseCommandError | null {
  const error = result?.error;
  if (
    error &&
    typeof error === "object" &&
    "code" in error &&
    "message" in error &&
    typeof error.code === "string" &&
    typeof error.message === "string"
  ) {
    return {
      code: error.code as ComputerUseCommandError["code"],
      message: error.message,
    };
  }
  return null;
}

function runningCommandHasTimedOut(
  row: ComputerUseCommandRow,
  now: Date,
): boolean {
  if (!row.claimedAt) {
    return false;
  }
  return now.getTime() - row.claimedAt.getTime() > row.timeoutMs;
}

function queuedCommandHasTimedOut(
  row: ComputerUseCommandRow,
  at: Date,
): boolean {
  return (
    row.status === "queued" &&
    at.getTime() - row.createdAt.getTime() > row.timeoutMs
  );
}

function queuedCommandIsUnexpired() {
  return sql`${computerUseCommands.createdAt} + ${computerUseCommands.timeoutMs} * interval '1 millisecond' >= ${nowDateSql()}`;
}

function timeoutErrorForCommand(
  row: ComputerUseCommandRow,
): ComputerUseCommandError {
  return {
    code: "timeout",
    message: `Computer-use command timed out after ${row.timeoutMs}ms`,
  };
}

function serializeHost(row: ComputerUseHostRow, online: boolean) {
  return {
    id: row.id,
    hostName: row.displayName,
    displayName: row.displayName,
    appVersion: row.appVersion,
    osVersion: row.osVersion,
    supportedCapabilities: row.supportedCapabilities,
    permissions: normalizeHostPermissions(row.permissions),
    status: online ? ("online" as const) : ("offline" as const),
    lastSeenAt: row.lastSeenAt.toISOString(),
    createdAt: row.createdAt.toISOString(),
  };
}

export interface RunThreadContext {
  readonly threadId: string;
  readonly threadTitle: string | null;
}

export const resolveRunThreadContext$ = command(
  async (
    { get },
    params: {
      readonly orgId: string;
      readonly userId: string;
      readonly runId: string;
    },
    signal: AbortSignal,
  ): Promise<RunThreadContext | null> => {
    if (!uuid().safeParse(params.runId).success) {
      return null;
    }
    const [row] = await get(db$)
      .select({
        threadId: chatThreads.id,
        threadTitle: chatThreads.title,
      })
      .from(activeAgentRuns)
      .innerJoin(chatThreads, eq(chatThreads.id, activeAgentRuns.chatThreadId))
      .where(
        and(
          eq(activeAgentRuns.runId, params.runId),
          eq(activeAgentRuns.orgId, params.orgId),
          eq(activeAgentRuns.userId, params.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!row) {
      return null;
    }
    const trimmedTitle = row.threadTitle?.trim() || null;
    return {
      threadId: row.threadId,
      threadTitle: trimmedTitle,
    };
  },
);

function serializeCommand(
  row: ComputerUseCommandRow,
  hostName: string | null,
  thread?: RunThreadContext | null,
) {
  const result = row.status === "succeeded" ? row.result : null;
  return {
    id: row.id,
    kind: row.kind as ComputerUseCommandKind,
    status: row.status as ComputerUseCommandStatus,
    hostId: row.hostId,
    hostName,
    payload: row.payload,
    ...(result
      ? { result: toClientResult(result) as ComputerUseCommandResult }
      : {}),
    ...(row.status === "failed" ? { error: commandErrorFromRow(row) } : {}),
    timeoutMs: row.timeoutMs,
    ...(thread
      ? { threadId: thread.threadId, threadTitle: thread.threadTitle }
      : {}),
    createdAt: row.createdAt.toISOString(),
    claimedAt: row.claimedAt?.toISOString() ?? null,
    completedAt: row.completedAt?.toISOString() ?? null,
  };
}

function desktopRegistrationAudit() {
  return remoteConnectionAuditSql(
    computerUseHosts,
    "desktop",
    sql`CASE WHEN xmax = 0 THEN 'connection.created' ELSE 'connection.updated' END`,
  ).as("audit_event_id");
}

function computerCommandAuditSql() {
  return auditEventSql({
    orgId: computerUseCommands.orgId,
    userId: computerUseCommands.userId,
    type: "remote_device",
    action: "operation.completed",
    runId: computerUseCommands.runId,
    connectionId: computerUseCommands.hostId,
    connectionKind: "desktop",
    deviceId: sql`(SELECT remote_device_id FROM computer_use_hosts WHERE id = ${computerUseCommands.hostId}
      AND org_id = ${computerUseCommands.orgId} AND user_id = ${computerUseCommands.userId})`,
    sessionId: sql`${computerUseCommands.payload}->>'sessionId'`,
    sourceEventId: sql`'desktop:' || ${computerUseCommands.id}::text || ':terminal'`,
    outcome: sql`CASE WHEN ${computerUseCommands.status} = 'succeeded' THEN 'success' ELSE 'failure' END`,
    details: auditDetailsSql({
      operation: computerUseCommands.kind,
      reason: computerUseCommands.error,
    }),
  });
}
const insertComputerUseCommandAuditEvent$ = command(
  async (
    { set },
    params: {
      readonly command: ComputerUseCommandRow;
      readonly event: "completed";
      readonly result?: ComputerUseCommandResult | null;
      readonly error?: ComputerUseCommandError | null;
      readonly createdAt: Date;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    if (!isAuditableComputerUseCommandKind(params.command.kind)) {
      return;
    }
    const redactedResult = redactedResultForAudit(params.result);

    await set(writeDb$)
      .insert(computerUseCommandAuditEvents)
      .values({
        commandId: params.command.id,
        orgId: params.command.orgId,
        userId: params.command.userId,
        runId: params.command.runId,
        hostId: params.command.hostId,
        kind: params.command.kind,
        app:
          typeof params.command.payload.app === "string"
            ? params.command.payload.app
            : null,
        event: params.event,
        redactedResult,
        error: errorForAudit(params.error),
        createdAt: params.createdAt,
      });
    signal.throwIfAborted();
  },
);

/**
 * Fail one queued or running command past its deadline. The UPDATE is a
 * single-row compare-and-set on the observed status, so of several concurrent
 * readers, pollers and completions exactly one wins; only the winner writes
 * the audit event. Returns the failed row, or null when another writer got
 * there first.
 */
const failTimedOutComputerUseCommand$ = command(
  async (
    { set },
    commandRow: ComputerUseCommandRow,
    now: Date,
    signal: AbortSignal,
  ): Promise<ComputerUseCommandRow | null> => {
    const error = timeoutErrorForCommand(commandRow);
    const [timedOut] = await set(writeDb$)
      .update(computerUseCommands)
      .set({
        status: "failed",
        result: { error },
        error: error.code,
        completedAt: now,
        updatedAt: now,
      })
      .where(
        and(
          eq(computerUseCommands.id, commandRow.id),
          eq(computerUseCommands.status, commandRow.status),
        ),
      )
      .returning({
        ...getTableColumns(computerUseCommands),
        auditEventId: computerCommandAuditSql().as("audit_event_id"),
      });
    signal.throwIfAborted();
    if (!timedOut) {
      return null;
    }
    publishComputerUseResultChangedSafely(timedOut);
    await set(
      insertComputerUseCommandAuditEvent$,
      {
        command: timedOut,
        event: "completed",
        error,
        createdAt: now,
      },
      signal,
    );
    signal.throwIfAborted();
    return timedOut;
  },
);

function resolveComputerUseCommandTargets(params: {
  readonly onlineHosts: readonly ComputerUseHostRow[];
  readonly kind: ComputerUseCommandKind;
  readonly targetHostId?: string;
}): ResolveComputerUseCommandTargetsResult {
  if (params.onlineHosts.length === 0) {
    return { status: "host_offline" };
  }

  const candidates = params.targetHostId
    ? params.onlineHosts.filter((host) => {
        return host.id === params.targetHostId;
      })
    : params.onlineHosts;
  if (candidates.length === 0) {
    return { status: "host_offline" };
  }

  const supported = candidates.filter((host) => {
    return hostSupportsCommand({
      host,
      kind: params.kind,
    });
  });
  if (supported.length === 0) {
    return { status: "host_unsupported" };
  }
  if (supported.length > 1) {
    return { status: "host_ambiguous" };
  }

  const [host] = supported;
  if (!host) {
    throw new Error("Expected a supported computer-use host");
  }
  return {
    status: "resolved",
    targetHostId: host.id,
    notifyHosts: [host],
  };
}

/**
 * Registers or reactivates the Desktop installation's host with one upsert:
 * one active host per (org, user, installation), keeping its id and
 * `created_at` and advancing its connection generation.
 */
interface StartComputerUseHostParams extends ComputerUseSessionIdentity {
  readonly installationId: string;
  readonly livenessMode?: "presence";
  readonly presenceOnly?: boolean;
  readonly hostName: string;
  readonly appVersion: string;
  readonly osVersion: string;
  readonly supportedCapabilities: readonly string[];
  readonly permissions: ComputerUseHostRow["permissions"];
  readonly localPort?: number | null;
  readonly localToken?: string | null;
}

export const startComputerUseHost$ = command(
  async (
    { set },
    params: StartComputerUseHostParams,
    signal: AbortSignal,
  ): Promise<
    | StartComputerUseHostResult
    | DesktopUpgradeRequired
    | { readonly status: "invalid_session" }
  > => {
    signal.throwIfAborted();
    const db = set(writeDb$);
    const displayName = normalizeHostName(params.hostName);
    const appVersion = normalizeVersion(params.appVersion);
    const osVersion = normalizeOsVersion(params.osVersion);
    const supportedCapabilities = normalizeCapabilities(
      params.supportedCapabilities,
    );
    const now = nowDate();
    const livenessMode = params.livenessMode
      ? params.presenceOnly
        ? "presence-only"
        : "presence"
      : "heartbeat";
    if (!(await set(verifyComputerUseHostSession$, params, signal))) {
      return { status: "invalid_session" };
    }
    const minimum = desktopMinimumSupportedVersion();
    if (
      minimum !== null &&
      !desktopVersionIsSupported(params.appVersion, minimum)
    ) {
      return { status: "upgrade_required", minimumSupportedVersion: minimum };
    }
    const candidateId = randomUUID();
    const paired = db.$with("registered_desktop_host").as(
      db
        .insert(computerUseHosts)
        .values({
          orgId: params.orgId,
          userId: params.userId,
          installationId: params.installationId,
          displayName,
          remoteDeviceId: candidateId,
          sessionId: params.sessionId,
          sessionValidatedAt: now,
          connectionGeneration: 1,
          appVersion,
          osVersion,
          supportedCapabilities,
          permissions: params.permissions,
          livenessMode,
          status: "online",
          lastSeenAt: now,
          localPort: params.localPort ?? null,
          localToken: params.localToken ?? null,
          createdAt: now,
          updatedAt: now,
        })
        .onConflictDoUpdate({
          target: [
            computerUseHosts.orgId,
            computerUseHosts.userId,
            computerUseHosts.installationId,
          ],
          targetWhere: and(
            isNotNull(computerUseHosts.installationId),
            isNull(computerUseHosts.revokedAt),
          ),
          set: {
            displayName,
            sessionId: params.sessionId,
            sessionValidatedAt: now,
            connectionGeneration: sql`${computerUseHosts.connectionGeneration} + 1`,
            appVersion,
            osVersion,
            supportedCapabilities,
            permissions: params.permissions,
            livenessMode,
            status: "online",
            lastSeenAt: now,
            localPort: params.localPort ?? null,
            localToken: params.localToken ?? null,
            updatedAt: now,
          },
        })
        .returning({
          auditEventId: desktopRegistrationAudit(),
          id: computerUseHosts.id,
          remoteDeviceId: computerUseHosts.remoteDeviceId,
          orgId: computerUseHosts.orgId,
          userId: computerUseHosts.userId,
          connectionGeneration: computerUseHosts.connectionGeneration,
        }),
    );
    const device = publishRemoteConnectionDevice(
      db,
      paired,
      displayName,
      candidateId,
    );
    const [host] = await db
      .with(paired, device)
      .select({
        id: paired.id,
        connectionGeneration: paired.connectionGeneration,
      })
      .from(paired);
    signal.throwIfAborted();
    if (!host) {
      throw new Error("Failed to start computer-use host");
    }
    await publishComputerUseHostsChanged(params.userId);
    signal.throwIfAborted();
    return {
      status: "started",
      hostId: host.id,
      connectionGeneration: host.connectionGeneration,
      livenessMode,
    };
  },
);

/**
 * Enrolls an okou-gateway host via an interactive Clerk OAuth Device Flow token
 * and issues a per-host credential hash bound strictly to that single host row.
 */
interface EnrollGatewayHostParams {
  readonly userId: string;
  readonly orgId: string;
  readonly installationId: string;
  readonly livenessMode?: "presence";
  readonly presenceOnly?: boolean;
  readonly hostName: string;
  readonly appVersion: string;
  readonly osVersion: string;
  readonly supportedCapabilities: readonly string[];
  readonly permissions: ComputerUseHostRow["permissions"];
}

type EnrollGatewayHostResult =
  | {
      readonly status: "enrolled";
      readonly hostId: string;
      readonly hostCredential: string;
    }
  | DesktopUpgradeRequired
  | { readonly status: "invalid_session" };

export const enrollGatewayComputerUseHost$ = command(
  async (
    { set },
    params: EnrollGatewayHostParams,
    signal: AbortSignal,
  ): Promise<EnrollGatewayHostResult> => {
    signal.throwIfAborted();
    if (!(await verifyClerkComputerUseMembership(params, signal))) {
      return { status: "invalid_session" };
    }
    const minimum = gatewayMinimumSupportedVersion();
    if (
      minimum !== null &&
      !desktopVersionIsSupported(params.appVersion, minimum)
    ) {
      return { status: "upgrade_required", minimumSupportedVersion: minimum };
    }

    const db = set(writeDb$);
    const displayName = normalizeHostName(params.hostName);
    const appVersion = normalizeVersion(params.appVersion);
    const osVersion = normalizeOsVersion(params.osVersion);
    const supportedCapabilities = normalizeCapabilities(
      params.supportedCapabilities,
    );
    const now = nowDate();
    const livenessMode = params.livenessMode
      ? params.presenceOnly
        ? "presence-only"
        : "presence"
      : "presence-only";
    const { credential, hash } = generateGatewayHostCredential();
    const candidateHostId = randomUUID();
    const candidateDeviceId = randomUUID();

    const paired = db.$with("enrolled_gateway_host").as(
      db
        .insert(computerUseHosts)
        .values({
          id: candidateHostId,
          orgId: params.orgId,
          userId: params.userId,
          installationId: params.installationId,
          displayName,
          remoteDeviceId: candidateDeviceId,
          sessionId: gatewayHostSessionId(candidateHostId),
          sessionValidatedAt: now,
          gatewayCredentialHash: hash,
          connectionGeneration: 0,
          appVersion,
          osVersion,
          supportedCapabilities,
          permissions: params.permissions,
          livenessMode,
          status: "offline",
          lastSeenAt: now,
          createdAt: now,
          updatedAt: now,
        })
        .onConflictDoUpdate({
          target: [
            computerUseHosts.orgId,
            computerUseHosts.userId,
            computerUseHosts.installationId,
          ],
          targetWhere: and(
            isNotNull(computerUseHosts.installationId),
            isNull(computerUseHosts.revokedAt),
          ),
          set: {
            displayName,
            sessionId: sql`'gateway:' || ${computerUseHosts.id}::text`,
            sessionValidatedAt: now,
            gatewayCredentialHash: hash,
            connectionGeneration: sql`${computerUseHosts.connectionGeneration} + 1`,
            appVersion,
            osVersion,
            supportedCapabilities,
            permissions: params.permissions,
            livenessMode,
            status: "offline",
            lastSeenAt: now,
            updatedAt: now,
          },
        })
        .returning({
          auditEventId: desktopRegistrationAudit(),
          id: computerUseHosts.id,
          remoteDeviceId: computerUseHosts.remoteDeviceId,
          orgId: computerUseHosts.orgId,
          userId: computerUseHosts.userId,
        }),
    );
    const device = publishRemoteConnectionDevice(
      db,
      paired,
      displayName,
      candidateDeviceId,
    );
    const [host] = await db
      .with(paired, device)
      .select({ id: paired.id })
      .from(paired);
    signal.throwIfAborted();
    if (!host) {
      throw new Error("Failed to enroll gateway host");
    }
    await publishComputerUseHostsChanged(params.userId);
    signal.throwIfAborted();
    return {
      status: "enrolled",
      hostId: host.id,
      hostCredential: credential,
    };
  },
);

/**
 * Starts an already-enrolled okou-gateway host authenticated by its per-host
 * credential. Never inserts a new row, so deleted or revoked hosts cannot resurrect.
 */
export const startGatewayComputerUseHost$ = command(
  async (
    { set },
    params: {
      readonly hostId: string;
      readonly userId: string;
      readonly orgId: string;
      readonly credentialHash: string;
      readonly livenessMode?: "presence";
      readonly presenceOnly?: boolean;
      readonly hostName: string;
      readonly appVersion: string;
      readonly osVersion: string;
      readonly supportedCapabilities: readonly string[];
      readonly permissions: ComputerUseHostRow["permissions"];
      readonly localPort?: number | null;
      readonly localToken?: string | null;
    },
    signal: AbortSignal,
  ): Promise<
    | StartComputerUseHostResult
    | DesktopUpgradeRequired
    | { readonly status: "invalid_session" }
  > => {
    signal.throwIfAborted();
    if (!(await verifyClerkComputerUseMembership(params, signal))) {
      return { status: "invalid_session" };
    }
    const minimum = gatewayMinimumSupportedVersion();
    if (
      minimum !== null &&
      !desktopVersionIsSupported(params.appVersion, minimum)
    ) {
      return { status: "upgrade_required", minimumSupportedVersion: minimum };
    }
    const db = set(writeDb$);
    const displayName = normalizeHostName(params.hostName);
    const appVersion = normalizeVersion(params.appVersion);
    const osVersion = normalizeOsVersion(params.osVersion);
    const supportedCapabilities = normalizeCapabilities(
      params.supportedCapabilities,
    );
    const now = nowDate();
    const livenessMode = params.livenessMode
      ? params.presenceOnly
        ? "presence-only"
        : "presence"
      : "heartbeat";

    const [host] = await db
      .update(computerUseHosts)
      .set({
        displayName,
        sessionId: gatewayHostSessionId(params.hostId),
        sessionValidatedAt: now,
        connectionGeneration: sql`${computerUseHosts.connectionGeneration} + 1`,
        appVersion,
        osVersion,
        supportedCapabilities,
        permissions: params.permissions,
        livenessMode,
        status: "online",
        lastSeenAt: now,
        updatedAt: now,
      })
      .where(
        and(
          eq(computerUseHosts.id, params.hostId),
          eq(computerUseHosts.orgId, params.orgId),
          eq(computerUseHosts.userId, params.userId),
          eq(computerUseHosts.gatewayCredentialHash, params.credentialHash),
          isNull(computerUseHosts.revokedAt),
        ),
      )
      .returning({
        id: computerUseHosts.id,
        connectionGeneration: computerUseHosts.connectionGeneration,
      });
    signal.throwIfAborted();
    if (!host) {
      return { status: "invalid_session" };
    }
    await publishComputerUseHostsChanged(params.userId);
    signal.throwIfAborted();
    return {
      status: "started",
      hostId: host.id,
      connectionGeneration: host.connectionGeneration,
      livenessMode,
    };
  },
);

/**
 * Permanently revokes a gateway host's per-host credential, takes it offline,
 * and signals any live connection to retire active shells and pipes.
 */
export const revokeGatewayComputerUseHost$ = command(
  async (
    { set },
    params: {
      readonly hostId: string;
      readonly orgId: string;
      readonly userId: string;
      readonly credentialHash?: string;
      readonly sessionId?: string;
    },
    signal: AbortSignal,
  ): Promise<StopComputerUseHostResult> => {
    const db = set(writeDb$);
    const now = nowDate();
    const [revoked] = await db
      .update(computerUseHosts)
      .set({
        status: "offline",
        revokedAt: now,
        gatewayCredentialHash: null,
        connectionGeneration: sql`${computerUseHosts.connectionGeneration} + 1`,
        updatedAt: now,
      })
      .where(
        and(
          eq(computerUseHosts.id, params.hostId),
          eq(computerUseHosts.orgId, params.orgId),
          eq(computerUseHosts.userId, params.userId),
          isNull(computerUseHosts.revokedAt),
          params.credentialHash
            ? eq(computerUseHosts.gatewayCredentialHash, params.credentialHash)
            : params.sessionId
              ? eq(computerUseHosts.sessionId, params.sessionId)
              : undefined,
        ),
      )
      .returning({
        auditEventId: remoteConnectionAuditSql(
          computerUseHosts,
          "desktop",
          "connection.deleted",
        ).as("audit_event_id"),
        id: computerUseHosts.id,
        userId: computerUseHosts.userId,
        orgId: computerUseHosts.orgId,
        connectionGeneration: computerUseHosts.connectionGeneration,
      });
    signal.throwIfAborted();
    if (!revoked) {
      return { status: "invalid_connection" };
    }
    publishComputerUseAccessRevokedSafely({
      userId: revoked.userId,
      orgId: revoked.orgId,
      hostId: revoked.id,
      connectionGeneration: Math.max(0, revoked.connectionGeneration - 1),
    });
    await publishComputerUseHostsChanged(revoked.userId);
    signal.throwIfAborted();
    return { status: "stopped", hostId: revoked.id };
  },
);

/**
 * Verifies that the target host currently has active Shell / Remote Device
 * authorization before minting a pipe grant, returning the remaining TTL in
 * seconds so a pipe never outlives its approval window.
 */
export const resolvePipeGrantAccess$ = command(
  async (
    { get, set },
    params: {
      readonly orgId: string;
      readonly userId: string;
      readonly runId: string;
      readonly deviceMode: boolean;
      readonly targetHostId: string;
    },
    signal: AbortSignal,
  ): Promise<
    | {
        readonly status: "allowed";
        readonly hostId: string;
        readonly connectionGeneration: number;
        readonly supportsDirectPipe: boolean;
        readonly maxTtlSeconds?: number;
      }
    | { readonly status: "not_authorized" }
    | { readonly status: "host_offline" }
  > => {
    const now = nowDate();
    const { hasHosts, onlineHosts } = await set(
      availableCommandHosts$,
      {
        orgId: params.orgId,
        userId: params.userId,
        runId: params.runId,
        deviceMode: params.deviceMode,
        targetHostId: params.targetHostId,
      },
      now,
      signal,
    );
    signal.throwIfAborted();
    if (!hasHosts) {
      return { status: "not_authorized" };
    }
    const host = onlineHosts.find((candidate) => {
      return candidate.id === params.targetHostId;
    });
    if (!host) {
      return { status: "host_offline" };
    }
    const supportsDirectPipe = host.supportedCapabilities.includes(
      PIPE_DIRECT_CAPABILITY,
    );
    if (
      !supportsDirectPipe &&
      !hostSupportsCommand({ host, kind: "shell.cmd" })
    ) {
      return { status: "not_authorized" };
    }
    const allowedBase = {
      status: "allowed" as const,
      hostId: host.id,
      connectionGeneration: host.connectionGeneration,
      supportsDirectPipe,
    };
    if (params.deviceMode) {
      const [device] = await get(db$)
        .select({
          accessAllowed: remoteDevices.accessAllowed,
          accessExpiresAt: remoteDevices.accessExpiresAt,
        })
        .from(remoteDevices)
        .where(
          and(
            eq(remoteDevices.id, host.remoteDeviceId),
            eq(remoteDevices.orgId, params.orgId),
            eq(remoteDevices.userId, params.userId),
            eq(remoteDevices.accessAllowed, true),
          ),
        )
        .limit(1);
      signal.throwIfAborted();
      if (!device) {
        return { status: "not_authorized" };
      }
      if (device.accessExpiresAt !== null) {
        const remainingSeconds = Math.floor(
          (device.accessExpiresAt.getTime() - now.getTime()) / 1000,
        );
        if (remainingSeconds <= 0) {
          return { status: "not_authorized" };
        }
        return { ...allowedBase, maxTtlSeconds: remainingSeconds };
      }
      return allowedBase;
    }

    const [grant] = await get(db$)
      .select({ grantExpiresAt: desktopShellAuthorizations.grantExpiresAt })
      .from(desktopShellAuthorizations)
      .innerJoin(
        activeAgentRuns,
        eq(
          activeAgentRuns.chatThreadId,
          desktopShellAuthorizations.chatThreadId,
        ),
      )
      .where(
        and(
          eq(activeAgentRuns.runId, params.runId),
          eq(activeAgentRuns.orgId, params.orgId),
          eq(activeAgentRuns.userId, params.userId),
          eq(desktopShellAuthorizations.orgId, params.orgId),
          eq(desktopShellAuthorizations.userId, params.userId),
          eq(desktopShellAuthorizations.computerUseHostId, params.targetHostId),
          eq(desktopShellAuthorizations.status, "approved"),
          gt(desktopShellAuthorizations.grantExpiresAt, now),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!grant?.grantExpiresAt) {
      return { status: "not_authorized" };
    }
    const remainingSeconds = Math.floor(
      (grant.grantExpiresAt.getTime() - now.getTime()) / 1000,
    );
    if (remainingSeconds <= 0) {
      return { status: "not_authorized" };
    }
    return { ...allowedBase, maxTtlSeconds: remainingSeconds };
  },
);

export const resolveDirectoryPipeAccess$ = command(
  async (
    { get, set },
    params: {
      readonly orgId: string;
      readonly userId: string;
      readonly targetHostId: string;
    },
    signal: AbortSignal,
  ): Promise<
    | {
        readonly status: "allowed";
        readonly hostId: string;
        readonly connectionGeneration: number;
        readonly supportsDirectoryPipe: boolean;
        readonly maxTtlSeconds?: number;
      }
    | { readonly status: "not_found" }
    | { readonly status: "device_access_required" }
    | { readonly status: "host_offline" }
    | { readonly status: "host_unsupported" }
  > => {
    const now = nowDate();
    const [existing] = await get(db$)
      .select({
        id: computerUseHosts.id,
        remoteDeviceId: computerUseHosts.remoteDeviceId,
        deviceAllowed: sql`${remoteDeviceAllowed(computerUseHosts)}`.mapWith(
          pgBooleanDecoder,
        ),
      })
      .from(computerUseHosts)
      .where(
        and(
          eq(computerUseHosts.id, params.targetHostId),
          eq(computerUseHosts.orgId, params.orgId),
          eq(computerUseHosts.userId, params.userId),
          isNull(computerUseHosts.revokedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!existing) {
      return { status: "not_found" };
    }
    if (!existing.deviceAllowed) {
      return { status: "device_access_required" };
    }

    const { onlineHosts } = await set(
      availableCommandHosts$,
      {
        orgId: params.orgId,
        userId: params.userId,
        targetHostId: params.targetHostId,
        requireDeviceAccess: true,
      },
      now,
      signal,
    );
    signal.throwIfAborted();
    const host = onlineHosts.find((candidate) => {
      return candidate.id === params.targetHostId;
    });
    if (!host) {
      return { status: "host_offline" };
    }
    const supportsDirectoryPipe = host.supportedCapabilities.includes(
      DIRECTORIES_PIPE_CAPABILITY,
    );
    const supportsLegacyDirectories = hostSupportsCommand({
      host,
      kind: "directories.list",
    });
    if (!supportsDirectoryPipe && !supportsLegacyDirectories) {
      return { status: "host_unsupported" };
    }
    const [device] = await get(db$)
      .select({
        accessExpiresAt: remoteDevices.accessExpiresAt,
      })
      .from(remoteDevices)
      .where(
        and(
          eq(remoteDevices.id, existing.remoteDeviceId),
          eq(remoteDevices.orgId, params.orgId),
          eq(remoteDevices.userId, params.userId),
          eq(remoteDevices.accessAllowed, true),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!device) {
      return { status: "device_access_required" };
    }
    if (device.accessExpiresAt !== null) {
      const remainingSeconds = Math.floor(
        (device.accessExpiresAt.getTime() - now.getTime()) / 1000,
      );
      if (remainingSeconds <= 0) {
        return { status: "device_access_required" };
      }
      return {
        status: "allowed",
        hostId: host.id,
        connectionGeneration: host.connectionGeneration,
        supportsDirectoryPipe,
        maxTtlSeconds: remainingSeconds,
      };
    }
    return {
      status: "allowed",
      hostId: host.id,
      connectionGeneration: host.connectionGeneration,
      supportsDirectoryPipe,
    };
  },
);

/**
 * How stale `last_seen_at` may get before a heartbeat or claim poll rewrites
 * an otherwise unchanged host row. Well inside the online window, so a host
 * that keeps polling stays online even when a refresh or two is lost.
 */
const COMPUTER_USE_HOST_LIVENESS_REFRESH_MS = 30 * 1000;

function computerUseHostLivenessIsFresh(
  host: {
    readonly appVersion: string;
    readonly sessionId: string | null;
    readonly status: string;
    readonly revokedAt: Date | null;
    readonly lastSeenAt: Date;
  },
  now: Date,
): boolean {
  return (
    computerUseHostIsOnline(host, now) &&
    now.getTime() - host.lastSeenAt.getTime() <
      COMPUTER_USE_HOST_LIVENESS_REFRESH_MS
  );
}

/**
 * The heartbeat is the most frequent Computer Use call and only refreshes a
 * row that already exists, so it runs without a transaction: one plain read,
 * and a write only when the host went offline, its reported state changed, or
 * its liveness stamp is getting stale. The write is a single conditional
 * UPDATE guarded by the row version (`xmin`) the read saw. When a concurrent
 * writer (stop, revocation, another heartbeat) got there first it matches
 * nothing and this beat simply skips its write; the next one reads the new
 * row.
 */
export const heartbeatComputerUseHost$ = command(
  async (
    { get, set },
    params: ComputerUseHostAuthority & {
      readonly hostName: string;
      readonly appVersion: string;
      readonly osVersion: string;
      readonly supportedCapabilities: readonly string[];
      readonly permissions: ComputerUseHostRow["permissions"];
      readonly localPort?: number | null;
      readonly localToken?: string | null;
    },
    signal: AbortSignal,
  ): Promise<HeartbeatComputerUseHostResult> => {
    const db = set(writeDb$);
    const displayName = normalizeHostName(params.hostName);
    const appVersion = normalizeVersion(params.appVersion);
    const osVersion = normalizeOsVersion(params.osVersion);
    const supportedCapabilities = normalizeCapabilities(
      params.supportedCapabilities,
    );

    const host = await set(resolveComputerUseHost$, params, signal);
    signal.throwIfAborted();
    if (!host) {
      return { status: "invalid_connection" };
    }

    const claimableKinds = COMPUTER_USE_COMMANDS.filter((kind) => {
      return hostSupportsCommand({ host: { supportedCapabilities }, kind });
    });
    const [pendingCommand] =
      claimableKinds.length === 0
        ? []
        : await get(db$)
            .select({ id: computerUseCommands.id })
            .from(computerUseCommands)
            .where(
              and(
                eq(computerUseCommands.orgId, host.orgId),
                eq(computerUseCommands.userId, host.userId),
                eq(computerUseCommands.hostId, host.id),
                eq(computerUseCommands.status, "queued"),
                queuedCommandIsUnexpired(),
                inArray(computerUseCommands.kind, claimableKinds),
              ),
            )
            .limit(1);
    signal.throwIfAborted();
    const hasPendingCommands = pendingCommand !== undefined;

    const now = nowDate();
    const nextLocalPort =
      params.localPort !== undefined ? params.localPort : host.localPort;
    const nextLocalToken =
      params.localToken !== undefined ? params.localToken : host.localToken;
    const stateChanged =
      host.displayName !== displayName ||
      host.appVersion !== appVersion ||
      host.osVersion !== osVersion ||
      !sameStringArray(host.supportedCapabilities, supportedCapabilities) ||
      !samePermissions(host.permissions, params.permissions) ||
      host.localPort !== nextLocalPort ||
      host.localToken !== nextLocalToken;
    if (!stateChanged && computerUseHostLivenessIsFresh(host, now)) {
      return { status: "ok", hostId: host.id, hasPendingCommands };
    }

    const updated = await db
      .update(computerUseHosts)
      .set({
        displayName,
        appVersion,
        osVersion,
        supportedCapabilities,
        permissions: params.permissions,
        localPort: nextLocalPort,
        localToken: nextLocalToken,
        status: "online",
        lastSeenAt: now,
        updatedAt: now,
      })
      .where(
        and(
          computerUseHostAuthorityCondition(params),
          sql`${computerUseHosts}.xmin = ${host.rowVersion}::xid`,
        ),
      )
      .returning({ id: computerUseHosts.id });
    signal.throwIfAborted();
    if (
      updated.length > 0 &&
      (stateChanged || !computerUseHostIsOnline(host, now))
    ) {
      await publishComputerUseHostsChanged(host.userId);
      signal.throwIfAborted();
    }
    return { status: "ok", hostId: host.id, hasPendingCommands };
  },
);

/** Independent of Ably publication, including committed commands with no result reader. */
export const waitForComputerUseHostCommands$ = command(
  async (
    { get, set },
    authority: ComputerUseHostAuthority,
    signal: AbortSignal,
  ) => {
    const deadline = performance.now() + 60_000;
    let received = false;
    while (true) {
      const host = await set(resolveComputerUseHost$, authority, signal);
      if (!host) {
        return { status: "invalid_connection" as const };
      }
      if (!received) {
        await set(refreshComputerUseHostLiveness$, host, nowDate(), signal);
        received = true;
      }
      const [pending] = await get(db$)
        .select({ id: computerUseCommands.id })
        .from(computerUseCommands)
        .where(
          and(
            eq(computerUseCommands.hostId, host.id),
            eq(computerUseCommands.orgId, host.orgId),
            eq(computerUseCommands.userId, host.userId),
            eq(computerUseCommands.status, "queued"),
            queuedCommandIsUnexpired(),
            inArray(
              computerUseCommands.kind,
              COMPUTER_USE_COMMANDS.filter((kind) => {
                return hostSupportsCommand({ host, kind });
              }),
            ),
            computerUseRunCommandAllowed(computerUseCommands),
          ),
        )
        .limit(1);
      signal.throwIfAborted();
      const remaining = deadline - performance.now();
      if (pending || remaining <= 0) {
        return {
          status: "ok" as const,
          hasPendingCommands: pending !== undefined,
        };
      }
      await delay(Math.min(15_000, remaining), undefined, { signal });
    }
  },
);

/** End exactly the authenticated generation; stale connections cannot stop its replacement. */
export const stopComputerUseHost$ = command(
  async (
    { set },
    params: ComputerUseHostAuthority,
    signal: AbortSignal,
  ): Promise<StopComputerUseHostResult> => {
    const db = set(writeDb$);
    if (!(await set(resolveComputerUseHost$, params, signal))) {
      return { status: "invalid_connection" };
    }
    const now = nowDate();
    const [stopped] = await db
      .update(computerUseHosts)
      .set({
        status: "offline",
        localPort: null,
        localToken: null,
        connectionGeneration: sql`${computerUseHosts.connectionGeneration} + 1`,
        updatedAt: now,
      })
      .where(computerUseHostAuthorityCondition(params))
      .returning({
        auditEventId: remoteConnectionAuditSql(
          computerUseHosts,
          "desktop",
          "session.ended",
        ).as("audit_event_id"),
        id: computerUseHosts.id,
        userId: computerUseHosts.userId,
      });
    signal.throwIfAborted();
    if (!stopped) {
      return { status: "invalid_connection" };
    }
    await publishComputerUseHostsChanged(stopped.userId);
    signal.throwIfAborted();
    return { status: "stopped", hostId: stopped.id };
  },
);

export const listComputerUseHosts$ = command(
  async (
    { get, set },
    params: {
      readonly orgId: string;
      readonly userId: string;
      readonly deviceRunId?: string;
    },
    signal: AbortSignal,
  ): Promise<{ readonly hosts: readonly ComputerUseHost[] }> => {
    const db = get(db$);
    const now = nowDate();
    const hosts = await db
      .select()
      .from(computerUseHosts)
      .where(
        and(
          eq(computerUseHosts.orgId, params.orgId),
          eq(computerUseHosts.userId, params.userId),
          isNull(computerUseHosts.revokedAt),
          params.deviceRunId
            ? and(
                remoteDeviceMode(params),
                remoteDeviceRunActive(params, params.deviceRunId),
                remoteDeviceAllowed(computerUseHosts),
              )
            : undefined,
        ),
      )
      .orderBy(desc(computerUseHosts.lastSeenAt));
    signal.throwIfAborted();
    return {
      hosts: await joinAll(
        hosts.map(async (host) => {
          return serializeHost(
            host,
            await set(computerUseHostIsOnline$, host, now, signal),
          );
        }),
      ),
    };
  },
);

// This finite delivery owner exists only for a newly queued command. Successful
// publication ends it; failed publication retries within the request background
// budget. A later result read or reconnect can repair delivery after that window.
const deliverQueuedComputerUseCommand$ = command(
  async ({ get, set }, commandId: string, signal: AbortSignal) => {
    const db = get(db$);
    const deliveryDeadline = performance.now() + 20_000;
    let deadline: number | undefined;
    let attempt = 0;
    while (true) {
      signal.throwIfAborted();
      const [row] = await db
        .select()
        .from(computerUseCommands)
        .where(eq(computerUseCommands.id, commandId))
        .limit(1);
      signal.throwIfAborted();
      if (!row || row.status !== "queued") {
        return;
      }
      const at = nowDate();
      deadline ??=
        performance.now() +
        Math.max(0, row.createdAt.getTime() + row.timeoutMs - at.getTime());
      if (queuedCommandHasTimedOut(row, at) || performance.now() >= deadline) {
        await set(failTimedOutComputerUseCommand$, row, at, signal);
        return;
      }
      if (performance.now() >= deliveryDeadline) {
        L.warn("Computer-use notification retry window exhausted", {
          commandId,
        });
        return;
      }
      const [host] = await db
        .select()
        .from(computerUseHosts)
        .where(eq(computerUseHosts.id, row.hostId))
        .limit(1);
      signal.throwIfAborted();
      if (!host || host.status !== "online" || host.revokedAt !== null) {
        return;
      }
      const published = await settle(
        publishComputerUseCommandsChanged({
          userId: host.userId,
          orgId: host.orgId,
          hostId: host.id,
          connectionGeneration: host.connectionGeneration,
        }),
      );
      signal.throwIfAborted();
      if (published.ok) {
        return;
      }
      attempt += 1;
      L.debug("Retrying queued computer-use command notification", {
        hostId: host.id,
        commandId,
        attempt,
      });
      const remaining =
        Math.min(deadline, deliveryDeadline) - performance.now();
      if (remaining <= 0) {
        continue;
      }
      await delay(
        Math.min(1000 * 2 ** Math.min(attempt - 1, 3), remaining),
        undefined,
        { signal },
      );
    }
  },
);

export const notifyQueuedComputerUseCommand$ = command(
  async (
    { set },
    commandId: string,
    hosts: readonly ComputerUseCommandNotificationHost[],
    signal: AbortSignal,
  ) => {
    // The command queue is authoritative. Result reads repair lost wakeups;
    // legacy Desktop clients also recover through heartbeat pending-work hints.
    if (
      hosts.some((host) => {
        return host.livenessMode === "presence-only";
      })
    ) {
      return await tapError(
        set(deliverQueuedComputerUseCommand$, commandId, signal),
        (error) => {
          L.warn("Unable to deliver queued computer-use notification", {
            commandId,
            error,
          });
        },
      );
    }
    for (const host of hosts) {
      publishComputerUseCommandsChangedSafely({
        userId: host.userId,
        orgId: host.orgId,
        hostId: host.id,
        connectionGeneration: host.connectionGeneration,
      });
    }
  },
);

const availableCommandHosts$ = command(
  async (
    { get, set },
    params: {
      readonly orgId: string;
      readonly userId: string;
      readonly runId?: string;
      readonly deviceMode?: boolean;
      readonly requireDeviceAccess?: boolean;
      readonly targetHostId?: string;
    },
    now: Date,
    signal: AbortSignal,
  ) => {
    const hosts = await get(db$)
      .select()
      .from(computerUseHosts)
      .where(
        and(
          eq(computerUseHosts.orgId, params.orgId),
          eq(computerUseHosts.userId, params.userId),
          isNull(computerUseHosts.revokedAt),
          params.deviceMode && params.runId && params.targetHostId
            ? and(
                eq(computerUseHosts.id, params.targetHostId),
                remoteDeviceMode(params),
                remoteDeviceRunActive(params, params.runId),
                remoteDeviceAllowed(computerUseHosts),
              )
            : params.requireDeviceAccess && params.targetHostId
              ? and(
                  eq(computerUseHosts.id, params.targetHostId),
                  remoteDeviceAllowed(computerUseHosts),
                )
              : undefined,
        ),
      )
      .orderBy(desc(computerUseHosts.lastSeenAt));
    signal.throwIfAborted();
    const availability = await joinAll(
      hosts.map((host) => {
        return set(computerUseHostIsOnline$, host, now, signal);
      }),
    );
    signal.throwIfAborted();
    return {
      hasHosts: hosts.length > 0,
      onlineHosts: hosts.filter((_, index) => {
        return availability[index];
      }),
    };
  },
);

interface CreateComputerUseCommandInput {
  readonly orgId: string;
  readonly userId: string;
  readonly runId?: string;
  readonly deviceMode?: boolean;
  readonly requireDeviceAccess?: boolean;
  readonly targetHostId?: string;
  readonly kind: ComputerUseCommandKind;
  readonly payload: ComputerUseCommandPayload;
  readonly timeoutMs: number;
}

const publishComputerUseCommand$ = command(
  async (
    { set },
    params: CreateComputerUseCommandInput,
    {
      hostId,
      payload,
      at,
    }: {
      readonly hostId: string;
      readonly payload: ReturnType<typeof commandPayload>;
      readonly at: Date;
    },
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const legacyShell = params.kind.startsWith("shell.") && !params.deviceMode;
    const deviceRun = params.deviceMode ? params.runId : undefined;
    const values = {
      orgId: params.orgId,
      userId: params.userId,
      runId: params.runId ?? null,
      hostId,
      kind: params.kind,
      payload,
      timeoutMs: params.timeoutMs,
    };
    if (!legacyShell && !deviceRun && !params.requireDeviceAccess) {
      const [row] = await db
        .insert(computerUseCommands)
        .values({ ...values, createdAt: at, updatedAt: at })
        .returning({ id: computerUseCommands.id });
      signal.throwIfAborted();
      return row;
    }

    const atIso = at.toISOString();
    const shellGrant = db
      .select({ id: desktopShellAuthorizations.id })
      .from(desktopShellAuthorizations)
      .innerJoin(
        activeAgentRuns,
        eq(
          activeAgentRuns.chatThreadId,
          desktopShellAuthorizations.chatThreadId,
        ),
      )
      .where(
        and(
          eq(activeAgentRuns.runId, sql`${values.runId}::uuid`),
          eq(activeAgentRuns.orgId, values.orgId),
          eq(activeAgentRuns.userId, values.userId),
          eq(desktopShellAuthorizations.orgId, values.orgId),
          eq(desktopShellAuthorizations.userId, values.userId),
          eq(desktopShellAuthorizations.computerUseHostId, hostId),
          eq(desktopShellAuthorizations.status, "approved"),
          gt(desktopShellAuthorizations.grantExpiresAt, at),
        ),
      )
      .as("desktop_shell_grant");
    const source = legacyShell ? sql`FROM ${shellGrant}` : sql.empty();
    const accessGate = deviceRun
      ? sql`${remoteDeviceMode(params)}
          AND ${remoteDeviceRunActive(params, deviceRun)}
          AND ${computerUseHostDeviceAllowed(params, hostId)}`
      : params.requireDeviceAccess
        ? computerUseHostDeviceAllowed(params, hostId)
        : not(remoteDeviceMode(params));
    const [row] = parseRawRows(
      object({ id: uuid() }),
      await db.execute(sql`
      INSERT INTO ${computerUseCommands} (org_id, user_id, run_id, host_id, kind, payload,
        timeout_ms, shell_authorization_id, created_at, updated_at)
      SELECT ${values.orgId}, ${values.userId}, ${values.runId}, ${values.hostId}::uuid,
        ${values.kind}, ${JSON.stringify(values.payload)}::jsonb, ${values.timeoutMs},
        ${legacyShell ? shellGrant.id : sql`NULL`},
        ${atIso}::timestamp, ${atIso}::timestamp
      ${source}
      WHERE ${accessGate}
      RETURNING id
    `),
    );
    signal.throwIfAborted();
    return row;
  },
);
export const createComputerUseCommand$ = command(
  async (
    { set },
    params: CreateComputerUseCommandInput,
    signal: AbortSignal,
  ): Promise<CreateComputerUseCommandResult> => {
    signal.throwIfAborted();
    if (!COMPUTER_USE_COMMANDS.includes(params.kind)) {
      return { status: "host_unsupported" };
    }
    if (params.deviceMode && (!params.runId || !params.targetHostId)) {
      return { status: "no_host" };
    }

    const now = nowDate();
    const { hasHosts, onlineHosts } = await set(
      availableCommandHosts$,
      params,
      now,
      signal,
    );
    signal.throwIfAborted();
    if (!hasHosts) {
      return { status: "no_host" };
    }
    const payload = commandPayload(params.payload);
    const target = resolveComputerUseCommandTargets({
      onlineHosts,
      kind: params.kind,
      targetHostId: params.targetHostId,
    });
    if (target.status !== "resolved") {
      return target;
    }

    if (params.kind.startsWith("shell.")) {
      const host = onlineHosts.find((candidate) => {
        return candidate.id === target.targetHostId;
      });
      const permission = host && shellPermissionId(host);
      if (!permission) {
        return { status: "host_unsupported" };
      }
      payload.shellPermissionId = permission;
    }
    const row = await set(
      publishComputerUseCommand$,
      params,
      { hostId: target.targetHostId, payload, at: now },
      signal,
    );
    signal.throwIfAborted();
    if (!row) {
      if (params.deviceMode) {
        return { status: "no_host" };
      }
      if (params.requireDeviceAccess) {
        return { status: "device_access_required" };
      }
      if (params.kind.startsWith("shell.")) {
        return { status: "shell_authorization_required" };
      }
      throw new Error("Failed to create computer-use command");
    }
    return {
      status: "created",
      commandId: row.id,
      commandStatus: "queued",
      notifyHosts: target.notifyHosts,
    };
  },
);

const failUnauthorizedQueuedShellCommands$ = command(
  async (
    { set },
    owner: {
      readonly orgId: string;
      readonly userId: string;
      readonly commandId?: string;
      readonly hostId?: string;
    },
    signal: AbortSignal,
  ) => {
    const now = nowDate();
    await set(writeDb$)
      .update(computerUseCommands)
      .set(queuedShellAccessDeniedValues(now))
      .where(
        and(
          eq(computerUseCommands.orgId, owner.orgId),
          eq(computerUseCommands.userId, owner.userId),
          queuedShellCommandCondition(),
          not(queuedShellCommandAllowed(now)),
          ...(owner.commandId
            ? [eq(computerUseCommands.id, owner.commandId)]
            : []),
          ...(owner.hostId
            ? [eq(computerUseCommands.hostId, owner.hostId)]
            : []),
        ),
      );
    signal.throwIfAborted();
  },
);

/**
 * Command status reads are polled while an agent waits for a result, so they
 * run without a transaction or locks: one bounded read of the command, a
 * compare-and-set only when that command is past its timeout, and a separate
 * host-name read.
 */
export const getComputerUseCommand$ = command(
  async (
    { get, set },
    params: {
      readonly orgId: string;
      readonly userId: string;
      readonly commandId: string;
      readonly hostId?: string;
      readonly deviceRunId?: string;
      readonly kind?: ComputerUseCommandKind;
      readonly requireDeviceAccess?: boolean;
    },
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    await set(failUnauthorizedQueuedShellCommands$, params, signal);
    const db = get(db$);
    const [row] = await db
      .select()
      .from(computerUseCommands)
      .where(
        and(
          eq(computerUseCommands.orgId, params.orgId),
          eq(computerUseCommands.userId, params.userId),
          eq(computerUseCommands.id, params.commandId),
          params.kind
            ? eq(computerUseCommands.kind, params.kind)
            : inArray(computerUseCommands.kind, COMPUTER_USE_COMMANDS),
          params.deviceRunId
            ? and(
                eq(computerUseCommands.runId, params.deviceRunId),
                remoteDeviceMode(params),
                computerUseRunCommandAllowed(computerUseCommands),
              )
            : params.requireDeviceAccess
              ? and(
                  isNull(computerUseCommands.runId),
                  computerUseHostDeviceAllowed(
                    params,
                    computerUseCommands.hostId,
                  ),
                )
              : undefined,
          ...(params.hostId
            ? [eq(computerUseCommands.hostId, params.hostId)]
            : []),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!row) {
      return null;
    }

    let commandRow = row;
    const now = nowDate();
    if (
      queuedCommandHasTimedOut(row, now) ||
      (row.status === "running" && runningCommandHasTimedOut(row, now))
    ) {
      // A loser keeps the row it read; the next poll sees the winner's state.
      commandRow =
        (await set(failTimedOutComputerUseCommand$, row, now, signal)) ?? row;
    }

    const [host] = await db
      .select()
      .from(computerUseHosts)
      .where(eq(computerUseHosts.id, commandRow.hostId))
      .limit(1);
    signal.throwIfAborted();
    if (
      commandRow.status === "queued" &&
      host &&
      host.livenessMode !== "heartbeat" &&
      host.status === "online" &&
      host.revokedAt === null
    ) {
      publishComputerUseCommandsChangedSafely({
        userId: host.userId,
        orgId: host.orgId,
        hostId: host.id,
        connectionGeneration: host.connectionGeneration,
      });
    }
    return serializeCommand(commandRow, host?.displayName ?? null);
  },
);

export const getComputerUseCommandScreenshotUrl$ = command(
  async (
    { get, set },
    params: {
      readonly orgId: string;
      readonly userId: string;
      readonly commandId: string;
      readonly hostId?: string;
      readonly deviceRunId?: string;
    },
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const [row] = await get(db$)
      .select({
        status: computerUseCommands.status,
        result: computerUseCommands.result,
      })
      .from(computerUseCommands)
      .where(
        and(
          eq(computerUseCommands.orgId, params.orgId),
          eq(computerUseCommands.userId, params.userId),
          eq(computerUseCommands.id, params.commandId),
          inArray(computerUseCommands.kind, COMPUTER_USE_COMMANDS),
          params.deviceRunId
            ? and(
                eq(computerUseCommands.runId, params.deviceRunId),
                remoteDeviceMode(params),
                computerUseRunCommandAllowed(computerUseCommands),
              )
            : undefined,
          ...(params.hostId
            ? [eq(computerUseCommands.hostId, params.hostId)]
            : []),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (row?.status !== "succeeded" || !row.result) {
      return null;
    }
    const screenshot = row.result.screenshot;
    if (!isStoredScreenshotPointer(screenshot)) {
      return null;
    }
    const filename = `screenshot.${extensionForScreenshotMime(screenshot.mimeType)}`;
    const downloadUrl = await set(signPresignedGetUrl$, {
      bucket: screenshot.bucket,
      key: screenshot.key,
      publicEndpoint: true,
      filename,
      signingDate: nowDate(),
      responseCacheControl: "private, no-store",
    });
    signal.throwIfAborted();
    return {
      downloadUrl,
      filename,
      contentType: screenshot.mimeType,
      size: screenshot.sizeBytes,
    };
  },
);

/**
 * Whether this host still has a running command. A running command past its
 * timeout is failed here; a poll that loses that race still reports busy.
 */
const hostHasRunningComputerUseCommand$ = command(
  async (
    { get, set },
    hostId: string,
    now: Date,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const [runningCommand] = await get(db$)
      .select()
      .from(computerUseCommands)
      .where(
        and(
          eq(computerUseCommands.hostId, hostId),
          eq(computerUseCommands.status, "running"),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!runningCommand) {
      return false;
    }
    if (!runningCommandHasTimedOut(runningCommand, now)) {
      return true;
    }
    const timedOut = await set(
      failTimedOutComputerUseCommand$,
      runningCommand,
      now,
      signal,
    );
    return timedOut === null;
  },
);

const refreshComputerUseClaimAdvertisement$ = command(
  async (
    { set },
    params: ComputerUseHostAuthority,
    host: ComputerUseHostRow,
    capabilities: readonly string[],
    signal: AbortSignal,
  ) => {
    const now = nowDate();
    // Only rewrite the host row when its capabilities changed or its liveness
    // stamp is getting stale.
    if (
      !sameStringArray(host.supportedCapabilities, capabilities) ||
      !computerUseHostLivenessIsFresh(host, now)
    ) {
      await set(writeDb$)
        .update(computerUseHosts)
        .set({
          supportedCapabilities: [...capabilities],
          status: "online",
          lastSeenAt: now,
          updatedAt: now,
        })
        .where(computerUseHostAuthorityCondition(params));
      signal.throwIfAborted();
    }
  },
);

/**
 * Claim polls run every 0.5–5s per host, so they hold no transaction and no
 * lock. Everything is read up front with plain bounded queries, then each
 * write is one single-row conditional UPDATE used as a compare-and-set. A
 * poll that loses a race reports `idle` and the next poll tries again. The
 * partial unique index on running commands per host is what keeps one host
 * from running two commands when two polls race.
 */
export const claimNextComputerUseHostCommand$ = command(
  async (
    { get, set },
    params: ComputerUseHostAuthority & {
      readonly supportedCapabilities: readonly string[];
    },
    signal: AbortSignal,
  ): Promise<ClaimNextComputerUseHostCommandResult> => {
    const db = set(writeDb$);
    const capabilities = normalizeCapabilities(params.supportedCapabilities);
    const host = await set(resolveComputerUseHost$, params, signal);
    signal.throwIfAborted();
    if (!host) {
      return { status: "invalid_connection" };
    }
    const minimum = hostMinimumSupportedVersion(host.sessionId);
    if (
      minimum !== null &&
      !desktopVersionIsSupported(host.appVersion, minimum)
    ) {
      return { status: "upgrade_required", minimumSupportedVersion: minimum };
    }

    const now = nowDate();

    await set(
      refreshComputerUseClaimAdvertisement$,
      params,
      host,
      capabilities,
      signal,
    );

    await set(
      failUnauthorizedQueuedShellCommands$,
      { orgId: host.orgId, userId: host.userId, hostId: host.id },
      signal,
    );

    if (await set(hostHasRunningComputerUseCommand$, host.id, now, signal)) {
      return { status: "idle" };
    }

    const candidateRows = await get(db$)
      .select()
      .from(computerUseCommands)
      .where(
        and(
          eq(computerUseCommands.orgId, host.orgId),
          eq(computerUseCommands.userId, host.userId),
          eq(computerUseCommands.status, "queued"),
          eq(computerUseCommands.hostId, host.id),
          queuedCommandIsUnexpired(),
          inArray(computerUseCommands.kind, COMPUTER_USE_COMMANDS),
          computerUseRunCommandAllowed(computerUseCommands),
        ),
      )
      .orderBy(asc(computerUseCommands.createdAt))
      .limit(50);
    signal.throwIfAborted();

    const row = candidateRows.find((candidate) => {
      return hostSupportsCommand({
        host: { supportedCapabilities: capabilities },
        kind: candidate.kind as ComputerUseCommandKind,
      });
    });
    if (!row) {
      return { status: "idle" };
    }

    const claimed = await settle(
      db
        .update(computerUseCommands)
        .set({
          hostId: host.id,
          status: "running",
          claimedAt: now,
          claimedConnectionGeneration: params.connectionGeneration,
          updatedAt: now,
        })
        .where(
          and(
            eq(computerUseCommands.id, row.id),
            eq(computerUseCommands.status, "queued"),
            queuedCommandIsUnexpired(),
            sql`CASE WHEN ${computerUseCommands.kind} LIKE 'shell.%'
              THEN ${queuedShellCommandAllowed(nowDate())}
              ELSE ${computerUseRunCommandAllowed(computerUseCommands)} END`,
            exists(
              db
                .select({ id: computerUseHosts.id })
                .from(computerUseHosts)
                .where(computerUseHostAuthorityCondition(params)),
            ),
          ),
        )
        .returning(),
    );
    signal.throwIfAborted();
    if (!claimed.ok) {
      // Another poll for this host started a command first.
      if (isUniqueViolation(claimed.error)) {
        return { status: "idle" };
      }
      throw claimed.error;
    }
    const [updated] = claimed.value;
    if (!updated) {
      return { status: "idle" };
    }
    const thread = updated.runId
      ? await set(
          resolveRunThreadContext$,
          {
            orgId: host.orgId,
            userId: host.userId,
            runId: updated.runId,
          },
          signal,
        )
      : null;
    signal.throwIfAborted();
    return {
      status: "command",
      command: serializeCommand(updated, host.displayName, thread),
    };
  },
);

/** Refresh a host's liveness from a completion only when it is getting stale. */
const refreshComputerUseHostLiveness$ = command(
  async (
    { set },
    host: ComputerUseHostRow,
    now: Date,
    signal: AbortSignal,
  ): Promise<void> => {
    if (computerUseHostLivenessIsFresh(host, now)) {
      return;
    }
    await set(writeDb$)
      .update(computerUseHosts)
      .set({ status: "online", lastSeenAt: now, updatedAt: now })
      .where(
        and(
          eq(computerUseHosts.id, host.id),
          isNull(computerUseHosts.revokedAt),
          eq(computerUseHosts.connectionGeneration, host.connectionGeneration),
          eq(computerUseHosts.status, "online"),
        ),
      );
    signal.throwIfAborted();
  },
);

/**
 * Structured per-command state metrics logged on every successful completion.
 * Covers all command kinds (including high-frequency `app.state` reads, which
 * never reach the user-facing audit-event table) so state-size and trimming
 * changes can be evaluated from log analytics.
 */
function computerUseCommandStateMetrics(
  row: ComputerUseCommandRow,
): Record<string, unknown> {
  const result = row.result ?? {};
  const metrics: Record<string, unknown> = {
    commandId: row.id,
    orgId: row.orgId,
    hostId: row.hostId,
    kind: row.kind,
    app: typeof row.payload.app === "string" ? row.payload.app : null,
    durationMs: row.completedAt
      ? row.completedAt.getTime() - row.createdAt.getTime()
      : null,
  };
  if (typeof result.appState === "string") {
    metrics.appStateChars = result.appState.length;
  }
  if (result.elements !== undefined) {
    metrics.elementsJsonBytes = JSON.stringify(result.elements).length;
  }
  if (typeof result.visibleText === "string") {
    metrics.visibleTextChars = result.visibleText.length;
  }
  if (Array.isArray(result.visibleElements)) {
    metrics.visibleElementCount = result.visibleElements.length;
  }
  const screenshot = result.screenshot;
  if (isStoredScreenshotPointer(screenshot)) {
    metrics.screenshotBytes = screenshot.sizeBytes;
  } else if (typeof screenshot === "string") {
    metrics.screenshotBytes = screenshot.length;
  }
  if (typeof result.truncated === "boolean") {
    metrics.truncated = result.truncated;
  }
  if (Array.isArray(result.truncationReasons)) {
    metrics.truncationReasons = result.truncationReasons.filter((reason) => {
      return typeof reason === "string";
    });
  }
  const hostMetrics = scalarRecordForAudit(result.metrics);
  if (hostMetrics) {
    metrics.hostMetrics = hostMetrics;
  }
  return metrics;
}

function logComputerUseCommandStateMetrics(
  row: ComputerUseCommandRow | null,
): void {
  if (row?.status !== "succeeded") {
    return;
  }
  // debug level: the Axiom transport receives every level unconditionally,
  // so these metrics stay queryable while skipping routine console output.
  L.debug(
    "Computer-use command state metrics",
    computerUseCommandStateMetrics(row),
  );
}

function logComputerUseCompletionSanitization(
  row: ComputerUseCommandRow | null,
  nulCharacterCount: number,
  keyCollisionCount: number,
): void {
  if (!row || nulCharacterCount === 0) {
    return;
  }
  const level =
    row.status === "succeeded" && keyCollisionCount === 0 ? "info" : "warn";
  L[level]("Replaced NUL characters in computer-use completion", {
    commandId: row.id,
    kind: row.kind,
    status: row.status,
    nulCharacterCount,
    keyCollisionCount,
  });
}

/**
 * Completion runs without a transaction or locks: plain reads of the host and
 * command, the S3 offload, then one compare-and-set on `status = 'running'`.
 * A completion that loses to the timeout sweep reports the command as
 * already completed.
 */
export const completeComputerUseHostCommand$ = command(
  async (
    { get, set },
    params: CompleteComputerUseHostCommandParams,
    signal: AbortSignal,
  ): Promise<CompleteComputerUseHostCommandResult> => {
    const db = set(writeDb$);
    const host = await set(resolveComputerUseHost$, params, signal);
    signal.throwIfAborted();
    if (!host) {
      return { status: "invalid_connection" };
    }
    const [commandRow] = await get(db$)
      .select({ status: computerUseCommands.status })
      .from(computerUseCommands)
      .where(
        and(
          eq(computerUseCommands.id, params.commandId),
          eq(computerUseCommands.hostId, host.id),
          eq(
            computerUseCommands.claimedConnectionGeneration,
            params.connectionGeneration,
          ),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!commandRow) {
      return { status: "not_found" };
    }
    if (commandRow.status === "succeeded" || commandRow.status === "failed") {
      await set(refreshComputerUseHostLiveness$, host, nowDate(), signal);
      return { status: "completed" };
    }
    if (commandRow.status !== "running") {
      return { status: "not_running" };
    }

    let nulCharacterCount = 0;
    let keyCollisionCount = 0;
    let storedResult: ComputerUseCommandResult | null = null;
    let suppliedError: ComputerUseCommandError | null = null;
    if (params.status === "succeeded") {
      const sanitizedResult = sanitizeComputerUseJsonRecord(params.result);
      nulCharacterCount = sanitizedResult.nulCharacterCount;
      keyCollisionCount = sanitizedResult.keyCollisionCount;
      storedResult = await set(
        offloadScreenshotForResult$,
        {
          owner: host,
          commandId: params.commandId,
          result: sanitizedResult.value,
        },
        signal,
      );
    } else {
      const sanitizedMessage = sanitizeComputerUseJsonString(
        params.error.message,
      );
      nulCharacterCount = sanitizedMessage.nulCharacterCount;
      suppliedError = { ...params.error, message: sanitizedMessage.value };
    }
    signal.throwIfAborted();
    const storageError = commandErrorFromResult(storedResult);
    const completedAt = nowDate();
    const finalError = storageError ?? suppliedError;
    const finalStatus = finalError ? "failed" : params.status;
    const commandResult =
      finalStatus === "succeeded" && params.status === "succeeded"
        ? storedResult
        : { error: finalError };
    const [updated] = await db
      .update(computerUseCommands)
      .set({
        status: finalStatus,
        result: commandResult,
        error: finalStatus === "failed" ? finalError?.code : null,
        completedAt,
        updatedAt: completedAt,
      })
      .where(
        and(
          eq(computerUseCommands.id, params.commandId),
          eq(computerUseCommands.hostId, host.id),
          eq(computerUseCommands.status, "running"),
          exists(
            db
              .select({ id: computerUseHosts.id })
              .from(computerUseHosts)
              .where(computerUseHostAuthorityCondition(params)),
          ),
        ),
      )
      .returning({
        ...getTableColumns(computerUseCommands),
        auditEventId: computerCommandAuditSql().as("audit_event_id"),
      });
    signal.throwIfAborted();
    if (!updated) {
      const [authorized] = await get(db$)
        .select({ id: computerUseHosts.id })
        .from(computerUseHosts)
        .where(computerUseHostAuthorityCondition(params))
        .limit(1);
      signal.throwIfAborted();
      return { status: authorized ? "completed" : "invalid_connection" };
    }

    publishComputerUseResultChangedSafely(updated);

    await set(
      insertComputerUseCommandAuditEvent$,
      {
        command: updated,
        event: "completed",
        result: finalStatus === "succeeded" ? storedResult : null,
        error: finalStatus === "failed" ? finalError : null,
        createdAt: completedAt,
      },
      signal,
    );
    signal.throwIfAborted();
    await set(refreshComputerUseHostLiveness$, host, completedAt, signal);

    logComputerUseCompletionSanitization(
      updated,
      nulCharacterCount,
      keyCollisionCount,
    );
    logComputerUseCommandStateMetrics(updated);
    return { status: "completed" };
  },
);

export function computerUseAuditEvents(
  scope$: Computed<{
    readonly orgId: string;
    readonly userId: string;
    readonly limit: number;
    readonly commandId?: string;
    readonly hostId?: string;
    readonly runId?: string;
  }>,
) {
  return computed(async (get) => {
    const args = get(scope$);
    const filters = [
      eq(computerUseCommandAuditEvents.orgId, args.orgId),
      eq(computerUseCommandAuditEvents.userId, args.userId),
      inArray(computerUseCommandAuditEvents.kind, COMPUTER_USE_COMMANDS),
    ];
    if (args.commandId) {
      filters.push(eq(computerUseCommandAuditEvents.commandId, args.commandId));
    }
    if (args.hostId) {
      filters.push(eq(computerUseCommandAuditEvents.hostId, args.hostId));
    }
    if (args.runId) {
      filters.push(eq(computerUseCommandAuditEvents.runId, args.runId));
    }

    const rows = await get(db$)
      .select({
        id: computerUseCommandAuditEvents.id,
        commandId: computerUseCommandAuditEvents.commandId,
        runId: computerUseCommandAuditEvents.runId,
        hostId: computerUseCommandAuditEvents.hostId,
        kind: computerUseCommandAuditEvents.kind,
        app: computerUseCommandAuditEvents.app,
        event: computerUseCommandAuditEvents.event,
        redactedResult: computerUseCommandAuditEvents.redactedResult,
        error: computerUseCommandAuditEvents.error,
        createdAt: computerUseCommandAuditEvents.createdAt,
      })
      .from(computerUseCommandAuditEvents)
      .where(and(...filters))
      .orderBy(desc(computerUseCommandAuditEvents.createdAt))
      .limit(args.limit);
    return {
      auditEvents: rows.map((row) => {
        return {
          id: row.id,
          commandId: row.commandId,
          runId: row.runId,
          hostId: row.hostId,
          kind: row.kind as ComputerUseCommandKind,
          app: row.app,
          event: row.event as "completed",
          redactedResult: row.redactedResult,
          error: row.error,
          createdAt: row.createdAt.toISOString(),
        };
      }),
    };
  });
}
