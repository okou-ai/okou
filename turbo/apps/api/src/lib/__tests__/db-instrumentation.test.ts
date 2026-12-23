import { EventEmitter } from "node:events";
import { trace } from "@opentelemetry/api";
import { describe, expect, it } from "vitest";
import { createDeferredPromise } from "../../signals/utils";
import { instrumentPgPool } from "../db-instrumentation";
import { PgDiagnostics } from "../pg-diagnostics";
import { withRequestRuntime, type RequestRuntime } from "../request-runtime";

type PoolTarget = Parameters<typeof instrumentPgPool>[0];
type PoolConnectCallback = (
  error: Error | undefined,
  client?: FakeClient,
  release?: (error?: Error | boolean) => void,
) => void;

interface FakeClient {
  query: (
    text: string,
    callback?: (error: Error | undefined, result?: unknown) => void,
  ) => unknown;
}

interface FakePoolState {
  idleCount: number;
  waitingCount: number;
  totalCount: number;
  max: number;
  connectError?: Error;
  queryError?: Error;
  disconnect?: boolean;
}

function createFakePool(state: FakePoolState) {
  const events = new EventEmitter();
  const clientEvents = new EventEmitter();
  const client = Object.assign(clientEvents, {
    query(_text, callback) {
      const result = { command: "SELECT", rowCount: 1, rows: [{ ok: 1 }] };
      if (callback) {
        queueMicrotask(() => {
          if (state.disconnect) {
            clientEvents.emit("error", state.queryError);
          }
          callback(state.queryError, result);
        });
        return undefined;
      }
      return state.queryError
        ? Promise.reject(state.queryError)
        : Promise.resolve(result);
    },
  } satisfies FakeClient);

  function connect(callback: PoolConnectCallback): void;
  function connect(): Promise<FakeClient>;
  function connect(callback?: PoolConnectCallback): Promise<FakeClient> | void {
    if (callback) {
      const error = state.connectError;
      queueMicrotask(() => {
        if (error) {
          callback(error);
          return;
        }
        events.emit("acquire", client);
        callback(undefined, client, (failure) => {
          events.emit("release", failure, client);
          if (failure) {
            clientEvents.emit("end");
          }
        });
      });
      return;
    }
    if (state.connectError) {
      return Promise.reject(state.connectError);
    }
    events.emit("acquire", client);
    return Promise.resolve(client);
  }

  const pool = {
    on: events.on.bind(events),
    get idleCount() {
      return state.idleCount;
    },
    get waitingCount() {
      return state.waitingCount;
    },
    get totalCount() {
      return state.totalCount;
    },
    options: {
      get max() {
        return state.max;
      },
    },
    connect,
    async query(text: string) {
      const settled = createDeferredPromise<
        | { readonly ok: true; readonly value: unknown }
        | { readonly ok: false; readonly error: unknown }
      >(new AbortController().signal);
      pool.connect((connectError, acquired, release) => {
        if (connectError || !acquired) {
          settled.resolve({
            ok: false,
            error: connectError ?? new Error("Missing client"),
          });
          return;
        }
        acquired.query(text, (queryError, result) => {
          release?.(queryError);
          if (queryError) {
            settled.resolve({ ok: false, error: queryError });
            return;
          }
          settled.resolve({ ok: true, value: result });
        });
      });
      const outcome = await settled.promise;
      if (!outcome.ok) {
        throw outcome.error;
      }
      return outcome.value;
    },
  };

  const instrumented = instrumentPgPool(
    pool as unknown as PoolTarget,
    trace.getTracer("test-pg"),
  );
  return { pool: instrumented };
}

function untracedRequest(pool: PoolTarget): RequestRuntime {
  const dbDiagnostics = new PgDiagnostics();
  dbDiagnostics.watch(pool, () => {});
  return {
    dbDiagnostics,
    signal: new AbortController().signal,
    storage: {},
    database() {
      throw new Error("Unexpected database access");
    },
    observeHttp() {},
    traceQuery(_name, execute) {
      return execute({ setAttributes() {} });
    },
  };
}

describe("db-instrumentation", () => {
  it("classifies idle, new, and queued pool checkout paths", async () => {
    const cases = [
      {
        state: { idleCount: 1, waitingCount: 0, totalCount: 1, max: 10 },
        expected: "idle",
      },
      {
        state: { idleCount: 0, waitingCount: 0, totalCount: 1, max: 10 },
        expected: "new",
      },
      {
        state: { idleCount: 0, waitingCount: 0, totalCount: 10, max: 10 },
        expected: "queued",
      },
      {
        state: { idleCount: 1, waitingCount: 1, totalCount: 1, max: 10 },
        expected: "new",
      },
    ] as const;

    for (const testCase of cases) {
      const { pool } = createFakePool({ ...testCase.state });
      const attributes: Record<string, string | number> = {};
      await withRequestRuntime(
        {
          dbDiagnostics: new PgDiagnostics(),
          signal: new AbortController().signal,
          storage: {},
          database() {
            throw new Error("Unexpected database access");
          },
          observeHttp() {},
          traceQuery(_name, execute) {
            return execute({
              setAttributes(values) {
                Object.assign(attributes, values);
              },
            });
          },
        },
        async () => {
          await pool.query("SELECT 1");
        },
      );
      expect(attributes["vm0.db.pool.acquire.path"]).toBe(testCase.expected);
      expect(
        attributes["vm0.db.pool.acquire.duration_ms"],
      ).toBeGreaterThanOrEqual(0);
    }
  });

  it("redacts nested driver failures without losing the first unsampled disconnect", async () => {
    const cause = Object.assign(new Error("Network connection lost."), {
      retryable: false,
      code: "sensitive-code",
    });
    const state = {
      idleCount: 1,
      waitingCount: 0,
      totalCount: 1,
      max: 1,
      queryError: new Error("SELECT secret FROM private", { cause }),
      disconnect: true,
    };
    const { pool } = createFakePool(state);
    const request = untracedRequest(pool);
    await withRequestRuntime(request, async () => {
      await expect(pool.query("SELECT secret FROM private")).rejects.toBe(
        state.queryError,
      );
      state.disconnect = false;
      state.queryError = new Error("cleanup failed");
      await expect(pool.query("ROLLBACK")).rejects.toBe(state.queryError);
    });
    expect(request.dbDiagnostics.failure).toStrictEqual({
      db_failure_phase: "query",
      db_acquire_path: "idle",
      db_acquire_ms: expect.any(Number),
      db_query_ms: expect.any(Number),
      db_client_error_ms: expect.any(Number),
      db_failure_kind: "network_connection_lost",
      db_failure_retryable: false,
    });
  });

  it("preserves checkout and query results across concurrent untraced requests", async () => {
    const state = { idleCount: 0, waitingCount: 0, totalCount: 0, max: 1 };
    const connectError = new Error("connection refused");
    const queryError = new Error("query rejected");
    const failed = createFakePool({ ...state, connectError }).pool;
    const rejected = createFakePool({ ...state, queryError }).pool;
    const healthy = createFakePool(state).pool;
    await Promise.all([
      withRequestRuntime(untracedRequest(failed), async () => {
        await expect(failed.query("SELECT 1")).rejects.toBe(connectError);
        await expect(failed.connect()).rejects.toBe(connectError);
      }),
      withRequestRuntime(untracedRequest(rejected), async () => {
        await expect(rejected.query("SELECT 1")).rejects.toBe(queryError);
      }),
      withRequestRuntime(untracedRequest(healthy), async () => {
        await expect(healthy.query("SELECT 1")).resolves.toMatchObject({
          rows: [{ ok: 1 }],
        });
      }),
    ]);
  });

  it("propagates a failed pool checkout", async () => {
    const failed = createFakePool({
      idleCount: 0,
      waitingCount: 0,
      totalCount: 1,
      max: 10,
      connectError: new Error("connection refused"),
    });
    await expect(failed.pool.query("SELECT 1")).rejects.toThrow(
      "connection refused",
    );
  });

  it("propagates a failed promise checkout", async () => {
    const failedConnect = createFakePool({
      idleCount: 0,
      waitingCount: 0,
      totalCount: 1,
      max: 10,
      connectError: new Error("promise connect refused"),
    });
    await expect(failedConnect.pool.connect()).rejects.toThrow(
      "promise connect refused",
    );
  });
});
