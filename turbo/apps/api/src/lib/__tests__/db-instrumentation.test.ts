import { trace } from "@opentelemetry/api";
import { describe, expect, it } from "vitest";
import { createDeferredPromise } from "../../signals/utils";
import {
  instrumentPgPool,
  withPgPoolAcquisitionCapture,
  withPgQueryExecutionCapture,
  type PgPoolAcquisitionCapture,
  type PgQueryExecutionCapture,
} from "../db-instrumentation";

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
  const client: FakeClient = {
    query(_text, callback) {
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
  return { pool: instrumented };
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

  it("records a failed pool checkout", async () => {
    const failed = createFakePool({
      idleCount: 0,
      waitingCount: 0,
      totalCount: 1,
      max: 10,
      connectError: new Error("connection refused"),
    });
    const failedCapture: PgPoolAcquisitionCapture = {
      acquisitions: [],
    };

    await expect(
      withPgPoolAcquisitionCapture(failedCapture, async () => {
        await failed.pool.query("SELECT 1");
      }),
    ).rejects.toThrow("connection refused");
    expect(failedCapture.acquisitions).toHaveLength(1);
  });

  it("records a failed promise checkout", async () => {
    const failedConnect = createFakePool({
      idleCount: 0,
      waitingCount: 0,
      totalCount: 1,
      max: 10,
      connectError: new Error("promise connect refused"),
    });
    const failedConnectCapture: PgPoolAcquisitionCapture = {
      acquisitions: [],
    };
    await expect(
      withPgPoolAcquisitionCapture(failedConnectCapture, async () => {
        await failedConnect.pool.connect();
      }),
    ).rejects.toThrow("promise connect refused");
    expect(failedConnectCapture.acquisitions).toHaveLength(1);
  });
});
