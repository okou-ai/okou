import { DatabaseError, type Pool } from "pg";

import { safeSync } from "../signals/utils";
import { monotonicNow } from "./time";

export type PoolAcquirePath = "idle" | "new" | "queued";

interface Checkout {
  readonly path: PoolAcquirePath;
  readonly durationMs: number;
  errorAt?: number;
  endAt?: number;
}

export interface PgOperation {
  checkout?: Checkout;
  queryStartedAt?: number;
}

function failureKind(error: Error) {
  if (error instanceof DatabaseError) {
    return "postgres_error";
  }
  switch (error.message) {
    case "Network connection lost.":
    case "Network connection lost": {
      return "network_connection_lost";
    }
    case "Connection terminated unexpectedly": {
      return "connection_terminated_unexpectedly";
    }
    case "Connection terminated": {
      return "connection_terminated";
    }
    case "timeout exceeded when trying to connect":
    case "Connection terminated due to connection timeout": {
      return "connect_timeout";
    }
  }
  if ("code" in error) {
    const code = error.code;
    switch (code) {
      case "ECONNRESET":
      case "ECONNREFUSED":
      case "ETIMEDOUT":
      case "EPIPE": {
        return code;
      }
    }
  }
}

function classifyFailure(error: unknown) {
  let kind: ReturnType<typeof failureKind>;
  let retryable: boolean | undefined;
  // Bound cause traversal even for cyclic driver errors. Never copy arbitrary
  // codes, names, messages, statements or parameters into the request record.
  for (let depth = 0; depth < 4 && error instanceof Error; depth += 1) {
    kind = failureKind(error) ?? kind;
    const flag = "retryable" in error ? error.retryable : undefined;
    if (typeof flag === "boolean") {
      retryable = flag;
    }
    error = error.cause;
  }
  return {
    db_failure_kind: kind ?? "unknown",
    ...(retryable !== undefined && { db_failure_retryable: retryable }),
  };
}

function summarizeFailure(error: unknown, operation: PgOperation) {
  const { checkout, queryStartedAt } = operation;
  const classification = safeSync(() => {
    return classifyFailure(error);
  });
  return {
    ...("ok" in classification
      ? classification.ok
      : { db_failure_kind: "unknown" }),
    ...(checkout && {
      db_acquire_path: checkout.path,
      db_acquire_ms: checkout.durationMs,
    }),
    ...(queryStartedAt === undefined
      ? { db_failure_phase: checkout ? "acquire" : "unknown" }
      : {
          db_failure_phase: "query",
          db_query_ms: monotonicNow() - queryStartedAt,
          ...(checkout?.errorAt !== undefined &&
            checkout.errorAt >= queryStartedAt && {
              db_client_error_ms: checkout.errorAt - queryStartedAt,
            }),
          ...(checkout?.endAt !== undefined &&
            checkout.endAt >= queryStartedAt && {
              db_client_end_ms: checkout.endAt - queryStartedAt,
            }),
        }),
  };
}

/** One Worker invocation, with independent observations for concurrent checkouts. */
export class PgDiagnostics {
  private readonly clients = new WeakMap<object, Checkout>();
  failure?: ReturnType<typeof summarizeFailure>;

  watch(pool: Pool, observeError: (error: Error) => void): void {
    const clients = this.clients;
    function clientError(this: object, error: Error): void {
      const checkout = clients.get(this);
      if (checkout) {
        checkout.errorAt ??= monotonicNow();
      }
      observeError(error);
    }
    function clientEnd(this: object): void {
      const checkout = clients.get(this);
      if (checkout) {
        checkout.endAt ??= monotonicNow();
      }
    }
    pool.on("error", observeError);
    pool.on("acquire", (client) => {
      client.on("error", clientError);
      client.on("end", clientEnd);
    });
    pool.on("release", (_error, client) => {
      // pg also closes clients during ordinary query error cleanup. Only
      // signals observed before release belong to this checkout.
      client.removeListener("error", clientError);
      client.removeListener("end", clientEnd);
      clients.delete(client);
    });
  }

  acquired(client: object, checkout: Checkout): void {
    this.clients.set(client, checkout);
  }

  clientQuery(client: object): PgOperation {
    return {
      checkout: this.clients.get(client),
      queryStartedAt: monotonicNow(),
    };
  }

  record(error: unknown, operation: PgOperation): void {
    // A failed query can trigger more failures during transaction cleanup.
    this.failure ??= summarizeFailure(error, operation);
  }
}
