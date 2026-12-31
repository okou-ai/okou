import {
  createDeferredPromise,
  detach,
  jsonParseOr,
  Reason,
  setLoop,
  type DeferredPromise,
} from "../../utils.ts";
import type { ProtocolMapping } from "devtools-protocol/types/protocol-mapping";
import { addBreadcrumb } from "@sentry/react";
import { CdpFault, isRecord, type CdpConnectionObservation } from "./errors.ts";
import { maximumCdpMessageLength } from "../display/limits.ts";
import type { EvaluationPhase } from "../viewer/types.ts";
import { monotonicNow } from "../../../lib/time.ts";

const responseTimeoutMs = 30_000;

type Method = keyof ProtocolMapping.Commands;
type Params<M extends Method> =
  | ProtocolMapping.Commands[M]["paramsType"][0]
  | (M extends "Page.startScreencast"
      ? Omit<
          NonNullable<ProtocolMapping.Commands[M]["paramsType"][0]>,
          "format"
        > & {
          format?: "jpeg" | "png" | "webp";
        }
      : never);
type Result<M extends Method> = ProtocolMapping.Commands[M]["returnType"];

export interface Termination {
  readonly status?: string;
  readonly errorCode?: number;
}

/** Chromium termination statuses. Unrecognized protocol text is never diagnostic data. */
export function readTermination({
  status,
  errorCode,
}: Record<string, unknown>): Termination | undefined {
  const known =
    typeof status === "string" &&
    [
      "normal",
      "abnormal",
      "killed",
      "crashed",
      "still running",
      "oom killed",
      "oom protected",
      "failed to launch",
      "oom",
      "integrity failure",
      "evicted for memory",
    ].includes(status);
  const integer =
    typeof errorCode === "number" && Number.isSafeInteger(errorCode);
  return known || integer
    ? { ...(known && { status }), ...(integer && { errorCode }) }
    : undefined;
}

export interface CdpEvent {
  method: string;
  params: Record<string, unknown>;
  sessionId?: string;
}
interface RequestOptions {
  readonly phase?: EvaluationPhase;
  readonly late?: (result: unknown) => void | Promise<void>;
}
// Only these protocol owners inspect negative replies. Input also needs
// the terminal wire/session event to distinguish a lost key-up from a hover.
// Caller cancellation and arbitrary exceptions always reject.
type ReceiptMethod =
  | "Browser.getWindowForTarget"
  | "Browser.getVersion"
  | "Target.getTargets"
  | "Target.activateTarget"
  | "Target.attachToTarget"
  | "Target.getTargetInfo"
  | "Inspector.enable"
  | "Page.enable"
  | "Browser.setWindowBounds"
  | "Browser.setContentsSize"
  | "Emulation.setDeviceMetricsOverride"
  | "Emulation.clearDeviceMetricsOverride"
  | "Page.getLayoutMetrics"
  | "Page.getNavigationHistory"
  | "Input.dispatchKeyEvent"
  | "Input.dispatchMouseEvent"
  | "Input.insertText"
  | "Input.imeSetComposition"
  | "Page.navigate"
  | "Page.reload"
  | "Page.navigateToHistoryEntry"
  | "Page.startScreencast"
  | "Page.stopScreencast"
  | "Runtime.evaluate";
interface Pending extends RequestOptions {
  readonly protocolReply: boolean;
  readonly method: string;
  readonly readOnly: boolean;
  readonly sessionId: string | undefined;
  readonly deadline: number;
  readonly resolve: (result: unknown) => void;
  readonly reject: (error: unknown) => void;
  unwatch: (() => void) | undefined;
  settled: boolean;
}
export interface CdpClient {
  readonly signal: AbortSignal;
  readonly opened: Promise<void>;
  request<M extends Method>(
    method: M,
    params: Params<M>,
    sessionId?: string,
    options?: RequestOptions,
    signal?: AbortSignal,
  ): Promise<Result<M>>;
  exchange<M extends ReceiptMethod>(
    method: M,
    params: Params<M>,
    sessionId?: string,
    options?: RequestOptions,
    signal?: AbortSignal,
  ): Promise<Result<M> | CdpFault>;
  requestRaw(
    method: string,
    params: unknown,
    sessionId?: string,
    options?: RequestOptions,
    signal?: AbortSignal,
  ): Promise<unknown>;
  /** Only an owning typed adapter may establish that an opaque request is pure. */
  readRaw(
    method: string,
    params: unknown,
    sessionId?: string,
    signal?: AbortSignal,
  ): Promise<unknown>;
  notify<M extends Method>(
    method: M,
    params: Params<M>,
    sessionId?: string,
  ): void;
  recheckCrash(sessionId: string, termination: Termination | undefined): void;
  takeTermination(sessionId: string): Termination | undefined;
  onEvent(listener: (event: CdpEvent) => void): () => void;
  onDisconnected(listener: (error: CdpFault) => void): () => void;
  close(fault?: CdpFault): void;
}

/** Native protocol correlation only; viewer/domain state stays in ccstate. */
interface Connection {
  readonly socket: WebSocket;
  readonly opening: DeferredPromise<void>;
  readonly pending: Map<number, Pending>;
  readonly listeners: Set<(event: CdpEvent) => void>;
  readonly closeListeners: Set<(fault: CdpFault) => void>;
  recheck: {
    id: number;
    sessionId: string;
    termination: Termination | undefined;
  } | null;
  nextId: number;
  failure: CdpFault | null;
}
interface Message {
  id: number;
  method: string;
  params?: unknown;
  sessionId?: string | undefined;
}

function createWire(connection: Connection) {
  function close(reason?: CdpFault): void {
    if (connection.failure) {
      return;
    }
    const fault =
      reason ?? new CdpFault("connection", "The connection is closed.");
    // Local shutdown cancels opening and reads. Writes may have taken effect.
    const readError =
      reason ?? new DOMException("The viewer was closed.", "AbortError");
    connection.failure = fault;
    if (!connection.opening.settled()) {
      connection.opening.reject(readError);
    }
    for (const entry of connection.pending.values()) {
      entry.unwatch?.();
      if (!entry.settled) {
        if (
          entry.protocolReply &&
          entry.method.startsWith("Input.") &&
          fault.kind === "connection"
        ) {
          entry.resolve(fault);
        } else {
          entry.reject(entry.readOnly ? readError : fault);
        }
      }
    }
    connection.pending.clear();
    // A subscriber can reenter, unsubscribe or throw. In every case the
    // original socket must be released after its pending requests are retired.
    using _wire = {
      [Symbol.dispose]: () => {
        connection.closeListeners.clear();
        connection.listeners.clear();
        connection.socket.close();
      },
    };
    const subscribers = [...connection.closeListeners];
    for (const listener of subscribers) {
      listener(fault);
    }
  }
  function send(message: Message): boolean {
    if (connection.failure || connection.socket.readyState !== 1) {
      return false;
    }
    if (connection.socket.bufferedAmount > 4 * 1024 * 1024) {
      close(
        new CdpFault("connection", "The browser connection is not draining."),
      );
      return false;
    }
    connection.socket.send(JSON.stringify(message));
    return true;
  }
  return { close, send };
}
type Wire = ReturnType<typeof createWire>;
type ConnectionRole = "control" | "frames";

function isReadMethod(method: string): boolean {
  switch (method) {
    case "Browser.getVersion":
    case "Target.getTargets":
    case "Browser.getWindowForTarget":
    case "Page.getFrameTree":
    case "Page.getLayoutMetrics":
    case "Page.getNavigationHistory": {
      return true;
    }
    default: {
      return false;
    }
  }
}

function createRequestSender(
  connection: Connection,
  wire: Wire,
  signal: AbortSignal,
) {
  async function sendRequest(
    method: string,
    params: unknown,
    sessionId: string | undefined,
    options: RequestOptions & {
      readonly readOnly: boolean;
      readonly protocolReply?: boolean;
    },
    operation?: AbortSignal,
  ): Promise<unknown> {
    const { late, readOnly } = options;
    operation?.throwIfAborted();
    if (connection.failure || connection.socket.readyState !== 1) {
      throw new CdpFault(
        "connection",
        "The connection is closed.",
        undefined,
        Object.freeze({ method }),
        connection.failure ? { cause: connection.failure } : undefined,
      );
    }
    if (connection.pending.size >= 256) {
      const fault = new CdpFault(
        "protocol",
        "Too many pending browser requests.",
      );
      wire.close(fault);
      throw fault;
    }
    const id = connection.nextId++;
    // Responses arrive in a later task, so a request is pending only once its
    // message was written; a failed write rejects without leaving an entry.
    if (!wire.send({ id, method, params, sessionId })) {
      throw new CdpFault(
        "connection",
        "The connection is closed.",
        undefined,
        Object.freeze({ method }),
        connection.failure ? { cause: connection.failure } : undefined,
      );
    }
    // The returned operation owns handling/reporting. This wire receipt must
    // not independently report a failure that its caller may handle normally.
    const deferred = createDeferredPromise<unknown>(
      { rejection: "owner" },
      signal,
    );
    const entry: Pending = {
      method,
      readOnly: readOnly && !late,
      protocolReply: options.protocolReply === true,
      sessionId,
      deadline: monotonicNow() + responseTimeoutMs,
      resolve: (result) => {
        if (!deferred.settled()) {
          deferred.resolve(result);
        }
      },
      reject: (error) => {
        if (!deferred.settled()) {
          deferred.reject(error);
        }
      },
      unwatch: undefined,
      settled: false,
      late,
      phase: options.phase,
    };
    connection.pending.set(id, entry);
    if (operation) {
      const abortRequest = () => {
        if (entry.settled) {
          return;
        }
        entry.settled = true;
        entry.unwatch?.();
        if (!entry.late) {
          connection.pending.delete(id);
        }
        entry.reject(operation.reason);
      };
      operation.addEventListener("abort", abortRequest, { once: true });
      entry.unwatch = () => {
        operation.removeEventListener("abort", abortRequest);
      };
    }
    return await deferred.promise;
  }
  return sendRequest;
}

function createRequests(
  connection: Connection,
  wire: Wire,
  signal: AbortSignal,
) {
  const sendRequest = createRequestSender(connection, wire, signal);
  function requestRaw(
    method: string,
    params: unknown,
    sessionId?: string,
    options?: RequestOptions,
    operation?: AbortSignal,
  ): Promise<unknown> {
    return sendRequest(
      method,
      params,
      sessionId,
      { ...options, readOnly: isReadMethod(method) },
      operation,
    );
  }
  function readRaw(
    method: string,
    params: unknown,
    sessionId?: string,
    operation?: AbortSignal,
  ): Promise<unknown> {
    return sendRequest(
      method,
      params,
      sessionId,
      { readOnly: true },
      operation,
    );
  }
  function notify<M extends Method>(
    method: M,
    params: Params<M>,
    sessionId?: string,
  ): void {
    wire.send({ id: connection.nextId++, method, params, sessionId });
  }
  function recheckCrash(
    sessionId: string,
    termination: Termination | undefined,
  ) {
    // Inspector re-announces a crashed session before replying to enable.
    // Keep only this notification's receipt, without a new request deadline.
    const id = connection.nextId++;
    // Overlapping rechecks for the same attachment cannot identify one exit.
    const ambiguous = connection.recheck?.sessionId === sessionId;
    connection.recheck = {
      id,
      sessionId,
      termination: ambiguous ? undefined : termination,
    };
    wire.send({ id, method: "Inspector.enable", sessionId });
  }
  function takeTermination(sessionId: string) {
    if (connection.recheck?.sessionId !== sessionId) {
      return undefined;
    }
    const { termination } = connection.recheck;
    connection.recheck = null;
    return termination;
  }
  async function request<M extends Method>(
    method: M,
    params: Params<M>,
    sessionId?: string,
    options?: RequestOptions,
    operation?: AbortSignal,
  ): Promise<Result<M>> {
    return (await requestRaw(
      method,
      params,
      sessionId,
      options,
      operation,
    )) as Result<M>;
  }
  async function exchange<M extends ReceiptMethod>(
    method: M,
    params: Params<M>,
    sessionId?: string,
    options?: RequestOptions,
    operation?: AbortSignal,
  ): Promise<Result<M> | CdpFault> {
    return (await sendRequest(
      method,
      params,
      sessionId,
      { ...options, readOnly: isReadMethod(method), protocolReply: true },
      operation,
    )) as Result<M> | CdpFault;
  }
  return {
    request,
    requestRaw,
    readRaw,
    notify,
    recheckCrash,
    takeTermination,
    exchange,
  };
}

async function releaseLate(
  entry: Pending,
  value: unknown,
  wire: Wire,
): Promise<void> {
  // An unreleased late session must not outlive its connection.
  let released = false;
  using _release = {
    [Symbol.dispose]: () => {
      if (!released) {
        wire.close(
          new CdpFault(
            "protocol",
            "A late browser session could not be released.",
          ),
        );
      }
    },
  };
  await entry.late?.(value);
  released = true;
}

function receiveResponse(
  connection: Connection,
  wire: Wire,
  value: Record<string, unknown> & { id: number },
): void {
  const entry = connection.pending.get(value.id);
  if (!entry) {
    return;
  }
  const success = value.error === undefined && isRecord(value.result);
  const failure = value.result === undefined && isRecord(value.error);
  if (!success && !failure) {
    wire.close(new CdpFault("protocol", "Invalid CDP response."));
    return;
  }
  connection.pending.delete(value.id);
  entry.unwatch?.();
  if (isRecord(value.error)) {
    if (!entry.settled) {
      const code =
        typeof value.error.code === "number" ? value.error.code : undefined;
      const fault = new CdpFault(
        "protocol",
        "CDP request failed.",
        code,
        Object.freeze({
          method: entry.method,
          ...(entry.phase ? { phase: entry.phase } : {}),
          ...(code !== undefined && Number.isSafeInteger(code) ? { code } : {}),
        }),
        { readOnly: entry.readOnly },
      );
      if (
        entry.protocolReply &&
        code !== undefined &&
        Number.isSafeInteger(code)
      ) {
        entry.resolve(fault);
      } else {
        entry.reject(fault);
      }
    }
  } else if (entry.settled) {
    if (entry.late) {
      detach(
        releaseLate(entry, value.result, wire),
        Reason.DomCallback,
        "browser late session cleanup",
      );
    }
  } else {
    entry.resolve(value.result);
  }
}

function endSession(connection: Connection, sessionId: string): void {
  if (connection.recheck?.sessionId === sessionId) {
    connection.recheck = null;
  }
  for (const [id, entry] of connection.pending) {
    if (entry.sessionId !== sessionId) {
      continue;
    }
    connection.pending.delete(id);
    entry.unwatch?.();
    entry.unwatch = undefined;
    if (!entry.settled) {
      entry.settled = true;
      const fault = new CdpFault(
        "target-unavailable",
        "The browser target session is closed.",
        undefined,
        Object.freeze({ method: entry.method }),
      );
      if (
        entry.protocolReply &&
        (entry.method.startsWith("Input.") ||
          entry.method === "Page.stopScreencast")
      ) {
        entry.resolve(fault);
      } else {
        entry.reject(fault);
      }
    }
  }
}

function receiveMessage(
  connection: Connection,
  wire: Wire,
  event: MessageEvent<unknown>,
): void {
  if (
    typeof event.data !== "string" ||
    event.data.length > maximumCdpMessageLength
  ) {
    wire.close(new CdpFault("protocol", "Invalid or oversized CDP message."));
    return;
  }
  const value = jsonParseOr<unknown>(event.data, null);
  if (!isRecord(value)) {
    wire.close(new CdpFault("protocol", "Invalid CDP envelope."));
    return;
  }
  if (typeof value.id === "number") {
    if (connection.recheck?.id === value.id) {
      connection.recheck = null;
    }
    receiveResponse(
      connection,
      wire,
      value as Record<string, unknown> & { id: number },
    );
  } else if (
    typeof value.method === "string" &&
    (value.params === undefined || isRecord(value.params))
  ) {
    const message: CdpEvent = {
      method: value.method,
      params: value.params ?? {},
      ...(typeof value.sessionId === "string"
        ? { sessionId: value.sessionId }
        : {}),
    };
    if (
      message.method === "Target.detachedFromTarget" &&
      typeof message.params.sessionId === "string"
    ) {
      endSession(connection, message.params.sessionId);
    }
    const subscribers = [...connection.listeners];
    for (const listener of subscribers) {
      listener(message);
    }
  }
}

function listen(
  connection: Connection,
  wire: Wire,
  signal: AbortSignal,
  role: ConnectionRole | undefined,
): void {
  let phase: "before-open" | "after-open" = "before-open";
  const opened = () => {
    phase = "after-open";
    if (!connection.opening.settled()) {
      connection.opening.resolve();
    }
  };
  const message = (event: MessageEvent<unknown>) => {
    receiveMessage(connection, wire, event);
  };
  const error = () => {
    wire.close(
      new CdpFault(
        "connection",
        `WebSocket error (phase=${phase}, readyState=${connection.socket.readyState}; close details unavailable).`,
        undefined,
        undefined,
        {
          connection: {
            source: "native-error",
            ...observeConnection(connection, role, phase),
          },
        },
      ),
    );
  };
  const closed = (event: CloseEvent) => {
    // Snapshot written requests before teardown clears them. Missing responses
    // do not establish whether the remote effects occurred or are safe to retry.
    const observation: CdpConnectionObservation = {
      source: "native-close",
      ...observeConnection(connection, role, phase),
      code: event.code,
      was_clean: event.wasClean,
    };
    addBreadcrumb({
      category: "browser.connection",
      level: "info",
      data: { ...observation },
    });
    wire.close(
      new CdpFault(
        "connection",
        `WebSocket closed (phase=${phase}, readyState=${connection.socket.readyState}, code=${event.code}, wasClean=${event.wasClean}).`,
        undefined,
        undefined,
        { connection: observation },
      ),
    );
  };
  const abort = () => {
    wire.close();
  };
  connection.socket.addEventListener("open", opened);
  connection.socket.addEventListener("message", message);
  connection.socket.addEventListener("error", error);
  connection.socket.addEventListener("close", closed);
  signal.addEventListener("abort", abort, { once: true });
  connection.closeListeners.add(() => {
    signal.removeEventListener("abort", abort);
    connection.socket.removeEventListener("open", opened);
    connection.socket.removeEventListener("message", message);
    connection.socket.removeEventListener("error", error);
    connection.socket.removeEventListener("close", closed);
  });
}

function observeConnection(
  connection: Connection,
  role: ConnectionRole | undefined,
  phase: "before-open" | "after-open",
) {
  let cancelled = 0;
  for (const entry of connection.pending.values()) {
    if (entry.settled) {
      cancelled++;
    }
  }
  return {
    ...(role ? { role } : {}),
    phase: phase === "after-open" ? ("open" as const) : ("opening" as const),
    ready_state: connection.socket.readyState,
    pending_requests: connection.pending.size - cancelled,
    cancelled_awaiting_response: cancelled,
  };
}

/** HTTP renewal and incoming events are not receipts for an outstanding request. */
function observeDeadlines(
  connection: Connection,
  wire: Wire,
  signal: AbortSignal,
  role: ConnectionRole | undefined,
): void {
  const openingDeadline = monotonicNow() + responseTimeoutMs;
  setLoop(
    () => {
      if (connection.failure) {
        return true;
      }
      const opening = !connection.opening.settled();
      const time = monotonicNow();
      let expired: Pending | undefined;
      for (const [id, entry] of connection.pending) {
        if (time < entry.deadline) {
          continue;
        }
        if (!entry.readOnly) {
          expired = entry;
          break;
        }
        connection.pending.delete(id);
        entry.unwatch?.();
        entry.settled = true;
        const timeout = new CdpFault(
          "protocol",
          "The browser read did not respond in time.",
          undefined,
          Object.freeze({ method: entry.method }),
          { readOnly: true },
        );
        if (entry.protocolReply) {
          entry.resolve(timeout);
        } else {
          entry.reject(timeout);
        }
      }
      if ((opening && time >= openingDeadline) || expired) {
        // An unanswered write has an unknown outcome. Retire its original wire;
        // never retry it or let a late reply authorize a replacement connection.
        wire.close(
          new CdpFault(
            "connection",
            opening
              ? "The browser connection did not open in time. Reconnect the browser."
              : "The browser did not respond in time. Reconnect the browser.",
            undefined,
            expired ? Object.freeze({ method: expired.method }) : undefined,
            {
              connection: {
                source: opening ? "opening-timeout" : "response-timeout",
                ...observeConnection(
                  connection,
                  role,
                  opening ? "before-open" : "after-open",
                ),
              },
            },
          ),
        );
        return true;
      }
      return false;
    },
    1000,
    signal,
    { testIntervalMs: 10 },
  );
}

/** One mounted surface owns this native socket adapter and its protocol receipts. */
export function createCdpClient(
  url: string,
  options: {
    readonly role?: ConnectionRole;
  },
  signal: AbortSignal,
): CdpClient {
  signal.throwIfAborted();
  const connection: Connection = {
    socket: new WebSocket(url),
    opening: createDeferredPromise<void>({ rejection: "owner" }, signal),
    pending: new Map(),
    listeners: new Set(),
    closeListeners: new Set(),
    nextId: 1,
    recheck: null,
    failure: null,
  };
  const wire = createWire(connection);
  const requests = createRequests(connection, wire, signal);
  const onEvent = (listener: (event: CdpEvent) => void) => {
    connection.listeners.add(listener);
    return () => {
      return connection.listeners.delete(listener);
    };
  };
  const onDisconnected = (listener: (fault: CdpFault) => void) => {
    connection.closeListeners.add(listener);
    return () => {
      return connection.closeListeners.delete(listener);
    };
  };
  listen(connection, wire, signal, options.role);
  observeDeadlines(connection, wire, signal, options.role);
  if (signal.aborted) {
    wire.close();
  }
  return {
    signal,
    opened: connection.opening.promise,
    ...requests,
    onEvent,
    onDisconnected,
    close: wire.close,
  };
}
