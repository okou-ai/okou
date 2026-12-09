import { runnerBrowserContract } from "@okouai/api-contracts/contracts/runner-browser";
import { command, computed } from "ccstate";

import { runnerAuth$ } from "../auth/runner-auth";
import { authorization$, setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { browserErrorResponse } from "../services/browser-error";
import { createBrowserGraph } from "../services/browser.service";

const authorizeBrowserRunner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "no-store");
    const auth = await set(runnerAuth$, get(authorization$), signal);
    signal.throwIfAborted();
    if (!auth) {
      return {
        status: 401 as const,
        body: {
          error: { code: "UNAUTHORIZED", message: "Authentication required" },
        },
      };
    }
    if (auth.type !== "official-runner") {
      return {
        status: 403 as const,
        body: {
          error: {
            code: "FORBIDDEN",
            message: "Only official runners can access Browser connections",
          },
        },
      };
    }
    return null;
  },
);

function openRunnerBrowser(
  route: typeof runnerBrowserContract.use | typeof runnerBrowserContract.create,
  status: 200 | 201,
) {
  const body$ = bodyResultOf(route);
  const params$ = pathParamsOf(route);
  const browser = createBrowserGraph(
    computed(async (get) => {
      const body = await get(body$);
      return body.ok ? { ...body.data, runId: get(params$).runId } : null;
    }),
  );
  return command(async ({ get, set }, signal: AbortSignal) => {
    const error = await set(authorizeBrowserRunner$, signal);
    if (error) {
      return error;
    }
    const body = await get(body$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const result = await set(browser.open$, signal);
    return result.kind === "error"
      ? browserErrorResponse(result)
      : { status, body: result.value };
  });
}

const restartBody$ = bodyResultOf(runnerBrowserContract.restart);
const restartParams$ = pathParamsOf(runnerBrowserContract.restart);
const restartBrowser = createBrowserGraph(
  computed(async (get) => {
    const body = await get(restartBody$);
    return body.ok
      ? {
          runId: get(restartParams$).runId,
          runnerIdentity: body.data.runnerIdentity,
        }
      : null;
  }),
);
const restart$ = command(async ({ get, set }, signal: AbortSignal) => {
  const error = await set(authorizeBrowserRunner$, signal);
  if (error) {
    return error;
  }
  const body = await get(restartBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const result = await set(
    restartBrowser.restart$,
    body.data.instanceId,
    signal,
  );
  return result.kind === "error"
    ? browserErrorResponse(result)
    : { status: 200 as const, body: result.value };
});

export const runnerBrowserRoutes: readonly RouteEntry[] = [
  {
    route: runnerBrowserContract.use,
    handler: openRunnerBrowser(runnerBrowserContract.use, 200),
  },
  {
    route: runnerBrowserContract.create,
    handler: openRunnerBrowser(runnerBrowserContract.create, 201),
  },
  { route: runnerBrowserContract.restart, handler: restart$ },
];
