import { runnerBrowserContract } from "@okouai/api-contracts/contracts/runner-browser";
import { command, computed } from "ccstate";

import { isOfficialRunnerAuthorization } from "../auth/runner-auth";
import { authorization$, setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { browserErrorResponse } from "../services/browser-error";
import { createBrowserGraph } from "../services/browser.service";

const authorizeBrowserRunner$ = command(({ get, set }) => {
  set(setResHeader$, "Cache-Control", "no-store");
  if (!isOfficialRunnerAuthorization(get(authorization$))) {
    return {
      status: 401 as const,
      body: {
        error: { code: "UNAUTHORIZED", message: "Authentication required" },
      },
    };
  }
  return null;
});

function runnerBrowserHandler<
  R extends
    | typeof runnerBrowserContract.use
    | typeof runnerBrowserContract.create
    | typeof runnerBrowserContract.restart,
  Status extends 200 | 201,
>(route: R, status: Status, mode: "open" | "restart") {
  const body$ = bodyResultOf(route);
  const params$ = pathParamsOf(route);
  const input$ = computed(async (get) => {
    const body = await get(body$);
    if (!body.ok) {
      return null;
    }
    return {
      ...body.data,
      runId: get(params$).runId,
    };
  });
  const browser = createBrowserGraph(input$);
  return command(async ({ get, set }, signal: AbortSignal) => {
    const error = set(authorizeBrowserRunner$);
    if (error) {
      return error;
    }
    const body = await get(body$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const result =
      mode === "restart" && "instanceId" in body.data
        ? await set(browser.restart$, body.data.instanceId, signal)
        : await set(browser.open$, signal);
    return result.kind === "error"
      ? browserErrorResponse(result)
      : { status, body: result.value };
  });
}

export const runnerBrowserRoutes: readonly RouteEntry[] = [
  {
    route: runnerBrowserContract.use,
    handler: runnerBrowserHandler(runnerBrowserContract.use, 200, "open"),
  },
  {
    route: runnerBrowserContract.create,
    handler: runnerBrowserHandler(runnerBrowserContract.create, 201, "open"),
  },
  {
    route: runnerBrowserContract.restart,
    handler: runnerBrowserHandler(
      runnerBrowserContract.restart,
      200,
      "restart",
    ),
  },
];
