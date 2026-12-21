import { setImmediate } from "node:timers/promises";
import type { ClientResponseTransform } from "@okouai/api-contracts/client-transforms/types";
import { selectClientResponseTransforms } from "@okouai/api-contracts/client-transforms/select";
import {
  CLIENT_TYPE_HEADER,
  CLIENT_VERSION_HEADER,
} from "@okouai/api-contracts/contracts/client-headers";
import {
  type AppRoute,
  validateResponse,
} from "@okouai/api-contracts/contracts/trpc-contract";
import { command, createStore, type Command, type Computed } from "ccstate";
import type { Context, Handler } from "hono";
import type { ContentfulStatusCode, StatusCode } from "hono/utils/http-status";

import { envSingleton, optionalEnv } from "../../lib/env";
import { currentRequestRuntime } from "../../lib/request-runtime";
import { monotonicNow, now } from "../../lib/time";
import { logger } from "../../lib/log";
import { initHono$, type RequestBodyPolicy } from "./hono";
import { requestValidation$ } from "./request";
import { setRootSignal$ } from "./root";
import { waitUntil } from "./wait-until";
import { warmRunCatalogSnapshot$ } from "../services/connector-catalog-run-snapshot.service";
import { safeSync, settleIncludingAbort } from "../utils";

export type SignalRouteHandler<T> = Computed<T> | Command<T, [AbortSignal]>;

const L = logger("SignalRoute");

// Fluid shares a function across routes. Offer one early discovery attempt
// per instance and leave retries to actual Run traffic.
const runCatalogWarmup = envSingleton(() => {
  return { pending: Boolean(optionalEnv("VERCEL_REGION")) };
});

const warmRunCatalogAfterResponse$ = command(async ({ set }) => {
  await setImmediate();
  const result = await settleIncludingAbort(() => {
    return set(warmRunCatalogSnapshot$);
  });
  if (!result.ok) {
    L.warn("Could not start Run catalog warmup");
  }
});

export interface JsonResponseObservation {
  readonly byteLength: number;
  readonly serializationDurationMs: number;
}

export type JsonResponseObserver = (
  context: Context,
  observation: JsonResponseObservation,
) => void;

interface HonoSignalHandlerOptions {
  readonly requestBodyPolicy?: RequestBodyPolicy;
  readonly responseTransforms?: readonly ClientResponseTransform[];
  readonly initializeServices$: Command<void, []>;

  readonly observeJsonResponse?: JsonResponseObserver;
  readonly streamJsonResponse?: boolean;
}

interface RouteResult {
  readonly status: number;
  readonly body: unknown;
}

interface HeadersLike {
  [Symbol.iterator](): IterableIterator<[string, string]>;
}

interface ResponseLike {
  readonly status: number;
  readonly statusText?: string;
  readonly headers: HeadersLike;
  readonly body: ConstructorParameters<typeof Response>[0];
}

function isRecord(value: unknown): value is Record<PropertyKey, unknown> {
  return typeof value === "object" && value !== null;
}

function isHeadersLike(value: unknown): value is HeadersLike {
  return isRecord(value) && typeof value[Symbol.iterator] === "function";
}

function isResponseLike(value: unknown): value is ResponseLike {
  return (
    isRecord(value) &&
    typeof value.status === "number" &&
    isHeadersLike(value.headers) &&
    typeof value.arrayBuffer === "function" &&
    typeof value.blob === "function" &&
    typeof value.clone === "function" &&
    typeof value.formData === "function" &&
    typeof value.json === "function" &&
    typeof value.text === "function"
  );
}

function cloneHeaders(headers: HeadersLike): Headers {
  const cloned = new Headers();
  for (const [key, value] of headers) {
    cloned.append(key, value);
  }
  return cloned;
}

function toResponse(response: ResponseLike): Response {
  const init = {
    headers: cloneHeaders(response.headers),
    status: response.status,
  };
  if (typeof response.statusText === "string") {
    return new Response(response.body, {
      ...init,
      statusText: response.statusText,
    });
  }
  return new Response(response.body, init);
}

function isRouteResult(value: unknown): value is RouteResult {
  return (
    isRecord(value) &&
    "status" in value &&
    "body" in value &&
    typeof value.status === "number"
  );
}

function isCommand<T>(
  handler$: SignalRouteHandler<T>,
): handler$ is Command<T, [AbortSignal]> {
  return "write" in handler$;
}

function isContentlessStatus(status: StatusCode): boolean {
  return status === 101 || status === 204 || status === 205 || status === 304;
}

export function honoSignalHandler(
  handler$: SignalRouteHandler<unknown>,
  contract: AppRoute,
  getSignal: () => AbortSignal,
  {
    initializeServices$,
    responseTransforms = [],
    requestBodyPolicy,

    observeJsonResponse,
    streamJsonResponse,
  }: HonoSignalHandlerOptions,
): Handler {
  return async (context) => {
    const apiStartTime = now();
    const signal = getSignal();
    const store = createStore();
    store.set(setRootSignal$, signal);
    store.set(initHono$, context, contract, apiStartTime, requestBodyPolicy);
    store.set(initializeServices$);

    // Mirror the contract client order: path/query validation
    // precedes auth and downstream services, so a malformed request returns
    // 400 without touching either.
    const validationError = store.get(requestValidation$);
    if (validationError) {
      return context.json(validationError.body, validationError.status);
    }

    const data = await (isCommand(handler$)
      ? store.set(handler$, signal)
      : store.get(handler$));

    const finish = (response: Response) => {
      const warmup = runCatalogWarmup();
      if (warmup.pending && response.ok && !currentRequestRuntime()) {
        warmup.pending = false;
        waitUntil(store.set(warmRunCatalogAfterResponse$));
      }
      return response;
    };

    if (data instanceof Response) {
      return finish(data);
    }

    if (isResponseLike(data)) {
      return finish(toResponse(data));
    }

    if (!isRouteResult(data)) {
      throw new Error("Route handler must return a contract response object");
    }

    const response = validateResponse({
      appRoute: contract,
      response: data,
    });
    const status = response.status as StatusCode;
    if (
      isContentlessStatus(status) ||
      !("body" in response) ||
      response.body === undefined
    ) {
      return finish(context.body(null, status));
    }

    // Older clients receive the response shape they were built against. The
    // transforms run on the body validated above and their output is the old
    // contract by design, so it is not validated again. Both serialization
    // paths below send, and observe, the transformed body.
    const body = selectClientResponseTransforms({
      transforms: responseTransforms,
      client: context.req.header(CLIENT_TYPE_HEADER),
      version: context.req.header(CLIENT_VERSION_HEADER),
      method: contract.method,
      path: contract.path,
      status,
    }).reduce<unknown>((current, entry) => {
      return entry.transform(current);
    }, response.body);
    if (body === undefined) {
      throw new Error(
        `Client response transform for ${contract.method} ${contract.path} returned no body`,
      );
    }

    if (
      (!observeJsonResponse && !streamJsonResponse) ||
      status < 200 ||
      status >= 300
    ) {
      return finish(context.json(body, status as ContentfulStatusCode));
    }

    const serializationStartedAt = monotonicNow();
    const serialized = JSON.stringify(body);
    if (serialized === undefined) {
      throw new Error("JSON response could not be serialized");
    }
    const serializationDurationMs = Math.max(
      0,
      monotonicNow() - serializationStartedAt,
    );
    // Streaming avoids the function's buffered response ceiling. Bytes are
    // sliced after UTF-8 encoding, so a boundary cannot corrupt a character.
    const bytes = streamJsonResponse
      ? new TextEncoder().encode(serialized)
      : null;
    let offset = 0;
    const stream =
      bytes === null
        ? null
        : new ReadableStream<Uint8Array>({
            pull(controller) {
              if (offset >= bytes.length) {
                controller.close();
                return;
              }
              const end = Math.min(offset + 64 * 1024, bytes.length);
              controller.enqueue(bytes.subarray(offset, end));
              offset = end;
            },
          });
    const jsonResponse = context.body(
      stream ?? serialized,
      status as ContentfulStatusCode,
      {
        "Content-Type": "application/json",
      },
    );
    const observationResult = safeSync(() => {
      observeJsonResponse?.(context, {
        byteLength: Buffer.byteLength(serialized),
        serializationDurationMs,
      });
    });
    if ("error" in observationResult) {
      // An ordinary observation error must not fail a successful claim.
      L.warn("JSON response observation failed");
    }
    return finish(jsonResponse);
  };
}
