import { AsyncLocalStorage } from "node:async_hooks";

import type {
  DurableObjectNamespace,
  R2Bucket,
} from "@cloudflare/workers-types";
import type { StorageReadSite } from "@okouai/core/log-utils";

import type { SignedApnsNotification } from "./apns-transport";
import type { ApiDb } from "./db-types";
import type { PgDiagnostics } from "./pg-diagnostics";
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

export interface StorageBindings {
  readonly MEDIA?: {
    input(body: ReadableStream<Uint8Array>): {
      transform(options: { width: number }): {
        output(options: { mode: "frame"; time: string; format: "jpg" }): {
          response(): Promise<Pick<Response, "ok" | "headers" | "arrayBuffer">>;
        };
      };
    };
  };
  readonly VOICE_UPLOADS?: DurableObjectNamespace;
  readonly USER_STORAGES_BUCKET?: R2Bucket;
  readonly PUBLIC_ARTIFACTS_BUCKET?: R2Bucket;
  readonly PRIVATE_ARTIFACTS_BUCKET?: R2Bucket;
  readonly HOSTED_SITES_BUCKET?: R2Bucket;
}

/** Worker request bindings and lifecycle hooks. */
export interface RequestRuntime {
  /** Root signal for one HTTP request. */
  readonly signal: AbortSignal;
  /** Set only when deployment attached a private chat tail consumer. */
  readonly chatLaunchTail?: boolean;
  /** Only the private APNs transport may form device-token URLs. */
  readonly apns?: {
    readonly send: (notification: SignedApnsNotification) => Promise<Response>;
  };
  readonly storage: StorageBindings;
  /** Allocated only on failure. Concurrent reads must keep their own call sites. */
  storageReadSites?: WeakMap<Error, StorageReadSite>;
  /** The host owns the client-certificate private key and TLS handshake. */
  readonly gcpMtls?: {
    readonly fetch: (url: string, init: RequestInit) => Promise<Response>;
  };
  readonly database: () => ApiDb;
  readonly dbDiagnostics: PgDiagnostics;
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
