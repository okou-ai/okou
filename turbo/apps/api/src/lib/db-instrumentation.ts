import { AsyncLocalStorage } from "node:async_hooks";
import { Socket } from "node:net";
import { performance } from "node:perf_hooks";

import {
  context,
  createContextKey,
  SpanKind,
  SpanStatusCode,
  type Span,
  type Tracer,
} from "@opentelemetry/api";
import type { Pool, PoolClient } from "pg";

import { singleton } from "./singleton";
import { deriveSqlSpanName } from "./sql-span-name";
import {
  currentRequestRuntime,
  type RequestQuerySpan,
} from "./request-runtime";
import { now } from "./time";
import { safeSync } from "../signals/utils";

const POOL_QUERY_SPAN_KEY = createContextKey("vm0.pg.pool-query-span");
const POOL_ACQUIRE_DURATION_ATTRIBUTE = "vm0.db.pool.acquire.duration_ms";
const POOL_ACQUIRE_PATH_ATTRIBUTE = "vm0.db.pool.acquire.path";
const CONNECTION_LOOKUP_DURATION_ATTRIBUTE =
  "vm0.db.connection.lookup.duration_ms";
const CONNECTION_SOCKET_CONNECT_DURATION_ATTRIBUTE =
  "vm0.db.connection.socket_connect.duration_ms";
const CONNECTION_ATTEMPT_COUNT_ATTRIBUTE = "vm0.db.connection.attempt_count";
const CONNECTION_ATTEMPT_FAILED_COUNT_ATTRIBUTE =
  "vm0.db.connection.attempt_failed_count";
const CONNECTION_ATTEMPT_TIMEOUT_COUNT_ATTRIBUTE =
  "vm0.db.connection.attempt_timeout_count";
const CONNECTION_ADDRESS_FAMILY_ATTRIBUTE = "vm0.db.connection.address_family";
const RESULT_COMMAND_ATTRIBUTE = "vm0.db.result.command";
const RESULT_ROW_COUNT_ATTRIBUTE = "vm0.db.result.row_count";

const scopedRuntimePoolQuerySpan = singleton(() => {
  return new AsyncLocalStorage<RequestQuerySpan | undefined>();
});

type AnyArgs = readonly unknown[];
type PgQuery = (...args: AnyArgs) => unknown;
type PoolAcquirePath = "idle" | "new" | "queued";
export interface PgPoolAcquisition {
  readonly durationMs: number;
  readonly path: PoolAcquirePath;
  readonly finishedAt: number;
}

export interface PgPoolAcquisitionCapture {
  readonly acquisitions: PgPoolAcquisition[];
  readonly onAcquire?: () => void;
}

const scopedPgPoolAcquisitionCapture = singleton(() => {
  return new AsyncLocalStorage<PgPoolAcquisitionCapture | undefined>();
});

export function availableIdlePoolConnections(
  pool: Pick<Pool, "idleCount" | "waitingCount">,
): number {
  return Math.max(0, pool.idleCount - pool.waitingCount);
}

function runOutsidePoolQueryInstrumentation(onAcquire: () => void): void {
  // Clear per-query instrumentation scopes before firing onAcquire so work
  // launched from this hook does not inherit the parent's acquisition capture,
  // execution capture, or active query span marker.
  const activeContext = context.active().deleteValue(POOL_QUERY_SPAN_KEY);
  context.with(activeContext, () => {
    scopedPgPoolAcquisitionCapture().run(undefined, () => {
      scopedPgQueryExecutionCapture().run(undefined, () => {
        scopedRuntimePoolQuerySpan().run(undefined, () => {
          safeSync(onAcquire);
        });
      });
    });
  });
}

export async function withPgPoolAcquisitionCapture<T>(
  capture: PgPoolAcquisitionCapture,
  operation: () => Promise<T>,
): Promise<T> {
  return await scopedPgPoolAcquisitionCapture().run(capture, operation);
}

export interface PgQueryExecution {
  // Client-call wall includes network and driver decoding, not just server SQL.
  readonly durationMs: number;
  readonly finishedAt: number;
}

export interface PgQueryExecutionCapture {
  readonly executions: PgQueryExecution[];
}

const scopedPgQueryExecutionCapture = singleton(() => {
  return new AsyncLocalStorage<PgQueryExecutionCapture | undefined>();
});

export async function withPgQueryExecutionCapture<T>(
  capture: PgQueryExecutionCapture,
  operation: () => Promise<T>,
): Promise<T> {
  return await scopedPgQueryExecutionCapture().run(capture, operation);
}

type PoolRelease = (error?: Error | boolean) => void;
type PoolConnectCallback = (
  error: Error | undefined,
  client?: PoolClient,
  release?: PoolRelease,
) => void;

class PoolQuerySpan {
  constructor(readonly span: Span) {}
}

function normalizeAddressFamily(
  family: string | undefined,
): "ipv4" | "ipv6" | undefined {
  if (family === "IPv4") {
    return "ipv4";
  }
  if (family === "IPv6") {
    return "ipv6";
  }
  return undefined;
}

export function createInstrumentedPgStream(): Socket {
  const markedSpan = context.active().getValue(POOL_QUERY_SPAN_KEY);
  const querySpan =
    markedSpan instanceof PoolQuerySpan && markedSpan.span.isRecording()
      ? markedSpan.span
      : undefined;
  const socket = new Socket();
  if (!querySpan) {
    return socket;
  }
  const recordingSpan = querySpan;

  const startedAt = performance.now();
  let attemptCount = 0;
  let failedAttemptCount = 0;
  let timedOutAttemptCount = 0;

  function onLookup(): void {
    recordingSpan.setAttribute(
      CONNECTION_LOOKUP_DURATION_ATTRIBUTE,
      performance.now() - startedAt,
    );
  }

  function onConnectionAttempt(): void {
    attemptCount += 1;
    recordingSpan.setAttribute(
      CONNECTION_ATTEMPT_COUNT_ATTRIBUTE,
      attemptCount,
    );
  }

  function onConnectionAttemptFailed(): void {
    failedAttemptCount += 1;
    recordingSpan.setAttribute(
      CONNECTION_ATTEMPT_FAILED_COUNT_ATTRIBUTE,
      failedAttemptCount,
    );
  }

  function onConnectionAttemptTimeout(): void {
    timedOutAttemptCount += 1;
    recordingSpan.setAttribute(
      CONNECTION_ATTEMPT_TIMEOUT_COUNT_ATTRIBUTE,
      timedOutAttemptCount,
    );
  }

  function removePhaseListeners(): void {
    socket.removeListener("lookup", onLookup);
    socket.removeListener("connectionAttempt", onConnectionAttempt);
    socket.removeListener("connectionAttemptFailed", onConnectionAttemptFailed);
    socket.removeListener(
      "connectionAttemptTimeout",
      onConnectionAttemptTimeout,
    );
    socket.removeListener("connect", onConnect);
    socket.removeListener("close", removePhaseListeners);
  }

  function onConnect(): void {
    recordingSpan.setAttribute(
      CONNECTION_SOCKET_CONNECT_DURATION_ATTRIBUTE,
      performance.now() - startedAt,
    );
    const addressFamily = normalizeAddressFamily(socket.remoteFamily);
    if (addressFamily) {
      recordingSpan.setAttribute(
        CONNECTION_ADDRESS_FAMILY_ATTRIBUTE,
        addressFamily,
      );
    }
    removePhaseListeners();
  }

  socket.once("lookup", onLookup);
  socket.on("connectionAttempt", onConnectionAttempt);
  socket.on("connectionAttemptFailed", onConnectionAttemptFailed);
  socket.on("connectionAttemptTimeout", onConnectionAttemptTimeout);
  socket.once("connect", onConnect);
  socket.once("close", removePhaseListeners);

  return socket;
}

function extractSql(args: AnyArgs): string {
  const first = args[0];
  if (typeof first === "string") {
    return first;
  }
  if (
    first &&
    typeof first === "object" &&
    "text" in first &&
    typeof first.text === "string"
  ) {
    return first.text;
  }
  return "pg.query";
}

/**
 * pg's rowCount is the number of rows affected by INSERT, UPDATE, DELETE and
 * MERGE, or returned by SELECT. It describes only the top-level command: rows
 * changed inside a data-modifying CTE are not included.
 */
function queryResultAttributes(
  result: unknown,
): Record<string, string | number> {
  const attributes: Record<string, string | number> = {};
  if (typeof result !== "object" || result === null) {
    return attributes;
  }
  if ("command" in result && typeof result.command === "string") {
    attributes[RESULT_COMMAND_ATTRIBUTE] = result.command;
  }
  if ("rowCount" in result && typeof result.rowCount === "number") {
    attributes[RESULT_ROW_COUNT_ATTRIBUTE] = result.rowCount;
  }
  return attributes;
}

function acquisitionPath(pool: Pool): PoolAcquirePath {
  // With no idle client, pg-pool either starts a connection immediately or
  // queues solely based on whether the pool is full. This can leapfrog older
  // waiters while a removed client is still closing.
  if (pool.idleCount === 0) {
    return pool.totalCount < pool.options.max ? "new" : "queued";
  }

  // Idle delivery is deferred to the next tick, so a synchronous burst can
  // observe the same idle clients before earlier waiters receive them. Treat
  // waitingCount as the new request's zero-based position and reserve both
  // idle clients and remaining connection slots for earlier requests.
  const position = pool.waitingCount;
  if (position < pool.idleCount) {
    return "idle";
  }
  const availableClientCount =
    pool.idleCount + pool.options.max - pool.totalCount;
  if (position < availableClientCount) {
    return "new";
  }
  return "queued";
}

function isPoolConnectCallback(value: unknown): value is PoolConnectCallback {
  return typeof value === "function";
}

function instrumentQuery(
  target: object,
  original: PgQuery,
  tracer: Tracer,
  markPoolQuery: boolean,
): PgQuery {
  return function instrumentedQuery(this: unknown, ...args: AnyArgs): unknown {
    // Only client calls own execution; the outer pool call includes acquisition.
    // Capture the request scope at entry, including callback-style pool queries.
    const capture = markPoolQuery
      ? undefined
      : scopedPgQueryExecutionCapture.peek()?.getStore();
    const startedAt = capture ? performance.now() : undefined;
    const recordExecution = (): void => {
      if (capture && startedAt !== undefined) {
        safeSync(() => {
          capture.executions.push({
            durationMs: performance.now() - startedAt,
            finishedAt: now(),
          });
        });
      }
    };
    // pg query is overloaded: when the caller passes a trailing callback
    // (pool.query does this internally to drive client.query), the result is
    // undefined and the callback is the only completion signal. The outer
    // pool query already produced a span, so do not create another client span.
    const callback = args[args.length - 1];
    if (typeof callback === "function") {
      if (!capture) {
        return Reflect.apply(original, target, args);
      }
      const wrappedCallback = function (this: unknown, ...result: AnyArgs) {
        recordExecution();
        return Reflect.apply(callback, this, result);
      };
      return Reflect.apply(original, target, [
        ...args.slice(0, -1),
        wrappedCallback,
      ]);
    }

    const sql = extractSql(args);
    const spanName = deriveSqlSpanName(sql) ?? "pg.query";
    const runtime = currentRequestRuntime();
    if (runtime) {
      // Native Workers spans inherit the platform's active request span, not
      // an unrelated Node SDK provider. Callback-style pool internals above
      // remain untraced so each query is counted only once.
      return runtime
        .traceQuery(spanName, sql, async (span) => {
          const execute = (): Promise<unknown> => {
            return Reflect.apply(original, target, args) as Promise<unknown>;
          };
          const result = await (markPoolQuery
            ? scopedRuntimePoolQuerySpan().run(span, execute)
            : execute());
          span.setAttributes(queryResultAttributes(result));
          return result;
        })
        .finally(recordExecution);
    }
    return tracer.startActiveSpan(
      spanName,
      {
        kind: SpanKind.CLIENT,
        attributes: {
          "db.system": "postgresql",
          "db.statement": sql,
        },
      },
      (span) => {
        // Pool-level queries mark their exact outer span while pg-pool
        // synchronously calls connect(callback). The callback may run much
        // later, so acquisition instrumentation captures this marked span at
        // connect entry instead of looking up whichever request context is
        // active when a queued client finally becomes available.
        const execute = (): Promise<unknown> => {
          return Reflect.apply(original, target, args) as Promise<unknown>;
        };
        const query =
          markPoolQuery && span.isRecording()
            ? context.with(
                context
                  .active()
                  .setValue(POOL_QUERY_SPAN_KEY, new PoolQuerySpan(span)),
                execute,
              )
            : execute();

        // The span parents to whatever request span is active when the query
        // starts. Slice DB spans by route via a trace_id join to the Hono
        // server span; never copy request-scoped attributes onto pooled
        // client spans.
        return query
          .then(
            (result) => {
              span.setAttributes(queryResultAttributes(result));
              span.setStatus({ code: SpanStatusCode.OK });
              return result;
            },
            (error: unknown) => {
              span.setStatus({
                code: SpanStatusCode.ERROR,
                message: error instanceof Error ? error.message : String(error),
              });
              span.recordException(
                error instanceof Error ? error : String(error),
              );
              throw error;
            },
          )
          .finally(() => {
            recordExecution();
            span.end();
          });
      },
    );
  } as PgQuery;
}

export function instrumentPgPool(pool: Pool, tracer: Tracer): Pool {
  // Establish the scope before any checkout is queued. Otherwise a callback
  // registered before the first capture could inherit that later request's
  // scope when its connection is delivered by the request's release.
  const queryCaptureStorage = scopedPgQueryExecutionCapture();
  const originalQuery = pool.query.bind(pool) as PgQuery;
  pool.query = instrumentQuery(
    pool,
    originalQuery,
    tracer,
    true,
  ) as Pool["query"];

  const instrumentedClients = new WeakSet<PoolClient>();
  const instrumentClient = (client: PoolClient): PoolClient => {
    if (!instrumentedClients.has(client)) {
      const clientQuery = client.query.bind(client) as PgQuery;
      client.query = instrumentQuery(
        client,
        clientQuery,
        tracer,
        false,
      ) as PoolClient["query"];
      instrumentedClients.add(client);
    }
    return client;
  };
  const originalConnect = pool.connect.bind(pool);
  pool.connect = function patchedConnect(...args: AnyArgs) {
    const callback = args[args.length - 1];
    if (isPoolConnectCallback(callback)) {
      const markedSpan = context.active().getValue(POOL_QUERY_SPAN_KEY);
      // Capture before enqueueing: another request can release the client
      // that eventually delivers this checkout.
      const runtimeSpan = scopedRuntimePoolQuerySpan.peek()?.getStore();
      const capture = scopedPgPoolAcquisitionCapture.peek()?.getStore();
      const queryCapture = queryCaptureStorage.getStore();

      const startedAt = performance.now();
      const path = acquisitionPath(pool);
      const wrappedCallback: PoolConnectCallback = (error, client, release) => {
        const durationMs = performance.now() - startedAt;
        if (markedSpan instanceof PoolQuerySpan) {
          markedSpan.span.setAttributes({
            [POOL_ACQUIRE_DURATION_ATTRIBUTE]: durationMs,
            [POOL_ACQUIRE_PATH_ATTRIBUTE]: path,
          });
        }
        runtimeSpan?.setAttributes({
          [POOL_ACQUIRE_DURATION_ATTRIBUTE]: durationMs,
          [POOL_ACQUIRE_PATH_ATTRIBUTE]: path,
        });
        if (capture) {
          // Optional diagnostics must not interrupt delivery of the client or
          // its original acquisition error to the query owner.
          safeSync(() => {
            capture.acquisitions.push({ durationMs, path, finishedAt: now() });
          });
        }
        if (client && queryCapture) {
          instrumentClient(client);
        }
        // A queued checkout can be delivered by another request's release.
        // Its client query must use the checkout owner's capture, not that
        // releasing request's currently active AsyncLocalStorage context.
        queryCaptureStorage.run(queryCapture, () => {
          callback(error, client, release);
        });
        if (!error && client && capture?.onAcquire) {
          runOutsidePoolQueryInstrumentation(capture.onAcquire);
        }
      };
      const wrappedArgs = [...args.slice(0, -1), wrappedCallback] as const;
      return Reflect.apply(originalConnect, pool, wrappedArgs);
    }

    const capture = scopedPgPoolAcquisitionCapture.peek()?.getStore();
    const startedAt = capture ? performance.now() : undefined;
    const path = capture ? acquisitionPath(pool) : undefined;
    const recordAcquisition = (): void => {
      if (capture && startedAt !== undefined && path) {
        safeSync(() => {
          capture.acquisitions.push({
            durationMs: performance.now() - startedAt,
            path,
            finishedAt: now(),
          });
        });
      }
    };
    const promise = Reflect.apply(
      originalConnect,
      pool,
      args,
    ) as Promise<PoolClient>;
    return promise.then(
      (client) => {
        recordAcquisition();
        const instrumented = instrumentClient(client);
        if (capture?.onAcquire) {
          runOutsidePoolQueryInstrumentation(capture.onAcquire);
        }
        return instrumented;
      },
      (error: unknown) => {
        recordAcquisition();
        throw error;
      },
    );
  } as Pool["connect"];

  return pool;
}
