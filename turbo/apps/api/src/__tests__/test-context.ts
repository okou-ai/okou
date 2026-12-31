import {
  afterAll,
  afterEach,
  beforeEach,
  expect,
  onTestFinished,
} from "vitest";
import type { Hono } from "hono";
import type { AcceptedResponse } from "@okouai/api-contracts/client/types";
import type { IosCompatibilityPolicy } from "@okouai/api-contracts/contracts/ios-client-compatibility";
import { createStore } from "ccstate";
import { closeDbPool, db } from "../lib/db";
import { PgDiagnostics } from "../lib/pg-diagnostics";
import {
  withRequestRuntime,
  type StorageBindings,
} from "../lib/request-runtime";
import desktopCompatibilityConfig from "../lib/desktop-compatibility.json";
import nodeCompatibilityConfig from "../lib/node-compatibility.json";
import { clearMockedEnv } from "../lib/env";
import iosClientCompatibilityConfig from "../lib/ios-client-compatibility.json";
import androidClientCompatibilityConfig from "../lib/android-client-compatibility.json";
import { updateMaxAutonomyBudgetForTest$ } from "../signals/autonomy-budget-limit";
import { clearMockListStripeInvoices } from "../signals/external/stripe-client";
import { clearAllDetached, settleIncludingAbort } from "../signals/utils";
import type { RouteEntry } from "../signals/route-entry";
import { beginCaseDatabase } from "../test-fixtures/case-database";
import { runnerControlHttp } from "./runner-control-http";
import { getApiTestMocks, type ApiTestMocks } from "./mocks";

export interface TestAppCacheNode {
  readonly next: WeakMap<RouteEntry, TestAppCacheNode>;
  defaultApp?: Hono;
  rethrowApp?: Hono;
}

export interface TestContext {
  readonly signal: AbortSignal;
  readonly mocks: ApiTestMocks;
  readonly registerRunnerControl: ReturnType<typeof runnerControlHttp>;
  readonly sessionHistoryBlobs: Map<string, Uint8Array>;
  readonly appCache: WeakMap<AbortSignal, TestAppCacheNode>;
}

export const desktopCompatibility: { minimumSupportedVersion: string | null } =
  desktopCompatibilityConfig;
export const shippedDesktopMinimumVersion =
  desktopCompatibility.minimumSupportedVersion;

export const nodeCompatibility: { minimumSupportedVersion: string | null } =
  nodeCompatibilityConfig;
export const shippedNodeMinimumVersion =
  nodeCompatibility.minimumSupportedVersion;

export const iosClientCompatibility: IosCompatibilityPolicy =
  iosClientCompatibilityConfig;
const shippedIosPolicy = Object.freeze({ ...iosClientCompatibility });
export const androidClientCompatibility: {
  minimumSupportedVersion: string | null;
} = androidClientCompatibilityConfig;
const shippedAndroidMinimumVersion =
  androidClientCompatibility.minimumSupportedVersion;

function formatBody(body: unknown): string {
  if (typeof body === "string") {
    return body;
  }

  return JSON.stringify(body) ?? String(body);
}

export async function accept<
  TResponse extends { status: number; body: unknown },
  TStatus extends TResponse["status"] & number,
>(
  promise: Promise<TResponse>,
  statuses: readonly TStatus[],
): Promise<AcceptedResponse<TResponse, TStatus>> {
  const result = await promise;
  if (!(statuses as readonly number[]).includes(result.status)) {
    expect(
      statuses,
      `Expected API response status to be one of ${statuses.join(
        ", ",
      )}, received ${result.status}. Body: ${formatBody(result.body)}`,
    ).toContain(result.status as TStatus);
  }

  return result as AcceptedResponse<TResponse, TStatus>;
}

/** Attach Worker storage without replacing the database selected by the test case. */
export function withStorageBindings<T>(
  context: TestContext,
  storage: StorageBindings,
  request: () => Promise<T>,
) {
  const database = db();
  return withRequestRuntime(
    {
      signal: context.signal,
      storage,
      dbDiagnostics: new PgDiagnostics(),
      database: () => {
        return database;
      },
      observeHttp() {},
      traceQuery(_name, execute) {
        return execute({ setAttributes() {} });
      },
    },
    request,
  );
}

export function testContext(): TestContext {
  let controller = new AbortController();

  const context: TestContext = {
    get signal(): AbortSignal {
      return controller.signal;
    },
    mocks: getApiTestMocks(),
    registerRunnerControl: runnerControlHttp(getApiTestMocks()),
    sessionHistoryBlobs: new Map<string, Uint8Array>(),
    appCache: new WeakMap<AbortSignal, TestAppCacheNode>(),
  };

  beforeEach(() => {
    // General route fixtures model the disabled compatibility window. Policy
    // tests explicitly select the shipped or activated floor through this input.
    desktopCompatibility.minimumSupportedVersion = null;
    const closeDatabase = beginCaseDatabase();
    // Vitest runs finished callbacks in reverse registration order. Register
    // first so case-owned API cleanup finishes before the database is closed.
    onTestFinished(async () => {
      controller.abort(new DOMException("Test case finished", "AbortError"));
      const detached = await settleIncludingAbort(clearAllDetached);
      const closed = await settleIncludingAbort(closeDatabase);
      const errors = [detached, closed].flatMap((result) => {
        return result.ok ? [] : [result.error];
      });
      if (errors.length === 1) {
        throw errors[0];
      }
      if (errors.length > 1) {
        throw new AggregateError(errors, "Test cleanup failed");
      }
    });
    controller = new AbortController();
  });

  afterEach(async () => {
    const error = new Error("Aborted due to finished test");
    error.name = "AbortError";
    // Abort foreground work and give API-based cleanup its own live signal.
    controller.abort(error);
    controller = new AbortController();

    await clearAllDetached();
    context.sessionHistoryBlobs.clear();
    clearMockedEnv();
    createStore().set(updateMaxAutonomyBudgetForTest$, undefined);
    clearMockListStripeInvoices();
    desktopCompatibility.minimumSupportedVersion = shippedDesktopMinimumVersion;
    nodeCompatibility.minimumSupportedVersion = shippedNodeMinimumVersion;
    Object.assign(iosClientCompatibility, shippedIosPolicy);
    androidClientCompatibility.minimumSupportedVersion =
      shippedAndroidMinimumVersion;
  });

  afterAll(async () => {
    await closeDbPool();
  });

  return context;
}
