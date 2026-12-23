import { createLocalTask, webChatHost } from "./api-task-host";
import { captureException } from "@sentry/node";
import {
  initClient,
  type ApiFetcher,
  type ApiFetcherArgs,
  type AppRouter,
  type InitClientArgs,
  type InitClientReturn,
} from "@okouai/api-contracts/contracts/trpc-contract";

import { createAppWithRoutes } from "../app-factory-core";
import type { RouteEntry } from "../signals/route-entry";
import type { TestAppCacheNode, TestContext } from "./test-context";

interface TestAppWithRoutesOptions {
  readonly context: TestContext;
  readonly routes: readonly RouteEntry[];
  readonly signal?: AbortSignal;
}

interface SetupAppWithRoutesOptions extends TestAppWithRoutesOptions {
  readonly baseUrl?: string;
  readonly rethrowErrors?: boolean;
}

function parseResponseBody(response: Response): Promise<unknown> | undefined {
  if (response.status === 204 || response.status === 205) {
    return undefined;
  }

  const contentType = response.headers.get("content-type") ?? "";
  if (contentType.includes("application/json")) {
    return response.json();
  }

  if (contentType.startsWith("text/")) {
    return response.text();
  }

  return response.blob();
}

async function requestApp(
  app: ReturnType<typeof createAppWithRoutes>,
  args: ApiFetcherArgs,
): Promise<{ status: number; body: unknown; headers: Headers }> {
  const response = await app.request(args.path, {
    ...args.fetchOptions,
    method: args.method,
    headers: args.headers,
    body: args.body,
  });

  return {
    status: response.status,
    body: await parseResponseBody(response),
    headers: response.headers,
  };
}

function cachedApp({
  appCache,
  signal,
  routes,
  rethrowErrors,
}: {
  readonly appCache: WeakMap<AbortSignal, TestAppCacheNode>;
  readonly signal: AbortSignal;
  readonly routes: readonly RouteEntry[];
  readonly rethrowErrors?: boolean;
}): ReturnType<typeof createAppWithRoutes> {
  let existing = appCache.get(signal);
  if (!existing) {
    existing = { next: new WeakMap() };
    appCache.set(signal, existing);
  }
  let node: TestAppCacheNode = existing;
  for (const entry of routes) {
    let child: TestAppCacheNode | undefined = node.next.get(entry);
    if (!child) {
      child = { next: new WeakMap() };
      node.next.set(entry, child);
    }
    node = child;
  }
  const key = rethrowErrors ? "rethrowApp" : "defaultApp";
  let app = node[key];
  if (!app) {
    app = createAppWithRoutes({
      wakeApiTask: createLocalTask,
      webChatHost,
      signal,
      routes,
      captureException,
    });
    if (rethrowErrors) {
      app.onError((error) => {
        throw error;
      });
    }
    node[key] = app;
  }
  return app;
}

function createAppFetcher({
  context,
  routes,
  signal,
  rethrowErrors,
}: SetupAppWithRoutesOptions): ApiFetcher {
  return (args) => {
    const app = cachedApp({
      appCache: context.appCache,
      signal: signal ?? context.signal,
      routes,
      rethrowErrors,
    });
    return requestApp(app, args);
  };
}

/**
 * Sends a request the ts-rest client cannot express, so a route test can cover
 * what a non-TypeScript caller sends: a body that the contract schema rejects.
 * Everything the typed client can express belongs on `setupAppWithRoutes`.
 */
export function setupRawAppRequestWithRoutes({
  context,
  routes,
  signal,
}: TestAppWithRoutesOptions) {
  return async (
    path: string,
    init: RequestInit,
  ): Promise<{
    readonly status: number;
    readonly body: unknown;
    readonly headers: Headers;
  }> => {
    const app = createAppWithRoutes({
      wakeApiTask: createLocalTask,
      webChatHost,
      captureException,
      signal: signal ?? context.signal,
      routes,
    });
    const response = await app.request(path, init);
    return {
      status: response.status,
      body: await parseResponseBody(response),
      headers: response.headers,
    };
  };
}

export function setupAppWithRoutes({
  baseUrl = "http://api.test",
  context,
  routes,
  signal,
  rethrowErrors,
}: SetupAppWithRoutesOptions) {
  const app = createAppFetcher({
    context,
    routes,
    signal,
    rethrowErrors,
  });

  return <TContract extends AppRouter>(
    contract: TContract,
  ): InitClientReturn<TContract, InitClientArgs> => {
    return initClient(contract, {
      baseUrl,
      jsonQuery: false,
      throwOnUnknownStatus: true,
      validateResponse: true,
      api: app,
    });
  };
}
