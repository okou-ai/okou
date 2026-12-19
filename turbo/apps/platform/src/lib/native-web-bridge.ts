import {
  boolean,
  literal,
  object,
  string,
  union,
  unknown,
  type infer as zInfer,
  type ZodType,
} from "zod";
import {
  createDeferredPromise,
  detach,
  isNonArrayRecord,
  jsonParseOr,
  Reason,
  type DeferredPromise,
} from "../signals/utils.ts";

const DEFAULT_BRIDGE_TIMEOUT_MS = 15_000;

const nativeSessionUserSchema = object({
  id: string().min(1),
  fullName: string().nullable(),
  firstName: string().nullable(),
  email: string().nullable(),
  imageUrl: string(),
});

const nativeSessionOrganizationSchema = object({
  id: string().min(1),
  name: string(),
  imageUrl: string(),
  hasImage: boolean(),
});

const nativeSessionSchema = object({
  sessionId: string().min(1),
  user: nativeSessionUserSchema,
  organization: nativeSessionOrganizationSchema.nullable(),
});

const nativeTokenResponseSchema = object({
  token: string().nullable(),
});

const nativeReverifyResponseSchema = object({
  verified: boolean(),
});

const responseEnvelopeSchema = union([
  object({
    id: string().optional(),
    ok: literal(true),
    data: unknown(),
  }),
  object({
    id: string().optional(),
    ok: literal(false),
    error: string(),
  }),
]);

export type NativeWebSessionData = zInfer<typeof nativeSessionSchema>;
export type NativeWebCloseReason = "settings_dismissed" | "workspace_exited";

export type NativeWebNotification =
  | { readonly type: "close"; readonly reason: NativeWebCloseReason }
  | { readonly type: "workspaceUpdated" };

type NativeWebRequestPayload =
  | { readonly type: "getSession" }
  | {
      readonly type: "getToken";
      readonly forceRefresh?: boolean;
      readonly organizationId?: string;
    }
  | { readonly type: "reverify" };

export interface NativeWebTokenOptions {
  readonly forceRefresh?: boolean;
  readonly organizationId?: string;
}

export interface NativeWebBridge {
  getSession(signal?: AbortSignal): Promise<NativeWebSessionData>;
  getToken(
    options?: NativeWebTokenOptions,
    signal?: AbortSignal,
  ): Promise<string | null>;
  reverify(signal: AbortSignal): Promise<boolean>;
  notifyClose(reason: NativeWebCloseReason): void;
  notifyWorkspaceUpdated(): void;
}

type NativeWebTransport =
  | { readonly kind: "android"; readonly host: OkouAndroidNativeWebHost }
  | { readonly kind: "apple"; readonly host: OkouAppleNativeWebHost };

interface PendingAndroidRequest {
  readonly deferred: DeferredPromise<unknown>;
  readonly cleanup: () => void;
}

function detectNativeWebTransport(): NativeWebTransport | null {
  if (typeof window === "undefined") {
    return null;
  }
  const androidHost = window.okouNativeWeb;
  if (
    androidHost &&
    typeof androidHost.postMessage === "function" &&
    typeof androidHost.addEventListener === "function" &&
    typeof androidHost.removeEventListener === "function"
  ) {
    return { kind: "android", host: androidHost };
  }
  const appleHost = window.webkit?.messageHandlers?.okouNativeWeb;
  if (appleHost && typeof appleHost.postMessage === "function") {
    return { kind: "apple", host: appleHost };
  }
  return null;
}

/**
 * Returns true when running inside an embedded native WebView that injected
 * either the Android (`window.okouNativeWeb`) or Apple
 * (`window.webkit.messageHandlers.okouNativeWeb`) bridge host.
 */
export function isNativeWebEmbedded(): boolean {
  return detectNativeWebTransport() !== null;
}

/**
 * Send a fire-and-forget notification to the active native host bridge.
 * No-ops outside an embedded native WebView.
 */
export function notifyNativeWebHost(notification: NativeWebNotification): void {
  const transport = detectNativeWebTransport();
  if (!transport) {
    return;
  }
  if (transport.kind === "android") {
    transport.host.postMessage(JSON.stringify(notification));
    return;
  }
  // WKScriptMessageHandlerWithReply always returns a Promise; settle it so
  // rejected fire-and-forget notifications do not produce unhandled rejections.
  detach(
    Promise.allSettled([
      Promise.resolve(transport.host.postMessage(notification)),
    ]),
    Reason.DomCallback,
    "native-web-notify",
  );
}

function composeRequestSignal(
  primarySignal: AbortSignal,
  extraSignal?: AbortSignal,
): AbortSignal {
  const signals: AbortSignal[] = [primarySignal];
  if (extraSignal && extraSignal !== primarySignal) {
    signals.push(extraSignal);
  }
  const rootSignal =
    typeof window !== "undefined" ? window._okou?.rootSignal : undefined;
  if (
    rootSignal &&
    rootSignal !== primarySignal &&
    rootSignal !== extraSignal
  ) {
    signals.push(rootSignal);
  }
  return signals.length === 1 ? primarySignal : AbortSignal.any(signals);
}

async function awaitWithAbort<T>(
  promise: Promise<T>,
  signal: AbortSignal,
): Promise<T> {
  signal.throwIfAborted();
  const aborted = createDeferredPromise<never>({ rejection: "owner" }, signal);
  const [outcome] = await Promise.allSettled([
    Promise.race([promise, aborted.promise]),
  ]);
  if (!aborted.settled()) {
    aborted.reject(
      new DOMException("Native bridge call settled", "AbortError"),
    );
  }
  if (outcome.status === "rejected") {
    throw outcome.reason;
  }
  signal.throwIfAborted();
  return outcome.value;
}

function parseResponsePayload<T>(
  rawData: unknown,
  dataSchema: ZodType<T>,
  requestType: NativeWebRequestPayload["type"],
): T {
  const parsed = dataSchema.safeParse(rawData);
  if (!parsed.success) {
    throw new Error(
      `Invalid native web bridge ${requestType} response payload`,
    );
  }
  return parsed.data;
}

async function sendAppleNativeRequest<T>(
  host: OkouAppleNativeWebHost,
  id: string,
  payload: NativeWebRequestPayload,
  dataSchema: ZodType<T>,
  signal: AbortSignal,
): Promise<T> {
  const rawResponse = await awaitWithAbort(
    Promise.resolve(host.postMessage({ ...payload, id })),
    signal,
  );
  const normalized =
    typeof rawResponse === "string"
      ? jsonParseOr<unknown>(rawResponse, null)
      : rawResponse;
  const envelope = responseEnvelopeSchema.safeParse(normalized);
  if (!envelope.success) {
    throw new Error("Invalid native web bridge response envelope");
  }
  if (!envelope.data.ok) {
    throw new Error(envelope.data.error);
  }
  return parseResponsePayload(envelope.data.data, dataSchema, payload.type);
}

function createAndroidRequestChannel() {
  const pending = new Map<string, PendingAndroidRequest>();
  let attachedHost: OkouAndroidNativeWebHost | null = null;

  const detachListenerIfIdle = (): void => {
    if (pending.size > 0 || attachedHost === null) {
      return;
    }
    attachedHost.removeEventListener("message", onAndroidMessage);
    attachedHost = null;
  };

  const onAndroidMessage = (event: MessageEvent<unknown>): void => {
    const raw =
      typeof event.data === "string"
        ? jsonParseOr<unknown>(event.data, null)
        : event.data;
    if (!isNonArrayRecord(raw) || typeof raw.id !== "string") {
      return;
    }
    const entry = pending.get(raw.id);
    if (!entry) {
      return;
    }
    pending.delete(raw.id);
    entry.cleanup();
    detachListenerIfIdle();
    if (entry.deferred.settled()) {
      return;
    }
    const envelope = responseEnvelopeSchema.safeParse(raw);
    if (!envelope.success) {
      entry.deferred.reject(
        new Error("Invalid native web bridge response envelope"),
      );
      return;
    }
    if (envelope.data.ok) {
      entry.deferred.resolve(envelope.data.data);
    } else {
      entry.deferred.reject(new Error(envelope.data.error));
    }
  };

  const attachListener = (host: OkouAndroidNativeWebHost): void => {
    if (attachedHost === host) {
      return;
    }
    if (attachedHost !== null) {
      attachedHost.removeEventListener("message", onAndroidMessage);
    }
    host.addEventListener("message", onAndroidMessage);
    attachedHost = host;
  };

  return async <T>(
    host: OkouAndroidNativeWebHost,
    id: string,
    payload: NativeWebRequestPayload,
    dataSchema: ZodType<T>,
    signal: AbortSignal,
  ): Promise<T> => {
    const deferred = createDeferredPromise<unknown>(
      { rejection: "owner" },
      signal,
    );
    const onAbort = (): void => {
      if (pending.delete(id)) {
        detachListenerIfIdle();
      }
    };
    const cleanup = (): void => {
      signal.removeEventListener("abort", onAbort);
    };
    signal.addEventListener("abort", onAbort, { once: true });
    pending.set(id, { deferred, cleanup });
    attachListener(host);
    // Run postMessage inside an async IIFE so synchronous throws settle cleanly
    // without try/catch while still executing synchronously before any await.
    const [postOutcome] = await Promise.allSettled([
      (async () => {
        host.postMessage(JSON.stringify({ ...payload, id }));
        await Promise.resolve();
      })(),
    ]);
    if (postOutcome.status === "rejected") {
      pending.delete(id);
      cleanup();
      detachListenerIfIdle();
      if (!deferred.settled()) {
        deferred.reject(postOutcome.reason);
      }
      throw postOutcome.reason;
    }
    const rawData = await deferred.promise;
    signal.throwIfAborted();
    return parseResponsePayload(rawData, dataSchema, payload.type);
  };
}

/**
 * Create a Store-scoped client for the injected native WebView session bridge.
 * Supports both Android EventTarget (`window.okouNativeWeb`) and Apple Promise
 * (`window.webkit.messageHandlers.okouNativeWeb`) transports with zero
 * package-level mutable state.
 */
export function createNativeWebBridge(
  timeoutMs = DEFAULT_BRIDGE_TIMEOUT_MS,
): NativeWebBridge {
  let nextRequestId = 0;
  const sendAndroid = createAndroidRequestChannel();

  const sendRequest = async <T>(
    payload: NativeWebRequestPayload,
    dataSchema: ZodType<T>,
    signal: AbortSignal,
  ): Promise<T> => {
    const transport = detectNativeWebTransport();
    if (!transport) {
      throw new Error("Native web bridge is unavailable");
    }
    signal.throwIfAborted();
    nextRequestId += 1;
    const id = String(nextRequestId);

    if (transport.kind === "android") {
      return await sendAndroid(transport.host, id, payload, dataSchema, signal);
    }
    return await sendAppleNativeRequest(
      transport.host,
      id,
      payload,
      dataSchema,
      signal,
    );
  };

  return {
    getSession(signal?: AbortSignal): Promise<NativeWebSessionData> {
      return sendRequest(
        { type: "getSession" },
        nativeSessionSchema,
        composeRequestSignal(AbortSignal.timeout(timeoutMs), signal),
      );
    },

    async getToken(
      options?: NativeWebTokenOptions,
      signal?: AbortSignal,
    ): Promise<string | null> {
      const payload: NativeWebRequestPayload = {
        type: "getToken",
        ...(options?.forceRefresh ? { forceRefresh: true } : {}),
        ...(options?.organizationId !== undefined
          ? { organizationId: options.organizationId }
          : {}),
      };
      const response = await sendRequest(
        payload,
        nativeTokenResponseSchema,
        composeRequestSignal(AbortSignal.timeout(timeoutMs), signal),
      );
      return response.token && response.token.length > 0
        ? response.token
        : null;
    },

    async reverify(signal: AbortSignal): Promise<boolean> {
      const response = await sendRequest(
        { type: "reverify" },
        nativeReverifyResponseSchema,
        composeRequestSignal(signal),
      );
      return response.verified;
    },

    notifyClose(reason: NativeWebCloseReason): void {
      notifyNativeWebHost({ type: "close", reason });
    },

    notifyWorkspaceUpdated(): void {
      notifyNativeWebHost({ type: "workspaceUpdated" });
    },
  };
}
