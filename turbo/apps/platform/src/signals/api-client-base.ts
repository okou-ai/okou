import { chatThreadEventsContract } from "@okouai/api-contracts/client/chat-threads";
import {
  initClient,
  trpcRestFetchApi,
} from "@okouai/api-contracts/client/transport";
import type {
  ClientRoute,
  ClientRouter,
  ApiFetcherArgs,
  ApiFetcherResponse,
  InitClientArgs,
  InitClientReturn,
} from "@okouai/api-contracts/client/types";
import { validateClientResponse } from "@okouai/api-contracts/client/response-validation";
import {
  CLIENT_REQUEST_ID_HEADER,
  SESSION_TOKEN_EXPIRED_HEADER,
} from "@okouai/api-contracts/contracts/client-headers";

import { IN_VITEST } from "../env.ts";
import { markReadFailure } from "../lib/network-error.ts";
import {
  clientTelemetryOutcomeForError,
  type ClientTelemetryOperation,
  recordClientTelemetry,
  startClientTelemetryMeasurement,
} from "../lib/client-telemetry.ts";
import { addClientHeaders } from "./client-headers.ts";
import { reportForceUpgradeResponse } from "./force-upgrade.ts";
import { isAbortError, onRejection } from "./utils.ts";

export interface RequestAuth {
  readonly token: string | null;
  readonly recovery?: {
    readonly validate: () => void;
    readonly refresh: () => Promise<string | null>;
  };
}

function sessionTokenExpired(
  response: Pick<ApiFetcherResponse, "status" | "headers">,
) {
  return (
    response.status === 401 &&
    response.headers.get(SESSION_TOKEN_EXPIRED_HEADER) === "1"
  );
}

/** Inspect only HTTP results. The caller still passes the original promise to
 * accept so transport failures keep their usual presentation and cancellation. */
export async function readEndedWithExpiredSession(
  request: Promise<Pick<ApiFetcherResponse, "status" | "headers">>,
) {
  const [response] = await Promise.allSettled([request]);
  return response.status === "fulfilled" && sessionTokenExpired(response.value);
}

interface AuthedClientOptions {
  readonly baseUrl: string;
  readonly clientVersion: string;
  readonly recoverableReads: readonly ClientRoute[];
  readonly getAuth: (
    canRecover: boolean,
    signal?: AbortSignal,
  ) => Promise<RequestAuth>;
  readonly getTokenGuard?: () => () => void;
  readonly getVercelProtectionBypass: () => string | undefined;
  readonly resolvePath?: (
    path: string,
    ctx: { method: string },
  ) => Promise<string> | string;
}

const API_BOOTSTRAP_SELECTOR =
  'script[type="application/json"][data-okou-api-bootstrap]';

function findBootstrapResponseScript(
  method: string,
  path: string,
): HTMLScriptElement | null {
  const currentDocument = globalThis.document;
  if (currentDocument === undefined) {
    return null;
  }

  for (const script of currentDocument.querySelectorAll<HTMLScriptElement>(
    API_BOOTSTRAP_SELECTOR,
  )) {
    if (
      script.dataset.method !== method ||
      script.dataset.path !== encodeURIComponent(path) ||
      script.dataset.contentType !== "application/json"
    ) {
      continue;
    }

    return script;
  }

  return null;
}

/** Discard an unread Worker prefetch when its resource is invalidated. */
export function discardApiBootstrapResponse(
  method: string,
  path: string,
): void {
  findBootstrapResponseScript(method, path)?.remove();
}

function takeBootstrapResponse(
  method: string,
  requestUrl: string,
  baseUrl: string,
): {
  readonly status: 200 | 409;
  readonly body: unknown;
  readonly headers: Headers;
} | null {
  const url = new URL(requestUrl, baseUrl);
  const script = findBootstrapResponseScript(
    method,
    `${url.pathname}${url.search}`,
  );
  if (!script) {
    return null;
  }

  // Bootstrap can also carry the preferences initialization response (409).
  const body: unknown = JSON.parse(script.textContent ?? "");
  const headers = new Headers({ "Content-Type": "application/json" });
  script.remove();
  return { status: script.dataset.status === "409" ? 409 : 200, body, headers };
}

export function createAuthedContractClient<T extends ClientRouter>(
  contract: T,
  options: AuthedClientOptions,
): InitClientReturn<T, InitClientArgs> {
  return initClient(contract, {
    baseUrl: options.baseUrl,
    jsonQuery: false,
    // Validation is handled below so errors include the actual response body.
    validateResponse: false,
    api: async (args: ApiFetcherArgs) => {
      const canRecover = options.recoverableReads.includes(args.route);
      // Shared reads can outlive a route, but a discarded document must not
      // start or finish another attempt after an upgrade or session switch.
      const signal =
        args.fetchOptions?.signal ??
        (canRecover ? window._okou?.rootSignal : undefined);
      const path = options.resolvePath
        ? await options.resolvePath(args.path, { method: args.route.method })
        : args.path;
      signal?.throwIfAborted();

      const requestWithToken = async (
        token: string | null,
        retryOf?: string,
      ) => {
        const headers = new Headers(args.headers);
        if (token) {
          headers.set("Authorization", `Bearer ${token}`);
        }
        addClientHeaders(headers, options.clientVersion);
        const requestId = headers.get(CLIENT_REQUEST_ID_HEADER) ?? undefined;
        const vercelProtectionBypass = options.getVercelProtectionBypass();
        if (vercelProtectionBypass) {
          headers.set("X-Vercel-Protection-Bypass", vercelProtectionBypass);
        }
        const measurement = startClientTelemetryMeasurement();
        const requestTelemetry = {
          event_name: "http.request",
          method: args.route.method,
          route: args.route.path,
          ...(retryOf && { retry_of: retryOf, client_request_id: requestId }),
        } satisfies ClientTelemetryOperation;
        const request = trpcRestFetchApi({
          ...args,
          fetchOptions: {
            ...args.fetchOptions,
            signal,
            credentials: "include",
          },
          headers,
          path,
        });
        // eslint-disable-next-line ccstate/no-on-rejection -- 存量 2026/10/21: shared network-failure telemetry.
        const result = await onRejection(request, (error) => {
          const isCatchUp = args.route === chatThreadEventsContract.catchUp;
          // A cancelled fetch can surface a transport error while reading the body.
          const cancelled =
            isCatchUp && signal?.aborted && isAbortError(signal.reason);
          recordClientTelemetry(
            measurement,
            requestTelemetry,
            cancelled ? "aborted" : clientTelemetryOutcomeForError(error),
          );
          if (cancelled) {
            signal.throwIfAborted();
          }
          if (args.route.method === "GET" || isCatchUp) {
            markReadFailure(
              error,
              { resource: "api", route: args.route },
              signal,
            );
          }
        });
        recordClientTelemetry(
          measurement,
          {
            ...requestTelemetry,
            response_status_code: result.status,
            ...(result.status === 401 && { client_request_id: requestId }),
          },
          result.status >= 500 ? "error" : "success",
        );
        return { result, requestId };
      };

      let response: ApiFetcherResponse | null = takeBootstrapResponse(
        args.method,
        path,
        options.baseUrl,
      );
      if (!response) {
        const validateToken = options.getTokenGuard?.();
        signal?.throwIfAborted();
        validateToken?.();
        const { token, recovery } = await options.getAuth(canRecover, signal);
        signal?.throwIfAborted();
        validateToken?.();
        const first = await requestWithToken(token);
        response = first.result;
        if (recovery && sessionTokenExpired(response)) {
          const validate = () => {
            recovery.validate();
            validateToken?.();
          };
          validate();
          const fresh = await recovery.refresh();
          validate();
          if (fresh && fresh !== token) {
            response = (await requestWithToken(fresh, first.requestId)).result;
            validate();
          }
        }
      }

      reportForceUpgradeResponse(response);

      if (IN_VITEST) {
        return validateClientResponse(args.route, response);
      }

      return response;
    },
  });
}
