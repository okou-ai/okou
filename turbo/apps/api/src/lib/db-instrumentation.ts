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

import { settleIncludingAbort } from "../signals/utils";
import type { PgOperation, PoolAcquirePath } from "./pg-diagnostics";
import { singleton } from "./singleton";
import { monotonicNow } from "./time";
import { deriveSqlSpanName } from "./sql-span-name";
import {
  currentRequestRuntime,
  type RequestQuerySpan,
} from "./request-runtime";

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
  return new AsyncLocalStorage<{
    readonly span: RequestQuerySpan;
    readonly operation: PgOperation;
  }>();
});

type AnyArgs = readonly unknown[];
type PgQuery = (...args: AnyArgs) => unknown;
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
    // pg query is overloaded: when the caller passes a trailing callback
    // (pool.query does this internally to drive client.query), the result is
    // undefined and the callback is the only completion signal. The outer
    // pool query already produced a span, so do not create another client span.
    const callback = args[args.length - 1];
    if (typeof callback === "function") {
      return Reflect.apply(original, target, args);
    }

    const sql = extractSql(args);
    const spanName = deriveSqlSpanName(sql) ?? "pg.query";
    const runtime = currentRequestRuntime();
    if (runtime) {
      // Native Workers spans inherit the platform's active request span, not
      // an unrelated Node SDK provider. Callback-style pool internals above
      // remain untraced so each query is counted only once.
      return runtime.traceQuery(spanName, async (span) => {
        const execute = (): Promise<unknown> => {
          return Reflect.apply(original, target, args) as Promise<unknown>;
        };
        const operation: PgOperation = markPoolQuery
          ? {}
          : runtime.dbDiagnostics.clientQuery(target);
        const result = await settleIncludingAbort(() => {
          return markPoolQuery
            ? scopedRuntimePoolQuerySpan().run({ span, operation }, execute)
            : execute();
        });
        if (!result.ok) {
          runtime.dbDiagnostics.record(result.error, operation);
          throw result.error;
        }
        span.setAttributes(queryResultAttributes(result.value));
        return result.value;
      });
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
            span.end();
          });
      },
    );
  } as PgQuery;
}

export function instrumentPgPool(pool: Pool, tracer: Tracer): Pool {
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
    const runtime = currentRequestRuntime();
    if (!runtime && !isPoolConnectCallback(callback)) {
      return originalConnect().then(instrumentClient);
    }
    const startedAt = monotonicNow();
    const path = acquisitionPath(pool);
    if (isPoolConnectCallback(callback)) {
      const markedSpan = context.active().getValue(POOL_QUERY_SPAN_KEY);
      // Capture before enqueueing: another request can release the client
      // that eventually delivers this checkout.
      const query = scopedRuntimePoolQuerySpan.peek()?.getStore();
      const wrappedCallback: PoolConnectCallback = (error, client, release) => {
        const completedAt = monotonicNow();
        const durationMs = completedAt - startedAt;
        if (markedSpan instanceof PoolQuerySpan) {
          markedSpan.span.setAttributes({
            [POOL_ACQUIRE_DURATION_ATTRIBUTE]: durationMs,
            [POOL_ACQUIRE_PATH_ATTRIBUTE]: path,
          });
        }
        if (query) {
          query.span.setAttributes({
            [POOL_ACQUIRE_DURATION_ATTRIBUTE]: durationMs,
            [POOL_ACQUIRE_PATH_ATTRIBUTE]: path,
          });
          const checkout = { path, durationMs };
          query.operation.checkout = checkout;
          if (client && !error) {
            query.operation.queryStartedAt = completedAt;
            runtime?.dbDiagnostics.acquired(client, checkout);
          }
        }
        callback(error, client, release);
      };
      const wrappedArgs = [...args.slice(0, -1), wrappedCallback] as const;
      return Reflect.apply(originalConnect, pool, wrappedArgs);
    }

    return originalConnect().then(
      (client) => {
        runtime?.dbDiagnostics.acquired(client, {
          path,
          durationMs: monotonicNow() - startedAt,
        });
        return instrumentClient(client);
      },
      (error: unknown) => {
        runtime?.dbDiagnostics.record(error, {
          checkout: { path, durationMs: monotonicNow() - startedAt },
        });
        throw error;
      },
    );
  } as Pool["connect"];

  return pool;
}
