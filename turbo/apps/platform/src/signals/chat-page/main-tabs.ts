import { command, computed, state } from "ccstate";
import {
  authenticatedSessionKey$,
  currentWorkspaceIdentity$,
} from "../auth.ts";
import { createTabStore } from "../external/workspace-tab-store.ts";
import { desktopWorkspaceMode$ } from "../okou-page/workspace-sidebar-mode.ts";
import { detachedNavigateTo$, pageRouter } from "../route.ts";
import { ROUTES } from "../route-paths.ts";

export type MainPage =
  | { readonly type: "home" }
  | { readonly type: "project"; readonly projectId: string }
  | { readonly type: "chat"; readonly threadId: string };

export interface MainTab {
  readonly id: string;
  readonly page: MainPage;
}

const store = createTabStore<MainTab>("okou-main-tabs", "main_tabs");

const mainPage$ = computed((get): MainPage | null => {
  const route = get(pageRouter.type$);
  const params = get(pageRouter.pathParams$);
  if (route === ROUTES.home) {
    return { type: "home" };
  }
  if (route === ROUTES.project && typeof params?.projectId === "string") {
    return { type: "project", projectId: params.projectId };
  }
  if (route === ROUTES.chat && typeof params?.threadId === "string") {
    return { type: "chat", threadId: params.threadId };
  }
  return null;
});

export const canUseMainTabs$ = computed((get) => {
  return get(desktopWorkspaceMode$) && get(mainPage$) !== null;
});

function samePage(a: MainPage, b: MainPage) {
  switch (a.type) {
    case "chat": {
      return b.type === "chat" && a.threadId === b.threadId;
    }
    case "project": {
      return b.type === "project" && a.projectId === b.projectId;
    }
    case "home": {
      return b.type === "home";
    }
  }
}

interface Selection {
  readonly active: MainTab;
  readonly tabs: readonly MainTab[];
}

type Change =
  | {
      readonly type: "visit";
      readonly page: MainPage;
      readonly beside?: boolean;
    }
  | { readonly type: "select"; readonly tab: MainTab }
  | { readonly type: "close"; readonly id: string; readonly neighbor: MainTab }
  | { readonly type: "move"; readonly from: string; readonly to: string };

interface Session {
  readonly key: string;
  readonly page: MainPage;
  readonly pending: Promise<Selection>;
  readonly lastClosed: MainPage | null;
}

const session$ = state<Session | null>(null);

export const mainTabWrite$ = computed((get) => {
  return get(session$)?.pending;
});

const currentSession$ = computed((get) => {
  const session = get(session$);
  return session?.key === get(authenticatedSessionKey$) ? session : null;
});

export interface MainTabSelection extends Selection {
  readonly pending: Promise<Selection>;
  readonly lastClosed: MainPage | null;
}

export const mainTabs$ = computed(
  async (get): Promise<MainTabSelection | null> => {
    const session = get(currentSession$);
    if (!session) {
      return null;
    }
    return {
      ...(await session.pending),
      pending: session.pending,
      lastClosed: session.lastClosed,
    };
  },
);

export const desktopMenuTabs$ = computed((get) => {
  return get(desktopWorkspaceMode$) && get(mainPage$) ? get(mainTabs$) : null;
});

function moveTab(tabs: MainTab[], from: string, to: string) {
  const start = tabs.findIndex((tab) => {
    return tab.id === from;
  });
  const end = tabs.findIndex((tab) => {
    return tab.id === to;
  });
  if (start === -1 || end === -1 || start === end) {
    return;
  }
  tabs.splice(end, 0, ...tabs.splice(start, 1));
  return tabs.map((tab) => {
    return tab.id;
  });
}

// The page router owns the destination. Only the slot and its order are local.
// Bind the workspace before awaiting any earlier write, just like panel tabs.
async function changeTabs(
  identity: Promise<{ userId: string; orgId: string } | null>,
  pending: Promise<Selection> | undefined,
  change: Change,
): Promise<Selection> {
  const [identityResult, result] = await Promise.allSettled([
    identity,
    pending,
  ]);
  if (identityResult.status === "rejected") {
    throw identityResult.reason;
  }
  const owner = identityResult.value;
  // The shell reports a failed write. Re-read the committed list on the
  // next navigation rather than making failure permanent for this session.
  const previous = result.status === "fulfilled" ? result.value : undefined;
  if (!owner) {
    throw new DOMException("Workspace changed", "AbortError");
  }
  const tabs = previous ? [...previous.tabs] : await store.read(owner);
  const current = previous?.active;
  if (change.type === "select") {
    return { tabs, active: change.tab };
  }
  if (change.type === "close") {
    await store.write(owner, change.id, null);
    return {
      tabs: tabs.filter((tab) => {
        return tab.id !== change.id;
      }),
      active: current && current.id !== change.id ? current : change.neighbor,
    };
  }
  if (change.type === "move") {
    const ids = moveTab(tabs, change.from, change.to);
    if (ids) {
      await store.reorder(owner, ids);
    }
    return { tabs, active: current ?? tabs[0] };
  }

  // A normal visit replaces the current slot. Open resources are unique,
  // except when the user explicitly asks for another blank start page.
  const { page, beside } = change;
  const existing = tabs.find((tab) => {
    return samePage(tab.page, page);
  });
  if (existing && (!beside || page.type !== "home")) {
    return { tabs, active: existing };
  }
  const index = beside
    ? -1
    : tabs.findIndex((tab) => {
        return tab.id === current?.id;
      });
  const active = { id: tabs[index]?.id ?? crypto.randomUUID(), page };
  tabs[index === -1 ? tabs.length : index] = active;
  await store.write(owner, active.id, active);
  return { tabs, active };
}

const change$ = command(
  ({ get, set }, change: Change, page: MainPage, closed?: MainPage) => {
    const key = get(authenticatedSessionKey$);
    if (!key || !get(desktopWorkspaceMode$)) {
      return;
    }
    const session = get(currentSession$);
    const pending = changeTabs(
      get(currentWorkspaceIdentity$),
      session?.pending,
      change,
    );
    const last = session?.lastClosed;
    // A single undo stays in this session only, never in the durable tab list.
    const lastClosed = closed ?? (last && !samePage(last, page) ? last : null);
    set(session$, { key, page, pending, lastClosed });
  },
);

export const recordMainLocation$ = command(({ get, set }) => {
  if (!get(desktopWorkspaceMode$)) {
    return;
  }
  const page = get(mainPage$);
  const previous = get(currentSession$);
  if (page && (!previous || !samePage(previous.page, page))) {
    set(change$, { type: "visit", page }, page);
  }
});

const navigate$ = command(({ set }, page: MainPage) => {
  switch (page.type) {
    case "home": {
      set(detachedNavigateTo$, ROUTES.home);
      break;
    }
    case "project": {
      set(detachedNavigateTo$, ROUTES.project, {
        pathParams: { projectId: page.projectId },
      });
      break;
    }
    case "chat": {
      set(detachedNavigateTo$, ROUTES.chat, {
        pathParams: { threadId: page.threadId },
      });
      break;
    }
  }
});

export const openMainTab$ = command(({ get, set }, page: MainPage) => {
  if (!get(canUseMainTabs$)) {
    return false;
  }
  set(recordMainLocation$);
  set(change$, { type: "visit", page, beside: true }, page);
  set(navigate$, page);
  return true;
});

export const activateMainTab$ = command(({ get, set }, tab: MainTab) => {
  if (!get(canUseMainTabs$)) {
    return;
  }
  set(change$, { type: "select", tab }, tab.page);
  set(navigate$, tab.page);
});

export const switchMainTab$ = command(
  async ({ get, set }, direction: "prev" | "next", signal: AbortSignal) => {
    const selection = await get(mainTabs$);
    signal.throwIfAborted();
    if (!selection || selection.pending !== get(currentSession$)?.pending) {
      return;
    }
    const { tabs, active } = selection;
    const index = tabs.findIndex((tab) => {
      return tab.id === active.id;
    });
    if (index === -1 || tabs.length < 2) {
      return;
    }
    const step = direction === "prev" ? -1 : 1;
    set(activateMainTab$, tabs[(index + step + tabs.length) % tabs.length]);
  },
);

export const closeMainTab$ = command(
  ({ get, set }, selection: MainTabSelection, id: string) => {
    const session = get(currentSession$);
    if (!session || !get(desktopWorkspaceMode$)) {
      return;
    }
    if (selection.pending !== session.pending) {
      return;
    }
    const { tabs } = selection;
    const index = tabs.findIndex((item) => {
      return item.id === id;
    });
    if (index === -1) {
      return;
    }
    const tab = tabs[index];
    const neighbor = tabs[index + 1] ?? tabs[index - 1];
    if (!neighbor) {
      if (tab.page.type !== "home") {
        const home = { type: "home" } as const;
        set(change$, { type: "visit", page: home }, home, tab.page);
        set(navigate$, home);
      }
      return;
    }
    const closing = selection.active.id === id;
    set(
      change$,
      { type: "close", id, neighbor },
      closing ? neighbor.page : session.page,
      tab.page,
    );
    if (closing) {
      set(navigate$, neighbor.page);
    }
  },
);

export const moveMainTab$ = command(
  ({ get, set }, from: string, to: string) => {
    const session = get(currentSession$);
    if (session && from !== to) {
      set(change$, { type: "move", from, to }, session.page);
    }
  },
);
