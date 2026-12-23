import { command, computed, state, type Command } from "ccstate";
import { match } from "path-to-regexp";
import { ROUTES, type RoutePath } from "./route-paths";
import {
  clerk$,
  clerkUser$,
  needsOrgSelection$,
  resolveAppAuthUrl,
} from "./auth.ts";
import { hash, pathname, pushState, replaceState, search } from "./location.ts";
import { pageVersion$, setPageSignal$ } from "./page-signal.ts";
import { rootSignal$ } from "./root-signal.ts";
import { chatDatabaseReady$ } from "./chat-database/signals.ts";
import { detach, onDomEventFn, Reason, resetSignal } from "./utils.ts";
import { logger } from "./log.ts";
import { capturePageView, markBootstrapRouteSetup$ } from "../lib/posthog.ts";
import { redactProofUrl } from "../lib/redact-proof-url.ts";
import { Sentry } from "../lib/sentry.ts";
import { isIntegrationAuthContinuation } from "./integration-continuation.ts";
import { mobileChatViewport$ } from "./okou-page/pwa-navigation.ts";
import {
  pwaPageTransitionDirection,
  type PwaPageTransitionDirection,
} from "./okou-page/pwa-page-transition.ts";

const L = logger("Route");

const reloadPathname$ = state(0);
const internalHistoryState$ = state<unknown>(window.history.state);

export const pathname$ = computed((get) => {
  get(reloadPathname$);
  return pathname();
});

export const searchParams$ = computed((get) => {
  get(reloadPathname$);
  return new URLSearchParams(search());
});

export const hash$ = computed((get) => {
  get(reloadPathname$);
  return hash();
});

export const historyState$ = computed((get) => {
  return get(internalHistoryState$);
});

function isPanelParam(key: string) {
  return key.startsWith("pnl_");
}

export function withoutPanel(params: URLSearchParams) {
  return new URLSearchParams(
    [...params].filter(([key]) => {
      return !isPanelParam(key);
    }),
  );
}

export function panelQuery(params: URLSearchParams) {
  const panel = new URLSearchParams(
    [...params].filter(([key]) => {
      return isPanelParam(key);
    }),
  );
  return panel.toString();
}

const panelQuery$ = computed((get) => {
  return panelQuery(get(searchParams$));
});
export const panelSearchParams$ = computed((get) => {
  return new URLSearchParams(get(panelQuery$));
});

function writeSearchParams(write: typeof pushState) {
  return command(
    (
      { get, set },
      params: URLSearchParams,
      historyState: unknown = get(historyState$),
      fragment = get(hash$),
    ) => {
      const str = params.toString();
      const url = `${pathname()}${str ? `?${str}` : ""}${fragment}`;
      if (isCurrentLocation(url) && historyState === get(historyState$)) {
        return;
      }
      write(historyState, "", url);
      set(internalHistoryState$, historyState);
      set(reloadPathname$, (x) => {
        return x + 1;
      });
      set(syncRoutePanel$);
    },
  );
}

export const updateSearchParams$ = writeSearchParams(pushState);
export const replaceSearchParams$ = writeSearchParams(replaceState);

export const replacePathSilently$ = command(
  (
    { set },
    pathnameTemplate: Parameters<typeof generateRouterPath>[0],
    pathParams?: Parameters<typeof generateRouterPath>[1],
    searchParams?: URLSearchParams,
  ) => {
    const newPath = generateRouterPath(pathnameTemplate, pathParams);
    const searchStr = searchParams?.toString();
    replaceState({}, "", `${newPath}${searchStr ? `?${searchStr}` : ""}`);
    set(internalHistoryState$, {});
    set(reloadPathname$, (x) => {
      return x + 1;
    });
    set(syncRoutePanel$);
  },
);

interface Route {
  path: string;
  setup: Command<Promise<void> | void, [AbortSignal]>;
  analytics?: boolean;
  /** Query changes the mounted page owns without replacing its lifetime. */
  inPlaceSearchParams?: readonly string[];
  syncPanel$?: Command<void, [AbortSignal]>;
}

function isInPlaceSearchChange(
  previous: URLSearchParams,
  next: URLSearchParams,
  route: Route,
): boolean {
  const keys = new Set([...previous.keys(), ...next.keys()]);
  const changed = [...keys].filter((key) => {
    const before = previous.getAll(key);
    const after = next.getAll(key);
    return (
      before.length !== after.length ||
      before.some((value, index) => {
        return value !== after[index];
      })
    );
  });
  return (
    changed.length > 0 &&
    changed.every((key) => {
      return (
        (route.syncPanel$ && isPanelParam(key)) ||
        route.inPlaceSearchParams?.includes(key)
      );
    })
  );
}

const internalRouteConfig$ = state<Route[] | undefined>(undefined);

const currentRoute$ = computed((get) => {
  const config = get(internalRouteConfig$);
  if (!config) {
    return null;
  }

  const currentPath = get(pathname$);

  for (const route of config) {
    const matcher = match(route.path, { decode: decodeURIComponent });
    const result = matcher(currentPath);
    if (result) {
      return route;
    }
  }

  return null;
});

export const pathParams$ = computed((get) => {
  const currentRoute = get(currentRoute$);
  if (!currentRoute) {
    return undefined;
  }
  const matcher = match(currentRoute.path, { decode: decodeURIComponent });
  const currentPath = get(pathname$);
  const result = matcher(currentPath);
  return result ? result.params : undefined;
});

// All in-place navigations, including direct search writes and popstate,
// go through the same panel lifecycle without restarting the page.
export const syncRoutePanel$ = command(({ get, set }) => {
  const sync = get(currentRoute$)?.syncPanel$;
  if (sync && get(pageVersion$) > 0) {
    set(sync, get(rootSignal$));
  }
});
const resetRouteSignal$ = resetSignal();

const loadRoute$ = command(async ({ get, set }, signal: AbortSignal) => {
  const routeSignal = set(
    resetRouteSignal$,
    ...([signal].filter(Boolean) as AbortSignal[]),
  );

  const currentRoute = get(currentRoute$);
  if (!currentRoute) {
    throw new Error("No route matches, pathname: " + get(pathname$));
  }
  set(markBootstrapRouteSetup$, currentRoute.path);
  L.debug("loading route", currentRoute.path);
  const [setup] = await Promise.allSettled([
    set(currentRoute.setup, routeSignal),
  ]);
  signal.throwIfAborted();
  // Navigation may replace a route during its setup. The replacement owns the
  // page now; cancellation of the old route does not cancel app bootstrap.
  if (routeSignal.aborted) {
    return;
  }
  if (setup.status === "rejected") {
    throw setup.reason;
  }
  if (currentRoute.analytics !== false) {
    capturePageView();
  }
});

const navigateToDefaultWhenInvalid$ = command(({ get, set }) => {
  const config = get(internalRouteConfig$);

  if (!config) {
    return;
  }

  if (!get(currentRoute$)) {
    set(reloadPathname$, (x) => {
      return x + 1;
    });
    pushState({}, "", "/");
    set(internalHistoryState$, {});
  }
});

// Read before the route state moves, while it still describes the page on
// screen.
const pageTransitionDirectionTo$ = command(
  (
    { get },
    pathname: string,
    searchParams: URLSearchParams,
  ): PwaPageTransitionDirection => {
    if (
      !get(mobileChatViewport$) ||
      !("startViewTransition" in document) ||
      !CSS.supports("selector(:active-view-transition-type(a))")
    ) {
      return "none";
    }
    return pwaPageTransitionDirection(
      { pathname: get(pathname$), searchParams: get(searchParams$) },
      { pathname, searchParams },
    );
  },
);

type RouteMove =
  | { readonly kind: "push" | "replace"; readonly path: string }
  | { readonly kind: "pop"; readonly historyState: unknown };

interface RouteTransitionContext {
  readonly transition_id: string;
  readonly direction: "push" | "pop";
  readonly move_kind: RouteMove["kind"];
  readonly from_pathname: string;
  readonly to_pathname: string;
}

function recordRouteTransition(
  context: RouteTransitionContext,
  phase:
    | "started"
    | "update_started"
    | "route_updated"
    | "update_callback_done"
    | "navigation_completed",
  signal: AbortSignal,
): void {
  Sentry.addBreadcrumb({
    category: "navigation.view_transition",
    level: "info",
    data: {
      ...context,
      phase,
      visibility_state: document.visibilityState,
      signal_aborted: signal.aborted,
    },
  });
}

const moveRouteState$ = command(({ set }, move: RouteMove) => {
  if (move.kind === "pop") {
    set(internalHistoryState$, move.historyState);
  } else {
    if (move.kind === "replace") {
      replaceState({}, "", move.path);
    } else {
      pushState({}, "", move.path);
    }
    set(internalHistoryState$, {});
  }
  set(reloadPathname$, (x) => {
    return x + 1;
  });
});

// The browser captures the page on screen, then the update moves the route.
// The incoming page is a live layer, so it renders inside the slide as the
// next route's setup runs.
const slideRoute$ = command(
  async (
    { get, set },
    direction: "push" | "pop",
    move: RouteMove,
    signal: AbortSignal,
  ) => {
    const context: RouteTransitionContext = {
      transition_id: crypto.randomUUID(),
      direction,
      move_kind: move.kind,
      from_pathname: get(pathname$),
      // Route queries and fragments can contain authorization and handoff data.
      to_pathname:
        move.kind === "pop"
          ? pathname()
          : new URL(move.path, window.location.href).pathname,
    };
    recordRouteTransition(context, "started", signal);
    await document.startViewTransition({
      update: () => {
        recordRouteTransition(context, "update_started", signal);
        signal.throwIfAborted();
        set(moveRouteState$, move);
        recordRouteTransition(context, "route_updated", signal);
      },
      types: [direction],
    }).updateCallbackDone;
    signal.throwIfAborted();
    recordRouteTransition(context, "update_callback_done", signal);
    return context;
  },
);

export const initRoutes$ = command(
  async ({ get, set }, config: readonly Route[], signal: AbortSignal) => {
    set(internalRouteConfig$, config as Route[]);
    set(navigateToDefaultWhenInvalid$);

    window.addEventListener(
      "popstate",
      onDomEventFn(async (event: PopStateEvent) => {
        const nextParams = new URLSearchParams(search());
        const route = get(currentRoute$);
        const inPlace =
          route !== null &&
          pathname() === get(pathname$) &&
          hash() === get(hash$) &&
          isInPlaceSearchChange(get(searchParams$), nextParams, route);
        // The browser has already moved to the destination, while the route
        // state still describes the page on screen. After an edge swipe the
        // browser has animated the change itself, so a slide would play twice.
        const direction = event.hasUAVisualTransition
          ? "none"
          : set(pageTransitionDirectionTo$, pathname(), nextParams);
        const move: RouteMove = { kind: "pop", historyState: event.state };
        let transition: RouteTransitionContext | undefined;
        if (direction === "none") {
          set(moveRouteState$, move);
        } else {
          transition = await set(slideRoute$, direction, move, signal);
        }
        set(navigateToDefaultWhenInvalid$);
        if (!inPlace) {
          await set(loadRoute$, signal);
        } else if (route.syncPanel$) {
          set(syncRoutePanel$);
        }
        if (transition) {
          recordRouteTransition(transition, "navigation_completed", signal);
        }
      }),
      { signal },
    );

    await set(loadRoute$, signal);
  },
);

interface NavigateOptions {
  searchParams?: URLSearchParams;
  hash?: string;
  replace?: boolean;
}

function routeHash(hash: string | undefined): string {
  if (!hash) {
    return "";
  }
  return hash.startsWith("#") ? hash : `#${hash}`;
}

// The router builds paths in serialized form, so comparing one with the
// current address is the browser's URL equality.
function isCurrentLocation(path: string): boolean {
  return path === `${pathname()}${search()}${hash()}`;
}

const navigate$ = command(
  async (
    { get, set },
    pathname: string,
    options: NavigateOptions,
    signal: AbortSignal,
  ) => {
    const searchStr = options.searchParams?.toString();
    const newPath = `${pathname}${searchStr ? `?${searchStr}` : ""}${routeHash(options.hash)}`;
    // Navigation query strings can carry authorization codes and tokens.
    L.debug("navigating to", pathname);
    const current = get(currentRoute$);
    const inPlace =
      current &&
      pathname === get(pathname$) &&
      routeHash(options.hash) === get(hash$) &&
      isInPlaceSearchChange(
        get(searchParams$),
        options.searchParams ?? new URLSearchParams(),
        current,
      );
    if (inPlace) {
      set(
        options.replace ? replaceSearchParams$ : updateSearchParams$,
        options.searchParams ?? new URLSearchParams(),
      );
      signal.throwIfAborted();
      return;
    }
    const direction = set(
      pageTransitionDirectionTo$,
      pathname,
      options.searchParams ?? new URLSearchParams(),
    );
    // Like the browser, a navigation to the URL already open replaces its
    // history entry instead of adding a duplicate, and still reloads the page:
    // its setup runs again below.
    const move: RouteMove = {
      kind: options.replace || isCurrentLocation(newPath) ? "replace" : "push",
      path: newPath,
    };
    let transition: RouteTransitionContext | undefined;
    if (direction === "none") {
      set(moveRouteState$, move);
    } else {
      transition = await set(slideRoute$, direction, move, signal);
    }
    // Use rootSignal$ (not the caller's route signal) so the new route gets
    // a fresh, non-aborted signal.  resetRouteSignal$ inside loadRoute$ will
    // abort the previous route's controller, which would poison any signal
    // derived from it — passing the caller's signal here causes the new
    // route's signal to be born-aborted.
    await set(loadRoute$, get(rootSignal$));
    signal.throwIfAborted();
    if (transition) {
      recordRouteTransition(transition, "navigation_completed", signal);
    }
  },
);

interface NavigateToOptions {
  pathParams?: Parameters<typeof generateRouterPath>[1];
  searchParams?: URLSearchParams;
  hash?: string;
  replace?: boolean;
}

export const navigateTo$ = command(
  (
    { set },
    pathname: Parameters<typeof generateRouterPath>[0],
    options: NavigateToOptions | undefined,
    signal: AbortSignal,
  ) => {
    return set(
      navigate$,
      generateRouterPath(pathname, options?.pathParams),
      options ?? {},
      signal,
    );
  },
);

export const detachedNavigateTo$ = command(
  (
    { set, get },
    pathname: Parameters<typeof generateRouterPath>[0],
    options?: NavigateToOptions,
  ) => {
    detach(
      set(navigateTo$, pathname, options, get(rootSignal$)),
      Reason.Entrance,
    );
  },
);

type ExtractParamSegment<T extends string> = T extends `:${infer Param}`
  ? Record<Param, string>
  : Record<never, never>;

type ExtractParamSegments<T extends string> =
  T extends `${infer Segment}/${infer Rest}`
    ? ExtractParamSegment<Segment> & ExtractParamSegments<Rest>
    : ExtractParamSegment<T>;

type ExtractParams<T extends string> = T extends string
  ? keyof ExtractParamSegments<T> extends never
    ? undefined
    : ExtractParamSegments<T>
  : never;

export type RouterPathParams<T extends RoutePath = RoutePath> =
  ExtractParams<T>;

export const generateRouterPath = <T extends RoutePath>(
  path: T,
  pathParams?: ExtractParams<T>,
): string => {
  if (!pathParams || Object.keys(pathParams).length === 0) {
    return path;
  }
  let _path = path as string;
  for (const [key, value] of Object.entries(pathParams)) {
    _path = _path.replace(`:${key}`, encodeURIComponent(String(value)));
  }
  return _path;
};

export const setupPageWrapper = (
  fn: Command<Promise<void> | void, [AbortSignal]>,
) => {
  return command(async ({ set }, signal: AbortSignal) => {
    set(setPageSignal$, signal);
    await set(fn, signal);
    signal.throwIfAborted();
    set(syncRoutePanel$);
  });
};

/**
 * Wraps a page setup function with authentication requirement.
 * Opens sign-in dialog if user is not authenticated.
 * Organization pages also require selection and an initialized chat database.
 * Identity-only resource authorization pages do not join or create a workspace.
 */
export const setupAuthPageWrapper = (
  fn: Command<Promise<void> | void, [AbortSignal]>,
  options: { readonly requireOrganization?: boolean } = {},
) => {
  return command(async ({ get, set }, signal: AbortSignal) => {
    const clerk = await get(clerk$);
    signal.throwIfAborted();

    if (!clerk.loaded) {
      return;
    }

    // Wait out Clerk's transitive state instead of reading `clerk.user`: while
    // `setActive()` navigates, the user is `undefined` rather than signed out,
    // and redirecting here would bounce a completed sign-in back to the form.
    const user = await get(clerkUser$);
    signal.throwIfAborted();

    if (!user) {
      const authUrl = new URL(
        resolveAppAuthUrl("/sign-in", { redirectUrl: location.href }),
      );
      const redirectUrl = authUrl.searchParams.get("redirect_url");
      L.info("redirect unauthenticated user to app authentication", {
        currentUrl: redactProofUrl(location.href),
        authUrl: redactProofUrl(authUrl.toString()),
        redirectUrl: redirectUrl ? redactProofUrl(redirectUrl) : redirectUrl,
      });
      window.location.href = authUrl.toString();
      return;
    }

    if (options.requireOrganization === false) {
      await set(setupPageWrapper(fn), signal);
      return;
    }

    const needsSelection = await get(needsOrgSelection$);
    signal.throwIfAborted();

    if (needsSelection) {
      L.debug(
        "redirect to choose-organization because org selection is needed",
      );
      window.location.href = resolveAppAuthUrl(
        "/sign-in/tasks/choose-organization",
        {
          redirectUrl:
            isIntegrationAuthContinuation(new URL(location.href)) ||
            (pathname() === ROUTES.onboarding &&
              new URLSearchParams(search()).has("prefill"))
              ? location.href
              : undefined,
        },
      );
      return;
    }

    await get(chatDatabaseReady$);
    signal.throwIfAborted();
    await set(setupPageWrapper(fn), signal);
  });
};
