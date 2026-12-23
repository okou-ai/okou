import { browserContract } from "@okouai/api-contracts/contracts/browser";
import { command, computed, type Command } from "ccstate";
import { constrainBrowserDisplay } from "@okouai/core/browser-display";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import { setResHeader$ } from "../context/hono";
import type { RouteEntry } from "../route-entry";
import {
  browserErrorResponse as errorResponse,
  type BrowserServiceError,
} from "../services/browser-error";
import { createBrowserGraph } from "../services/browser.service";

const requireViewerAccess$ = command(({ get, set }, includeViewer: boolean) => {
  if (includeViewer) {
    set(setResHeader$, "Cache-Control", "no-store");
  }
  return includeViewer && get(organizationAuthContext$).tokenType !== "session"
    ? errorResponse({
        kind: "error",
        status: 403,
        code: "BROWSER_VIEWER_SESSION_REQUIRED",
        message: "Browser viewer connections require a signed-in session",
      })
    : null;
});

const runBrowserInput$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  return {
    orgId: auth.orgId,
    userId: auth.userId,
    includeLiveUrl: auth.tokenType === "session",
    ...("runId" in auth ? { runId: auth.runId } : {}),
  };
});
const runBrowser = createBrowserGraph(runBrowserInput$);
const threadParams$ = pathParamsOf(browserContract.get);
const threadBrowserInput$ = computed(async (get) => {
  return {
    ...(await get(runBrowserInput$)),
    chatThreadId: get(threadParams$).threadId,
  };
});
const threadBrowser = createBrowserGraph(threadBrowserInput$);
const resizeByThreadBody$ = bodyResultOf(browserContract.resizeByThread);
const resizeBrowserInput$ = computed(async (get) => {
  const body = await get(resizeByThreadBody$);
  return body.ok
    ? {
        ...(await get(threadBrowserInput$)),
        aspectRatio: body.data.aspectRatio,
      }
    : null;
});
const resizeBrowser = createBrowserGraph(resizeBrowserInput$);

function browserActionRoute<T, B>(
  body$: ReturnType<typeof bodyResultOf>,
  action$: Command<
    Promise<{ readonly kind: "ok"; readonly value: T } | BrowserServiceError>,
    [AbortSignal]
  >,
  formatBody: (value: T) => B,
) {
  return command(async ({ get, set }, signal: AbortSignal) => {
    const body = await get(body$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const result = await set(action$, signal);
    return result.kind === "error"
      ? errorResponse(result)
      : { status: 200 as const, body: formatBody(result.value) };
  });
}

const leaseBrowserInner$ = browserActionRoute(
  bodyResultOf(browserContract.lease),
  runBrowser.lease$,
  (browser) => {
    return { browser };
  },
);
const leaseBrowserByThreadInner$ = browserActionRoute(
  bodyResultOf(browserContract.leaseByThread),
  threadBrowser.lease$,
  (browser) => {
    return { browser };
  },
);
const takeOverBrowserInner$ = browserActionRoute(
  bodyResultOf(browserContract.takeOver),
  threadBrowser.takeOver$,
  (value) => {
    return value;
  },
);
const closeBrowserInner$ = browserActionRoute(
  bodyResultOf(browserContract.close),
  threadBrowser.close$,
  (value) => {
    return value;
  },
);
const resizeBrowserByThreadInner$ = browserActionRoute(
  resizeByThreadBody$,
  resizeBrowser.resize$,
  (browser) => {
    return { browser };
  },
);

const openBody$ = bodyResultOf(browserContract.open);
const openQuery$ = queryOf(browserContract.open);
const openBrowserInput$ = computed(async (get) => {
  const body = await get(openBody$);
  if (!body.ok) {
    return null;
  }
  const initialDisplay = body.data.initialDisplay
    ? constrainBrowserDisplay(body.data.initialDisplay)
    : undefined;
  // The request's dimension and density limits guarantee a representable raster.
  if (initialDisplay === null) {
    throw new Error("Validated Browser display cannot fit the raster budget");
  }
  return {
    ...(await get(threadBrowserInput$)),
    initialDisplay,
    viewer: get(openQuery$)?.viewer === "native",
    operationId: body.data.operationId,
  };
});
const openBrowser = createBrowserGraph(openBrowserInput$);
const openBrowserInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await get(openBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const includeViewer = get(openQuery$)?.viewer === "native";
  const denied = set(requireViewerAccess$, includeViewer);
  if (denied) {
    return denied;
  }
  const result = await set(openBrowser.open$, signal);
  return result.kind === "error"
    ? errorResponse(result)
    : {
        status: 200 as const,
        body: {
          browser: result.value.browser,
          ...(includeViewer ? { viewer: result.value } : {}),
        },
      };
});

const currentBrowserInner$ = command(async ({ set }, signal: AbortSignal) => {
  const result = await set(runBrowser.present$, false, signal);
  return result.kind === "error"
    ? errorResponse(result)
    : { status: 200 as const, body: result.value };
});

const getQuery$ = queryOf(browserContract.get);
const getBrowserInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const includeViewer = get(getQuery$)?.viewer === "native";
  const denied = set(requireViewerAccess$, includeViewer);
  if (denied) {
    return denied;
  }
  const result = await set(threadBrowser.present$, includeViewer, signal);
  return result.kind === "error"
    ? errorResponse(result)
    : { status: 200 as const, body: result.value };
});

const browserAgentAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  agentAccess: true,
  accept: ["agent"],
} as const;
// Viewers can also keep their browser alive and restart it without a live Run.
const browserViewerAuth = {
  ...browserAgentAuth,
  accept: ["session", "agent"],
} as const;

export const browserRoutes: readonly RouteEntry[] = [
  {
    route: browserContract.lease,
    handler: authRoute(browserAgentAuth, leaseBrowserInner$),
  },
  {
    route: browserContract.leaseByThread,
    handler: authRoute(browserViewerAuth, leaseBrowserByThreadInner$),
  },
  {
    route: browserContract.open,
    handler: authRoute(browserViewerAuth, openBrowserInner$),
  },
  {
    route: browserContract.takeOver,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        accept: ["session"],
      },
      takeOverBrowserInner$,
    ),
  },
  {
    route: browserContract.close,
    handler: authRoute(browserViewerAuth, closeBrowserInner$),
  },
  {
    route: browserContract.resizeByThread,
    handler: authRoute(browserViewerAuth, resizeBrowserByThreadInner$),
  },
  {
    route: browserContract.current,
    handler: authRoute(browserAgentAuth, currentBrowserInner$),
  },
  {
    route: browserContract.get,
    handler: authRoute(browserViewerAuth, getBrowserInner$),
  },
];
