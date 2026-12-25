import { openDB } from "idb";
import { fireEvent, isInaccessible, render } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { toast } from "@okouai/ui/components/ui/sonner";

import type { TestContext } from "../signals/__tests__/test-helpers";
import {
  installMockedClerkBootstrap,
  type mockOrganization,
  type mockUser,
} from "./mock-auth";
import { loadClerkJSScript } from "../test/mocks/clerk-resource.ts";
import {
  createBootstrapRoot,
  installBootstrapSkeleton,
  queryBootstrapSkeleton,
} from "../test/bootstrap-skeleton.ts";
import { bootstrap$, createPageRoutes } from "../signals/bootstrap";
import { setupRouter } from "../views/main";
import {
  mockPushState,
  mockReplaceState,
  setHash,
  setPathname,
  setSearch,
} from "../signals/location";
import { vi } from "vitest";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { authContract } from "@okouai/api-contracts/contracts/auth";
import { setMockFeatureSwitches } from "../mocks/handlers/api-feature-switches.helpers";
import { setDebugLoggerLocalStorage$ } from "../signals/bootstrap/loggers";
import { createDeferredPromise, detach, Reason } from "../signals/utils";
import type { ChatThreadEventQueryResult } from "../signals/chat-database/types.ts";
import {
  CHAT_IDB_VERSION,
  CHAT_THREAD_EVENTS_STORE,
  CHAT_THREAD_SNAPSHOT_ID,
  CHAT_THREAD_SNAPSHOT_STORE,
  upgradeChatIdb,
} from "../signals/external/chat-idb-schema.ts";
import { resolvePlatformRuntimeConfig } from "../lib/platform-host.ts";
import {
  DEFAULT_LOCALE,
  SUPPORTED_LOCALES,
  type SupportedLocale,
} from "../i18n/resources.ts";
import {
  initializeI18nWithResources,
  loadInitialLocaleResources,
} from "../i18n/index.ts";

function ensureTestLocalStorage(): void {
  const currentLocalStorage = globalThis.localStorage;
  if (
    typeof currentLocalStorage !== "undefined" &&
    typeof currentLocalStorage.getItem === "function" &&
    typeof currentLocalStorage.setItem === "function"
  ) {
    return;
  }
  const values = new Map<string, string>();
  Object.defineProperty(globalThis, "localStorage", {
    configurable: true,
    value: {
      clear: () => {
        values.clear();
      },
      getItem: (key: string) => {
        return values.get(key) ?? null;
      },
      key: (index: number) => {
        return Array.from(values.keys())[index] ?? null;
      },
      get length() {
        return values.size;
      },
      removeItem: (key: string) => {
        values.delete(key);
      },
      setItem: (key: string, value: string) => {
        values.set(key, value);
      },
    } satisfies Storage,
  });
}

type MockedUser = Exclude<Parameters<typeof mockUser>[0], null>;
type MockedSession = Exclude<Parameters<typeof mockUser>[1], null>;
type MockedOrganization = Parameters<typeof mockOrganization>[0];

export type SetupPageAuth = null | {
  readonly user: MockedUser;
  readonly organization?: MockedOrganization;
  readonly session?: MockedSession | null;
};

interface SetupPageOptions {
  readonly context: TestContext;
  readonly path: string;
  readonly host?: string;
  readonly locale?: SupportedLocale;
  readonly auth?: SetupPageAuth;
  readonly debugLoggers?: string[];
  readonly env?: PageEnvironment;
  readonly featureSwitches?: Partial<Record<FeatureSwitchKey, boolean>>;
  /**
   * Seeds the per-workspace chat IndexedDB cache before startup so page-level
   * stories observe an existing local projection during hydration.
   */
  readonly cachedChatThreadEvents?: ChatThreadEventQueryResult;
}

async function seedCachedChatThreadEvents(
  userId: string,
  orgId: string,
  cached: ChatThreadEventQueryResult,
): Promise<void> {
  if (cached.snapshot === null && cached.events.length === 0) {
    return;
  }
  const db = await openDB(`vm0-chat-${userId}-${orgId}`, CHAT_IDB_VERSION, {
    upgrade(database, oldVersion) {
      upgradeChatIdb(database, oldVersion);
    },
  });
  try {
    const tx = db.transaction(
      [CHAT_THREAD_SNAPSHOT_STORE, CHAT_THREAD_EVENTS_STORE],
      "readwrite",
    );
    if (cached.snapshot !== null) {
      await tx.objectStore(CHAT_THREAD_SNAPSHOT_STORE).put({
        ...cached.snapshot,
        id: CHAT_THREAD_SNAPSHOT_ID,
      });
    }
    const eventsStore = tx.objectStore(CHAT_THREAD_EVENTS_STORE);
    for (const event of cached.events) {
      await eventsStore.put(event);
    }
    await tx.done;
  } finally {
    db.close();
  }
}

type EnvironmentValue = string | undefined;
type PageEnvironment = Readonly<Record<string, EnvironmentValue>>;

const originalEnvironmentBySignal = new WeakMap<
  AbortSignal,
  Map<string, EnvironmentValue>
>();

function applyPageEnvironment(
  env: PageEnvironment | undefined,
  signal: AbortSignal,
): void {
  if (!env) {
    return;
  }
  let originals = originalEnvironmentBySignal.get(signal);
  if (!originals) {
    const originalValues = new Map<string, EnvironmentValue>();
    originals = originalValues;
    originalEnvironmentBySignal.set(signal, originalValues);
    signal.addEventListener(
      "abort",
      () => {
        for (const [key, value] of originalValues) {
          vi.stubEnv(key, value);
        }
        originalEnvironmentBySignal.delete(signal);
      },
      { once: true },
    );
  }
  for (const [key, value] of Object.entries(env)) {
    if (!originals.has(key)) {
      const current: unknown = import.meta.env[key];
      originals.set(key, typeof current === "string" ? current : undefined);
    }
    vi.stubEnv(key, value);
  }
}

const DEFAULT_USER: MockedUser = {
  id: "test-user-123",
  fullName: "Test User",
};

const DEFAULT_SESSION: MockedSession = { token: "test-token" };

const DEFAULT_ORGANIZATION: MockedOrganization = {
  activeOrg: { id: "org_default", name: "Default Org" },
  memberships: [{ id: "org_default" }],
};

function initialPageUrl(path: string, host: string): URL {
  const protocol = host === "localhost" ? "http" : "https";
  return new URL(path, `${protocol}://${host}`);
}

// Mirrors the inline Clerk bootstrap in index.html, which owns the single
// browser runtime before the app module runs.
function installClerkBootstrap(pageUrl: URL, signal: AbortSignal): void {
  // A test that installs its own bootstrap owns the whole object.
  if (window.__okouClerkBootstrap) {
    return;
  }
  const authOrigin = pageUrl.origin;
  const publishableKey = resolvePlatformRuntimeConfig().clerkPublishableKey;
  installMockedClerkBootstrap(signal, {
    coreReady: loadClerkJSScript({ publishableKey }),
    loadOptions: {
      afterSignOutUrl: new URL("/sign-in", authOrigin).toString(),
      routerPush(url, metadata) {
        const navigate = window.__okouClerkRouter?.push;
        return navigate
          ? navigate(url, metadata)
          : metadata?.windowNavigate(url);
      },
      routerReplace(url, metadata) {
        const navigate = window.__okouClerkRouter?.replace;
        return navigate
          ? navigate(url, metadata)
          : metadata?.windowNavigate(url);
      },
      signInUrl: new URL("/sign-in", authOrigin).toString(),
      signUpUrl: new URL("/sign-up", authOrigin).toString(),
    },
  });
}

function resolveAuth(options: SetupPageOptions): {
  readonly organization: MockedOrganization;
  readonly session: MockedSession | null;
  readonly signedOut: boolean;
  readonly user: MockedUser | null;
} {
  if (options.auth === null) {
    return {
      organization: { activeOrg: null, memberships: [] },
      session: null,
      signedOut: true,
      user: null,
    };
  }

  return {
    organization: options.auth?.organization ?? DEFAULT_ORGANIZATION,
    session:
      options.auth?.session === undefined
        ? DEFAULT_SESSION
        : options.auth.session,
    signedOut: false,
    user: options.auth?.user ?? DEFAULT_USER,
  };
}

interface PageStartup {
  readonly ready: Promise<void>;
}

async function setupPageAsync(
  options: SetupPageOptions,
  signal: AbortSignal,
  pageRendered: () => void,
): Promise<PageStartup> {
  ensureTestLocalStorage();
  applyPageEnvironment(options.env, signal);
  installBootstrapSkeleton(signal);
  await initializeI18nWithResources(
    await loadInitialLocaleResources(options.locale ?? DEFAULT_LOCALE, signal),
    signal,
  );
  signal.throwIfAborted();
  // setupPage exercises the shared MSW fixture data even when a test does not
  // customize a handler. Start the lazy mock lifecycle so abort resets any
  // fixture mutations made by the application during this test.
  const { mocks, store } = options.context;
  if (options.locale) {
    mocks.data.userPreferences({
      locale: options.locale,
      supportedLocales: [...SUPPORTED_LOCALES],
    });
  }
  const initialUrl = initialPageUrl(options.path, options.host ?? "localhost");
  mocks.browser.url(initialUrl.toString());
  // Browser navigation and Clerk outlive the app during an account switch.
  createPushStateMock(options.context.signal, initialUrl);
  const clerk = mocks.clerk();
  installClerkBootstrap(initialUrl, options.context.signal);

  if (options.debugLoggers) {
    store.set(
      setDebugLoggerLocalStorage$,
      JSON.stringify(options.debugLoggers ?? []),
    );
  }

  const auth = resolveAuth(options);
  const activeOrgId = auth.organization.activeOrg?.id ?? null;
  const featureSwitchOverrides = { ...options.featureSwitches };
  if (options.featureSwitches) {
    setMockFeatureSwitches(featureSwitchOverrides);
  }
  clerk.sessionSignedOut(auth.signedOut);
  clerk.user(auth.user, auth.session);
  clerk.organization(auth.organization);
  const user = auth.user;
  if (user) {
    mocks.api(authContract.me, ({ respond }) => {
      return respond(200, {
        userId: user.id,
        email: user.email ?? "test@example.com",
        orgId: activeOrgId ?? null,
      });
    });
  }
  if (user && activeOrgId && options.cachedChatThreadEvents) {
    await seedCachedChatThreadEvents(
      user.id,
      activeOrgId,
      options.cachedChatThreadEvents,
    );
  }
  signal.throwIfAborted();
  const ready = store.set(
    bootstrap$,
    createPageRoutes(signal),
    (view) => {
      setupRouter(store, view, (element) => {
        const container = createBootstrapRoot();
        document.body.appendChild(container);
        const { unmount } = render(element, { container });
        pageRendered();
        signal.addEventListener(
          "abort",
          () => {
            // Sonner schedules React updates when a toast is dismissed. Remove
            // its subscriber before dismissing, so those updates cannot outlive
            // the test's DOM environment.
            unmount();
            toast.dismiss();
          },
          { once: true },
        );
      });
    },
    signal,
  );
  return { ready };
}

function waitForFirstPageContent(signal: AbortSignal): {
  readonly pageRendered: () => void;
  readonly ready: Promise<void>;
} {
  let pageHasRendered = false;
  // Some startPage callers inspect blocked startup without awaiting ready.
  // The deferred owns their cancellation rejection as well as awaited ones.
  const ready = createDeferredPromise<void>(signal);

  const observer = new MutationObserver(checkPageContent);

  function dispose(): void {
    observer.disconnect();
    signal.removeEventListener("abort", dispose);
  }

  function checkPageContent(): void {
    if (ready.settled()) {
      return;
    }
    const skeleton = queryBootstrapSkeleton();
    if (
      pageHasRendered &&
      (skeleton === null || skeleton.getAttribute("aria-hidden") === "true")
    ) {
      dispose();
      ready.resolve();
    }
  }

  observer.observe(document.body, {
    attributeFilter: ["aria-hidden"],
    attributes: true,
    childList: true,
    subtree: true,
  });
  signal.addEventListener("abort", dispose, { once: true });
  checkPageContent();

  return {
    pageRendered: () => {
      pageHasRendered = true;
      checkPageContent();
    },
    ready: ready.promise,
  };
}

interface StartedPage {
  // Resolves once the first page content is observable. This boundary is
  // independent of startup, so tests that deliberately block a startup request
  // can still await the rendered page before their first assertion.
  readonly content: Promise<void>;
  readonly ready: Promise<void>;
}

export async function startPage(
  options: SetupPageOptions,
): Promise<StartedPage> {
  // testContext rotates its signal at teardown; async startup belongs to the
  // lifetime that initiated it, never the next test's context.
  const rootSignal = window._okou?.rootSignal;
  if (!rootSignal) {
    throw new Error("Platform lifecycle was not initialized");
  }
  const signal = AbortSignal.any([options.context.signal, rootSignal]);
  signal.throwIfAborted();
  const content = waitForFirstPageContent(signal);
  const startup = await setupPageAsync(options, signal, content.pageRendered);
  const ready = waitForPageStartup(startup.ready, content.ready, signal);
  // startPage deliberately returns while startup may still be blocked. Ordinary
  // setupPage callers await the same finite operation directly below.
  detach(ready, Reason.Entrance, "pending page startup");
  return { content: content.ready, ready };
}

async function waitForPageStartup(
  startup: Promise<void>,
  content: Promise<void>,
  signal: AbortSignal,
): Promise<void> {
  await Promise.all([startup, content]);
  signal.throwIfAborted();
}

export async function setupPage(options: SetupPageOptions): Promise<void> {
  const rootSignal = window._okou?.rootSignal;
  if (!rootSignal) {
    throw new Error("Platform lifecycle was not initialized");
  }
  const signal = AbortSignal.any([options.context.signal, rootSignal]);
  signal.throwIfAborted();
  const content = waitForFirstPageContent(signal);
  const startup = await setupPageAsync(options, signal, content.pageRendered);
  await waitForPageStartup(startup.ready, content.ready, signal);
}

// Helper to create a browser history mock that updates mockLocation.
function createPushStateMock(signal: AbortSignal, initialUrl: URL): void {
  interface HistoryEntry {
    readonly data: unknown;
    readonly url: URL;
  }

  const entries: HistoryEntry[] = [{ data: null, url: initialUrl }];
  let currentEntryIndex = 0;
  let currentUrl = initialUrl;
  // A replacement Router may inherit the previous test history spy on this instance.
  const replaceBrowserUrl = History.prototype.replaceState.bind(window.history);

  const resolveUrl = (url?: string | URL | null) => {
    return url === undefined || url === null
      ? currentUrl
      : new URL(url.toString(), currentUrl);
  };

  const updateLocation = (entry: HistoryEntry) => {
    currentUrl = entry.url;
    if (entry.url.origin === window.location.origin) {
      replaceBrowserUrl(entry.data, "", entry.url);
    } else {
      window.location.href = entry.url.toString();
    }
    setPathname(entry.url.pathname, signal);
    setSearch(entry.url.search, signal);
    setHash(entry.url.hash, signal);
  };

  updateLocation(entries[0]);

  const fn = vi
    .spyOn(window.history, "pushState")
    .mockImplementation(
      (data: unknown, _unused: string, url?: string | URL | null) => {
        const entry = { data, url: resolveUrl(url) };
        entries.splice(currentEntryIndex + 1);
        entries.push(entry);
        currentEntryIndex = entries.length - 1;
        updateLocation(entry);
      },
    );
  mockPushState(fn, signal);

  const replaceFn = vi
    .spyOn(window.history, "replaceState")
    .mockImplementation(
      (data: unknown, _unused: string, url?: string | URL | null) => {
        const entry = { data, url: resolveUrl(url) };
        if (currentEntryIndex === -1) {
          entries.push(entry);
          currentEntryIndex = 0;
        } else {
          entries[currentEntryIndex] = entry;
        }
        updateLocation(entry);
      },
    );
  mockReplaceState(replaceFn, signal);

  function moveHistory(delta: number): void {
    const nextIndex = currentEntryIndex + delta;
    if (nextIndex < 0 || nextIndex >= entries.length) {
      return;
    }
    currentEntryIndex = nextIndex;
    const entry = entries[currentEntryIndex];
    if (!entry) {
      return;
    }
    updateLocation(entry);
    const event = new PopStateEvent("popstate", { state: entry.data });
    Object.defineProperty(event, "hasUAVisualTransition", {
      value: delta < 0 && swipingBack,
    });
    window.dispatchEvent(event);
  }

  vi.spyOn(window.history, "back").mockImplementation(() => {
    moveHistory(-1);
  });
  vi.spyOn(window.history, "forward").mockImplementation(() => {
    moveHistory(1);
  });
}

let swipingBack = false;

/**
 * Go back the way an edge swipe does: the browser animates the page change
 * itself and reports it on the popstate event.
 */
export function swipeBack(): void {
  swipingBack = true;
  window.history.back();
  swipingBack = false;
}

/**
 * Fast input helper: selects all existing content then types the new value.
 * Uses `delay: null` to skip per-keystroke timeouts — same events, zero delay.
 * Use this instead of `user.clear() + user.type()`.
 */
export async function fill(element: Element, value: string): Promise<void> {
  const fastUser = userEvent.setup({ delay: null });
  const editableElement =
    element.getAttribute("contenteditable") === "true"
      ? element
      : (element.querySelector('[contenteditable="true"]') ?? element);
  await fastUser.click(editableElement);
  await fastUser.keyboard("{Control>}a{/Control}");
  if (value) {
    await fastUser.paste(value);
  } else {
    await fastUser.keyboard("{Backspace}");
  }
}

/**
 * Fire a click on `element` that works for both regular buttons and headless UI
 * triggers (Dropdown/Select/Popover open on `pointerdown`, not `click`).
 *
 * Roughly 3x faster than `userEvent.click(el)` in happy-dom because it skips
 * the full pointer-event simulation (pointermove, hover, focus tracking)
 * that userEvent runs. Dispatches `pointerdown` + `click` only.
 */
export function click(element: Element): void {
  fireEvent.pointerDown(element, { button: 0 });
  fireEvent.click(element);
}

/**
 * Keep a rendered element's CSS transition or animation pending until the
 * returned callback runs. happy-dom does not implement Web Animations, so Base
 * UI otherwise completes exits immediately instead of retaining visible content.
 */
export function holdElementAnimations(element: Element): () => void {
  let finish = () => {};
  const finished = new Promise<void>((resolve) => {
    finish = resolve;
  });
  Object.defineProperty(element, "getAnimations", {
    configurable: true,
    value: () => {
      return [{ finished }];
    },
  });
  return finish;
}

/**
 * ARIA roles with fast native selectors. Text-content roles derive names from a
 * subtree text walk, so `*ByRole(role)` from @testing-library pays for an
 * O(documentSize) ARIA tree traversal even without `{ name }`. Profiling
 * showed `screen.getAllByRole("button")` taking ~360ms on the /connectors
 * page with only 5 buttons rendered.
 */
type FastRole =
  | "button"
  | "combobox"
  | "link"
  | "listitem"
  | "menuitem"
  | "menuitemcheckbox"
  | "menuitemradio"
  | "radio"
  | "option"
  | "tab"
  | "cell"
  | "columnheader"
  | "rowheader"
  | "gridcell";

const ROLE_SELECTORS: Record<FastRole, string> = {
  button: 'button, [role="button"]',
  combobox: 'select, [role="combobox"]',
  link: 'a[href], [role="link"]',
  listitem: 'li, [role~="listitem"]',
  menuitem: '[role="menuitem"]',
  menuitemcheckbox: '[role="menuitemcheckbox"]',
  menuitemradio: '[role="menuitemradio"]',
  // Base UI's Radio puts the role on the visible element and renders a
  // separate 1x1 input for form submission, so the role selector alone is
  // the visible control.
  radio: '[role="radio"]',
  option: 'option, [role="option"]',
  tab: '[role="tab"]',
  cell: 'td, [role="cell"]',
  // Plain <th> inside <thead> has implicit role="columnheader"; a <th
  // scope="row"> is a rowheader, so exclude it here to match
  // @testing-library/dom's role disambiguation.
  columnheader: 'th:not([scope="row"]), [role="columnheader"]',
  rowheader: 'th[scope="row"], [role="rowheader"]',
  gridcell: '[role="gridcell"]',
};

/**
 * Element is hidden from the accessibility tree — used to match the default
 * `getAllByRole(role, { hidden: false })` behaviour from
 * `@testing-library/dom`, which excludes ancestors flagged with
 * `aria-hidden="true"`, the `hidden` attribute, or `inert`. Modal overlays
 * commonly leave background portals mounted with `aria-hidden`; matching
 * those would inflate counts vs. the original role queries.
 */
function isAccessibilityHidden(element: Element): boolean {
  return element.closest('[aria-hidden="true"], [hidden], [inert]') !== null;
}

// Testing Library documents this cache hook and uses it in its own role query,
// but its published declaration only includes the first parameter.
const isInaccessibleWithSubtree: (
  element: Element,
  options: { isSubtreeInaccessible: (element: Element) => boolean },
) => boolean = isInaccessible;

/**
 * Fast role lookup that returns the same elements as
 * `getAllByRole(role)` for text-content roles, without the ARIA tree walk
 * `@testing-library/dom` performs. Use this anywhere you'd otherwise call
 * `screen.getAllByRole("button").find(el => /label/.test(el.textContent))`
 * or `within(container).getAllByRole("link")`.
 *
 * The native tag is the primary lookup; the `[role="…"]` fallback covers
 * elements that override their role explicitly. Elements inside an
 * `aria-hidden`, `hidden`, or `inert` subtree are filtered out to match the
 * default `getAllByRole` visibility semantics.
 * List items retain Testing Library's full CSS accessibility filter and
 * first-explicit-role semantics while avoiding generic implicit-role matching.
 */
export function queryAllByRoleFast(
  role: FastRole,
  container: ParentNode = document.body,
): HTMLElement[] {
  const inaccessibleSubtrees = new WeakMap<Element, boolean>();
  function cachedIsSubtreeInaccessible(element: Element): boolean {
    const cached = inaccessibleSubtrees.get(element);
    if (cached !== undefined) {
      return cached;
    }
    const view = element.ownerDocument.defaultView;
    if (!view) {
      throw new Error("Accessibility queries require an owner window");
    }
    // Cache subtree exclusion only. A descendant may override inherited
    // visibility, which is still checked by isInaccessible for each candidate.
    const inaccessible =
      ("hidden" in element && element.hidden === true) ||
      element.getAttribute("aria-hidden") === "true" ||
      view.getComputedStyle(element).display === "none";
    inaccessibleSubtrees.set(element, inaccessible);
    return inaccessible;
  }
  return Array.from(
    container.querySelectorAll<HTMLElement>(ROLE_SELECTORS[role]),
  ).filter((el) => {
    if (role === "listitem") {
      const explicitRole = el.getAttribute("role");
      return (
        (explicitRole === null || explicitRole.split(" ")[0] === role) &&
        !isInaccessibleWithSubtree(el, {
          isSubtreeInaccessible: cachedIsSubtreeInaccessible,
        })
      );
    }
    return !isAccessibilityHidden(el);
  });
}
