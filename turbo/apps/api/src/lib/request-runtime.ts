import { AsyncLocalStorage } from "node:async_hooks";

import type { ApiDb } from "./db-types";
import { singleton } from "./singleton";

/** Shared attributes supported by both native Workers and Node query spans. */
export interface RequestQuerySpan {
  readonly setAttributes: (
    attributes: Readonly<Record<string, string | number>>,
  ) => void;
}

export type RequestRoute =
  | { readonly path_template: string }
  | { readonly request_kind: "cors_preflight" | "client_upgrade" | "unknown" };

/** Only Workers supply this context; Node/Vercel retain their existing owners. */
export interface RequestRuntime {
  /** Application work, including waitUntil tasks, can outlive the HTTP client. */
  readonly signal: AbortSignal;
  /** The host owns the client-certificate private key and TLS handshake. */
  readonly gcpMtls?: {
    readonly fetch: (url: string, init: RequestInit) => Promise<Response>;
  };
  readonly database: () => ApiDb;
  readonly waitUntil: (work: Promise<unknown>) => void;
  readonly traceQuery: (
    name: string,
    execute: (span: RequestQuerySpan) => Promise<unknown>,
  ) => Promise<unknown>;
  readonly observeHttp: (
    method: string,
    route: RequestRoute,
    status: number,
  ) => void;
}

const requestRuntime = singleton(() => {
  return new AsyncLocalStorage<RequestRuntime>();
});

export function currentRequestRuntime(): RequestRuntime | undefined {
  return requestRuntime().getStore();
}

export function withRequestRuntime<T>(
  runtime: RequestRuntime,
  work: () => T,
): T {
  return requestRuntime().run(runtime, work);
}
