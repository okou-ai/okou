import { createViewRouter } from "./view-router.ts";
import { panelPath } from "./panel-routes.ts";
import {
  workflowAsSkills$,
  workspaceModeEnabled$,
} from "./external/feature-switch.ts";
import { command, computed, state, type Command } from "ccstate";
import { match } from "path-to-regexp";
import { tagArtifactSignIn } from "@okouai/core/artifact-referral";
import {
  artifactLanding,
  scheduleArtifactLanding$,
  transferHomeReferral$,
} from "../lib/artifact-referral.ts";
import { ROUTES, type RoutePath } from "./route-paths";
import {
  authenticatedSessionKey$,
  clerk$,
  clerkUser$,
  needsOrgSelection$,
  resolveAppAuthUrl,
} from "./auth.ts";
import { hash, pathname, pushState, replaceState, search } from "./location.ts";
import { setPageSignal$ } from "./page-signal.ts";
import { chatDatabaseReady$ } from "./chat-database/signals.ts";
import {
  createDeferredPromise,
  detach,
  onDomEventFn,
  Reason,
} from "./utils.ts";
import { logger } from "./log.ts";
import { capturePageView, markBootstrapRouteSetup$ } from "../lib/posthog.ts";
import { redactProofUrl } from "../lib/redact-proof-url.ts";
import { Sentry } from "../lib/sentry.ts";
import { updateWithViewTransition } from "../lib/view-transition.ts";
import { isIntegrationAuthContinuation } from "./integration-continuation.ts";
import { workflowPanelParams } from "./workflows-page/workflow-detail-route.ts";
import { legacyDirectoryParams } from "./okou-page/legacy-directory-route.ts";
import {
  sectionParams,
  sidebarMove,
  sidebarSection,
  desktopWorkspaceMode$,
  type SidebarMove,
  type SidebarSection,
} from "./okou-page/workspace-sidebar-mode.ts";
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

// One route table owns both spellings, including the onboarding guard,
// active tab and path parameters. Only the browser-facing path changes.
function directoryPath(path: string, asSkills: boolean) {
  return path.replace(
    /^\/(?:skills|workflows)(?=\/|$)/iu,
    asSkills ? "/skills" : ROUTES.workflows,
  );
}

export const routeMatchPathname$ = computed((get) => {
  return directoryPath(get(pathname$), false);
});

const locationParams$ = computed((get) => {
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
  return panelQuery(get(locationParams$));
});
export const panelRouteParams$ = computed((get) => {
  return new URLSearchParams(get(panelQuery$));
});

export const panelPinned$ = computed((get) => {
  return (
    get(desktopWorkspaceMode$) &&
    get(panelRouteParams$).get("pnl_pinned") === "1"
  );
});

// Presentation and pin changes do not redeliver an active resource.
// Folding still needs to reach the panel owner.
const panelLocationQuery$ = computed((get) => {
  const params = new URLSearchParams(get(panelQuery$));
  params.delete("pnl_pinned");
  params.delete("pnl_fullscreen");
  return params.toString();
});
const panelContentQuery$ = computed((get) => {
  const params = new URLSearchParams(get(panelLocationQuery$));
  params.delete("pnl_collapsed");
  return params.toString();
});
export const panelSearchParams$ = computed((get) => {
  return new URLSearchParams(get(panelContentQuery$));
});

// Keep the three query strings independent. In particular typing in the
// directory must leave both the editor and the current preview untouched.
function isSidebarParam(key: string) {
  return key.startsWith("sb_");
}

function sidebarQuery(params: URLSearchParams) {
  return new URLSearchParams(
    [...params].filter(([key]) => {
      return isSidebarParam(key);
    }),
  ).toString();
}

const sidebarQuery$ = computed((get) => {
  return get(workspaceModeEnabled$) ? sidebarQuery(get(locationParams$)) : "";
});
export const sidebarSearchParams$ = computed((get) => {
  return new URLSearchParams(get(sidebarQuery$));
});
export const sidebarSection$ = computed((get) => {
  return sidebarSection(get(sidebarSearchParams$));
});

const lastSidebarMove$ = state<SidebarMove | null>(null);

// Which way the switch moved to reach the current section, so its list can
// arrive from that side. A section reached by a link has no direction and
// simply appears.
export const sidebarDirection$ = computed((get) => {
  const move = get(lastSidebarMove$);
  return move?.to === get(sidebarSection$) ? move.direction : null;
});

/** The move is over once the sidebar closes, so reopening does not repeat it. */
export const endSidebarMove$ = command(({ set }) => {
  set(lastSidebarMove$, null);
});

function pageParams(params: URLSearchParams, sidebar: boolean) {
  return new URLSearchParams(
    [...params].filter(([key]) => {
      return !isPanelParam(key) && !(sidebar && isSidebarParam(key));
    }),
  );
}

const pageQuery$ = computed((get) => {
  return pageParams(
    get(locationParams$),
    get(workspaceModeEnabled$),
  ).toString();
});
export const searchParams$ = computed((get) => {
  return new URLSearchParams(get(pageQuery$));
});

function mergeSearchParams(
  page: URLSearchParams,
  panel: URLSearchParams | null,
  sidebar: URLSearchParams | null,
) {
  if (!panel && !sidebar?.size) {
    return page;
  }
  const params = withoutPanel(page);
  if (!params.has("sb_type")) {
    for (const [key, value] of sidebar ?? []) {
      if (isSidebarParam(key)) {
        params.set(key, value);
      }
    }
  }
  for (const [key, value] of panel ?? []) {
    if (isPanelParam(key)) {
      params.append(key, value);
    }
  }
  return params;
}

function routePath(path: string, params: URLSearchParams, fragment?: string) {
  const query = params.toString();
  return path + (query ? "?" + query : "") + routeHash(fragment);
}

export const panelHref$ = computed((get) => {
  const path = get(pathname$);
  const params = get(searchParams$);
  const fragment = get(hash$);
  const sidebar = get(sidebarSearchParams$);
  return (panel: URLSearchParams) => {
    return routePath(path, mergeSearchParams(params, panel, sidebar), fragment);
  };
});

function writeSearchParams(
  write: typeof pushState,
  target: "page" | "panel" | "sidebar",
  closeCurrent = false,
) {
  return command(
    (
      { get, set },
      params: URLSearchParams,
      historyState: unknown = get(historyState$),
      fragment: string = get(hash$),
    ) => {
      if (target === "sidebar" && !get(workspaceModeEnabled$)) {
        return;
      }
      const next = mergeSearchParams(
        target === "page"
          ? pageParams(params, get(workspaceModeEnabled$))
          : get(searchParams$),
        target === "panel" || (target === "page" && panelQuery(params))
          ? params
          : get(panelRouteParams$),
        target === "sidebar" ? params : get(sidebarSearchParams$),
      );
      if (
        target === "panel" &&
        (!params.has("pnl_type") || params.get("pnl_collapsed") === "1")
      ) {
        next.delete("sb_open");
      }
      const url = routePath(get(pathname$), next, fragment);
      if (isCurrentLocation(url) && historyState === get(historyState$)) {
        return;
      }
      if (target === "panel" || (target === "page" && panelQuery(params))) {
        set(
          beforePanelChange$,
          next,
          closeCurrent || (target === "panel" && !params.has("pnl_type")),
        );
      }
      write(historyState, "", url);
      set(internalHistoryState$, historyState);
      set(publishInPlace$);
    },
  );
}

export const updateSidebarSearchParams$ = writeSearchParams(
  replaceState,
  "sidebar",
);

export const navigateSidebar$ = command(
  ({ get, set }, section: SidebarSection) => {
    const current = get(sidebarSection$);
    if (!get(workspaceModeEnabled$) || current === section) {
      return;
    }
    set(lastSidebarMove$, sidebarMove(current, section));
    // A search or filter belongs only to the directory that supplied it.
    const next = sectionParams(section);
    if (get(sidebarSearchParams$).get("sb_open") === "1") {
      next.set("sb_open", "1");
    }
    set(updateSidebarSearchParams$, next);
  },
);

export const updateSearchParams$ = writeSearchParams(pushState, "page");
export const replaceSearchParams$ = writeSearchParams(replaceState, "page");
const pushPanel$ = writeSearchParams(pushState, "panel");
const closeTab$ = writeSearchParams(replaceState, "panel", true);
const replacePanel$ = writeSearchParams(replaceState, "panel");

function pinPanel(params: URLSearchParams) {
  const result = new URLSearchParams(params);
  result.set("pnl_pinned", "1");
  return result;
}

function isDevicePanel(type: string | null) {
  return type === "node";
}

// Switching tabs or devices keeps the panel's current pin. Only opening
// a device from outside that panel uses the destination's default.
const devicePanelPin$ = computed((get) => {
  const type = get(panelRouteParams$).get("pnl_type");
  return isDevicePanel(type) ? get(panelPinned$) : undefined;
});

export const withDefaultPanelPin$ = computed((get) => {
  const enabled = get(desktopWorkspaceMode$);
  const devicePin = get(devicePanelPin$);
  return (params: URLSearchParams) => {
    if (!enabled) {
      return params;
    }
    const type = params.get("pnl_type");
    if (devicePin !== undefined && isDevicePanel(type)) {
      return devicePin ? pinPanel(params) : params;
    }
    const pinned =
      type === "chat" ||
      (type === "node" &&
        params.has("pnl_tool") &&
        params.get("pnl_tool") !== "dashboard");
    return pinned ? pinPanel(params) : params;
  };
});

export const toggleNodeFullscreen$ = command(({ get, set }) => {
  const params = new URLSearchParams(get(panelRouteParams$));
  if (params.get("pnl_type") !== "node") {
    return;
  }
  if (params.get("pnl_fullscreen") === "1") {
    params.delete("pnl_fullscreen");
  } else {
    params.set("pnl_fullscreen", "1");
  }
  set(replacePanel$, params);
});

function sameDevicePanel(current: URLSearchParams, next: URLSearchParams) {
  return current.get("pnl_type") === "node" && next.get("pnl_type") === "node";
}
export const navigatePanel$ = command(
  ({ get, set }, params: URLSearchParams, mode?: "restore" | "close") => {
    if (mode === "close") {
      set(closeTab$, params);
      return;
    }
    if (mode !== "restore" && sameDevicePanel(get(panelRouteParams$), params)) {
      set(updatePanelSearchParams$, params);
      return;
    }
    set(
      pushPanel$,
      mode === "restore" ? params : get(withDefaultPanelPin$)(params),
    );
  },
);

// A local selection (including the dashboard/terminal toggle) belongs to
// this resource. Navigating to a different resource goes through navigatePanel$.
export const updatePanelSearchParams$ = command(
  ({ get, set }, params: URLSearchParams) => {
    const current = get(panelRouteParams$);
    if (params.get("pnl_type") !== current.get("pnl_type")) {
      set(replacePanel$, get(withDefaultPanelPin$)(params));
      return;
    }
    if (
      sameDevicePanel(current, params) &&
      current.get("pnl_fullscreen") === "1"
    ) {
      params = new URLSearchParams(params);
      params.set("pnl_fullscreen", "1");
    }
    set(
      replacePanel$,
      current.get("pnl_pinned") === "1" ? pinPanel(params) : params,
    );
  },
);

export const togglePanelPin$ = command(({ get, set }) => {
  const params = new URLSearchParams(get(panelRouteParams$));
  params.delete("pnl_pinned");
  set(replacePanel$, get(panelPinned$) ? params : pinPanel(params));
});

export const captureArtifactReferral$ = command(
  ({ get, set }, signal: AbortSignal) => {
    const params = get(searchParams$);
    const landing = artifactLanding(get(pathname$), params);
    if (!landing) {
      return;
    }
    // Consume only our markers before Clerk builds the return URL.
    const remaining = new URLSearchParams(params);
    for (const key of landing.tags.keys()) {
      remaining.delete(key);
    }
    set(replaceSearchParams$, remaining);
    set(scheduleArtifactLanding$, landing, signal);
  },
);

export const replacePathSilently$ = command(
  (
    { get, set },
    pathnameTemplate: Parameters<typeof generateRouterPath>[0],
    pathParams?: Parameters<typeof generateRouterPath>[1],
    searchParams?: URLSearchParams,
  ) => {
    const path = get(routeHref$)(
      pathnameTemplate,
      {
        pathParams,
        searchParams,
      },
      "in-place",
    );
    set(
      beforePanelChange$,
      new URL(path, window.location.href).searchParams,
      false,
    );
    replaceState({}, "", path);
    set(internalHistoryState$, {});
    set(publishInPlace$);
  },
);

interface Route {
  path: string;
  setup: Command<Promise<void> | void, [AbortSignal]>;
  analytics?: boolean;
  /** Query changes the mounted page owns without replacing its lifetime. */
  inPlaceSearchParams?: readonly string[];
  beforePanelChange$?: Command<void, [URLSearchParams, boolean]>;
  setupSidebar$?: Command<void, [AbortSignal]>;
  /** Visits, including same-page links and history, but not local edits. */
  onNavigate$?: Command<void, [AbortSignal]>;
  syncPanel$?: Command<void, [AbortSignal]>;
  stopPanel$?: Command<void, []>;
  recordLocation$?: Command<void, []>;
}

function isInPlaceSearchChange(
  previous: URLSearchParams,
  previousPanel: string,
  next: URLSearchParams,
  route: Route,
  previousSidebar: string | null,
): boolean {
  const page = pageParams(next, previousSidebar !== null);
  const keys = new Set([...previous.keys(), ...page.keys()]);
  const changed = [...keys].filter((key) => {
    const before = previous.getAll(key);
    const after = page.getAll(key);
    return (
      before.length !== after.length ||
      before.some((value, index) => {
        return value !== after[index];
      })
    );
  });
  if (!changed.length) {
    // Re-visiting an identical URL explicitly still reloads the page.
    return Boolean(
      (route.syncPanel$ && panelQuery(next) !== previousPanel) ||
      (route.setupSidebar$ &&
        previousSidebar !== null &&
        sidebarQuery(next) !== previousSidebar),
    );
  }
  return changed.every((key) => {
    return route.inPlaceSearchParams?.includes(key);
  });
}

const staysOnPage$ = command(
  ({ get }, path: string, params: URLSearchParams, fragment: string) => {
    const route = get(currentRoute$);
    return (
      !!route &&
      path === get(pathname$) &&
      fragment === get(hash$) &&
      isInPlaceSearchChange(
        get(searchParams$),
        get(panelQuery$),
        params,
        route,
        get(workspaceModeEnabled$) ? get(sidebarQuery$) : null,
      )
    );
  },
);

const internalRouter$ = state<ReturnType<typeof createRouter> | undefined>(
  undefined,
);

const router$ = computed((get) => {
  const router = get(internalRouter$);
  if (!router) {
    throw new Error("Navigation requires router setup");
  }
  return router;
});

const currentRoute$ = computed((get) => {
  const config = get(internalRouter$)?.routes;
  if (!config) {
    return null;
  }

  const currentPath = get(routeMatchPathname$);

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
  const currentPath = get(routeMatchPathname$);
  const result = matcher(currentPath);
  return result ? result.params : undefined;
});

export function sideChatId(params: URLSearchParams) {
  return params.get("pnl_type") === "chat" ? params.get("pnl_threadId") : null;
}

function onlyPanel(options: NavigateToOptions) {
  return (
    options.panel?.size &&
    !options.sidebar &&
    !options.searchParams &&
    options.hash === undefined
  );
}

// A skill opened from Settings, the sidebar or a chat belongs to the
// current workspace. Switching files and sections keeps its window controls.
const workflowPanelHref$ = computed((get) => {
  if (!get(workspaceModeEnabled$)) {
    return null;
  }
  const current = get(currentRoute$)?.syncPanel$ ? get(pathname$) : null;
  const panel = get(panelRouteParams$);
  const page = new URLSearchParams(get(searchParams$));
  const sidebar = new URLSearchParams(get(sidebarSearchParams$));
  const fragment = get(hash$);
  sidebar.delete("sb_open");
  if (page.get("settings") === "skills") {
    page.delete("settings");
  }
  return (template: RoutePath, options: NavigateToOptions) => {
    if (!options.pathParams || !("workflowId" in options.pathParams)) {
      return null;
    }
    const { workflowId } = options.pathParams;
    const skill = workflowPanelParams(
      template,
      workflowId,
      options.searchParams,
    );
    if (
      panel.get("pnl_type") === "skill" &&
      panel.get("pnl_workflowId") === workflowId
    ) {
      for (const key of ["pnl_pinned", "pnl_fullscreen"]) {
        if (panel.get(key) === "1") {
          skill.set(key, "1");
        }
      }
    }
    return current
      ? routePath(current, mergeSearchParams(page, skill, sidebar), fragment)
      : routePath(ROUTES.home, skill);
  };
});

// In-place edits keep the current panel. Only a pin carries it to another
// workspace page. Explicit panel links and browser history own their targets.
export const routeHref$ = computed((get) => {
  const config = get(internalRouter$)?.routes;
  const panel = get(currentRoute$)?.syncPanel$ ? get(panelRouteParams$) : null;
  const isWorkspaceRoute = (template: RoutePath) => {
    return (
      panel &&
      config?.some((route) => {
        return route.path === template && !!route.syncPanel$;
      })
    );
  };
  // Opening the side chat in the main pane must not mount it in both panes.
  const threadId = panel && sideChatId(panel);
  const sideChatPath =
    threadId && generateRouterPath(ROUTES.chat, { threadId });
  const current = get(pathname$);
  const href = get(panelHref$);
  const skillHref = get(workflowPanelHref$);
  const keepPanel = get(panelPinned$);
  const unified = get(workspaceModeEnabled$);
  const asSkills = get(workflowAsSkills$);
  const sidebar = new URLSearchParams(get(sidebarSearchParams$));
  // Opening a destination dismisses the temporary sheet.
  sidebar.delete("sb_open");
  return (
    template: RoutePath,
    options: NavigateToOptions = {},
    mode: "navigate" | "in-place" = "navigate",
  ) => {
    const skill = skillHref?.(template, options);
    if (skill) {
      return skill;
    }
    const path = directoryPath(
      generateRouterPath(template, options.pathParams),
      asSkills,
    );
    const params = options.searchParams ?? new URLSearchParams();
    if (path === current && options.panel && onlyPanel(options)) {
      return href(options.panel);
    }
    const workspace = isWorkspaceRoute(template);
    const inherit =
      workspace &&
      path !== sideChatPath &&
      (path === current || mode === "in-place" || keepPanel);
    const target =
      options.panel ?? (panelQuery(params) ? params : inherit ? panel : null);
    const merged = mergeSearchParams(
      params,
      target,
      options.sidebar ?? (workspace ? sidebar : null),
    );
    const directory =
      unified &&
      legacyDirectoryParams(directoryPath(path, false), merged, asSkills);
    return directory
      ? routePath(ROUTES.home, directory, options.hash)
      : routePath(path, merged, options.hash);
  };
});

// This is the last address delivered to a guarded workspace, never a source
// for navigation. A superseded page setup cannot consume a panel change.
const workspaceReady$ = state(false);
const deliveredPanel$ = state<string | null>(null);

// Build these actions once per app, before bootstrap. The current page can
// be replaced without cancelling a committed navigation or a retained panel.
export function createRouter(
  routes: readonly Route[],
  rootSignal: AbortSignal,
) {
  const reload$ = command(({ set }): Promise<void> => {
    return set(loadRoute$, rootSignal);
  });

  const syncWorkspace$ = command(({ get, set }) => {
    const route = get(currentRoute$);
    if (!route || !get(workspaceReady$)) {
      return;
    }
    if (route.setupSidebar$ && get(workspaceModeEnabled$)) {
      const sidebar = set(sidebarRouter.setup$, rootSignal);
      if (sidebar.changed) {
        set(route.setupSidebar$, sidebar.signal);
      }
    } else {
      set(sidebarRouter.stop$);
    }
    if (route.recordLocation$) {
      set(route.recordLocation$);
    }
    if (!route.syncPanel$) {
      return;
    }
    const key = JSON.stringify([
      get(authenticatedSessionKey$),
      get(panelLocationQuery$),
      // The same retained guide URL can be active on Home and dormant on
      // Workflows. Recheck its eligibility without redelivering live panels.
      get(panelRouteParams$).get("pnl_type") === "start" && route.path,
    ]);
    if (get(deliveredPanel$) !== key) {
      set(deliveredPanel$, key);
      set(route.syncPanel$, rootSignal);
    }
  });

  const navigateDetached$ = command(
    ({ set }, path: RoutePath, options?: NavigateToOptions): void => {
      detach(set(navigateTo$, path, options, rootSignal), Reason.Entrance);
    },
  );

  return { routes, reload$, syncWorkspace$, navigateDetached$ };
}

const publishWorkspaceLocation$ = command(
  ({ get, set }, visit?: AbortSignal) => {
    // Startup can rewrite referral parameters before the router is installed.
    const router = get(internalRouter$);
    if (!router) {
      return;
    }
    set(router.syncWorkspace$);
    const onNavigate = get(currentRoute$)?.onNavigate$;
    if (visit && onNavigate && get(workspaceReady$)) {
      set(onNavigate, visit);
    }
  },
);

const publishInPlace$ = command(({ set }) => {
  set(reloadPathname$, (x) => {
    return x + 1;
  });
  set(publishWorkspaceLocation$);
});

// A Git project can acquire or lose a folder without changing its URL.
export const syncRoutePanel$ = command(({ get, set }) => {
  const sync = get(currentRoute$)?.syncPanel$;
  if (sync) {
    set(deliveredPanel$, null);
    set(publishWorkspaceLocation$);
  }
});

const leaveWorkspace$ = command(({ get, set }) => {
  set(workspaceReady$, false);
  set(deliveredPanel$, null);
  set(sidebarRouter.stop$);
  const stop = get(currentRoute$)?.stopPanel$;
  if (stop) {
    set(stop);
  }
});

// Member changes rebootstrap the document. A new session for the same
// member can reuse it, but must pass the guards again before opening views.
export const routeSessionChanged$ = command(
  ({ get, set }, sameMember: boolean) => {
    const route = get(currentRoute$);
    if (!route?.syncPanel$) {
      return;
    }
    // Retire the panel immediately. A settled member switch navigates the
    // document via watchOrgSwitch$. Keep the mounted shell alive until that
    // navigation so settings can reconcile pending edits against the new identity.
    const mounted = get(workspaceReady$);
    set(leaveWorkspace$);
    if (sameMember) {
      detach(set(get(router$).reload$), Reason.Daemon);
    } else if (
      !mounted ||
      !get(authenticatedSessionKey$) ||
      route.path === ROUTES.artifacts
    ) {
      // Library requests and row actions must stop before the document
      // navigates away from the old member's workspace.
      set(pageRouter.stop$);
    }
  },
);

const loadRoute$ = command(async ({ get, set }, signal: AbortSignal) => {
  signal.throwIfAborted();
  set(workspaceReady$, false);
  const { signal: routeSignal } = set(pageRouter.setup$, signal, true);

  const currentRoute = get(currentRoute$);
  if (!currentRoute) {
    throw new Error("No route matches, pathname: " + get(pathname$));
  }
  if (!currentRoute.setupSidebar$) {
    set(sidebarRouter.stop$);
  }
  if (!currentRoute.syncPanel$) {
    set(panelRouter.stop$);
    set(deliveredPanel$, null);
  }
  set(markBootstrapRouteSetup$, currentRoute.path);
  L.debug("loading route", currentRoute.path);
  // Navigation can replace a route before its own setup completes. The root
  // still owns bootstrap, while the replacement owns the next page view.
  const replaced = createDeferredPromise<void>(signal);
  const release = () => {
    if (!replaced.settled()) {
      replaced.resolve();
    }
  };
  routeSignal.addEventListener("abort", release, { once: true });
  const setup = async () => {
    await set(currentRoute.setup, routeSignal);
  };
  await Promise.race([replaced.promise, setup()]).finally(() => {
    routeSignal.removeEventListener("abort", release);
    release();
  });
  signal.throwIfAborted();
  if (routeSignal.aborted) {
    return;
  }
  if (currentRoute.analytics !== false) {
    capturePageView();
  }
});

const normalizeLocation$ = command(({ get, set }) => {
  const config = get(internalRouter$)?.routes;

  if (!config) {
    return;
  }

  // Resolve bookmarks and history entries before selecting page and panel
  // owners. A directory link must never boot the retired page first.
  const asSkills = get(workflowAsSkills$);
  const path = get(pathname$);
  const canonical = directoryPath(path, asSkills);
  const params = get(locationParams$);
  const unified = get(workspaceModeEnabled$);
  const directory =
    unified &&
    legacyDirectoryParams(get(routeMatchPathname$), params, asSkills);
  const workflowId = unified && get(pathParams$)?.workflowId;
  const route = get(currentRoute$);
  const section = params.get("sb_type");
  const selected = asSkills ? "skills" : "workflows";
  let next: string | undefined;
  if (route && typeof workflowId === "string") {
    const skill = workflowPanelParams(route.path, workflowId, params);
    next = routePath(
      ROUTES.home,
      mergeSearchParams(
        new URLSearchParams(),
        skill,
        get(sidebarSearchParams$),
      ),
      get(hash$),
    );
  } else if (directory) {
    next = routePath(ROUTES.home, directory, get(hash$));
  } else if (
    unified &&
    (section === "skills" || section === "workflows") &&
    section !== selected
  ) {
    const updated = new URLSearchParams(params);
    updated.set("sb_type", selected);
    next = routePath(canonical, updated, get(hash$));
  } else if (canonical !== path) {
    next = canonical + search() + get(hash$);
  }
  if (next) {
    replaceState(get(historyState$), "", next);
    set(reloadPathname$, (x) => {
      return x + 1;
    });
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

const beforePanelChange$ = command(
  ({ get, set }, next: URLSearchParams, close: boolean) => {
    const capture = get(currentRoute$)?.beforePanelChange$;
    if (capture && get(workspaceReady$) && get(desktopWorkspaceMode$)) {
      set(capture, next, close);
    }
  },
);

const moveRouteState$ = command(({ set }, move: RouteMove) => {
  set(
    beforePanelChange$,
    move.kind === "pop"
      ? new URLSearchParams(search())
      : new URL(move.path, window.location.href).searchParams,
    false,
  );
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
    await updateWithViewTransition({
      update: () => {
        recordRouteTransition(context, "update_started", signal);
        signal.throwIfAborted();
        set(moveRouteState$, move);
        recordRouteTransition(context, "route_updated", signal);
      },
      types: [direction],
    });
    signal.throwIfAborted();
    recordRouteTransition(context, "update_callback_done", signal);
    return context;
  },
);

export const initRoutes$ = command(
  async (
    { set },
    router: ReturnType<typeof createRouter>,
    signal: AbortSignal,
  ) => {
    set(internalRouter$, router);
    set(normalizeLocation$);

    window.addEventListener(
      "popstate",
      onDomEventFn(async (event: PopStateEvent) => {
        const nextParams = new URLSearchParams(search());
        const inPlace = set(staysOnPage$, pathname(), nextParams, hash());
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
        set(normalizeLocation$);
        if (!inPlace) {
          await set(router.reload$);
        } else {
          set(publishWorkspaceLocation$, signal);
        }
        if (transition) {
          recordRouteTransition(transition, "navigation_completed", signal);
        }
      }),
      { signal },
    );

    await set(router.reload$);
  },
);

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
    newPath: string,
    replace: boolean,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const { pathname, searchParams, hash } = new URL(
      newPath,
      window.location.href,
    );
    // Navigation query strings can carry authorization codes and tokens.
    L.debug("navigating to", pathname);
    const inPlace = set(staysOnPage$, pathname, searchParams, hash);
    if (inPlace) {
      set(moveRouteState$, {
        kind: replace ? "replace" : "push",
        path: newPath,
      });
      set(publishWorkspaceLocation$, signal);
      signal.throwIfAborted();
      return;
    }
    const direction = set(pageTransitionDirectionTo$, pathname, searchParams);
    // Like the browser, a navigation to the URL already open replaces its
    // history entry instead of adding a duplicate, and still reloads the page:
    // its setup runs again below.
    const move: RouteMove = {
      kind: replace || isCurrentLocation(newPath) ? "replace" : "push",
      path: newPath,
    };
    let transition: RouteTransitionContext | undefined;
    if (direction === "none") {
      set(moveRouteState$, move);
    } else {
      transition = await set(slideRoute$, direction, move, signal);
    }
    // Loading the destination aborts the departing page, which may own the caller.
    await set(get(router$).reload$);
    signal.throwIfAborted();
    if (transition) {
      recordRouteTransition(transition, "navigation_completed", signal);
    }
  },
);

export interface NavigateToOptions {
  sidebar?: URLSearchParams;
  panel?: URLSearchParams;
  pathParams?: Parameters<typeof generateRouterPath>[1];
  searchParams?: URLSearchParams;
  hash?: string;
  replace?: boolean;
}

export const navigateTo$ = command(
  (
    { get, set },
    pathname: Parameters<typeof generateRouterPath>[0],
    options: NavigateToOptions | undefined,
    signal: AbortSignal,
  ) => {
    const href = get(routeHref$)(pathname, options);
    // Selecting the already-open skill should leave the underlying page mounted.
    if (
      options?.pathParams &&
      "workflowId" in options.pathParams &&
      get(workspaceModeEnabled$) &&
      isCurrentLocation(href)
    ) {
      signal.throwIfAborted();
      return Promise.resolve();
    }
    return set(navigate$, href, options?.replace ?? false, signal);
  },
);

export const detachedNavigateTo$ = command(
  (
    { set, get },
    pathname: Parameters<typeof generateRouterPath>[0],
    options?: NavigateToOptions,
  ) => {
    set(get(router$).navigateDetached$, pathname, options);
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
    set(publishWorkspaceLocation$, signal);
    await set(fn, signal);
    signal.throwIfAborted();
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
  const setup$ = setupPageWrapper(fn);
  return command(async ({ get, set }, signal: AbortSignal) => {
    const clerk = await get(clerk$);
    signal.throwIfAborted();

    if (!clerk.loaded) {
      set(leaveWorkspace$);
      return;
    }

    // Wait out Clerk's transitive state instead of reading `clerk.user`: while
    // `setActive()` navigates, the user is `undefined` rather than signed out,
    // and redirecting here would bounce a completed sign-in back to the form.
    const user = await get(clerkUser$);
    signal.throwIfAborted();

    if (!user) {
      set(leaveWorkspace$);
      const authUrl = new URL(
        resolveAppAuthUrl("/sign-in", { redirectUrl: location.href }),
      );
      if (pathname() === ROUTES.hostedSiteAuthorize) {
        tagArtifactSignIn(authUrl, "hosted_access");
      } else if (pathname() === ROUTES.home) {
        set(transferHomeReferral$, authUrl);
      }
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
      await set(setup$, signal);
      return;
    }

    const needsSelection = await get(needsOrgSelection$);
    signal.throwIfAborted();

    if (needsSelection) {
      set(leaveWorkspace$);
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
    // Neither window waits for the other's data. In-place URL writes are
    // allowed to synchronize the panel only after this route passed its guards.
    set(workspaceReady$, true);
    await set(setup$, signal);
  });
};

/** Only same-tab activations run the originating surface's cleanup. */
export const navigateFromLink$ = command(
  (
    { set },
    pathname: Parameters<typeof generateRouterPath>[0],
    options: NavigateToOptions | undefined,
    beforeNavigate?: () => void,
  ) => {
    beforeNavigate?.();
    set(detachedNavigateTo$, pathname, options);
  },
);

// Region adapters share a single URL writer and popstate listener. Only a
// full page visit (including a deliberate reload) forces a new page setup.
export const pageRouter = createViewRouter({
  type$: computed((get) => {
    return get(currentRoute$)?.path;
  }),
  pathParams$,
  searchParams$,
  navigate$: navigateTo$,
  update$: updateSearchParams$,
});

export const sidebarRouter = createViewRouter({
  type$: sidebarSection$,
  pathParams$: computed(() => {
    return null;
  }),
  searchParams$: sidebarSearchParams$,
  navigate$: navigateSidebar$,
  update$: updateSidebarSearchParams$,
});

const panelPath$ = computed((get) => {
  return panelPath(get(panelSearchParams$));
});
export const panelRouter = createViewRouter({
  type$: computed((get) => {
    return get(panelPath$)?.type;
  }),
  pathParams$: computed((get) => {
    return get(panelPath$)?.pathParams;
  }),
  searchParams$: panelSearchParams$,
  navigate$: navigatePanel$,
  update$: updatePanelSearchParams$,
});
