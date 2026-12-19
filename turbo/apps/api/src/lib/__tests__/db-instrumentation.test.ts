import { trace } from "@opentelemetry/api";
import { describe, expect, it } from "vitest";
import { createDeferredPromise } from "../../signals/utils";
import {
  availableIdlePoolConnections,
  instrumentPgPool,
  withPgPoolAcquisitionCapture,
  withPgQueryExecutionCapture,
  type PgPoolAcquisitionCapture,
  type PgQueryExecutionCapture,
} from "../db-instrumentation";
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
}

function createFakePool(state: FakePoolState) {
  const executedSql: string[] = [];
  const client: FakeClient = {
    query(text, callback) {
      executedSql.push(text);
      const result = { command: "SELECT", rowCount: 1, rows: [{ ok: 1 }] };
      if (callback) {
        queueMicrotask(() => {
          callback(undefined, result);
        });
        return undefined;
      }
      return Promise.resolve(result);
    },
  };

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
        callback(undefined, client, () => {});
      });
      return;
    }
    if (state.connectError) {
      return Promise.reject(state.connectError);
    }
    return Promise.resolve(client);
  }

  const pool = {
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
  return { pool: instrumented, executedSql };
}

describe("db-instrumentation", () => {
  it("computes unallocated idle pool connections without going negative", () => {
    expect(
      availableIdlePoolConnections({ idleCount: 0, waitingCount: 0 }),
    ).toBe(0);
    expect(
      availableIdlePoolConnections({ idleCount: 1, waitingCount: 0 }),
    ).toBe(1);
    expect(
      availableIdlePoolConnections({ idleCount: 1, waitingCount: 1 }),
    ).toBe(0);
    expect(
      availableIdlePoolConnections({ idleCount: 2, waitingCount: 1 }),
    ).toBe(1);
    expect(
      availableIdlePoolConnections({ idleCount: 1, waitingCount: 3 }),
    ).toBe(0);
  });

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
      const acquisitionCapture: PgPoolAcquisitionCapture = { acquisitions: [] };
      const executionCapture: PgQueryExecutionCapture = { executions: [] };

      await withPgPoolAcquisitionCapture(acquisitionCapture, () => {
        return withPgQueryExecutionCapture(executionCapture, async () => {
          await pool.query("SELECT 1");
        });
      });

      expect(acquisitionCapture.acquisitions).toHaveLength(1);
      expect(acquisitionCapture.acquisitions[0]?.path).toBe(testCase.expected);
      expect(
        acquisitionCapture.acquisitions[0]?.durationMs,
      ).toBeGreaterThanOrEqual(0);
      expect(executionCapture.executions).toHaveLength(1);
      expect(executionCapture.executions[0]?.durationMs).toBeGreaterThanOrEqual(
        0,
      );
    }
  });

  it("fires onAcquire after client dispatch and isolated from parent captures and runtime query spans", async () => {
    const state: FakePoolState = {
      idleCount: 1,
      waitingCount: 0,
      totalCount: 1,
      max: 10,
    };
    const { pool, executedSql } = createFakePool(state);

    const events: string[] = [];
    let unwrappedNestedQuery: Promise<unknown> | undefined;
    let capturedNestedQuery: Promise<unknown> | undefined;
    const nestedAcquisition: PgPoolAcquisitionCapture = { acquisitions: [] };
    const nestedExecution: PgQueryExecutionCapture = { executions: [] };
    const spanAttributesBySql = new Map<
      string,
      Record<string, string | number>
    >();

    const runtime: RequestRuntime = {
      signal: new AbortController().signal,
      database() {
        throw new Error(
          "database() should not be called directly in this test",
        );
      },
      waitUntil() {},
      async traceQuery(_name, sql, execute) {
        const attributes: Record<string, string | number> = {};
        if (sql) {
          spanAttributesBySql.set(sql, attributes);
        }
        return await execute({
          setAttributes(next) {
            Object.assign(attributes, next);
          },
        });
      },
      observeHttp() {},
    };

    const parentAcquisition: PgPoolAcquisitionCapture = {
      acquisitions: [],
      onAcquire() {
        events.push(`onAcquire:sql=${executedSql.join(",")}`);
        // Simulate starting both unwrapped and explicitly captured background
        // queries on a now-empty pool; neither may contaminate parent scopes.
        state.idleCount = 0;
        unwrappedNestedQuery = pool.query("SELECT 2");
        capturedNestedQuery = withPgPoolAcquisitionCapture(
          nestedAcquisition,
          () => {
            return withPgQueryExecutionCapture(nestedExecution, async () => {
              return await pool.query("SELECT 3");
            });
          },
        );
      },
    };
    const parentExecution: PgQueryExecutionCapture = { executions: [] };

    await withRequestRuntime(runtime, () => {
      return withPgPoolAcquisitionCapture(parentAcquisition, () => {
        return withPgQueryExecutionCapture(parentExecution, async () => {
          await pool.query("SELECT 1");
        });
      });
    });
    await Promise.all([unwrappedNestedQuery, capturedNestedQuery]);

    expect(events).toStrictEqual(["onAcquire:sql=SELECT 1"]);
    expect(parentAcquisition.acquisitions).toHaveLength(1);
    expect(parentAcquisition.acquisitions[0]?.path).toBe("idle");
    expect(parentExecution.executions).toHaveLength(1);
    expect(nestedAcquisition.acquisitions).toHaveLength(1);
    expect(nestedAcquisition.acquisitions[0]?.path).toBe("new");
    expect(nestedExecution.executions).toHaveLength(1);
    expect(spanAttributesBySql.get("SELECT 1")).toMatchObject({
      "vm0.db.pool.acquire.path": "idle",
    });
    expect(spanAttributesBySql.get("SELECT 2")).toMatchObject({
      "vm0.db.pool.acquire.path": "new",
    });
    expect(spanAttributesBySql.get("SELECT 3")).toMatchObject({
      "vm0.db.pool.acquire.path": "new",
    });
  });

  it("isolates unwrapped queries launched inside onAcquire on the default Node OTel path", async () => {
    const state: FakePoolState = {
      idleCount: 1,
      waitingCount: 0,
      totalCount: 1,
      max: 10,
    };
    const { pool } = createFakePool(state);
    let nestedQuery: Promise<unknown> | undefined;
    const parentAcquisition: PgPoolAcquisitionCapture = {
      acquisitions: [],
      onAcquire() {
        state.idleCount = 0;
        nestedQuery = pool.query("SELECT 2");
      },
    };
    const parentExecution: PgQueryExecutionCapture = { executions: [] };

    await withPgPoolAcquisitionCapture(parentAcquisition, () => {
      return withPgQueryExecutionCapture(parentExecution, async () => {
        await pool.query("SELECT 1");
      });
    });
    await nestedQuery;

    expect(parentAcquisition.acquisitions).toHaveLength(1);
    expect(parentAcquisition.acquisitions[0]?.path).toBe("idle");
    expect(parentExecution.executions).toHaveLength(1);
  });

  it("does not fire onAcquire on connect error and isolates non-abort errors thrown inside onAcquire", async () => {
    const failed = createFakePool({
      idleCount: 0,
      waitingCount: 0,
      totalCount: 1,
      max: 10,
      connectError: new Error("connection refused"),
    });
    let calledOnError = false;
    const failedCapture: PgPoolAcquisitionCapture = {
      acquisitions: [],
      onAcquire() {
        calledOnError = true;
      },
    };

    await expect(
      withPgPoolAcquisitionCapture(failedCapture, async () => {
        await failed.pool.query("SELECT 1");
      }),
    ).rejects.toThrow("connection refused");
    expect(calledOnError).toBeFalsy();
    expect(failedCapture.acquisitions).toHaveLength(1);

    const healthy = createFakePool({
      idleCount: 1,
      waitingCount: 0,
      totalCount: 1,
      max: 10,
    });
    const throwingCapture: PgPoolAcquisitionCapture = {
      acquisitions: [],
      onAcquire() {
        throw new Error("hook failure must not break query");
      },
    };
    const result = await withPgPoolAcquisitionCapture(
      throwingCapture,
      async () => {
        return await healthy.pool.query("SELECT 1");
      },
    );
    expect(result).toMatchObject({ command: "SELECT", rowCount: 1 });
    expect(throwingCapture.acquisitions).toHaveLength(1);
  });

  it("fires onAcquire on the promise pool.connect() overload outside the parent capture", async () => {
    const state: FakePoolState = {
      idleCount: 1,
      waitingCount: 0,
      totalCount: 1,
      max: 10,
    };
    const { pool } = createFakePool(state);
    let nestedPromise: Promise<unknown> | undefined;
    const parentCapture: PgPoolAcquisitionCapture = {
      acquisitions: [],
      onAcquire() {
        state.idleCount = 0;
        nestedPromise = pool.query("SELECT 2");
      },
    };

    await withPgPoolAcquisitionCapture(parentCapture, async () => {
      const client = await pool.connect();
      await client.query("SELECT 1");
    });
    await nestedPromise;

    expect(parentCapture.acquisitions).toHaveLength(1);
    expect(parentCapture.acquisitions[0]?.path).toBe("idle");

    const failedConnect = createFakePool({
      idleCount: 0,
      waitingCount: 0,
      totalCount: 1,
      max: 10,
      connectError: new Error("promise connect refused"),
    });
    let calledOnReject = false;
    const failedConnectCapture: PgPoolAcquisitionCapture = {
      acquisitions: [],
      onAcquire() {
        calledOnReject = true;
      },
    };
    await expect(
      withPgPoolAcquisitionCapture(failedConnectCapture, async () => {
        await failedConnect.pool.connect();
      }),
    ).rejects.toThrow("promise connect refused");
    expect(calledOnReject).toBeFalsy();
    expect(failedConnectCapture.acquisitions).toHaveLength(1);
  });
});
