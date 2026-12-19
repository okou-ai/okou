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
} from "../signals/utils.ts";

const DEFAULT_BRIDGE_TIMEOUT_MS = 15_000;

const nativeSessionSchema = object({
  sessionId: string().min(1),
  user: object({
    id: string().min(1),
    fullName: string().nullable(),
    firstName: string().nullable(),
    email: string().nullable(),
    imageUrl: string(),
  }),
  organization: object({
    id: string().min(1),
    name: string(),
    imageUrl: string(),
    hasImage: boolean(),
  }).nullable(),
});

const nativeTokenResponseSchema = object({
  token: string().nullable(),
});

const nativeReverifyResponseSchema = object({
  verified: boolean(),
});

const responseEnvelopeSchema = union([
  object({ id: string().optional(), ok: literal(true), data: unknown() }),
  object({ id: string().optional(), ok: literal(false), error: string() }),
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

export interface NativeWebBridge {
  getSession(signal?: AbortSignal): Promise<NativeWebSessionData>;
  getToken(
    options?: {
      readonly forceRefresh?: boolean;
      readonly organizationId?: string;
    },
    signal?: AbortSignal,
  ): Promise<string | null>;
  reverify(signal: AbortSignal): Promise<boolean>;
  notifyClose(reason: NativeWebCloseReason): void;
  notifyWorkspaceUpdated(): void;
}

type WebMessageBridge = NonNullable<Window["__okouNativeWeb"]>;
type WebKitMessageHandler = NonNullable<
  NonNullable<
    NonNullable<Window["webkit"]>["messageHandlers"]
  >["__okouNativeWeb"]
>;

type NativeWebTransport =
  | { readonly kind: "webMessage"; readonly host: WebMessageBridge }
  | { readonly kind: "webKit"; readonly host: WebKitMessageHandler };

function detectNativeWebTransport(): NativeWebTransport | null {
  if (typeof window === "undefined") {
    return null;
  }
  const webMessageBridge = window.__okouNativeWeb;
  if (
    webMessageBridge &&
    typeof webMessageBridge.postMessage === "function" &&
    typeof webMessageBridge.addEventListener === "function" &&
    typeof webMessageBridge.removeEventListener === "function"
  ) {
    return { kind: "webMessage", host: webMessageBridge };
  }
  const webKitHandler = window.webkit?.messageHandlers?.__okouNativeWeb;
  if (webKitHandler && typeof webKitHandler.postMessage === "function") {
    return { kind: "webKit", host: webKitHandler };
  }
  return null;
}

/**
 * Returns true when running inside an embedded native WebView that injected
 * either a WebMessageListener bridge (`window.__okouNativeWeb`) or a WebKit
 * message handler (`window.webkit.messageHandlers.__okouNativeWeb`).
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
  if (transport.kind === "webMessage") {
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
  primary: AbortSignal,
  extra?: AbortSignal,
): AbortSignal {
  const signals = Array.from(
    new Set(
      [
        primary,
        extra,
        typeof window !== "undefined" ? window._okou?.rootSignal : undefined,
      ].filter((signal): signal is AbortSignal => {
        return signal !== undefined;
      }),
    ),
  );
  return signals.length === 1 ? primary : AbortSignal.any(signals);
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
  return outcome.value;
}

function parseBridgeReply<T>(
  rawReply: unknown,
  dataSchema: ZodType<T>,
  requestType: NativeWebRequestPayload["type"],
): T {
  const normalized =
    typeof rawReply === "string"
      ? jsonParseOr<unknown>(rawReply, null)
      : rawReply;
  const envelope = responseEnvelopeSchema.safeParse(normalized);
  if (!envelope.success) {
    throw new Error("Invalid native web bridge response envelope");
  }
  if (!envelope.data.ok) {
    throw new Error(envelope.data.error);
  }
  const parsed = dataSchema.safeParse(envelope.data.data);
  if (!parsed.success) {
    throw new Error(
      `Invalid native web bridge ${requestType} response payload`,
    );
  }
  return parsed.data;
}

async function sendWebMessageRequest(
  host: WebMessageBridge,
  id: string,
  payload: NativeWebRequestPayload,
  signal: AbortSignal,
): Promise<unknown> {
  const deferred = createDeferredPromise<unknown>(
    { rejection: "owner" },
    signal,
  );
  const onMessage = (event: MessageEvent<unknown>): void => {
    const raw =
      typeof event.data === "string"
        ? jsonParseOr<unknown>(event.data, null)
        : event.data;
    if (!isNonArrayRecord(raw) || raw.id !== id || deferred.settled()) {
      return;
    }
    deferred.resolve(raw);
  };
  host.addEventListener("message", onMessage);
  const [outcome] = await Promise.allSettled([
    (async () => {
      host.postMessage(JSON.stringify({ ...payload, id }));
      return await deferred.promise;
    })(),
  ]);
  host.removeEventListener("message", onMessage);
  if (!deferred.settled()) {
    deferred.reject(
      new DOMException("Native bridge request closed", "AbortError"),
    );
  }
  if (outcome.status === "rejected") {
    throw outcome.reason;
  }
  return outcome.value;
}

/**
 * Create a Store-scoped client for the injected native WebView session bridge.
 * Supports both WebMessageListener (`window.__okouNativeWeb`) and WebKit
 * Promise (`window.webkit.messageHandlers.__okouNativeWeb`) transports.
 */
export function createNativeWebBridge(
  timeoutMs = DEFAULT_BRIDGE_TIMEOUT_MS,
): NativeWebBridge {
  let nextRequestId = 0;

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

    const rawReply =
      transport.kind === "webMessage"
        ? await sendWebMessageRequest(transport.host, id, payload, signal)
        : await awaitWithAbort(
            Promise.resolve(transport.host.postMessage({ ...payload, id })),
            signal,
          );
    signal.throwIfAborted();
    return parseBridgeReply(rawReply, dataSchema, payload.type);
  };

  return {
    getSession(signal?: AbortSignal): Promise<NativeWebSessionData> {
      return sendRequest(
        { type: "getSession" },
        nativeSessionSchema,
        composeRequestSignal(AbortSignal.timeout(timeoutMs), signal),
      );
    },

    async getToken(options, signal): Promise<string | null> {
      const response = await sendRequest(
        {
          type: "getToken",
          ...(options?.forceRefresh ? { forceRefresh: true } : {}),
          ...(options?.organizationId !== undefined
            ? { organizationId: options.organizationId }
            : {}),
        },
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
