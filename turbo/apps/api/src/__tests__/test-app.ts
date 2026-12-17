import {
  initClient,
  type ApiFetcher,
  type ApiFetcherArgs,
  type AppRouter,
  type InitClientArgs,
  type InitClientReturn,
} from "@okouai/api-contracts/contracts/trpc-contract";

import { createAppWithRoutes } from "../app-factory-core";
import { singleton } from "../lib/singleton";
import type { RouteEntry } from "../signals/route-entry";
import type { TestContext } from "./test-context";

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

interface CachedAppNode {
  app?: ReturnType<typeof createAppWithRoutes>;
  rethrowApp?: ReturnType<typeof createAppWithRoutes>;
  readonly children: WeakMap<RouteEntry, CachedAppNode>;
}

const cachedAppsBySignal = singleton(() => {
  return new WeakMap<AbortSignal, CachedAppNode>();
});

function getOrCreateTestApp(options: {
  readonly signal: AbortSignal;
  readonly routes: readonly RouteEntry[];
  readonly rethrowErrors: boolean;
}): ReturnType<typeof createAppWithRoutes> {
  const signalApps = cachedAppsBySignal();
  let node: CachedAppNode | undefined = signalApps.get(options.signal);
  if (!node) {
    node = { children: new WeakMap() };
    signalApps.set(options.signal, node);
  }
  for (const entry of options.routes) {
    let next: CachedAppNode | undefined = node.children.get(entry);
    if (!next) {
      next = { children: new WeakMap() };
      node.children.set(entry, next);
    }
    node = next;
  }
  const existing = options.rethrowErrors ? node.rethrowApp : node.app;
  if (existing) {
    return existing;
  }
  const app = createAppWithRoutes({
    signal: options.signal,
    routes: options.routes,
  });
  if (options.rethrowErrors) {
    app.onError((error) => {
      throw error;
    });
    node.rethrowApp = app;
  } else {
    node.app = app;
  }
  return app;
}

function createAppFetcher({
  context,
  routes,
  signal,
  rethrowErrors,
}: SetupAppWithRoutesOptions): ApiFetcher {
  const rethrow = Boolean(rethrowErrors);
  return (args) => {
    const app = getOrCreateTestApp({
      signal: signal ?? context.signal,
      routes,
      rethrowErrors: rethrow,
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
    const app = getOrCreateTestApp({
      signal: signal ?? context.signal,
      routes,
      rethrowErrors: false,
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
