import { accept, HttpStatusError } from "@okouai/connectors/accept";
import { createHash } from "node:crypto";
import {
  browserDisplayContents,
  type BrowserDisplaySize,
} from "@okouai/core/browser-display";

import {
  browserExtensionSchema,
  type BrowserExtension,
} from "@okouai/api-contracts/contracts/browser";
import {
  BROWSER_INITIAL_SCREEN_HEIGHT,
  BROWSER_SCREEN_WIDTH,
} from "../../lib/browser-constants";
import {
  CdpConnectionError,
  OkouBrowserClient,
  type CdpEvent,
} from "@okouai/browser-extension-client";
import {
  BROWSER_USER_ACTION_MAX_ACCEPT_LENGTH,
  BROWSER_USER_ACTION_MAX_FILES,
  BROWSER_USER_ACTION_MAX_FILE_NAME_LENGTH,
  BROWSER_USER_ACTION_MAX_FILE_TYPE_LENGTH,
  BROWSER_USER_ACTION_MAX_OBSERVED_FILE_BYTES,
  BROWSER_USER_ACTION_MAX_NUMBER_CONSTRAINT_LENGTH,
  BROWSER_USER_ACTION_MAX_OPTIONS,
  BROWSER_USER_ACTION_MAX_RADIO_MEMBERS,
  BROWSER_USER_ACTION_MAX_OPTION_LABEL_LENGTH,
  BROWSER_USER_ACTION_MAX_OPTION_VALUE_LENGTH,
} from "@okouai/api-contracts/contracts/browser-user-actions";
import {
  array,
  boolean,
  discriminatedUnion,
  iso,
  literal,
  number,
  object,
  record,
  string,
  tuple,
  uuid,
  enum as zEnum,
  unknown as zUnknown,
  url as zUrl,
  type ZodType,
  type infer as zInfer,
} from "zod";

import { env } from "../../lib/env";
import { logger } from "../../lib/log";
import { deadlineAfter, nowDate } from "../../lib/time";
import { mapConcurrent } from "../../lib/map-concurrent";
import {
  createDeferredPromise,
  bestEffort,
  readBoundedResponseText,
  safeJsonParse,
  safeSync,
  settle,
  settleIncludingAbort,
} from "../utils";

const BROWSER_USE_API_BASE_URL = "https://api.browser-use.com/api/v3";
const BROWSER_USE_CDP_REQUEST_TIMEOUT_MS = 15_000;
const L = logger("BrowserUseCDP");
const MAX_BROWSER_USE_RESPONSE_BYTES = 512 * 1024;
const MAX_BROWSER_USE_CDP_RESPONSE_BYTES = 64 * 1024;
const MAX_BROWSER_USE_SCREENSHOT_RESPONSE_BYTES = 4 * 1024 * 1024;
const MAX_BROWSER_USE_ERROR_MESSAGE_CHARS = 2048;
const MAX_BROWSER_USE_TAB_URLS = 50;
const MAX_BROWSER_USE_TAB_URL_CHARS = 8192;
const BROWSER_USE_SCREENSHOT_WIDTH = 640;
const BROWSER_USE_SCREENSHOT_QUALITY = 80;
const BROWSER_USE_WINDOW_LOOKUP_CONCURRENCY = 4;
const browserUseLiveUrlSchema = zUrl().refine((value) => {
  return new URL(value).origin === "https://live.browser-use.com";
});

const browserUseCdpUrlSchema = zUrl({
  protocol: /^(https|wss)$/u,
  hostname: /(^|\.)browser-use\.com$/u,
});
const browserUseCdpWebSocketUrlSchema = zUrl({
  protocol: /^wss$/u,
  hostname: /(^|\.)browser-use\.com$/u,
});
const browserUseCdpVersionSchema = object({
  webSocketDebuggerUrl: string().min(1),
});
const browserUseCdpResponseSchema = object({
  id: number().int(),
  result: zUnknown().optional(),
  error: object({
    code: number().int().optional(),
    message: string(),
  }).optional(),
});
const browserUseCdpTargetsSchema = object({
  targetInfos: array(
    object({
      targetId: string().min(1),
      type: string(),
      url: string(),
    }),
  ),
});
const browserUseCdpWindowSchema = object({
  windowId: number().int().nonnegative().safe(),
});
const browserUseCdpWindowBoundsSchema = object({
  bounds: object({
    windowState: zEnum(["normal", "minimized", "maximized", "fullscreen"]),
  }),
});
const browserUseCdpAttachedTargetSchema = object({
  sessionId: string().min(1),
});
const browserUseCdpFocusSchema = object({
  result: object({
    value: boolean().optional(),
  }),
});
const browserUseCdpFrameTreeSchema = object({
  frameTree: object({
    frame: object({
      id: string().min(1),
      loaderId: string().min(1),
      url: string(),
    }),
  }),
});
const browserUseCdpRemoteObjectSchema = object({
  object: object({ objectId: string().min(1) }),
});
const browserUseCdpValueSchema = object({
  result: object({ value: zUnknown().optional() }),
});
const browserUseCdpLayoutMetricsSchema = object({
  cssVisualViewport: object({
    pageX: number().finite(),
    pageY: number().finite(),
    clientWidth: number().positive().finite(),
    clientHeight: number().positive().finite(),
  }),
});
const browserUseCdpScreenshotSchema = object({
  data: string().min(1),
});
interface BrowserUseCdpCallOptions {
  readonly sessionId?: string;
  readonly maxResponseBytes?: number;
}

interface RawCdpSocket {
  readonly socket: WebSocket;
  readonly failure: CdpConnectionError | undefined;
  readonly onFailure: (
    listener: (error: CdpConnectionError) => void,
  ) => () => void;
}

interface BrowserUseCdpSocket extends RawCdpSocket {
  readonly send: (
    method: string,
    params: Readonly<Record<string, unknown>>,
    signal: AbortSignal,
    options?: BrowserUseCdpCallOptions,
  ) => Promise<unknown>;
  readonly call: <T>(
    schema: {
      parse: (input: unknown, params?: { reportInput?: boolean }) => T;
    },
    method: string,
    params: Readonly<Record<string, unknown>>,
    signal: AbortSignal,
    options?: BrowserUseCdpCallOptions,
  ) => Promise<T>;
  readonly callValue: (
    args: {
      readonly objectId: string;
      readonly functionDeclaration: string;
      readonly arguments: readonly Readonly<Record<string, unknown>>[];
      readonly sessionId: string;
    },
    signal: AbortSignal,
  ) => Promise<unknown>;
  readonly resolveNode: (
    args: {
      readonly backendNodeId: number;
      readonly sessionId: string;
      readonly executionContextId?: number;
    },
    signal: AbortSignal,
  ) => Promise<string | null>;
  readonly describeNode: (
    args: {
      readonly objectId: string;
      readonly sessionId: string;
      readonly nodeName: "INPUT" | "FORM";
    },
    signal: AbortSignal,
  ) => Promise<number | null>;
}

function sha256Hex(value: string): string {
  return createHash("sha256").update(value).digest("hex");
}

type SettledOutcome<T> =
  | { readonly ok: true; readonly value: T }
  | { readonly ok: false; readonly error: unknown };

function createSettledDeferred<T>(signal: AbortSignal) {
  const controller = new AbortController();
  const deferred = createDeferredPromise<SettledOutcome<T>>(controller.signal);
  const finish = (outcome: SettledOutcome<T>) => {
    if (!deferred.settled()) {
      signal.removeEventListener("abort", onAbort);
      deferred.resolve(outcome);
    }
  };
  const onAbort = () => {
    finish({ ok: false, error: signal.reason });
  };
  if (signal.aborted) {
    onAbort();
  } else {
    signal.addEventListener("abort", onAbort, { once: true });
  }
  return { promise: deferred.promise, finish, settled: deferred.settled };
}

interface BrowserUseCdpCommand {
  readonly id: number;
  readonly method: string;
  readonly params: Readonly<Record<string, unknown>>;
  readonly sessionId?: string;
  readonly maxResponseBytes?: number;
}

export class BrowserUseCdpCommandError extends Error {
  constructor(
    message: string,
    readonly code: number | undefined,
  ) {
    super(message);
    this.name = "BrowserUseCdpCommandError";
  }
}

export class BrowserUseWindowHealthError extends Error {
  constructor(
    readonly phase: "connection" | "command" | "validation",
    cause: unknown,
  ) {
    super("Managed Browser window health check failed", { cause });
    this.name = "BrowserUseWindowHealthError";
  }
}

const browserUseProfileSchema = object({
  id: uuid(),
  userId: string().nullable().optional(),
  name: string().nullable().optional(),
  createdAt: iso.datetime(),
  updatedAt: iso.datetime(),
});

function nullishToNull<T extends ZodType>(schema: T) {
  return schema.nullish().transform((value) => {
    return value ?? null;
  });
}

const browserUseSessionBaseSchema = object({
  id: uuid(),
  status: zEnum(["active", "stopped"]),
  timeoutAt: iso.datetime(),
  startedAt: iso.datetime(),
  liveUrl: nullishToNull(browserUseLiveUrlSchema),
  cdpUrl: nullishToNull(browserUseCdpUrlSchema),
  finishedAt: nullishToNull(iso.datetime()),
});

const browserUseSessionSchema = discriminatedUnion("status", [
  browserUseSessionBaseSchema.extend({
    status: literal("active"),
    extensions: tuple([browserExtensionSchema]),
  }),
  browserUseSessionBaseSchema.extend({ status: literal("stopped") }),
]);

export type BrowserUseSession = zInfer<typeof browserUseSessionSchema>;

export interface BrowserUseNativeConnection {
  readonly cdpUrl: string;
  readonly extension: BrowserExtension;
}

export function browserUseNativeConnection(
  session: BrowserUseSession,
): BrowserUseNativeConnection {
  if (session.status !== "active" || !session.cdpUrl) {
    throw new BrowserUseProviderError(
      502,
      "BROWSER_USE_INVALID_RESPONSE",
      "The active Browser has no native connection",
    );
  }
  return { cdpUrl: session.cdpUrl, extension: session.extensions[0] };
}

function parseBrowserUseSession(body: unknown): BrowserUseSession {
  return browserUseSessionSchema.parse(body, { reportInput: true });
}

export class BrowserUseProviderError extends Error {
  readonly status: 502 | 503;
  readonly code: string;

  constructor(
    status: 502 | 503,
    code: string,
    message: string,
    readonly upstreamHttpStatus?: number,
  ) {
    super(message);
    this.name = "BrowserUseProviderError";
    this.status = status;
    this.code = code;
  }
}

export class BrowserUseWindowHealthTimeoutError extends BrowserUseProviderError {
  constructor(
    readonly phase: BrowserUseWindowHealthError["phase"],
    cause: BrowserUseProviderError,
  ) {
    super(cause.status, cause.code, cause.message);
    this.name = "BrowserUseWindowHealthTimeoutError";
    this.cause = cause;
  }
}

export interface BrowserUseUserActionFingerprint {
  readonly tagName: "INPUT" | "TEXTAREA" | "SELECT";
  readonly inputType: string;
}

export interface BrowserUseUserActionTarget {
  readonly backendNodeId: number;
  readonly fingerprint: BrowserUseUserActionFingerprint;
  readonly radioMemberNodeIds?: readonly number[];
}

export interface BrowserUseUserActionValidation {
  readonly pageTargetId: string;
  readonly documentLoaderId: string;
  readonly pageUrl: string;
  readonly siteOrigin: string;
  readonly fields: readonly BrowserUseUserActionTarget[];
}

export type BrowserUseUserActionValidationFailureCode =
  | "page_target_not_found"
  | "unsupported_page"
  | "backend_node_not_found"
  | "unsupported_control";

export class BrowserUseUserActionValidationError extends Error {
  readonly code: BrowserUseUserActionValidationFailureCode;
  readonly fieldPosition?: number;

  constructor(
    code: BrowserUseUserActionValidationFailureCode,
    fieldPosition?: number,
  ) {
    super(`Browser user-action validation failed: ${code}`);
    this.name = "BrowserUseUserActionValidationError";
    this.code = code;
    this.fieldPosition = fieldPosition;
  }
}

export class BrowserUseUserActionMutationError extends Error {
  readonly writeStarted: boolean;

  constructor(writeStarted: boolean) {
    super("Browser user-action mutation failed");
    this.name = "BrowserUseUserActionMutationError";
    this.writeStarted = writeStarted;
  }
}

function browserUseCdpVersionUrl(cdpUrl: string): URL {
  const url = new URL(browserUseCdpUrlSchema.parse(cdpUrl));
  url.pathname = `${url.pathname.replace(/\/$/u, "")}/json/version`;
  return url;
}

async function browserUseCdpWebSocketUrl(
  cdpUrl: string,
  signal: AbortSignal,
): Promise<string> {
  signal.throwIfAborted();
  const endpoint = browserUseCdpUrlSchema.parse(cdpUrl);
  if (new URL(endpoint).protocol === "wss:") {
    return endpoint;
  }
  const response = await accept(
    fetch(browserUseCdpVersionUrl(cdpUrl), { signal }),
    [200],
  );
  signal.throwIfAborted();
  const text = await readBoundedResponseText(
    response,
    MAX_BROWSER_USE_CDP_RESPONSE_BYTES,
  );
  signal.throwIfAborted();
  if (text.kind === "too_large") {
    throw new Error("Browser Use CDP discovery failed");
  }
  const version = browserUseCdpVersionSchema.parse(safeJsonParse(text.text), {
    reportInput: true,
  });
  return browserUseCdpWebSocketUrlSchema.parse(version.webSocketDebuggerUrl);
}

export async function resolveBrowserUseViewerConnection(
  cdpUrl: string,
  liveUrl: string | null,
  signal: AbortSignal,
): Promise<string> {
  signal.throwIfAborted();
  // The provider's own viewer accepts either a WSS endpoint or an HTTPS
  // discovery URL in this parameter. Reuse a resolved WSS endpoint directly.
  const liveEndpoint = liveUrl
    ? new URL(liveUrl).searchParams.get("wss")
    : null;
  const decoded = liveEndpoint
    ? safeSync(() => {
        return decodeURIComponent(liveEndpoint);
      })
    : null;
  for (const candidate of [
    liveEndpoint,
    decoded && "ok" in decoded ? decoded.ok : null,
  ]) {
    const parsed = browserUseCdpWebSocketUrlSchema.safeParse(candidate);
    if (parsed.success) {
      return parsed.data;
    }
  }
  return await withProviderError(
    signal,
    {
      code: "BROWSER_USE_DISCOVERY_ERROR",
      message: "Managed browser provider could not connect the viewer",
    },
    () => {
      return browserUseCdpWebSocketUrl(cdpUrl, browserUseCdpSignal(signal));
    },
  );
}

async function waitForBrowserUseCdpSocket(
  socket: RawCdpSocket,
  signal: AbortSignal,
): Promise<void> {
  const open = createSettledDeferred<void>(signal);
  const onOpen = () => {
    open.finish({ ok: true, value: undefined });
  };
  socket.socket.addEventListener("open", onOpen, { once: true });
  const offFailure = socket.onFailure((error) => {
    open.finish({ ok: false, error });
  });
  const result = await open.promise;
  socket.socket.removeEventListener("open", onOpen);
  offFailure();
  signal.throwIfAborted();
  if (socket.failure) {
    throw socket.failure;
  }
  if (!result.ok) {
    throw result.error;
  }
}

async function sendBrowserUseCdpCommand(
  socket: RawCdpSocket,
  command: BrowserUseCdpCommand,
  signal: AbortSignal,
): Promise<unknown> {
  const { id, method, params, sessionId, maxResponseBytes } = command;
  signal.throwIfAborted();
  if (socket.failure) {
    throw socket.failure;
  }
  // Keep one listener for the entire command, including unrelated CDP events.
  const pending = createSettledDeferred<unknown>(signal);
  function onMessage(event: MessageEvent): void {
    if (
      pending.settled() ||
      typeof event.data !== "string" ||
      event.data.length >
        (maxResponseBytes ?? MAX_BROWSER_USE_CDP_RESPONSE_BYTES)
    ) {
      return;
    }
    const response = browserUseCdpResponseSchema.safeParse(
      safeJsonParse(event.data),
    );
    if (!response.success || response.data.id !== id) {
      return;
    }
    const error = response.data.error;
    pending.finish(
      error
        ? {
            ok: false,
            error: new BrowserUseCdpCommandError(error.message, error.code),
          }
        : { ok: true, value: response.data.result },
    );
  }
  socket.socket.addEventListener("message", onMessage);
  const offFailure = socket.onFailure((error) => {
    pending.finish({ ok: false, error });
  });
  if (!pending.settled()) {
    const sent = safeSync(() => {
      socket.socket.send(
        JSON.stringify({
          id,
          method,
          params,
          ...(sessionId ? { sessionId } : {}),
        }),
      );
    });
    if ("error" in sent) {
      pending.finish({ ok: false, error: sent.error });
    }
  }
  // Caller cancellation still wins. A later close belongs to the connection
  // owner and cannot erase this command's already accepted native reply.
  const result = await pending.promise;
  socket.socket.removeEventListener("message", onMessage);
  offFailure();
  signal.throwIfAborted();
  if (!result.ok) {
    throw result.error;
  }
  return result.value;
}

function createBrowserUseCdpSocket(
  baseSocket: RawCdpSocket,
): BrowserUseCdpSocket {
  let nextId = 1;
  const send: BrowserUseCdpSocket["send"] = async (
    method,
    params,
    commandSignal,
    options,
  ) => {
    return await sendBrowserUseCdpCommand(
      baseSocket,
      { id: nextId++, method, params, ...options },
      commandSignal,
    );
  };
  const call: BrowserUseCdpSocket["call"] = async (
    schema,
    method,
    params,
    commandSignal,
    options,
  ) => {
    return schema.parse(await send(method, params, commandSignal, options), {
      reportInput: true,
    });
  };
  return {
    ...baseSocket,
    send,
    call,
    callValue: async (args, commandSignal) => {
      const response = await call(
        browserUseCdpValueSchema,
        "Runtime.callFunctionOn",
        {
          objectId: args.objectId,
          functionDeclaration: args.functionDeclaration,
          arguments: args.arguments,
          returnByValue: true,
        },
        commandSignal,
        { sessionId: args.sessionId },
      );
      return response.result.value;
    },
    resolveNode: async (args, commandSignal) => {
      const resolved = await settle(
        send(
          "DOM.resolveNode",
          {
            backendNodeId: args.backendNodeId,
            ...(args.executionContextId === undefined
              ? {}
              : { executionContextId: args.executionContextId }),
          },
          commandSignal,
          { sessionId: args.sessionId },
        ),
      );
      commandSignal.throwIfAborted();
      if (!resolved.ok) {
        if (isMissingBrowserUseNode(resolved.error)) {
          return null;
        }
        throw resolved.error;
      }
      const remote = browserUseCdpRemoteObjectSchema.safeParse(resolved.value);
      if (!remote.success) {
        throw new Error("Browser Use CDP node resolution failed");
      }
      return remote.data.object.objectId;
    },
    describeNode: async (args, commandSignal) => {
      const description = object({
        node: object({
          backendNodeId: number().int().positive().safe(),
          nodeName: literal(args.nodeName),
        }),
      }).safeParse(
        await send(
          "DOM.describeNode",
          { objectId: args.objectId, depth: 0 },
          commandSignal,
          { sessionId: args.sessionId },
        ),
      );
      return description.success ? description.data.node.backendNodeId : null;
    },
  };
}

async function withBrowserUseCdpSocket<T>(
  cdpUrl: string,
  signal: AbortSignal,
  operation: (socket: BrowserUseCdpSocket, signal: AbortSignal) => Promise<T>,
  observeTimeout?: BrowserUseCdpTimeoutObserver,
  connectSignal: AbortSignal = signal,
): Promise<T> {
  const websocketUrl = await observeBrowserUseCdpPhase(
    "discovery",
    connectSignal,
    observeTimeout,
    async () => {
      return await browserUseCdpWebSocketUrl(cdpUrl, connectSignal);
    },
  );
  const socket = new WebSocket(websocketUrl);
  const disconnected = new AbortController();
  const listeners = new Set<(error: CdpConnectionError) => void>();
  let failure: CdpConnectionError | undefined;
  let phase: "opening" | "open" = "opening";
  const fail = (error: CdpConnectionError) => {
    if (failure) {
      return;
    }
    failure = error;
    disconnected.abort(error);
    for (const listener of listeners) {
      listener(error);
    }
  };
  const onOpen = () => {
    phase = "open";
  };
  const onClose = (event: CloseEvent) => {
    fail(
      new CdpConnectionError({
        source: "native-close",
        phase,
        ready_state: socket.readyState,
        code: event.code,
        was_clean: event.wasClean,
      }),
    );
  };
  const onError = () => {
    fail(
      new CdpConnectionError({
        source: "native-error",
        phase,
        ready_state: socket.readyState,
      }),
    );
  };
  socket.addEventListener("open", onOpen);
  socket.addEventListener("close", onClose);
  socket.addEventListener("error", onError);
  const context = createBrowserUseCdpSocket({
    socket,
    get failure() {
      return failure;
    },
    onFailure(listener) {
      if (failure) {
        listener(failure);
        return () => {};
      }
      listeners.add(listener);
      return () => {
        listeners.delete(listener);
      };
    },
  });
  const result = await settleIncludingAbort(
    (async () => {
      await observeBrowserUseCdpPhase(
        "connection",
        connectSignal,
        observeTimeout,
        async () => {
          return await waitForBrowserUseCdpSocket(context, connectSignal);
        },
      );
      return await operation(
        context,
        AbortSignal.any([signal, disconnected.signal]),
      );
    })(),
  );
  socket.removeEventListener("open", onOpen);
  socket.removeEventListener("close", onClose);
  socket.removeEventListener("error", onError);
  listeners.clear();
  if (
    socket.readyState === WebSocket.CONNECTING ||
    socket.readyState === WebSocket.OPEN
  ) {
    safeSync(() => {
      socket.close(1000);
    });
  }
  if (!result.ok) {
    throw result.error;
  }
  return result.value;
}

const browserUseNativeTabSchema = object({
  id: number().int().nonnegative().safe(),
  windowId: number().int().nonnegative().safe(),
  url: string().optional(),
});
const browserUseNativeWindowSchema = object({
  id: number().int().nonnegative().safe(),
  tabs: array(browserUseNativeTabSchema).optional(),
});
const browserUseCdpEventSchema = object({
  method: string(),
  params: record(string(), zUnknown()),
  sessionId: string().optional(),
});

async function withProviderError<T>(
  signal: AbortSignal,
  error: {
    readonly code: string;
    readonly message: string;
    readonly preserveProviderError?: boolean;
    readonly abortOnSuccess?: boolean;
  },
  operation: () => Promise<T>,
): Promise<T> {
  const result = await settleIncludingAbort(operation);
  if (!result.ok) {
    signal.throwIfAborted();
    if (
      error.preserveProviderError &&
      result.error instanceof BrowserUseProviderError
    ) {
      throw result.error;
    }
    throw new BrowserUseProviderError(502, error.code, error.message);
  }
  if (error.abortOnSuccess !== false) {
    signal.throwIfAborted();
  }
  return result.value;
}

async function nativeBrowserWindow(
  client: OkouBrowserClient,
  windowId: number,
  options?: { readonly populate?: boolean; readonly mismatchMessage?: string },
) {
  const observed = await client.call("getWindow", {
    windowId,
    ...(options?.populate ? { populate: true } : {}),
  });
  if (observed.value === null) {
    return null;
  }
  const window = browserUseNativeWindowSchema.parse(observed.value);
  if (window.id !== windowId) {
    throw new Error(
      options?.mismatchMessage ?? "Native Browser returned a different window",
    );
  }
  return window;
}

async function withBrowserUseSessionSocket<T>(
  cdpUrl: string,
  signal: AbortSignal,
  operation: (
    socket: BrowserUseCdpSocket,
    connectionSignal: AbortSignal,
  ) => Promise<T>,
): Promise<T> {
  const connectTimeout = deadlineAfter(BROWSER_USE_CDP_REQUEST_TIMEOUT_MS);
  let connected = false;
  const result = await settleIncludingAbort(
    withBrowserUseCdpSocket(
      cdpUrl,
      signal,
      async (socket, connectionSignal) => {
        connected = true;
        return await operation(socket, connectionSignal);
      },
      undefined,
      AbortSignal.any([signal, connectTimeout]),
    ),
  );
  signal.throwIfAborted();
  if (!connected && connectTimeout.aborted) {
    throw new BrowserUseProviderError(
      503,
      "BROWSER_USE_TIMEOUT",
      "Managed browser check timed out",
    );
  }
  if (!result.ok) {
    throw result.error;
  }
  return result.value;
}

/** The bridge owns only sessions on this bounded operation's existing socket. */
async function withBrowserUseBridgeOnSocket<T>(
  socket: BrowserUseCdpSocket,
  runtimeId: string,
  deadline: AbortSignal,
  connectionSignal: AbortSignal,
  operation: (client: OkouBrowserClient) => Promise<T>,
): Promise<T> {
  let client: OkouBrowserClient | undefined;
  const result = await settleIncludingAbort(async () => {
    client = await OkouBrowserClient.connect({
      runtimeId,
      signal: connectionSignal,
      transport: {
        request: async (method, params, sessionId) => {
          return await socket.send(method, params, deadline, {
            sessionId,
            maxResponseBytes: MAX_BROWSER_USE_RESPONSE_BYTES,
          });
        },
        onEvent: (listener: (event: CdpEvent) => void) => {
          const received = (event: MessageEvent) => {
            if (
              typeof event.data !== "string" ||
              event.data.length > MAX_BROWSER_USE_RESPONSE_BYTES
            ) {
              return;
            }
            const parsed = browserUseCdpEventSchema.safeParse(
              safeJsonParse(event.data),
            );
            if (parsed.success) {
              listener(parsed.data);
            }
          };
          socket.socket.addEventListener("message", received);
          return () => {
            socket.socket.removeEventListener("message", received);
          };
        },
      },
    });
    return await operation(client);
  });
  const released = await settleIncludingAbort(async () => {
    await client?.close();
  });
  if (!result.ok) {
    throw result.error;
  }
  if (!released.ok) {
    throw released.error;
  }
  return result.value;
}

async function withBrowserUseBridge<T>(
  connection: BrowserUseNativeConnection,
  signal: AbortSignal,
  operation: (client: OkouBrowserClient) => Promise<T>,
): Promise<T> {
  return await withBrowserUseDeadlineSocket(
    connection.cdpUrl,
    signal,
    async (socket, deadline, connectionSignal) => {
      return await withBrowserUseBridgeOnSocket(
        socket,
        connection.extension.runtimeId,
        deadline,
        connectionSignal,
        operation,
      );
    },
  );
}

function restorableBrowserUseTabUrl(url: string): boolean {
  return (
    url.length <= MAX_BROWSER_USE_TAB_URL_CHARS && httpPageUrl(url) !== null
  );
}

export interface BrowserUseWindowCandidate {
  readonly targetId: string;
  readonly primaryWindowId: number;
}

async function nativeWindowForTarget(
  socket: BrowserUseCdpSocket,
  targetId: string,
  signal: AbortSignal,
): Promise<number | null> {
  const result = await settle(
    socket.send("Browser.getWindowForTarget", { targetId }, signal),
  );
  signal.throwIfAborted();
  if (result.ok) {
    return browserUseCdpWindowSchema.parse(result.value).windowId;
  }
  if (result.error instanceof BrowserUseCdpCommandError) {
    const targets = await browserWindowTargets(socket, signal);
    signal.throwIfAborted();
    if (
      !targets.some((target) => {
        return target.targetId === targetId;
      })
    ) {
      return null;
    }
  }
  throw result.error;
}

async function browserWindowTargets(
  socket: BrowserUseCdpSocket,
  signal: AbortSignal,
  maxResponseBytes = MAX_BROWSER_USE_RESPONSE_BYTES,
) {
  return (
    await socket.call(
      browserUseCdpTargetsSchema,
      "Target.getTargets",
      {},
      signal,
      {
        maxResponseBytes,
      },
    )
  ).targetInfos;
}

async function browserUseInputWindowMatches(
  socket: BrowserUseCdpSocket,
  target: {
    readonly pageTargetId: string;
    readonly primaryWindowId: number;
  },
  signal: AbortSignal,
): Promise<boolean> {
  return (
    (await nativeWindowForTarget(socket, target.pageTargetId, signal)) ===
    target.primaryWindowId
  );
}

async function adoptInitialWindowOnSocket(
  socket: BrowserUseCdpSocket,
  deadline: AbortSignal,
): Promise<BrowserUseWindowCandidate> {
  const pages = (await browserWindowTargets(socket, deadline)).filter(
    (target) => {
      return target.type === "page";
    },
  );
  const page = pages[0];
  if (pages.length !== 1 || !page || page.url !== "about:blank") {
    throw new BrowserUseProviderError(
      502,
      "BROWSER_USE_INVALID_INITIAL_WINDOW",
      "The new Browser instance did not provide an empty initial window",
    );
  }
  const primaryWindowId = await nativeWindowForTarget(
    socket,
    page.targetId,
    deadline,
  );
  if (primaryWindowId === null) {
    throw new Error("The initial Browser window disappeared");
  }
  return { targetId: page.targetId, primaryWindowId };
}

async function createWindowOnSocket(
  socket: BrowserUseCdpSocket,
  initialDisplay: BrowserDisplaySize | undefined,
  deadline: AbortSignal,
): Promise<BrowserUseWindowCandidate> {
  const target = await socket.call(
    object({ targetId: string().min(1) }),
    "Target.createTarget",
    // Creation bounds are outer DIP. Calibrate exact contents after creation.
    {
      url: "about:blank",
      newWindow: true,
      ...(initialDisplay ? browserDisplayContents(initialDisplay, 1) : {}),
    },
    deadline,
  );
  const primaryWindowId = await nativeWindowForTarget(
    socket,
    target.targetId,
    deadline,
  );
  if (primaryWindowId === null) {
    throw new Error("The created Browser window is no longer available");
  }
  return { targetId: target.targetId, primaryWindowId };
}

async function prepareWindowDisplayOnSocket(
  socket: BrowserUseCdpSocket,
  window: BrowserUseWindowCandidate,
  display: BrowserDisplaySize,
  deadline: AbortSignal,
): Promise<void> {
  const assertTargetInWindow = async () => {
    if (
      (await nativeWindowForTarget(socket, window.targetId, deadline)) !==
      window.primaryWindowId
    ) {
      throw new Error("The Browser preparation target left its window");
    }
  };
  await assertTargetInWindow();
  // Closing this bounded socket releases its page session. A temporary
  // metrics override would reset at that point, so only observe native scale.
  const { sessionId } = await socket.call(
    browserUseCdpAttachedTargetSchema,
    "Target.attachToTarget",
    { targetId: window.targetId, flatten: true },
    deadline,
  );
  const layout = await socket.call(
    object({
      visualViewport: object({ clientWidth: number().positive() }),
      cssVisualViewport: object({
        clientWidth: number().positive(),
        zoom: number().positive().optional(),
      }),
    }),
    "Page.getLayoutMetrics",
    {},
    deadline,
    { sessionId },
  );
  const nativeDpr =
    layout.visualViewport.clientWidth /
    layout.cssVisualViewport.clientWidth /
    (layout.cssVisualViewport.zoom ?? 1);
  await assertTargetInWindow();
  await socket.send(
    "Browser.setContentsSize",
    {
      windowId: window.primaryWindowId,
      ...browserDisplayContents(display, nativeDpr),
    },
    deadline,
  );
}

async function resizeWindowOnSocket(
  socket: BrowserUseCdpSocket,
  primaryWindowId: number,
  width: number,
  height: number,
  deadline: AbortSignal,
): Promise<void> {
  await socket.send(
    "Browser.setContentsSize",
    { windowId: primaryWindowId, width, height },
    deadline,
  );
}

async function restoreTabUrlsOnSocket(
  socket: BrowserUseCdpSocket,
  connectionSignal: AbortSignal,
  args: {
    readonly runtimeId: string;
    readonly window: BrowserUseWindowCandidate;
    readonly restorable: readonly string[];
  },
  signal: AbortSignal,
): Promise<void> {
  const { runtimeId, window, restorable } = args;
  await withProviderError(
    signal,
    {
      code: "BROWSER_USE_SHARED_OPERATION_FAILED",
      message: "Managed Browser operation could not be confirmed",
      preserveProviderError: true,
    },
    async () => {
      await withBrowserUseCdpDeadline(signal, async (deadline) => {
        const stepSignal = AbortSignal.any([deadline, connectionSignal]);
        await withBrowserUseBridgeOnSocket(
          socket,
          runtimeId,
          stepSignal,
          stepSignal,
          async (client) => {
            if (!(await nativeBrowserWindow(client, window.primaryWindowId))) {
              throw new Error("The Browser restore window is unavailable");
            }
            for (const url of restorable) {
              const created = await client.call("createTab", {
                windowId: window.primaryWindowId,
                url,
                active: false,
              });
              const tab = browserUseNativeTabSchema.parse(created.value);
              if (tab.windowId !== window.primaryWindowId) {
                throw new Error(
                  "The Browser could not confirm restored tab placement",
                );
              }
            }
          },
        );
      });
    },
  );
  // The restored URLs are ready; blank-seed cleanup cannot undo that result.
  await bestEffort(
    withBrowserUseCdpDeadline(signal, async (deadline) => {
      const stepSignal = AbortSignal.any([deadline, connectionSignal]);
      if (
        (await nativeWindowForTarget(socket, window.targetId, stepSignal)) ===
        window.primaryWindowId
      ) {
        await socket.send(
          "Target.closeTarget",
          { targetId: window.targetId },
          stepSignal,
        );
      }
    }),
    signal,
  );
}

export type PreparedBrowserUseWindow =
  | { readonly kind: "ok"; readonly candidate: BrowserUseWindowCandidate }
  | {
      readonly kind: "error";
      readonly candidate?: BrowserUseWindowCandidate;
      readonly error: unknown;
    };

/**
 * Create or adopt and prepare a native window over one CDP WebSocket.
 * Creation is never retried; on failure, any known candidate is returned so
 * callers can clean up on healthy instances (e.g. caller cancellation).
 */
export async function prepareManagedBrowserUseWindow(
  args: BrowserUseNativeConnection & {
    readonly initial: boolean;
    readonly initialDisplay?: BrowserDisplaySize;
    readonly tabUrls: readonly string[];
  },
  signal: AbortSignal,
): Promise<PreparedBrowserUseWindow> {
  const restorable = restorableBrowserUseTabUrls(args.tabUrls);
  let candidate: BrowserUseWindowCandidate | undefined;
  let connected = false;
  const result = await settleIncludingAbort(
    withBrowserUseSessionSocket(
      args.cdpUrl,
      signal,
      async (socket, connectionSignal) => {
        connected = true;
        const created = args.initial
          ? await withBrowserUseCdpDeadline(signal, (deadline) => {
              return adoptInitialWindowOnSocket(
                socket,
                AbortSignal.any([deadline, connectionSignal]),
              );
            })
          : await withProviderError(
              signal,
              {
                code: "BROWSER_USE_WINDOW_CREATION_UNCERTAIN",
                message:
                  "Managed Browser window creation could not be confirmed",
                preserveProviderError: true,
                abortOnSuccess: false,
              },
              () => {
                return withBrowserUseCdpDeadline(signal, (deadline) => {
                  return createWindowOnSocket(
                    socket,
                    args.initialDisplay,
                    AbortSignal.any([deadline, connectionSignal]),
                  );
                });
              },
            );
        candidate = created;
        signal.throwIfAborted();
        if (args.initialDisplay) {
          const display = args.initialDisplay;
          await withProviderError(
            signal,
            {
              code: "BROWSER_USE_WINDOW_DISPLAY_ERROR",
              message:
                "Managed Browser provider could not prepare the window display",
            },
            () => {
              return withBrowserUseCdpDeadline(signal, (deadline) => {
                return prepareWindowDisplayOnSocket(
                  socket,
                  created,
                  display,
                  AbortSignal.any([deadline, connectionSignal]),
                );
              });
            },
          );
        } else {
          await withProviderError(
            signal,
            {
              code: "BROWSER_USE_RESIZE_ERROR",
              message: "Managed browser provider could not resize the browser",
            },
            () => {
              return withBrowserUseCdpDeadline(signal, (deadline) => {
                return resizeWindowOnSocket(
                  socket,
                  created.primaryWindowId,
                  BROWSER_SCREEN_WIDTH,
                  BROWSER_INITIAL_SCREEN_HEIGHT,
                  AbortSignal.any([deadline, connectionSignal]),
                );
              });
            },
          );
        }
        signal.throwIfAborted();
        if (restorable.length > 0) {
          await restoreTabUrlsOnSocket(
            socket,
            connectionSignal,
            {
              runtimeId: args.extension.runtimeId,
              window: created,
              restorable,
            },
            signal,
          );
          signal.throwIfAborted();
        }
        return created;
      },
    ),
  );
  if (result.ok) {
    return { kind: "ok", candidate: result.value };
  }
  const error =
    !signal.aborted &&
    !connected &&
    !args.initial &&
    !(result.error instanceof BrowserUseProviderError)
      ? new BrowserUseProviderError(
          502,
          "BROWSER_USE_WINDOW_CREATION_UNCERTAIN",
          "Managed Browser window creation could not be confirmed",
        )
      : result.error;
  return {
    kind: "error",
    ...(candidate ? { candidate } : {}),
    error,
  };
}

export async function browserUseWindowExists(
  connection: BrowserUseNativeConnection,
  primaryWindowId: number,
  signal: AbortSignal,
): Promise<boolean> {
  const checks = await browserUseWindowsExist(
    connection,
    [primaryWindowId],
    signal,
  );
  const health = checks.get(primaryWindowId);
  if (!health) {
    throw new Error("A native window health result is missing");
  }
  if (!health.ok) {
    throw health.error;
  }
  return health.value;
}

export type BrowserUseWindowHealth =
  | { readonly ok: true; readonly value: boolean; readonly observedAt: Date }
  | { readonly ok: false; readonly error: unknown };

function nativeWindowHealthFailure(
  phase: BrowserUseWindowHealthError["phase"],
  error: unknown,
): BrowserUseWindowHealth {
  if (error instanceof DOMException && error.name === "TimeoutError") {
    error = new BrowserUseProviderError(
      503,
      "BROWSER_USE_TIMEOUT",
      "Managed browser check timed out",
    );
  }
  if (
    error instanceof BrowserUseProviderError &&
    error.code === "BROWSER_USE_TIMEOUT"
  ) {
    return {
      ok: false,
      error: new BrowserUseWindowHealthTimeoutError(phase, error),
    };
  }
  return {
    ok: false,
    error:
      error instanceof BrowserUseProviderError ||
      error instanceof BrowserUseCdpCommandError
        ? error
        : new BrowserUseWindowHealthError(phase, error),
  };
}

/** One request-owned native attempt; every window retains its own actual reply. */
export async function browserUseWindowsExist(
  connection: BrowserUseNativeConnection,
  primaryWindowIds: readonly number[],
  signal: AbortSignal,
): Promise<ReadonlyMap<number, BrowserUseWindowHealth>> {
  signal.throwIfAborted();
  const checks = new Map<number, BrowserUseWindowHealth>();
  if (primaryWindowIds.length === 0) {
    return checks;
  }
  // Browser Use's HTTPS CDP gateway accepts WSS at the same URL. Native
  // window health does not need an additional /json/version round trip.
  const endpoint = new URL(browserUseCdpUrlSchema.parse(connection.cdpUrl));
  endpoint.protocol = "wss:";
  const attempt = await settleIncludingAbort(
    withBrowserUseDeadlineSocket(
      endpoint.href,
      signal,
      async (socket, deadline) => {
        await mapConcurrent(
          primaryWindowIds,
          BROWSER_USE_WINDOW_LOOKUP_CONCURRENCY,
          async (primaryWindowId) => {
            let phase: BrowserUseWindowHealthError["phase"] = "command";
            const health = await settleIncludingAbort(async () => {
              const result = await settle(
                socket.send(
                  "Browser.getWindowBounds",
                  { windowId: primaryWindowId },
                  deadline,
                ),
              );
              deadline.throwIfAborted();
              if (!result.ok) {
                if (
                  result.error instanceof BrowserUseCdpCommandError &&
                  result.error.code === -32_000 &&
                  result.error.message === "Browser window not found"
                ) {
                  return false;
                }
                throw result.error;
              }
              phase = "validation";
              browserUseCdpWindowBoundsSchema.parse(result.value);
              return true;
            });
            checks.set(
              primaryWindowId,
              health.ok
                ? { ...health, observedAt: nowDate() }
                : nativeWindowHealthFailure(phase, health.error),
            );
          },
        );
      },
    ),
  );
  signal.throwIfAborted();
  if (!attempt.ok) {
    for (const primaryWindowId of primaryWindowIds) {
      if (!checks.has(primaryWindowId)) {
        checks.set(
          primaryWindowId,
          nativeWindowHealthFailure("connection", attempt.error),
        );
      }
    }
  }
  return checks;
}

function boundedRestorableBrowserUseTabUrls(
  urls: Iterable<string>,
): readonly string[] {
  const boundedUrls: string[] = [];
  const seenUrls = new Set<string>();
  for (const url of urls) {
    if (!restorableBrowserUseTabUrl(url) || seenUrls.has(url)) {
      continue;
    }
    seenUrls.add(url);
    boundedUrls.push(url);
    if (boundedUrls.length === MAX_BROWSER_USE_TAB_URLS) {
      break;
    }
  }
  return boundedUrls;
}

function restorableBrowserUseTabUrls(
  urls: readonly string[],
): readonly string[] {
  return urls.filter((url) => {
    return url.length <= MAX_BROWSER_USE_TAB_URL_CHARS && URL.canParse(url);
  });
}

function browserUseCdpSignal(signal: AbortSignal): AbortSignal {
  return AbortSignal.any([
    signal,
    deadlineAfter(BROWSER_USE_CDP_REQUEST_TIMEOUT_MS),
  ]);
}

type BrowserUseCdpPreflightPhase =
  "discovery" | "connection" | "target" | "controls";
type BrowserUseCdpTimeoutObserver = (
  phase: BrowserUseCdpPreflightPhase,
  durationMs: number,
) => void;

async function observeBrowserUseCdpPhase<T>(
  phase: BrowserUseCdpPreflightPhase,
  signal: AbortSignal,
  observeTimeout: BrowserUseCdpTimeoutObserver | undefined,
  operation: () => Promise<T>,
): Promise<T> {
  if (!observeTimeout) {
    return await operation();
  }
  const startedAt = performance.now();
  const result = await settleIncludingAbort(operation());
  if (!result.ok) {
    if (
      signal.aborted &&
      signal.reason instanceof Error &&
      signal.reason.name === "TimeoutError"
    ) {
      observeTimeout(phase, Math.round(performance.now() - startedAt));
    }
    throw result.error;
  }
  return result.value;
}

async function withBrowserUseCdpDeadline<T>(
  signal: AbortSignal,
  operation: (cdpSignal: AbortSignal) => Promise<T>,
): Promise<T> {
  const timeoutSignal = deadlineAfter(BROWSER_USE_CDP_REQUEST_TIMEOUT_MS);
  const result = await settleIncludingAbort(
    operation(AbortSignal.any([signal, timeoutSignal])),
  );
  signal.throwIfAborted();
  if (timeoutSignal.aborted) {
    throw new BrowserUseProviderError(
      503,
      "BROWSER_USE_TIMEOUT",
      "Managed browser check timed out",
    );
  }
  if (!result.ok) {
    throw result.error;
  }
  return result.value;
}

async function withBrowserUseDeadlineSocket<T>(
  cdpUrl: string,
  signal: AbortSignal,
  operation: (
    socket: BrowserUseCdpSocket,
    deadline: AbortSignal,
    connectionSignal: AbortSignal,
  ) => Promise<T>,
  observeTimeout?: BrowserUseCdpTimeoutObserver,
): Promise<T> {
  return await withBrowserUseCdpDeadline(signal, async (deadline) => {
    return await withBrowserUseCdpSocket(
      cdpUrl,
      deadline,
      async (socket, connectionSignal) => {
        return await operation(socket, deadline, connectionSignal);
      },
      observeTimeout,
    );
  });
}

export async function listBrowserUseTabUrls(
  connection: BrowserUseNativeConnection,
  primaryWindowId: number,
  signal: AbortSignal,
): Promise<{
  readonly windowExists: boolean;
  readonly urls: readonly string[];
}> {
  return await withBrowserUseBridge(connection, signal, async (client) => {
    const window = await nativeBrowserWindow(client, primaryWindowId, {
      populate: true,
      mismatchMessage: "Browser URL inventory returned a different window",
    });
    if (!window) {
      return { windowExists: false, urls: [] };
    }
    const tabs = array(browserUseNativeTabSchema).parse(window.tabs);
    if (
      tabs.some((tab) => {
        return tab.windowId !== window.id;
      })
    ) {
      throw new Error("Browser URL inventory contains a moved tab");
    }
    if (tabs.length === 0) {
      throw new Error("Browser window has no capturable tabs");
    }
    return {
      windowExists: true,
      urls: boundedRestorableBrowserUseTabUrls(
        tabs.flatMap((tab) => {
          return tab.url === undefined ? [] : [tab.url];
        }),
      ),
    };
  });
}

async function selectBrowserScreenshotPage(
  socket: BrowserUseCdpSocket,
  pageTargets: readonly { readonly targetId: string }[],
  cdpSignal: AbortSignal,
) {
  let focusedSessionId: string | null = null;
  let fallbackSessionId: string | null = null;
  let selectedTargetId: string | null = null;
  for (const target of pageTargets) {
    const attached = await socket.call(
      browserUseCdpAttachedTargetSchema,
      "Target.attachToTarget",
      { targetId: target.targetId, flatten: true },
      cdpSignal,
    );
    fallbackSessionId = attached.sessionId;
    selectedTargetId = target.targetId;
    const focus = await socket.call(
      browserUseCdpFocusSchema,
      "Runtime.evaluate",
      { expression: "document.hasFocus()", returnByValue: true },
      cdpSignal,
      { sessionId: attached.sessionId },
    );
    if (focus.result.value === true) {
      focusedSessionId = attached.sessionId;
      break;
    }
  }

  const sessionId = focusedSessionId ?? fallbackSessionId;
  if (!sessionId || !selectedTargetId) {
    throw new Error("Browser Use CDP could not attach to a page target");
  }

  return { sessionId, selectedTargetId };
}

export async function captureBrowserUseScreenshot(
  cdpUrl: string,
  primaryWindowId: number,
  signal: AbortSignal,
): Promise<Buffer> {
  const cdpSignal = browserUseCdpSignal(signal);
  return await withBrowserUseCdpSocket(cdpUrl, cdpSignal, async (socket) => {
    let pageTargets = (
      await browserWindowTargets(
        socket,
        cdpSignal,
        MAX_BROWSER_USE_CDP_RESPONSE_BYTES,
      )
    ).filter((target) => {
      return target.type === "page";
    });
    const windowIds = await mapConcurrent(
      pageTargets,
      BROWSER_USE_WINDOW_LOOKUP_CONCURRENCY,
      async (target) => {
        return await nativeWindowForTarget(socket, target.targetId, cdpSignal);
      },
    );
    cdpSignal.throwIfAborted();
    pageTargets = pageTargets.filter((_target, index) => {
      return windowIds[index] === primaryWindowId;
    });
    if (pageTargets.length === 0) {
      throw new Error("Browser Use CDP returned no page target");
    }

    const { sessionId, selectedTargetId } = await selectBrowserScreenshotPage(
      socket,
      pageTargets,
      cdpSignal,
    );
    const layout = await socket.call(
      browserUseCdpLayoutMetricsSchema,
      "Page.getLayoutMetrics",
      {},
      cdpSignal,
      { sessionId },
    );
    const viewport = layout.cssVisualViewport;
    const assertPageInWindow = async () => {
      if (
        !(await browserUseInputWindowMatches(
          socket,
          { pageTargetId: selectedTargetId, primaryWindowId },
          cdpSignal,
        ))
      ) {
        throw new Error("The Browser screenshot page moved to another window");
      }
    };
    await assertPageInWindow();
    const screenshot = await socket.call(
      browserUseCdpScreenshotSchema,
      "Page.captureScreenshot",
      {
        format: "webp",
        quality: BROWSER_USE_SCREENSHOT_QUALITY,
        fromSurface: true,
        captureBeyondViewport: false,
        clip: {
          x: viewport.pageX,
          y: viewport.pageY,
          width: viewport.clientWidth,
          height: viewport.clientHeight,
          scale: BROWSER_USE_SCREENSHOT_WIDTH / viewport.clientWidth,
        },
      },
      cdpSignal,
      {
        sessionId,
        maxResponseBytes: MAX_BROWSER_USE_SCREENSHOT_RESPONSE_BYTES,
      },
    );
    await assertPageInWindow();
    return Buffer.from(screenshot.data, "base64");
  });
}

interface AttachedBrowserUsePage {
  readonly targetId: string;
  readonly sessionId: string;
  readonly url: string;
}

function httpPageUrl(value: string): URL | null {
  if (!URL.canParse(value)) {
    return null;
  }
  const url = new URL(value);
  return url.protocol === "http:" || url.protocol === "https:" ? url : null;
}

export interface BrowserUseSelectOption {
  readonly index: number;
  readonly label: string;
  readonly value: string;
  readonly disabled: boolean;
  readonly selected: boolean;
  readonly empty: boolean;
}

export interface BrowserUseControlInspection {
  readonly tagName: string;
  readonly inputType: string;
  readonly connected: boolean;
  readonly mainDocument: boolean;
  readonly writable: boolean;
  readonly siteRequired: boolean;
  readonly multiple: boolean;
  readonly checked?: boolean;
  readonly rangeValue?: string;
  readonly rangeStepBase?: string;
  readonly colorValue?: string;
  readonly colorMode?: "opaque-srgb";
  readonly accept?: string;
  readonly files?: readonly {
    readonly name: string;
    readonly size: number;
    readonly type: string;
  }[];
  readonly fileSetFingerprint?: string;
  readonly radioGroupFingerprint?: string;
  readonly radioOptions?: readonly {
    readonly index: number;
    readonly label: string;
    readonly disabled: boolean;
    readonly selected: boolean;
  }[];
  readonly minLength?: number;
  readonly maxLength?: number;
  readonly pattern?: string;
  readonly min?: string;
  readonly max?: string;
  readonly step?: string;
  readonly options?: readonly BrowserUseSelectOption[];
  readonly optionSetFingerprint?: string;
}

const numericConstraintRegex = /^-?(?:\d+(?:\.\d+)?|\.\d+)(?:[eE][+-]?\d+)?$/u;
const opaqueColorRegex = /^#[0-9a-f]{6}$/u;

function isNumericConstraint(value: unknown): value is string {
  return (
    typeof value === "string" &&
    value.length <= BROWSER_USER_ACTION_MAX_NUMBER_CONSTRAINT_LENGTH &&
    numericConstraintRegex.test(value) &&
    Number.isFinite(Number(value))
  );
}

const observedFileSchema = object({
  name: string().min(1).max(BROWSER_USER_ACTION_MAX_FILE_NAME_LENGTH),
  type: string().max(BROWSER_USER_ACTION_MAX_FILE_TYPE_LENGTH),
  size: number().int().min(0).max(BROWSER_USER_ACTION_MAX_OBSERVED_FILE_BYTES),
});

const selectOptionSchema = object({
  index: number().int().min(0),
  label: string().max(BROWSER_USER_ACTION_MAX_OPTION_LABEL_LENGTH),
  value: string().max(BROWSER_USER_ACTION_MAX_OPTION_VALUE_LENGTH),
  disabled: boolean(),
  selected: boolean(),
  empty: boolean(),
});

const controlInspectionBaseSchema = object({
  tagName: string().max(64),
  inputType: string().max(64),
  connected: boolean(),
  mainDocument: boolean(),
  writable: boolean(),
  siteRequired: boolean(),
  multiple: boolean(),
  checked: boolean().optional(),
  minLength: number().int().min(0).max(4096).optional(),
  maxLength: number().int().min(0).max(4096).optional(),
  pattern: string().max(512).optional(),
  min: string()
    .max(BROWSER_USER_ACTION_MAX_NUMBER_CONSTRAINT_LENGTH)
    .optional(),
  max: string()
    .max(BROWSER_USER_ACTION_MAX_NUMBER_CONSTRAINT_LENGTH)
    .optional(),
  step: string()
    .max(BROWSER_USER_ACTION_MAX_NUMBER_CONSTRAINT_LENGTH)
    .optional(),
});

function hasValidRangeStepBase(
  stepBase: string | undefined,
  base: Pick<BrowserUseControlInspection, "min" | "step">,
): boolean {
  if (stepBase === undefined) {
    return true;
  }
  return (
    base.min === undefined &&
    base.step !== "any" &&
    isNumericConstraint(stepBase) &&
    Math.abs(Number(stepBase)) <= 1e9
  );
}

function safeRangeInspection(
  value: unknown,
  base: Pick<BrowserUseControlInspection, "min" | "max" | "step">,
): { readonly rangeValue: string; readonly rangeStepBase?: string } | null {
  const { min, max, step } = base;
  const range = object({
    rangeValue: string(),
    rangeStepBase: string().optional(),
  }).safeParse(value);
  if (!range.success || !isNumericConstraint(range.data.rangeValue)) {
    return null;
  }
  // Chromium clamps a range to its minimum when min exceeds max (including
  // default bounds). This is a valid single-position control, not corruption.
  const validBounds =
    (min === undefined || isNumericConstraint(min)) &&
    (max === undefined || isNumericConstraint(max)) &&
    (step === undefined ||
      step === "any" ||
      (isNumericConstraint(step) && Number(step) > 0)) &&
    Math.abs(min === undefined ? 0 : Number(min)) <= 1e9 &&
    Math.abs(max === undefined ? 100 : Number(max)) <= 1e9;
  if (!validBounds || !hasValidRangeStepBase(range.data.rangeStepBase, base)) {
    return null;
  }
  return range.data.rangeStepBase === undefined
    ? { rangeValue: range.data.rangeValue }
    : {
        rangeValue: range.data.rangeValue,
        rangeStepBase: range.data.rangeStepBase,
      };
}

function safeSelectInspection(
  value: unknown,
  base: Pick<
    BrowserUseControlInspection,
    "inputType" | "siteRequired" | "writable"
  >,
):
  | {
      readonly ok: true;
      readonly fields?: Partial<BrowserUseControlInspection>;
    }
  | { readonly ok: false } {
  const select = object({
    options: array(selectOptionSchema).max(BROWSER_USER_ACTION_MAX_OPTIONS),
  }).safeParse(value);
  const validOptions =
    select.success &&
    select.data.options.every((option, index) => {
      return option.index === index && option.empty === (option.value === "");
    });
  if (!validOptions) {
    return base.writable ? { ok: false } : { ok: true };
  }
  return {
    ok: true,
    fields: {
      options: select.data.options,
      optionSetFingerprint: sha256Hex(
        JSON.stringify({
          mode: base.inputType,
          required: base.siteRequired,
          options: select.data.options,
        }),
      ),
    },
  };
}

function safeControlInspection(
  value: unknown,
): BrowserUseControlInspection | null {
  const parsed = controlInspectionBaseSchema.safeParse(value);
  if (!parsed.success) {
    return null;
  }
  const base = parsed.data;
  const { tagName, inputType, writable, siteRequired, multiple } = base;
  if (inputType === "checkbox" && base.checked === undefined) {
    return null;
  }
  const extra: Partial<BrowserUseControlInspection> = {};
  if (inputType === "range" && writable) {
    const range = safeRangeInspection(value, base);
    if (!range) {
      return null;
    }
    Object.assign(extra, range);
  }
  if (inputType === "color" && writable) {
    const color = object({
      colorMode: literal("opaque-srgb"),
      colorValue: string().regex(opaqueColorRegex),
    }).safeParse(value);
    if (!color.success) {
      return null;
    }
    Object.assign(extra, color.data);
  }
  if (inputType === "file" && writable) {
    const file = object({
      accept: string().max(BROWSER_USER_ACTION_MAX_ACCEPT_LENGTH),
      files: array(observedFileSchema).max(BROWSER_USER_ACTION_MAX_FILES),
    }).safeParse(value);
    if (!file.success) {
      return null;
    }
    Object.assign(extra, file.data, {
      fileSetFingerprint: sha256Hex(
        JSON.stringify({
          accept: file.data.accept,
          multiple,
          required: siteRequired,
          files: file.data.files,
        }),
      ),
    });
  }
  if (tagName === "SELECT") {
    const select = safeSelectInspection(value, base);
    if (!select.ok) {
      return null;
    }
    Object.assign(extra, select.fields);
  }
  return { ...base, ...extra };
}

// A successful per-node readback alone cannot detect a reversed group.
const browserUseFieldOrder = `const follows = (previous, control) =>
  previous.getRootNode() === document && previous.form === control.form &&
  (previous.compareDocumentPosition(control) & Node.DOCUMENT_POSITION_FOLLOWING) !== 0;`;

function browserUseControlInspectionFunction(): string {
  return `function (continuations, ...otherControls) {
    const controls = [this, ...otherControls];
    ${browserUseFieldOrder}
    const supportedInputTypes = new Set([
      "text", "password", "email", "tel", "url", "search", "number", "range", "color",
      "date", "time", "datetime-local", "month", "week", "checkbox", "radio", "file"
    ]);
    const dateTimeTypes = new Set(["date", "time", "datetime-local", "month", "week"]);
    return controls.map((control, index) => {
      const input = control instanceof HTMLInputElement;
      const textarea = control instanceof HTMLTextAreaElement;
      const select = control instanceof HTMLSelectElement;
      const options = select ? [...control.options] : [];
      const boundedOptions = !select || (options.length > 0 && options.length <= ${BROWSER_USER_ACTION_MAX_OPTIONS} &&
        options.every((option) => option.label.length <= ${BROWSER_USER_ACTION_MAX_OPTION_LABEL_LENGTH} &&
          option.value.length <= ${BROWSER_USER_ACTION_MAX_OPTION_VALUE_LENGTH}));
      const supported = (textarea || select || (input && supportedInputTypes.has(control.type))) &&
        (!continuations[index] || follows(controls[index - 1], control));
      const mainDocument = control.ownerDocument === document && control.getRootNode() === document;
      const textual = supported && (textarea || !["number", "range", "color", "date", "time", "datetime-local", "month", "week", "checkbox", "radio", "file"].includes(control.type));
      const range = input && control.type === "range";
      const color = input && control.type === "color";
      // Shadow-root controls share ownerDocument with the page but are outside this supported subset.
      const boundedColor = !color || (control.getRootNode() === document &&
        !control.hasAttribute("alpha") && !control.hasAttribute("colorspace") &&
        /^#[0-9a-f]{6}$/.test(control.value));
      const constrained = input && (control.type === "number" || range || dateTimeTypes.has(control.type));
      const file = input && control.type === "file";
      const boundedFiles = !file || (!control.webkitdirectory &&
        control.accept.length <= ${BROWSER_USER_ACTION_MAX_ACCEPT_LENGTH} &&
        control.files.length <= ${BROWSER_USER_ACTION_MAX_FILES} &&
        [...control.files].every((item) => item.name.length > 0 &&
          item.name.length <= ${BROWSER_USER_ACTION_MAX_FILE_NAME_LENGTH} &&
          item.type.length <= ${BROWSER_USER_ACTION_MAX_FILE_TYPE_LENGTH} &&
          Number.isSafeInteger(item.size) && item.size <= ${BROWSER_USER_ACTION_MAX_OBSERVED_FILE_BYTES}));
      const boundedNumberConstraints = !constrained ||
        [control.min, control.max, control.step].every((value) =>
          value.length <= ${BROWSER_USER_ACTION_MAX_NUMBER_CONSTRAINT_LENGTH});
      const numeric = (value) => /${numericConstraintRegex.source}/u.test(value) && Number.isFinite(Number(value));
      const rangeMin = range && control.min !== "" ? Number(control.min) : 0;
      const rangeMax = range && control.max !== "" ? Number(control.max) : 100;
      const rawRangeStepBase = range && !control.min && control.step !== "any"
        ? (control.getAttribute("value") ?? "") : "";
      const rangeStepBase = rawRangeStepBase && numeric(rawRangeStepBase)
        ? rawRangeStepBase : undefined;
      const boundedRange = !range || (boundedNumberConstraints &&
        (!control.min || numeric(control.min)) && (!control.max || numeric(control.max)) &&
        (!control.step || control.step === "any" || (numeric(control.step) && Number(control.step) > 0)) &&
        Math.abs(rangeMin) <= 1e9 && Math.abs(rangeMax) <= 1e9 &&
        (!rangeStepBase || (rangeStepBase.length <= ${BROWSER_USER_ACTION_MAX_NUMBER_CONSTRAINT_LENGTH} && Math.abs(Number(rangeStepBase)) <= 1e9)) &&
        control.value.length > 0 && control.value.length <= ${BROWSER_USER_ACTION_MAX_NUMBER_CONSTRAINT_LENGTH} &&
        numeric(control.value));
      return {
        tagName: typeof control.tagName === "string" ? control.tagName : "",
        inputType: input ? control.type : textarea ? "textarea" : select ? (control.multiple ? "select-multiple" : "select-one") : "",
        connected: control.isConnected === true,
        mainDocument,
        writable: mainDocument && supported && boundedFiles && boundedNumberConstraints && boundedRange && boundedColor && boundedOptions && !control.readOnly && !control.matches(":disabled") && !(input && control.type === "checkbox" && control.indeterminate),
        siteRequired: supported && control.required === true,
        ...(input && control.type === "checkbox" ? { checked: control.checked } : {}),
        ...(range && boundedRange ? { rangeValue: control.value, ...(rangeStepBase === undefined ? {} : { rangeStepBase }) } : {}),
        ...(color && boundedColor ? { colorValue: control.value, colorMode: "opaque-srgb" } : {}),
        multiple: select ? control.multiple : input && (control.type === "email" || file) && control.multiple === true,
        ...(file && boundedFiles ? { accept: control.accept, files: [...control.files].map((item) => ({
          name: item.name, size: item.size, type: item.type,
        })) } : {}),
        ...(select && boundedOptions ? { options: options.map((option, index) => ({
          index, label: option.label, value: option.value,
          disabled: option.disabled || (option.parentElement instanceof HTMLOptGroupElement && option.parentElement.disabled),
          selected: option.selected, empty: option.value === "",
        })) } : {}),
        ...(textual && control.minLength >= 0 && control.minLength <= 4096
          ? { minLength: control.minLength } : {}),
        ...(textual && control.maxLength >= 0 && control.maxLength <= 4096
          ? { maxLength: control.maxLength } : {}),
        ...(textual && input && control.pattern && control.pattern.length <= 512
          ? { pattern: control.pattern } : {}),
        ...(constrained && boundedNumberConstraints && control.min
          ? { min: control.min } : {}),
        ...(constrained && boundedNumberConstraints && control.max
          ? { max: control.max } : {}),
        ...(constrained && boundedNumberConstraints && control.step
          ? { step: control.step } : {}),
      };
    });
  }`;
}

function safeControlInspections(
  value: unknown,
  expectedLength: number,
): readonly NonNullable<ReturnType<typeof safeControlInspection>>[] | null {
  if (!Array.isArray(value) || value.length !== expectedLength) {
    return null;
  }
  const inspections: NonNullable<ReturnType<typeof safeControlInspection>>[] =
    [];
  for (const item of value) {
    const inspection = safeControlInspection(item);
    if (!inspection) {
      return null;
    }
    inspections.push(inspection);
  }
  return inspections;
}

async function inspectBrowserUseControls(
  socket: BrowserUseCdpSocket,
  sessionId: string,
  objectIds: readonly string[],
  continuations: readonly boolean[],
  signal: AbortSignal,
): Promise<readonly BrowserUseControlInspection[]> {
  const [firstObjectId, ...otherObjectIds] = objectIds;
  if (!firstObjectId) {
    return [];
  }
  const value = await socket.callValue(
    {
      objectId: firstObjectId,
      functionDeclaration: browserUseControlInspectionFunction(),
      arguments: [
        { value: continuations },
        ...otherObjectIds.map((objectId) => {
          return { objectId };
        }),
      ],
      sessionId,
    },
    signal,
  );
  const inspections = safeControlInspections(value, objectIds.length);
  if (!inspections) {
    throw new Error("Browser Use CDP control inspection failed");
  }
  return inspections;
}

interface BrowserUseRadioGroup {
  readonly name: string;
  readonly formOwnerObjectId: string | null;
  readonly memberNodeIds: readonly number[];
  readonly memberObjectIds: readonly string[];
  readonly options: readonly {
    readonly index: number;
    readonly label: string;
    readonly value: string;
    readonly disabled: boolean;
    readonly selected: boolean;
    readonly required: boolean;
  }[];
  readonly fingerprint: string;
  readonly siteRequired: boolean;
  readonly selectedIndex: number;
}

const browserUseRadioOptionSchema = object({
  label: string().min(1).max(BROWSER_USER_ACTION_MAX_OPTION_LABEL_LENGTH),
  value: string().max(BROWSER_USER_ACTION_MAX_OPTION_VALUE_LENGTH),
  disabled: boolean(),
  selected: boolean(),
  required: boolean(),
  writable: boolean(),
}).strict();

async function readBrowserUseRadioMembers(
  socket: BrowserUseCdpSocket,
  args: {
    readonly sessionId: string;
    readonly arrayObjectId: string;
    readonly anchorObjectId: string;
    readonly formOwnerObjectId: string | null;
    readonly memberObjectIds: readonly string[];
  },
  signal: AbortSignal,
): Promise<{
  readonly name: string;
  readonly options: readonly zInfer<typeof browserUseRadioOptionSchema>[];
  readonly memberNodeIds: readonly number[];
} | null> {
  const { sessionId, arrayObjectId, anchorObjectId, memberObjectIds } = args;
  const value = await socket.callValue(
    {
      objectId: arrayObjectId,
      sessionId,
      functionDeclaration: `function(anchor, owner) {
        if (!Array.isArray(this) || !(anchor instanceof HTMLInputElement) ||
            anchor.type !== "radio" || anchor.getRootNode() !== document || !anchor.name ||
            anchor.form !== owner ||
            !this.includes(anchor)) return null;
        const members = [...document.querySelectorAll("input")].filter((node) =>
          node.type === "radio" && node.getRootNode() === document &&
          node.name === anchor.name && node.form === anchor.form);
        if (members.length !== this.length || members.some((node, i) => node !== this[i])) return null;
        const options = members.map((node) => ({
          label: (node.getAttribute("aria-label") || [...(node.labels || [])].map((label) => label.textContent || "").join(" ")).trim(),
          value: node.value, disabled: node.matches(":disabled"), selected: node.checked,
          required: node.required, writable: !node.readOnly,
        }));
        return options.filter((option) => option.selected).length <= 1
          ? { name: anchor.name, options } : null;
      }`,
      arguments: [
        { objectId: anchorObjectId },
        args.formOwnerObjectId
          ? { objectId: args.formOwnerObjectId }
          : { value: null },
      ],
    },
    signal,
  );
  const parsed = object({
    name: string().min(1).max(128),
    options: array(browserUseRadioOptionSchema).length(memberObjectIds.length),
  }).safeParse(value);
  if (
    !parsed.success ||
    parsed.data.options.some((option) => {
      return !option.writable;
    })
  ) {
    return null;
  }
  const memberNodeIds: number[] = [];
  for (const objectId of memberObjectIds) {
    const backendNodeId = await socket.describeNode(
      { objectId, sessionId, nodeName: "INPUT" },
      signal,
    );
    if (backendNodeId === null) {
      return null;
    }
    memberNodeIds.push(backendNodeId);
  }
  return {
    name: parsed.data.name,
    options: parsed.data.options,
    memberNodeIds,
  };
}

async function readBrowserUseRadioGroupHandles(
  socket: BrowserUseCdpSocket,
  sessionId: string,
  arrayObjectId: string,
  signal: AbortSignal,
): Promise<{
  readonly memberObjectIds: readonly string[];
  readonly formOwnerObjectId: string | null;
  readonly formOwnerNodeId: number | null;
} | null> {
  const properties = await socket.call(
    object({
      result: array(
        object({
          name: string(),
          value: object({
            objectId: string().min(1).optional(),
            subtype: string().optional(),
            value: zUnknown().optional(),
          }).optional(),
        }).passthrough(),
      ),
    }),
    "Runtime.getProperties",
    { objectId: arrayObjectId, ownProperties: true },
    signal,
    { sessionId },
  );
  const indexed = properties.result
    .filter((property) => {
      return /^(0|[1-9][0-9]*)$/u.test(property.name);
    })
    .sort((left, right) => {
      return Number(left.name) - Number(right.name);
    });
  if (
    indexed.length < 1 ||
    indexed.length > BROWSER_USER_ACTION_MAX_RADIO_MEMBERS ||
    indexed.some((property, index) => {
      return Number(property.name) !== index || !property.value?.objectId;
    })
  ) {
    return null;
  }
  const formOwner = properties.result.find((property) => {
    return property.name === "formOwner";
  })?.value;
  if (
    !formOwner ||
    (!formOwner.objectId &&
      (formOwner.subtype !== "null" || formOwner.value !== null))
  ) {
    return null;
  }
  const formOwnerObjectId = formOwner.objectId ?? null;
  let formOwnerNodeId: number | null = null;
  if (formOwnerObjectId) {
    formOwnerNodeId = await socket.describeNode(
      { objectId: formOwnerObjectId, sessionId, nodeName: "FORM" },
      signal,
    );
    if (formOwnerNodeId === null) {
      return null;
    }
  }
  return {
    memberObjectIds: indexed.map((property) => {
      return property.value?.objectId ?? "";
    }),
    formOwnerObjectId,
    formOwnerNodeId,
  };
}

/** Discover actual same-form/name radios without trusting their possibly duplicate values. */
async function inspectBrowserUseRadioGroup(
  socket: BrowserUseCdpSocket,
  sessionId: string,
  anchorObjectId: string,
  signal: AbortSignal,
): Promise<BrowserUseRadioGroup | null> {
  const arrayResult = await socket.call(
    object({ result: object({ objectId: string().min(1).optional() }) }),
    "Runtime.callFunctionOn",
    {
      objectId: anchorObjectId,
      functionDeclaration: `function(limit) {
        if (!(this instanceof HTMLInputElement) || this.type !== "radio" ||
            this.getRootNode() !== document || !this.name || this.name.length > 128) return null;
        const members = [...document.querySelectorAll("input")].filter((node) =>
          node.type === "radio" && node.getRootNode() === document &&
          node.name === this.name && node.form === this.form);
        if (members.length < 1 || members.length > limit) return null;
        Object.defineProperty(members, "formOwner", { value: this.form });
        return members;
      }`,
      arguments: [{ value: BROWSER_USER_ACTION_MAX_RADIO_MEMBERS }],
      returnByValue: false,
    },
    signal,
    { sessionId },
  );
  const arrayObjectId = arrayResult.result.objectId;
  if (!arrayObjectId) {
    return null;
  }
  const handles = await readBrowserUseRadioGroupHandles(
    socket,
    sessionId,
    arrayObjectId,
    signal,
  );
  if (!handles) {
    return null;
  }
  const { memberObjectIds, formOwnerObjectId, formOwnerNodeId } = handles;
  const observed = await readBrowserUseRadioMembers(
    socket,
    {
      sessionId,
      arrayObjectId,
      anchorObjectId,
      formOwnerObjectId,
      memberObjectIds,
    },
    signal,
  );
  if (
    !observed ||
    new Set(observed.memberNodeIds).size !== observed.memberNodeIds.length
  ) {
    return null;
  }
  const { name, options, memberNodeIds } = observed;
  const siteRequired = options.some((option) => {
    return option.required;
  });
  return {
    name,
    formOwnerObjectId,
    memberNodeIds,
    memberObjectIds,
    siteRequired,
    fingerprint: sha256Hex(
      JSON.stringify({
        name,
        formOwnerNodeId,
        memberNodeIds,
        siteRequired,
        options: options.map(({ label, value, disabled }) => {
          return { label, value, disabled };
        }),
      }),
    ),
    selectedIndex: options.findIndex((option) => {
      return option.selected;
    }),
    options: options.map(({ writable: _writable, ...option }, index) => {
      return { index, ...option };
    }),
  };
}

async function openBrowserUsePage(
  socket: BrowserUseCdpSocket,
  target: {
    readonly pageTargetId: string;
    readonly primaryWindowId: number;
  },
  signal: AbortSignal,
): Promise<
  | { readonly kind: "page_target_not_found" | "unsupported_page" }
  | {
      readonly kind: "ok";
      readonly page: AttachedBrowserUsePage;
      readonly frameId: string;
      readonly loaderId: string;
      readonly pageUrl: URL;
    }
> {
  if (!(await browserUseInputWindowMatches(socket, target, signal))) {
    return { kind: "page_target_not_found" };
  }
  const pageTarget = (
    await browserWindowTargets(
      socket,
      signal,
      MAX_BROWSER_USE_CDP_RESPONSE_BYTES,
    )
  ).find((candidate) => {
    return (
      candidate.type === "page" && candidate.targetId === target.pageTargetId
    );
  });
  if (!pageTarget) {
    return { kind: "page_target_not_found" };
  }
  const { sessionId } = await socket.call(
    browserUseCdpAttachedTargetSchema,
    "Target.attachToTarget",
    { targetId: pageTarget.targetId, flatten: true },
    signal,
  );
  const { frame } = (
    await socket.call(
      browserUseCdpFrameTreeSchema,
      "Page.getFrameTree",
      {},
      signal,
      { sessionId },
    )
  ).frameTree;
  const pageUrl = httpPageUrl(frame.url);
  if (!pageUrl) {
    return { kind: "unsupported_page" };
  }
  return {
    kind: "ok",
    page: { ...pageTarget, sessionId },
    frameId: frame.id,
    loaderId: frame.loaderId,
    pageUrl,
  };
}

function isWritableControl(inspection: BrowserUseControlInspection): boolean {
  return inspection.connected && inspection.mainDocument && inspection.writable;
}

function isSupportedControlTag(
  tagName: string,
): tagName is "INPUT" | "TEXTAREA" | "SELECT" {
  return tagName === "INPUT" || tagName === "TEXTAREA" || tagName === "SELECT";
}

interface BrowserUseInputNode {
  readonly backendNodeId: number;
  readonly continuesField?: boolean;
}

async function resolveAndInspectControls(
  socket: BrowserUseCdpSocket,
  sessionId: string,
  nodes: readonly BrowserUseInputNode[],
  signal: AbortSignal,
): Promise<
  | { readonly ok: false; readonly missingPosition: number }
  | {
      readonly ok: true;
      readonly objectIds: readonly string[];
      readonly inspections: readonly BrowserUseControlInspection[];
    }
> {
  const objectIds: string[] = [];
  for (const [index, { backendNodeId }] of nodes.entries()) {
    const objectId = await socket.resolveNode(
      { sessionId, backendNodeId },
      signal,
    );
    if (!objectId) {
      return { ok: false, missingPosition: index + 1 };
    }
    objectIds.push(objectId);
  }
  const inspections = await inspectBrowserUseControls(
    socket,
    sessionId,
    objectIds,
    nodes.map((node) => {
      return node.continuesField === true;
    }),
    signal,
  );
  return { ok: true, objectIds, inspections };
}

interface BrowserUseCreationTarget {
  readonly pageTargetId: string;
  readonly primaryWindowId: number;
  readonly nodes: readonly BrowserUseInputNode[];
}

async function validateBrowserUseUserActionOnSocket(
  socket: BrowserUseCdpSocket,
  target: BrowserUseCreationTarget,
  signal: AbortSignal,
): Promise<BrowserUseUserActionValidation> {
  const opened = await openBrowserUsePage(socket, target, signal);
  if (opened.kind !== "ok") {
    throw new BrowserUseUserActionValidationError(opened.kind);
  }
  const resolved = await resolveAndInspectControls(
    socket,
    opened.page.sessionId,
    target.nodes,
    signal,
  );
  if (!resolved.ok) {
    throw new BrowserUseUserActionValidationError(
      "backend_node_not_found",
      resolved.missingPosition,
    );
  }
  const { objectIds, inspections } = resolved;
  const unsupportedPosition = inspections.findIndex((inspection) => {
    return (
      !isWritableControl(inspection) ||
      !isSupportedControlTag(inspection.tagName)
    );
  });
  if (unsupportedPosition !== -1) {
    throw new BrowserUseUserActionValidationError(
      "unsupported_control",
      unsupportedPosition + 1,
    );
  }
  const fields: BrowserUseUserActionTarget[] = [];
  const allIdentities: number[] = [];
  for (const [index, { backendNodeId }] of target.nodes.entries()) {
    const objectId = objectIds[index];
    const inspection = inspections[index];
    if (
      !objectId ||
      !inspection ||
      !isSupportedControlTag(inspection.tagName)
    ) {
      throw new BrowserUseUserActionValidationError(
        "unsupported_control",
        index + 1,
      );
    }
    let radioMemberNodeIds: readonly number[] | undefined;
    if (inspection.inputType === "radio") {
      const group = await inspectBrowserUseRadioGroup(
        socket,
        opened.page.sessionId,
        objectId,
        signal,
      );
      if (!group || !group.memberNodeIds.includes(backendNodeId)) {
        throw new BrowserUseUserActionValidationError(
          "unsupported_control",
          index + 1,
        );
      }
      radioMemberNodeIds = group.memberNodeIds;
    }
    allIdentities.push(...(radioMemberNodeIds ?? [backendNodeId]));
    fields.push({
      backendNodeId,
      ...(radioMemberNodeIds ? { radioMemberNodeIds } : {}),
      fingerprint: {
        tagName: inspection.tagName,
        inputType: inspection.inputType,
      },
    });
  }
  if (new Set(allIdentities).size !== allIdentities.length) {
    throw new BrowserUseUserActionValidationError("unsupported_control");
  }
  if (!(await browserUseInputWindowMatches(socket, target, signal))) {
    throw new BrowserUseUserActionValidationError("page_target_not_found");
  }
  return {
    pageTargetId: opened.page.targetId,
    documentLoaderId: opened.loaderId,
    pageUrl: opened.pageUrl.toString(),
    siteOrigin: opened.pageUrl.origin,
    fields,
  };
}

/**
 * Validate CLI-resolved creation targets without querying or rediscovering
 * controls. The returned fingerprints are derived from the current document.
 */
export async function validateBrowserUseUserAction(
  cdpUrl: string,
  target: BrowserUseCreationTarget,
  signal: AbortSignal,
): Promise<BrowserUseUserActionValidation> {
  return await withBrowserUseDeadlineSocket(
    cdpUrl,
    signal,
    async (socket, cdpSignal) => {
      return await validateBrowserUseUserActionOnSocket(
        socket,
        target,
        cdpSignal,
      );
    },
  );
}

export interface BrowserUseUserActionApplyField extends BrowserUseInputNode {
  readonly fingerprint: BrowserUseUserActionFingerprint;
  readonly radioMemberNodeIds?: readonly number[];
  readonly required?: boolean;
  readonly value?: string;
  readonly rangeChoice?: {
    readonly observedValue: string;
    readonly observedMin?: string;
    readonly observedMax?: string;
    readonly observedStep?: string;
    readonly value: string;
  };
  readonly colorChoice?: {
    readonly observedColor: string;
    readonly value: string;
  };
  readonly checkbox?: {
    readonly checked: boolean;
    readonly observedChecked: boolean;
  };
  readonly radioChoice?: {
    readonly memberIndex: number;
    readonly observedSelectedIndex: number;
    readonly groupFingerprint: string;
  };
  readonly selection?: {
    readonly optionIndexes: readonly number[];
    readonly optionSetFingerprint: string;
  };
  readonly fileChoice?: {
    readonly observedFingerprint: string;
    readonly operation: "keep" | "replace" | "clear";
    readonly files: readonly {
      readonly name: string;
      readonly type: string;
      readonly size: number;
      readonly contentBase64: string;
    }[];
  };
}

export interface BrowserUseUserActionExactTarget {
  readonly primaryWindowId: number;
  readonly pageTargetId: string;
  readonly documentLoaderId: string;
  readonly pageUrlHash: string;
  readonly fields: readonly BrowserUseUserActionApplyField[];
}

function isMissingBrowserUseNode(error: unknown): boolean {
  return (
    error instanceof BrowserUseCdpCommandError &&
    /^(?:No node with given id found|Could not find node with given id|Node with given id does not belong to the document)/iu.test(
      error.message,
    )
  );
}

interface ResolvedBrowserUseUserActionField extends Pick<
  BrowserUseUserActionApplyField,
  | "continuesField"
  | "required"
  | "value"
  | "rangeChoice"
  | "colorChoice"
  | "radioChoice"
  | "checkbox"
  | "selection"
> {
  readonly objectId: string;
  readonly radio?: BrowserUseRadioGroup;
  readonly inspection: BrowserUseControlInspection;
}

async function openBrowserUseApplyPage(
  socket: BrowserUseCdpSocket,
  target: BrowserUseUserActionExactTarget,
  signal: AbortSignal,
): Promise<(AttachedBrowserUsePage & { readonly frameId: string }) | null> {
  const opened = await openBrowserUsePage(socket, target, signal);
  if (
    opened.kind !== "ok" ||
    opened.loaderId !== target.documentLoaderId ||
    sha256Hex(opened.pageUrl.toString()) !== target.pageUrlHash
  ) {
    return null;
  }
  return { ...opened.page, frameId: opened.frameId };
}

function browserUseApplyChoiceMatches(
  field: BrowserUseUserActionApplyField,
  inspection: BrowserUseControlInspection,
  radio: BrowserUseRadioGroup | null | undefined,
): boolean {
  return (
    (field.checkbox === undefined ||
      inspection.checked === field.checkbox.observedChecked) &&
    (field.rangeChoice === undefined ||
      (inspection.rangeValue === field.rangeChoice.observedValue &&
        inspection.min === field.rangeChoice.observedMin &&
        inspection.max === field.rangeChoice.observedMax &&
        inspection.step === field.rangeChoice.observedStep)) &&
    (field.colorChoice === undefined ||
      (inspection.colorMode === "opaque-srgb" &&
        inspection.colorValue === field.colorChoice.observedColor)) &&
    (field.radioChoice === undefined ||
      (radio !== null &&
        radio !== undefined &&
        field.radioChoice.groupFingerprint === radio.fingerprint &&
        field.radioChoice.observedSelectedIndex === radio.selectedIndex)) &&
    (field.selection === undefined ||
      inspection.optionSetFingerprint === field.selection.optionSetFingerprint)
  );
}

function resolveBrowserUseApplyField(
  field: BrowserUseUserActionApplyField,
  original: BrowserUseControlInspection | undefined,
  radio: BrowserUseRadioGroup | null | undefined,
  objectId: string | undefined,
): ResolvedBrowserUseUserActionField | null {
  const inspection =
    original && radio
      ? {
          ...original,
          siteRequired: radio.siteRequired,
          radioGroupFingerprint: radio.fingerprint,
          radioOptions: radio.options.map(
            ({ index, label, disabled, selected }) => {
              return { index, label, disabled, selected };
            },
          ),
        }
      : original;
  if (
    !inspection ||
    !objectId ||
    !isWritableControl(inspection) ||
    inspection.tagName !== field.fingerprint.tagName ||
    inspection.inputType !== field.fingerprint.inputType ||
    !browserUseApplyChoiceMatches(field, inspection, radio)
  ) {
    return null;
  }
  const {
    backendNodeId: _backendNodeId,
    fingerprint: _fingerprint,
    radioMemberNodeIds: _radioMemberNodeIds,
    fileChoice: _fileChoice,
    ...choiceFields
  } = field;
  const value =
    field.colorChoice?.value ?? field.rangeChoice?.value ?? field.value;
  return {
    ...choiceFields,
    objectId,
    inspection,
    ...(radio ? { radio } : {}),
    ...(value === undefined ? {} : { value }),
  };
}

async function resolveBrowserUseApplyFields(
  socket: BrowserUseCdpSocket,
  sessionId: string,
  fields: readonly BrowserUseUserActionApplyField[],
  signal: AbortSignal,
): Promise<readonly ResolvedBrowserUseUserActionField[] | null> {
  const loaded = await resolveAndInspectControls(
    socket,
    sessionId,
    fields,
    signal,
  );
  if (!loaded.ok) {
    return null;
  }
  const { objectIds, inspections } = loaded;
  const resolved: ResolvedBrowserUseUserActionField[] = [];
  for (const [index, field] of fields.entries()) {
    let radio: BrowserUseRadioGroup | null = null;
    if (field.fingerprint.inputType === "radio") {
      const anchor = objectIds[index];
      if (!anchor || !field.radioMemberNodeIds) {
        return null;
      }
      radio = await inspectBrowserUseRadioGroup(
        socket,
        sessionId,
        anchor,
        signal,
      );
      if (
        !radio ||
        radio.memberNodeIds.length !== field.radioMemberNodeIds.length ||
        radio.memberNodeIds.some((id, position) => {
          return id !== field.radioMemberNodeIds?.[position];
        }) ||
        !radio.memberNodeIds.includes(field.backendNodeId)
      ) {
        return null;
      }
    }
    const matched = resolveBrowserUseApplyField(
      field,
      inspections[index],
      radio,
      objectIds[index],
    );
    if (!matched) {
      return null;
    }
    resolved.push(matched);
  }
  return resolved;
}

/** Read the same sealed target as apply, without a Browser value write. */
export async function preflightBrowserUseUserAction(
  cdpUrl: string,
  target: BrowserUseUserActionExactTarget,
  signal: AbortSignal,
  attemptId: string,
): Promise<
  | {
      readonly kind: "valid";
      readonly controls: readonly BrowserUseControlInspection[];
    }
  | { readonly kind: "stale" }
> {
  const observeTimeout: BrowserUseCdpTimeoutObserver = (phase, durationMs) => {
    L.warn("Browser input preflight CDP phase", {
      type: "browser_input_preflight_phase",
      attemptId,
      phase,
      outcome: "timeout",
      durationMs,
    });
  };
  return await withBrowserUseDeadlineSocket(
    cdpUrl,
    signal,
    async (socket, cdpSignal) => {
      const attached = await observeBrowserUseCdpPhase(
        "target",
        cdpSignal,
        observeTimeout,
        async () => {
          return await openBrowserUseApplyPage(socket, target, cdpSignal);
        },
      );
      if (!attached) {
        return { kind: "stale" };
      }
      const resolved = await observeBrowserUseCdpPhase(
        "controls",
        cdpSignal,
        observeTimeout,
        async () => {
          return await resolveBrowserUseApplyFields(
            socket,
            attached.sessionId,
            target.fields,
            cdpSignal,
          );
        },
      );
      return resolved &&
        (await browserUseInputWindowMatches(socket, target, cdpSignal))
        ? {
            kind: "valid",
            controls: resolved.map((field) => {
              return field.inspection;
            }),
          }
        : { kind: "stale" };
    },
    observeTimeout,
  );
}

function validSelectApplyFields(
  fields: readonly ResolvedBrowserUseUserActionField[],
): boolean {
  for (const field of fields) {
    if (field.inspection.tagName !== "SELECT") {
      continue;
    }
    const options = field.inspection.options;
    if (
      !options ||
      !field.inspection.optionSetFingerprint ||
      field.value !== undefined
    ) {
      return false;
    }
    const selected = field.selection?.optionIndexes;
    if (selected === undefined) {
      if (
        (field.inspection.siteRequired || field.required) &&
        !options.some((option) => {
          return option.selected && !option.disabled && !option.empty;
        })
      ) {
        return false;
      }
      continue;
    }
    if (
      (field.inspection.inputType === "select-one" && selected.length > 1) ||
      selected.some((index) => {
        return !options[index] || options[index].disabled;
      }) ||
      ((field.inspection.siteRequired || field.required) &&
        selected.every((index) => {
          return options[index]?.empty || options[index]?.disabled;
        }))
    ) {
      return false;
    }
  }
  return true;
}

async function validateBrowserUseApplyValues(
  socket: BrowserUseCdpSocket,
  sessionId: string,
  fields: readonly ResolvedBrowserUseUserActionField[],
  signal: AbortSignal,
): Promise<boolean> {
  if (
    !validSelectApplyFields(fields) ||
    fields.some((field) => {
      return (
        field.radio &&
        ((field.required === true &&
          (field.radioChoice?.memberIndex ?? -1) < 0) ||
          (field.radio.siteRequired &&
            (field.radioChoice?.memberIndex ?? field.radio.selectedIndex) <
              0) ||
          (field.radioChoice !== undefined &&
            (field.radioChoice.memberIndex >= field.radio.options.length ||
              (field.radioChoice.memberIndex >= 0 &&
                field.radio.options[field.radioChoice.memberIndex]?.disabled) ||
              (field.radioChoice.memberIndex === -1 &&
                field.radio.selectedIndex >= 0 &&
                field.radio.options[field.radio.selectedIndex]?.disabled))))
      );
    }) ||
    fields.some((field) => {
      return (
        field.inspection.inputType === "checkbox" &&
        (field.inspection.checked === undefined ||
          (field.required === true && field.checkbox?.checked !== true) ||
          (field.inspection.siteRequired &&
            (field.checkbox?.checked ?? field.inspection.checked) !== true))
      );
    })
  ) {
    return false;
  }
  const scalarFields = fields.filter((field) => {
    return (
      field.inspection.tagName !== "SELECT" &&
      field.inspection.inputType !== "checkbox" &&
      field.inspection.inputType !== "radio"
    );
  });
  const [firstField, ...otherFields] = scalarFields;
  if (!firstField) {
    return true;
  }
  const checked = await socket.callValue(
    {
      objectId: firstField.objectId,
      sessionId,
      functionDeclaration: `function (nextValue, ...otherControlValues) {
            const controls = [this];
            const values = [nextValue];
            for (let index = 0; index < otherControlValues.length; index += 2) {
              controls.push(otherControlValues[index]);
              values.push(otherControlValues[index + 1]);
            }
            return controls.every((control, index) => {
              const value = values[index];
              if (value === null) {
                return !control.required || (control.value !== "" &&
                  (!["date", "time", "datetime-local", "month", "week"].includes(control.type) || control.validity.valid));
              }
              if (typeof value !== "string") return false;
              if (control.minLength >= 0 && value.length < control.minLength) return false;
              if (control.maxLength >= 0 && value.length > control.maxLength) return false;
              const clone = control.cloneNode(false);
              clone.value = value;
              return clone.value === value && clone.checkValidity();
            });
          }`,
      arguments: [
        { value: firstField.value ?? null },
        ...otherFields.flatMap((field) => {
          return [{ objectId: field.objectId }, { value: field.value ?? null }];
        }),
      ],
    },
    signal,
  );
  return checked === true;
}

function browserUseControlMatcherSource(): string {
  return `${browserUseFieldOrder}
          const matches = (index, final) => {
            const control = controls[index];
            const spec = specs[index];
            if (!control.isConnected || control.ownerDocument !== document ||
                control.getRootNode() !== document || control.matches(":disabled")) return false;
            if (spec.continuesField && !follows(controls[index - 1], control)) return false;
            if (spec.kind === "radio") {
              if (!(control instanceof HTMLInputElement) || control.type !== "radio" ||
                  control.getRootNode() !== document || control.name !== spec.name ||
                  control.form !== spec.owner || !spec.members.includes(control) ||
                  spec.members.length !== spec.options.length) return false;
              const current = [...document.querySelectorAll("input")].filter((node) =>
                node.type === "radio" && node.getRootNode() === document &&
                node.name === control.name && node.form === control.form);
              if (current.length !== spec.members.length ||
                  current.some((node, index) => node !== spec.members[index])) return false;
              return spec.members.every((node, index) => {
                const expected = spec.options[index];
                const label = (node.getAttribute("aria-label") || [...(node.labels || [])].map((item) => item.textContent || "").join(" ")).trim();
                const selected = final && spec.index !== null ? index === spec.index : expected.selected;
                return node instanceof HTMLInputElement && node.isConnected &&
                  node.type === "radio" && !node.readOnly && node.value === expected.value &&
                  node.matches(":disabled") === expected.disabled && node.required === expected.required &&
                  label === expected.label && node.checked === selected;
              });
            }
            if (spec.kind === "checkbox") {
              return control instanceof HTMLInputElement && control.type === "checkbox" &&
                !control.indeterminate && control.required === spec.required &&
                control.checked === (final && spec.checked !== null ? spec.checked : spec.observedChecked);
            }
            if (spec.kind === "scalar") {
              const actualType = control instanceof HTMLInputElement ? control.type
                : control instanceof HTMLTextAreaElement ? "textarea" : null;
              if (control.tagName !== spec.tagName || actualType !== spec.inputType || control.readOnly ||
                  control.required !== spec.required) return false;
              const dateTime = control instanceof HTMLInputElement && ["date", "time", "datetime-local", "month", "week"].includes(control.type);
              const textual = control instanceof HTMLTextAreaElement || (control instanceof HTMLInputElement && !["number", "range", "color", "date", "time", "datetime-local", "month", "week", "checkbox", "radio"].includes(control.type));
              const constrained = control instanceof HTMLInputElement && (control.type === "number" || control.type === "range" || dateTime);
              if (actualType === "color" && (spec.colorMode !== "opaque-srgb" || control.hasAttribute("alpha") || control.hasAttribute("colorspace") || !/^#[0-9a-f]{6}$/.test(control.value))) return false;
              if ((control instanceof HTMLInputElement && control.type === "email" ? control.multiple : false) !== spec.multiple ||
                  (textual && (control.minLength !== (spec.minLength ?? -1) ||
                    control.maxLength !== (spec.maxLength ?? -1) ||
                    (control instanceof HTMLInputElement && (control.pattern || undefined) !== spec.pattern))) ||
                  (constrained && ((control.min || undefined) !== spec.min ||
                    (control.max || undefined) !== spec.max ||
                    (control.step || undefined) !== spec.step))) return false;
              if (!final && actualType === "range" && !spec.min && spec.step !== "any") {
                const rawStepBase = control.getAttribute("value") ?? "";
                const liveStepBase = rawStepBase && /${numericConstraintRegex.source}/u.test(rawStepBase) && Number.isFinite(Number(rawStepBase))
                  ? rawStepBase : undefined;
                if (liveStepBase !== spec.rangeStepBase) return false;
              }
              if (spec.value === null) {
                if ((spec.rangeValue !== undefined && control.value !== spec.rangeValue) || (spec.colorValue !== undefined && control.value !== spec.colorValue)) return false;
                if (!spec.required) return true;
                // Website handlers can invalidate other required controls; validity reads dispatch no invalid event.
                const value = control.value;
                return !(control.minLength >= 0 && value.length < control.minLength) &&
                  !(control.maxLength >= 0 && value.length > control.maxLength) &&
                  control.validity.valid;
              }
              return final ? control.value === spec.value && (!dateTime || control.validity.valid)
                : (spec.rangeValue === undefined || control.value === spec.rangeValue) && (spec.colorValue === undefined || control.value === spec.colorValue);
            }
            if (!(control instanceof HTMLSelectElement) ||
                (control.multiple ? "select-multiple" : "select-one") !== spec.mode ||
                control.required !== spec.required || !spec.options ||
                control.options.length !== spec.options.length) return false;
            return spec.options.every((expected, index) => {
              const option = control.options[index];
              const disabled = option.disabled ||
                (option.parentElement instanceof HTMLOptGroupElement && option.parentElement.disabled);
              const selected = final && spec.indices !== null
                ? spec.indices.includes(index) : expected.selected;
              return option.label === expected.label && option.value === expected.value &&
                disabled === expected.disabled && option.selected === selected;
            });
          };`;
}

function browserUseControlWriterFunction(): string {
  return `function (firstSpec, otherCount, ...rest) {
          const controls = [this];
          const specs = [firstSpec];
          for (let index = 0; index < otherCount; index++) {
            controls.push(rest[index * 2]);
            specs.push(rest[index * 2 + 1]);
          }
          let memberOffset = otherCount * 2;
          for (const spec of specs) {
            if (spec.kind !== "radio") continue;
            spec.members = rest.slice(memberOffset, memberOffset + spec.memberCount);
            spec.owner = rest[memberOffset + spec.memberCount];
            memberOffset += spec.memberCount + 1;
          }
          if (memberOffset !== rest.length) return false;
          ${browserUseControlMatcherSource()}
          const matchesAll = (final) => controls.every((_, index) => matches(index, final));
          if (firstSpec.verifyOnly === true) return matchesAll(true);
          if (!matchesAll(false)) return false;
          let fieldStart = 0;
          for (let index = 0; index < controls.length; index += 1) {
            const control = controls[index];
            const spec = specs[index];
            // A preceding input or change handler can replace any slot in this field.
            if (!spec.continuesField) fieldStart = index;
            for (let slot = fieldStart; slot === fieldStart || specs[slot]?.continuesField; slot += 1) {
              if (!matches(slot, false)) return false;
            }
            if (spec.kind === "radio") {
              if (spec.index === null || spec.index === spec.selectedIndex) continue;
              const target = spec.members[spec.index < 0 ? spec.selectedIndex : spec.index];
              const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, "checked")?.set;
              if (!target || !setter || target.matches(":disabled")) return false;
              setter.call(target, spec.index >= 0);
              target.dispatchEvent(new Event("input", { bubbles: true }));
              target.dispatchEvent(new Event("change", { bubbles: true }));
              continue;
            }
            if (spec.kind === "checkbox") {
              if (spec.checked === null || spec.checked === control.checked) continue;
              const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, "checked")?.set;
              if (!setter) return false;
              setter.call(control, spec.checked);
            } else if (spec.kind === "scalar" && spec.value !== null) {
              if ((spec.rangeValue !== undefined && spec.value === spec.rangeValue) || (spec.colorValue !== undefined && spec.value === spec.colorValue)) continue;
              const prototype = control instanceof HTMLTextAreaElement
                ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
              const setter = Object.getOwnPropertyDescriptor(prototype, "value")?.set;
              if (!setter) return false;
              setter.call(control, spec.value);
            } else if (spec.kind === "select" && spec.indices !== null) {
              if (spec.indices.length === 0) control.selectedIndex = -1;
              else for (let optionIndex = 0; optionIndex < control.options.length; optionIndex += 1) {
                control.options[optionIndex].selected = spec.indices.includes(optionIndex);
              }
            } else continue;
            control.dispatchEvent(new Event("input", { bubbles: true }));
            control.dispatchEvent(new Event("change", { bubbles: true }));
          }
          return matchesAll(true);
        }`;
}

async function writeAndVerifyBrowserUseControl(
  socket: BrowserUseCdpSocket,
  args: {
    readonly sessionId: string;
    readonly objectId: string;
    readonly writeFunction: string;
    readonly writeArguments: readonly Readonly<Record<string, unknown>>[];
    readonly verifyFunction: string;
    readonly verifyArguments: readonly Readonly<Record<string, unknown>>[];
  },
  mutation: { writeStarted: boolean },
  signal: AbortSignal,
): Promise<void> {
  mutation.writeStarted = true;
  const wrote = await socket.callValue(
    {
      objectId: args.objectId,
      sessionId: args.sessionId,
      functionDeclaration: args.writeFunction,
      arguments: args.writeArguments,
    },
    signal,
  );
  if (wrote !== true) {
    throw new BrowserUseUserActionMutationError(true);
  }
  // Every batch needs a separate CDP task to observe microtasks queued
  // by the website's event handlers, including those affecting scalar controls.
  const verified = await socket.callValue(
    {
      objectId: args.objectId,
      sessionId: args.sessionId,
      functionDeclaration: args.verifyFunction,
      arguments: args.verifyArguments,
    },
    signal,
  );
  if (verified !== true) {
    throw new BrowserUseUserActionMutationError(true);
  }
}

async function writeBrowserUseControlFields(
  socket: BrowserUseCdpSocket,
  sessionId: string,
  fields: readonly ResolvedBrowserUseUserActionField[],
  mutation: { writeStarted: boolean },
  signal: AbortSignal,
): Promise<void> {
  const [first, ...others] = fields;
  if (!first) {
    return;
  }
  const descriptor = (field: ResolvedBrowserUseUserActionField) => {
    return field.radio
      ? {
          kind: "radio",
          memberCount: field.radio.memberObjectIds.length,
          name: field.radio.name,
          options: field.radio.options,
          required: field.radio.siteRequired,
          selectedIndex: field.radio.selectedIndex,
          index: field.radioChoice?.memberIndex ?? null,
        }
      : field.inspection.inputType === "checkbox"
        ? {
            kind: "checkbox",
            checked: field.checkbox?.checked ?? null,
            observedChecked: field.inspection.checked,
            required: field.inspection.siteRequired,
          }
        : field.inspection.tagName === "SELECT"
          ? {
              kind: "select",
              mode: field.inspection.inputType,
              required: field.inspection.siteRequired,
              options: field.inspection.options,
              indices: field.selection?.optionIndexes ?? null,
            }
          : {
              kind: "scalar",
              continuesField: field.continuesField,
              tagName: field.inspection.tagName,
              inputType: field.inspection.inputType,
              required: field.inspection.siteRequired,
              multiple: field.inspection.multiple,
              minLength: field.inspection.minLength,
              maxLength: field.inspection.maxLength,
              pattern: field.inspection.pattern,
              min: field.inspection.min,
              max: field.inspection.max,
              step: field.inspection.step,
              rangeValue: field.inspection.rangeValue,
              rangeStepBase: field.inspection.rangeStepBase,
              colorValue: field.inspection.colorValue,
              colorMode: field.inspection.colorMode,
              value: field.value ?? null,
            };
  };
  const firstSpec = descriptor(first);
  const writerArguments = [
    { value: firstSpec },
    { value: others.length },
    ...others.flatMap((field) => {
      return [{ objectId: field.objectId }, { value: descriptor(field) }];
    }),
    ...fields.flatMap((field) => {
      if (!field.radio) {
        return [];
      }
      return [
        ...field.radio.memberObjectIds.map((objectId) => {
          return { objectId };
        }),
        field.radio.formOwnerObjectId
          ? { objectId: field.radio.formOwnerObjectId }
          : { value: null },
      ];
    }),
  ];
  const writerFunction = browserUseControlWriterFunction();
  await writeAndVerifyBrowserUseControl(
    socket,
    {
      sessionId,
      objectId: first.objectId,
      writeFunction: writerFunction,
      writeArguments: writerArguments,
      verifyFunction: writerFunction,
      verifyArguments: [
        { value: { ...firstSpec, verifyOnly: true } },
        ...writerArguments.slice(1),
      ],
    },
    mutation,
    signal,
  );
}

async function resolveBrowserUseFileControl(
  socket: BrowserUseCdpSocket,
  target: BrowserUseUserActionExactTarget,
  field: BrowserUseUserActionApplyField,
  signal: AbortSignal,
): Promise<{
  readonly page: AttachedBrowserUsePage;
  readonly objectId: string;
  readonly observed: BrowserUseControlInspection;
} | null> {
  const page = await openBrowserUseApplyPage(socket, target, signal);
  if (!page) {
    return null;
  }
  const world = await socket.call(
    object({ executionContextId: number().int().positive() }),
    "Page.createIsolatedWorld",
    {
      frameId: page.frameId,
      worldName: "okou-native-file-input",
      grantUniveralAccess: false,
    },
    signal,
    { sessionId: page.sessionId },
  );
  const objectId = await socket.resolveNode(
    {
      sessionId: page.sessionId,
      backendNodeId: field.backendNodeId,
      executionContextId: world.executionContextId,
    },
    signal,
  );
  if (!objectId) {
    return null;
  }
  const [observed] = await inspectBrowserUseControls(
    socket,
    page.sessionId,
    [objectId],
    [],
    signal,
  );
  if (
    !observed ||
    !isWritableControl(observed) ||
    observed.tagName !== "INPUT" ||
    observed.inputType !== "file" ||
    !observed.fileSetFingerprint ||
    !observed.files
  ) {
    return null;
  }
  return { page, objectId, observed };
}

function assessBrowserUseFileChoice(
  field: BrowserUseUserActionApplyField,
  observed: BrowserUseControlInspection,
): "succeeded" | "stale" | "invalid" | "write" {
  const choice = field.fileChoice;
  if (choice && choice.observedFingerprint !== observed.fileSetFingerprint) {
    return "stale";
  }
  if (!choice || choice.operation === "keep") {
    return (field.required || observed.siteRequired) &&
      observed.files?.length === 0
      ? "invalid"
      : "succeeded";
  }
  if (
    choice.operation === "clear" &&
    (field.required || observed.siteRequired)
  ) {
    return "invalid";
  }
  if (
    choice.operation === "replace" &&
    (!choice.files.length || (!observed.multiple && choice.files.length > 1))
  ) {
    return "invalid";
  }
  return "write";
}

const browserUseFileMatchExpression = `this instanceof HTMLInputElement && this.type === "file" &&
    this.isConnected && this.ownerDocument === document &&
    this.getRootNode() === document && !this.matches(":disabled") &&
    !this.webkitdirectory &&
    this.accept === original.accept && this.multiple === original.multiple &&
    this.required === original.required &&
    JSON.stringify([...this.files].map(f => ({ name: f.name, size: f.size, type: f.type })))`;

const browserUseFileWriter = `function (original, operation, files) {
    if (!(${browserUseFileMatchExpression} === JSON.stringify(original.files))) return false;
    const transfer = new DataTransfer();
    if (operation === "replace") for (const item of files) {
      const raw = atob(item.contentBase64);
      const bytes = Uint8Array.from(raw, c => c.charCodeAt(0));
      transfer.items.add(new File([bytes], item.name, { type: item.type }));
    }
    const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, "files")?.set;
    if (!setter) return false;
    setter.call(this, transfer.files);
    this.dispatchEvent(new Event("input", { bubbles: true }));
    this.dispatchEvent(new Event("change", { bubbles: true }));
    return true;
  }`;

const browserUseFileVerifier = `function (original, expected) {
    return ${browserUseFileMatchExpression} === JSON.stringify(expected);
  }`;

async function applyBrowserUseFileActionOnSocket(
  socket: BrowserUseCdpSocket,
  target: BrowserUseUserActionExactTarget,
  mutation: { writeStarted: boolean },
  signal: AbortSignal,
): Promise<"succeeded" | "stale" | "invalid"> {
  const field = target.fields[0];
  if (
    !field ||
    target.fields.length !== 1 ||
    field.fingerprint.tagName !== "INPUT" ||
    field.fingerprint.inputType !== "file"
  ) {
    return "invalid";
  }
  const resolved = await resolveBrowserUseFileControl(
    socket,
    target,
    field,
    signal,
  );
  if (!resolved) {
    return "stale";
  }
  const { page, objectId, observed } = resolved;
  const decision = assessBrowserUseFileChoice(field, observed);
  if (decision !== "write") {
    return decision;
  }
  const choice = field.fileChoice;
  if (!choice) {
    return "invalid";
  }
  const expected = choice.files.map(({ name, type, size }) => {
    return { name, size, type };
  });
  const snapshot = {
    accept: observed.accept,
    multiple: observed.multiple,
    required: observed.siteRequired,
    files: observed.files,
  };
  if (!(await browserUseInputWindowMatches(socket, target, signal))) {
    return "stale";
  }
  await writeAndVerifyBrowserUseControl(
    socket,
    {
      sessionId: page.sessionId,
      objectId,
      writeFunction: browserUseFileWriter,
      writeArguments: [
        { value: snapshot },
        { value: choice.operation },
        { value: choice.files },
      ],
      verifyFunction: browserUseFileVerifier,
      verifyArguments: [{ value: snapshot }, { value: expected }],
    },
    mutation,
    signal,
  );
  return "succeeded";
}

async function applyBrowserUseUserActionOnSocket(
  socket: BrowserUseCdpSocket,
  target: BrowserUseUserActionExactTarget,
  mutation: { writeStarted: boolean },
  signal: AbortSignal,
): Promise<"succeeded" | "stale" | "invalid"> {
  let outcome: "succeeded" | "stale" | "invalid";
  if (
    target.fields.some((field) => {
      return field.fingerprint.inputType === "file";
    })
  ) {
    outcome = await applyBrowserUseFileActionOnSocket(
      socket,
      target,
      mutation,
      signal,
    );
  } else {
    const attached = await openBrowserUseApplyPage(socket, target, signal);
    if (!attached) {
      return "stale";
    }
    const resolved = await resolveBrowserUseApplyFields(
      socket,
      attached.sessionId,
      target.fields,
      signal,
    );
    if (!resolved) {
      return "stale";
    }
    if (
      !(await validateBrowserUseApplyValues(
        socket,
        attached.sessionId,
        resolved,
        signal,
      ))
    ) {
      return "invalid";
    }
    if (!(await browserUseInputWindowMatches(socket, target, signal))) {
      return "stale";
    }
    await writeBrowserUseControlFields(
      socket,
      attached.sessionId,
      resolved,
      mutation,
      signal,
    );
    outcome = "succeeded";
  }
  if (
    outcome === "succeeded" &&
    mutation.writeStarted &&
    !(await browserUseInputWindowMatches(socket, target, signal))
  ) {
    throw new BrowserUseUserActionMutationError(true);
  }
  return outcome;
}

export async function applyBrowserUseUserAction(
  cdpUrl: string,
  target: BrowserUseUserActionExactTarget,
  signal: AbortSignal,
): Promise<"succeeded" | "stale" | "invalid"> {
  const mutation = { writeStarted: false };
  const cdpSignal = browserUseCdpSignal(signal);
  const operation = await settleIncludingAbort(
    withBrowserUseCdpSocket(cdpUrl, cdpSignal, async (socket) => {
      return await applyBrowserUseUserActionOnSocket(
        socket,
        target,
        mutation,
        cdpSignal,
      );
    }),
  );
  if (!operation.ok) {
    if (operation.error instanceof BrowserUseUserActionMutationError) {
      throw operation.error;
    }
    throw new BrowserUseUserActionMutationError(mutation.writeStarted);
  }
  return operation.value;
}

/** Residual native windows are reclaimed when the physical Browser stops. */
export async function tryCloseBrowserUseWindow(
  connection: BrowserUseNativeConnection,
  primaryWindowId: number,
  signal: AbortSignal,
): Promise<void> {
  await bestEffort(
    withBrowserUseBridge(connection, signal, async (client) => {
      await client.call("closeWindow", { windowId: primaryWindowId });
    }),
    signal,
  );
}

export async function resizeBrowserUseSession(
  cdpUrl: string,
  width: number,
  height: number,
  primaryWindowId: number,
  signal: AbortSignal,
): Promise<void> {
  await withProviderError(
    signal,
    {
      code: "BROWSER_USE_RESIZE_ERROR",
      message: "Managed browser provider could not resize the browser",
    },
    async () => {
      const cdpSignal = browserUseCdpSignal(signal);
      await withBrowserUseCdpSocket(cdpUrl, cdpSignal, async (socket) => {
        await resizeWindowOnSocket(
          socket,
          primaryWindowId,
          width,
          height,
          cdpSignal,
        );
      });
    },
  );
}

function boundedProviderMessage(message: string): string {
  const normalized = Array.from(message, (character) => {
    const codeUnit = character.charCodeAt(0);
    return codeUnit <= 0x1f || (codeUnit >= 0x7f && codeUnit <= 0x9f)
      ? " "
      : character;
  }).join("");
  return normalized.length <= MAX_BROWSER_USE_ERROR_MESSAGE_CHARS
    ? normalized
    : `${normalized.slice(0, MAX_BROWSER_USE_ERROR_MESSAGE_CHARS - 3)}...`;
}

function providerMessage(body: unknown): string {
  if (typeof body === "string" && body.trim()) {
    return boundedProviderMessage(body);
  }
  if (typeof body !== "object" || body === null || Array.isArray(body)) {
    return "Browser Use request failed";
  }
  for (const key of ["detail", "message", "error"] as const) {
    const value = Reflect.get(body, key);
    if (typeof value === "string" && value.trim()) {
      return boundedProviderMessage(value);
    }
  }
  return "Browser Use request failed";
}

function providerError(response: Response, body: unknown) {
  const { status } = response;
  const message = providerMessage(body);
  if (status === 401 || status === 403) {
    return new BrowserUseProviderError(
      503,
      "BROWSER_USE_AUTH_ERROR",
      "Managed browser provider authentication failed",
      status,
    );
  }
  if (status === 402 || status === 429) {
    return new BrowserUseProviderError(
      503,
      "BROWSER_USE_CAPACITY",
      "Managed browser capacity is temporarily unavailable",
      status,
    );
  }
  return new BrowserUseProviderError(
    502,
    "BROWSER_USE_ERROR",
    `Managed browser provider failed: ${message}`,
    status,
  );
}

async function browserUseResponse(
  path: string,
  init: RequestInit,
  signal: AbortSignal,
  acceptedStatuses: readonly number[] = [],
): Promise<{ readonly response: Response; readonly body: unknown }> {
  const apiKey = env("OKOU_BROWSER_USE_API_KEY");
  if (!apiKey) {
    throw new BrowserUseProviderError(
      503,
      "BROWSER_USE_NOT_CONFIGURED",
      "Managed browser provider is not configured",
    );
  }

  let upstreamHttpStatus: number | undefined;
  const result = await settle(
    (async (): Promise<{ response: Response; body: unknown }> => {
      const acceptedResponse = await settle(
        accept(
          fetch(`${BROWSER_USE_API_BASE_URL}${path}`, {
            ...init,
            headers: {
              "X-Browser-Use-API-Key": apiKey,
              ...(init.body ? { "Content-Type": "application/json" } : {}),
              ...init.headers,
            },
          }),
          [200, 201, 202, 204, ...acceptedStatuses],
        ),
      );
      let response: Response;
      if (acceptedResponse.ok) {
        response = acceptedResponse.value;
      } else if (
        acceptedResponse.error instanceof HttpStatusError &&
        acceptedResponse.error.status >= 300
      ) {
        response = acceptedResponse.error.response;
      } else {
        throw acceptedResponse.error;
      }
      upstreamHttpStatus = response.status;
      const text = await readBoundedResponseText(
        response,
        MAX_BROWSER_USE_RESPONSE_BYTES,
      );
      if (text.kind === "too_large") {
        throw new BrowserUseProviderError(
          502,
          "BROWSER_USE_OUTPUT_TOO_LARGE",
          "Managed browser provider response is too large",
          response.status,
        );
      }
      const body = text.text
        ? (safeJsonParse(text.text) ?? text.text)
        : undefined;
      return { response, body };
    })(),
  );

  if (!result.ok) {
    signal.throwIfAborted();
    if (result.error instanceof BrowserUseProviderError) {
      throw result.error;
    }
    throw new BrowserUseProviderError(
      502,
      "BROWSER_USE_ERROR",
      "Managed browser provider request failed",
      result.error instanceof HttpStatusError
        ? result.error.status
        : upstreamHttpStatus,
    );
  }

  if (
    !result.value.response.ok &&
    !acceptedStatuses.includes(result.value.response.status)
  ) {
    throw providerError(result.value.response, result.value.body);
  }
  return result.value;
}

async function browserUseRequest(
  path: string,
  init: RequestInit,
  signal: AbortSignal,
  acceptedStatuses: readonly number[] = [],
): Promise<unknown> {
  return (await browserUseResponse(path, init, signal, acceptedStatuses)).body;
}

function parseBrowserUseProfile(body: unknown) {
  const parsed = browserUseProfileSchema.safeParse(body);
  if (!parsed.success) {
    throw new BrowserUseProviderError(
      502,
      "BROWSER_USE_INVALID_RESPONSE",
      "Managed browser provider returned an invalid profile",
    );
  }
  return parsed.data;
}

export async function createBrowserUseProfile(
  name: string,
  signal: AbortSignal,
): Promise<string> {
  const body = await browserUseRequest(
    "/profiles",
    {
      method: "POST",
      body: JSON.stringify({
        name,
      }),
    },
    signal,
  );
  return parseBrowserUseProfile(body).id;
}

async function findBrowserUseById<T extends { readonly id: string }>(
  args: {
    readonly path: string;
    readonly expectedId: string;
    readonly parse: (body: unknown) => T;
    readonly mismatchMessage: string;
    readonly passSignalToFetch?: boolean;
  },
  signal: AbortSignal,
): Promise<T | null> {
  const result = await browserUseResponse(
    args.path,
    args.passSignalToFetch ? { method: "GET", signal } : { method: "GET" },
    signal,
    [404],
  );
  signal.throwIfAborted();
  if (result.response.status === 404) {
    return null;
  }
  const parsed = args.parse(result.body);
  if (parsed.id !== args.expectedId) {
    throw new BrowserUseProviderError(
      502,
      "BROWSER_USE_INVALID_RESPONSE",
      args.mismatchMessage,
    );
  }
  return parsed;
}

export async function getBrowserUseProfile(
  profileId: string,
  signal: AbortSignal,
): Promise<string | null> {
  const profile = await findBrowserUseById(
    {
      path: `/profiles/${encodeURIComponent(profileId)}`,
      expectedId: profileId,
      parse: parseBrowserUseProfile,
      mismatchMessage: "Managed browser provider returned a different profile",
    },
    signal,
  );
  return profile?.id ?? null;
}

export async function deleteBrowserUseProfile(
  profileId: string,
  signal: AbortSignal,
): Promise<void> {
  await browserUseRequest(
    `/profiles/${encodeURIComponent(profileId)}`,
    { method: "DELETE", signal },
    signal,
    [404],
  );
}

function initialBrowserUseScreen(display: BrowserDisplaySize | undefined) {
  const contents = display
    ? browserDisplayContents(display, 1)
    : { width: BROWSER_SCREEN_WIDTH, height: BROWSER_INITIAL_SCREEN_HEIGHT };
  // Provider launch limits differ from the viewer raster budget. Admission
  // calibrates the actual contents afterward with allowResizing enabled.
  return {
    width: Math.max(320, Math.min(6144, contents.width)),
    height: Math.max(320, Math.min(3456, contents.height)),
  };
}

export async function createBrowserUseSession(
  args: {
    readonly profileId: string;
    readonly extensionId: string;
    readonly timeoutMinutes: number;
    readonly instanceId: string;
    readonly initialDisplay?: BrowserDisplaySize;
  },
  signal: AbortSignal,
): Promise<BrowserUseSession> {
  const screen = initialBrowserUseScreen(args.initialDisplay);
  const body = await browserUseRequest(
    "/browsers",
    {
      method: "POST",
      body: JSON.stringify({
        profileId: args.profileId,
        proxyCountryCode: null,
        timeout: args.timeoutMinutes,
        browserScreenWidth: screen.width,
        browserScreenHeight: screen.height,
        allowResizing: true,
        enableRecording: false,
        extensionIds: [args.extensionId],
        metadata: { okouInstanceId: args.instanceId },
      }),
    },
    signal,
  );
  return parseBrowserUseSession(body);
}

/** A positive correlation recovers a lost create response; an empty list is uncertain. */
export async function findBrowserUseSessionByInstance(
  instanceId: string,
  signal: AbortSignal,
): Promise<string | null> {
  return await withBrowserUseCdpDeadline(signal, async (deadline) => {
    const query = new URLSearchParams({
      metadata: `okouInstanceId=${instanceId}`,
      pageSize: "2",
      pageNumber: "1",
    });
    const body = await browserUseRequest(
      `/browsers?${query.toString()}`,
      { method: "GET", signal: deadline },
      deadline,
    );
    const result = object({
      items: array(
        object({ id: uuid(), metadata: record(string(), string()) }),
      ),
      totalItems: number().int().nonnegative(),
    }).parse(body);
    deadline.throwIfAborted();
    if (result.totalItems === 0 && result.items.length === 0) {
      return null;
    }
    const [session] = result.items;
    if (
      result.totalItems !== 1 ||
      result.items.length !== 1 ||
      session?.metadata.okouInstanceId !== instanceId
    ) {
      throw new BrowserUseProviderError(
        502,
        "BROWSER_USE_INVALID_RESPONSE",
        "Managed browser creation identity is ambiguous",
      );
    }
    return session.id;
  });
}

export async function findBrowserUseSession(
  providerSessionId: string,
  signal: AbortSignal,
): Promise<BrowserUseSession | null> {
  return await withBrowserUseCdpDeadline(signal, async (deadline) => {
    return await findBrowserUseById(
      {
        path: `/browsers/${encodeURIComponent(providerSessionId)}`,
        expectedId: providerSessionId,
        parse: parseBrowserUseSession,
        mismatchMessage:
          "Managed browser provider returned a different session",
        passSignalToFetch: true,
      },
      deadline,
    );
  });
}

export async function getBrowserUseSession(
  providerSessionId: string,
  signal: AbortSignal,
): Promise<BrowserUseSession> {
  const body = await browserUseRequest(
    `/browsers/${encodeURIComponent(providerSessionId)}`,
    { method: "GET" },
    signal,
  );
  return parseBrowserUseSession(body);
}

export async function stopBrowserUseSessionForCleanup(
  providerSessionId: string,
  signal: AbortSignal,
): Promise<void> {
  await withBrowserUseCdpDeadline(signal, async (deadline) => {
    await browserUseRequest(
      `/browsers/${encodeURIComponent(providerSessionId)}`,
      {
        method: "PATCH",
        body: JSON.stringify({ action: "stop" }),
        signal: deadline,
      },
      deadline,
      [404],
    );
  });
}
