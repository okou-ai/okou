import { match } from "path-to-regexp";
import type { BrowserClerk, UserResource } from "@clerk/shared/types";
import { command, computed, state, type Command } from "ccstate";
import {
  derivePlatformServiceOrigin,
  isOkouProductionHostname,
  type PlatformService,
} from "@okouai/core/platform-service-origin";
import { readClerkBrowserRuntime } from "../lib/clerk-runtime.ts";
import { clearSentryUser, setSentryUser } from "../lib/sentry.ts";
import {
  clearPostHogUser,
  setPostHogOrganization,
  setPostHogUser,
} from "../lib/posthog.ts";
import { resolvePlatformEnvironment } from "../lib/platform-host.ts";
import { BRAND_NAME, type BrandName } from "./branding.ts";
import {
  createDeferredPromise,
  type DeferredPromise,
  NEVER_RESOLVED_PROMISE,
  onRejection,
} from "./utils.ts";
import { ROUTES } from "./route-paths.ts";
import {
  integrationPath,
  isConnectorOAuthPath,
  isChatActionLocation,
} from "./integration-continuation.ts";
import {
  automationEventDestination,
  automationEventLocation,
} from "../lib/automation-event-location.ts";

const reload$ = state(0);
const clerkVersion$ = state(0);
const internalAuthenticatedSessionKey$ = state<string | null>(null);

/** Only failed reads should subscribe to subsequent Clerk resource updates. */
export const clerkResourceVersion$ = computed((get) => {
  return get(clerkVersion$);
});

/** Stable ownership across token and profile refreshes for the same session. */
export const authenticatedSessionKey$ = computed((get) => {
  return get(internalAuthenticatedSessionKey$);
});

export function authenticatedSessionKey(
  clerk: Pick<BrowserClerk, "user" | "organization" | "session">,
): string | null {
  return clerk.user && clerk.organization && clerk.session
    ? JSON.stringify([clerk.organization.id, clerk.user.id, clerk.session.id])
    : null;
}

const ONBOARDING_PATH = "/onboarding";
const PRODUCTION_AUTH_REDIRECT_ORIGIN_PATTERN =
  /^https:\/\/(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)*okou\.ai(?::\d+)?$/i;

type AllowedAuthRedirectOrigin = string | RegExp;

export interface AuthBrandContext {
  readonly brandName: BrandName;
  readonly homeUrl: string;
}

const HTTP_URL_PREFIX_REGEX = /^https?:\/\//i;
const LEGACY_HTTP_URL_REGEX = /^https?:\/\/([^/?#\s]+)([/?#][^\s]*)?$/i;
const LEGACY_HOST_WITH_OPTIONAL_PORT_REGEX =
  /^([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*)(?::(\d{1,5}))?$/i;
const MAX_URL_PORT = 65_535;

// Derive a sibling service origin from a public origin, keeping protocol and
// port: https://app.vm7.ai:8443 + "www" -> https://www.vm7.ai:8443. No
// environment fallback — a wrong-environment URL is silent and sticks, while
// an error here surfaces the actual bug.
function deriveServiceOrigin(
  currentOrigin: string,
  service: Extract<PlatformService, "www" | "app" | "api">,
): string {
  const currentUrl = new URL(currentOrigin);
  if (isOkouProductionHostname(currentUrl.hostname)) {
    currentUrl.hostname = `${service}.okou.ai`;
    return currentUrl.origin;
  }
  return derivePlatformServiceOrigin(currentOrigin, service);
}

function resolveAppOrigin(): string {
  const origin = location.origin;
  return !origin || origin === "null" ? "" : origin;
}

function resolveAuthOrigin(): string {
  return resolveAppOrigin();
}

function parseUrl(value: string): URL | null {
  const trimmed = value.trim();
  if (!HTTP_URL_PREFIX_REGEX.test(trimmed)) {
    return null;
  }

  if (typeof URL.canParse === "function") {
    return URL.canParse(trimmed) ? new URL(trimmed) : null;
  }

  const legacyMatch = LEGACY_HTTP_URL_REGEX.exec(trimmed);
  const host = legacyMatch?.[1];
  if (!host) {
    return null;
  }

  const hostMatch = LEGACY_HOST_WITH_OPTIONAL_PORT_REGEX.exec(host);
  const port = hostMatch?.[2];
  if (!hostMatch || (port && Number(port) > MAX_URL_PORT)) {
    return null;
  }

  return new URL(trimmed);
}

export function resolveAppUrl(): string {
  return resolveAppOrigin();
}

export function resolveAppAuthUrl(
  path: `/sign-${string}`,
  options: { redirectUrl?: string } = {},
): string {
  const appOrigin = resolveAuthOrigin();
  if (!appOrigin) {
    return path;
  }
  const url = new URL(path, appOrigin);
  if (options.redirectUrl) {
    url.searchParams.set("redirect_url", options.redirectUrl);
  }
  return url.toString();
}

function getAllowedAuthRedirectOrigins(): AllowedAuthRedirectOrigin[] {
  const self = resolveAppOrigin();
  if (!self) {
    return [];
  }
  const productionOrigins =
    resolvePlatformEnvironment() === "production"
      ? [PRODUCTION_AUTH_REDIRECT_ORIGIN_PATTERN]
      : [];
  return [
    ...new Set([
      self,
      deriveServiceOrigin(self, "www"),
      deriveServiceOrigin(self, "api"),
      ...productionOrigins,
    ]),
  ];
}

export function getAllowedAuthRedirectOriginsForCurrentPage(): AllowedAuthRedirectOrigin[] {
  return getAllowedAuthRedirectOrigins();
}

function isAllowedRedirectOrigin(
  redirectUrl: URL,
  allowedRedirectOrigins: readonly AllowedAuthRedirectOrigin[],
): boolean {
  return allowedRedirectOrigins.some((allowedOrigin) => {
    if (allowedOrigin instanceof RegExp) {
      return allowedOrigin.test(redirectUrl.origin);
    }
    const url = parseUrl(allowedOrigin);
    if (!url) {
      return false;
    }
    return url.origin === redirectUrl.origin;
  });
}

function readAllowedRedirectUrl(
  params: URLSearchParams,
  allowedRedirectOrigins: readonly AllowedAuthRedirectOrigin[],
): URL | null {
  const rawRedirectUrl = params.get("redirect_url");
  if (!rawRedirectUrl) {
    return null;
  }

  const redirectUrl = parseUrl(rawRedirectUrl);
  if (!redirectUrl || redirectUrl.username || redirectUrl.password) {
    return null;
  }
  return isAllowedRedirectOrigin(redirectUrl, allowedRedirectOrigins)
    ? redirectUrl
    : null;
}

function readAuthRedirectParams(
  authSearch: string,
  authHash: string,
): URLSearchParams {
  const searchParams = new URLSearchParams(authSearch);
  if (searchParams.has("redirect_url")) {
    return searchParams;
  }

  const hashQueryIndex = authHash.indexOf("?");
  if (hashQueryIndex === -1) {
    return searchParams;
  }

  const hashParams = new URLSearchParams(authHash.slice(hashQueryIndex + 1));
  const hashRedirectUrl = hashParams.get("redirect_url");
  if (hashRedirectUrl) {
    searchParams.set("redirect_url", hashRedirectUrl);
  }
  return searchParams;
}

/** Only plain prefill, developer onboarding and OAuth links can reuse an active session. */
export function readActiveSessionContinuation(entry: URL): URL | null {
  const { search: authSearch, hash: authHash } = entry;
  const hashQueryIndex = authHash.indexOf("?");
  const hashPath = authHash.slice(
    0,
    hashQueryIndex === -1 ? undefined : hashQueryIndex,
  );
  if (hashPath && hashPath !== "#" && hashPath !== "#/") {
    return null;
  }
  const params = readAuthRedirectParams(authSearch, authHash);
  const hashParams = new URLSearchParams(
    hashQueryIndex === -1 ? "" : authHash.slice(hashQueryIndex + 1),
  );
  // Auth tickets, account selection, factor steps and other explicit intents
  // belong to Clerk's form, even when a session already exists.
  if (
    [...params.keys(), ...hashParams.keys()].some((key) => {
      return (
        (key.startsWith("__clerk_") && key !== "__clerk_db_jwt") ||
        key === "prompt"
      );
    })
  ) {
    return null;
  }
  const url = readAllowedRedirectUrl(params, [entry.origin]);
  if (!url) {
    return null;
  }
  const flow = url.searchParams.get("flow");
  if (
    url.pathname === ROUTES.onboarding &&
    (url.searchParams.has("prefill") ||
      flow === "developer" ||
      flow === "builder")
  ) {
    return url;
  }
  if (url.pathname !== ROUTES.oauthConsent) {
    return null;
  }
  if (
    ["max_age", "login_hint", "id_token_hint"].some((key) => {
      return url.searchParams.has(key);
    }) ||
    url.searchParams.getAll("prompt").some((prompt) => {
      return prompt.split(/\s+/).some((value) => {
        return value !== "consent";
      });
    })
  ) {
    return null;
  }
  return url;
}

export function resolveAuthBrandContext(): AuthBrandContext {
  return { brandName: BRAND_NAME, homeUrl: "/" };
}

export function buildSignupRedirectUrl(
  signUpSearch: string,
  signUpHash = "",
): string {
  const appUrl = resolveAppUrl();
  const params = readAuthRedirectParams(signUpSearch, signUpHash);
  const redirectUrl = readAllowedRedirectUrl(
    params,
    getAllowedAuthRedirectOriginsForCurrentPage(),
  );
  if (redirectUrl) {
    return redirectUrl.toString();
  }

  return new URL(ONBOARDING_PATH, appUrl).toString();
}

export function buildSignInRedirectUrl(
  signInSearch: string,
  signInHash = "",
): string {
  const params = readAuthRedirectParams(signInSearch, signInHash);
  const redirectUrl = readAllowedRedirectUrl(
    params,
    getAllowedAuthRedirectOriginsForCurrentPage(),
  );

  return redirectUrl?.toString() ?? resolveAppUrl();
}

export function buildAuthModeSwitchUrl(
  authSearch: string,
  authHash = "",
): string {
  const redirectUrl = readAllowedRedirectUrl(
    readAuthRedirectParams(authSearch, authHash),
    getAllowedAuthRedirectOriginsForCurrentPage(),
  );
  const searchParams = new URLSearchParams(authSearch);
  if (searchParams.has("redirect_url")) {
    if (redirectUrl) {
      searchParams.set("redirect_url", redirectUrl.toString());
    } else {
      searchParams.delete("redirect_url");
    }
  }

  const hashQueryIndex = authHash.indexOf("?");
  let hash = authHash;
  if (hashQueryIndex !== -1) {
    const hashParams = new URLSearchParams(authHash.slice(hashQueryIndex + 1));
    if (hashParams.has("redirect_url")) {
      if (redirectUrl) {
        hashParams.set("redirect_url", redirectUrl.toString());
      } else {
        hashParams.delete("redirect_url");
      }
      const hashPath = authHash.slice(0, hashQueryIndex);
      const hashSearch = hashParams.toString();
      hash = hashSearch ? `${hashPath}?${hashSearch}` : hashPath;
    }
  }

  const search = searchParams.toString();
  return `/sign-in${search ? `?${search}` : ""}${hash}`;
}

const clerkRuntime$ = computed(() => {
  return readClerkBrowserRuntime();
});

/** Loaded Clerk instance for consumers that need authentication state. */
export const clerk$ = computed(async (get) => {
  const runtime = await get(clerkRuntime$);
  await runtime.loaded;

  return runtime.clerk;
});

/** Pin a request to the session that was active before an asynchronous token read. */
export const authenticatedSessionGuard$ = computed(async (get) => {
  const identity = get(authenticatedSessionKey$);
  const clerk = await get(clerk$);
  return () => {
    if (!identity || authenticatedSessionKey(clerk) !== identity) {
      throw new DOMException("Authenticated session changed", "AbortError");
    }
  };
});

const internalClerkUser$ = state<Promise<UserResource | null>>(
  NEVER_RESOLVED_PROMISE,
);

/**
 * The settled Clerk user: `null` when signed out, never the transitive
 * `undefined`.
 *
 * Clerk publishes `session`, `user` and `organization` as `undefined` while
 * `setActive()` navigates and emits the real values only once that navigation
 * resolves. A direct `clerk.user` read inside that window reports a signed-out
 * user, so every transition swaps in a fresh promise that settles with the
 * value Clerk publishes next.
 */
export const clerkUser$ = computed((get): Promise<UserResource | null> => {
  return get(internalClerkUser$);
});

/**
 * Owns the Clerk listener behind {@link clerkUser$}. `bootstrap$` starts it in
 * its synchronous prologue, before the daemons and route setups that read the
 * signal; without an owner `clerkUser$` never settles.
 */
export const setupClerkUser$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    // Claim the signal before the first await. Daemons and route setups started
    // in the same synchronous pass then read a promise this command resolves,
    // instead of the module sentinel that nothing settles.
    const initialPending = createDeferredPromise<UserResource | null>(signal);
    let pending: DeferredPromise<UserResource | null> | null = initialPending;
    set(internalClerkUser$, initialPending.promise);

    // eslint-disable-next-line ccstate/no-on-rejection -- 存量 2026/10/21: propagate initialization failure to the initial-user deferred.
    const clerk = await onRejection(get(clerk$), (error) => {
      signal.throwIfAborted();
      pending = null;
      if (!initialPending.settled()) {
        initialPending.reject(error);
      }
    });
    signal.throwIfAborted();

    let publishedUserId: string | null | undefined;

    // Token, profile and session refreshes all emit here, often with a fresh
    // `UserResource` for the same account. Compare the account instead of the
    // object so they do not republish and re-run every consumer of
    // `clerkUser$`; `clerkVersion$` already covers mutable Clerk state.
    const publish = (): void => {
      const user = clerk.user;
      if (user === undefined) {
        if (pending) {
          return;
        }
        pending = createDeferredPromise<UserResource | null>(signal);
        set(internalClerkUser$, pending.promise);
        return;
      }
      publishedUserId = user?.id ?? null;
      if (pending) {
        const deferred = pending;
        pending = null;
        deferred.resolve(user);
        return;
      }
      set(internalClerkUser$, Promise.resolve(user));
    };

    const unsubscribe = clerk.addListener(() => {
      if (
        clerk.user !== undefined &&
        (clerk.user?.id ?? null) === publishedUserId &&
        !pending
      ) {
        return;
      }
      publish();
    });
    signal.addEventListener("abort", unsubscribe, { once: true });
    // Close the race between the current value and listener registration
    // instead of relying on Clerk's emit-on-subscribe behavior.
    publish();
  },
);

/** Load Clerk's optional hosted UI for auth pages and account switching. */
export const ensureClerkUiLoaded$ = command(
  async ({ get }, signal: AbortSignal) => {
    const runtime = await get(clerkRuntime$);
    signal.throwIfAborted();
    const ui = await runtime.ensureUiLoaded();
    signal.throwIfAborted();
    return ui;
  },
);

export type SessionChange = "initial" | "renewed" | "replaced";
const publishSession$ = command(
  (
    { get, set },
    key: string | null,
    onSessionChanged$: Command<void, [SessionChange]>,
    change: SessionChange,
  ) => {
    const previous = get(internalAuthenticatedSessionKey$);
    if (previous !== key) {
      set(internalAuthenticatedSessionKey$, key);
      set(onSessionChanged$, change);
    }
  },
);

/**
 * Command to setup Clerk authentication listeners.
 * The runtime starts during bootstrap; this command waits for it and installs
 * authentication state listeners.
 */
export const setupClerk$ = command(
  async (
    { set, get },
    onSessionChanged$: Command<void, [SessionChange]>,
    signal: AbortSignal,
  ) => {
    const clerk = await get(clerk$);
    signal.throwIfAborted();

    set(
      publishSession$,
      authenticatedSessionKey(clerk),
      onSessionChanged$,
      "initial",
    );

    // Set initial Sentry user context
    if (clerk.user) {
      setSentryUser(clerk.user.id);
      setPostHogUser({
        id: clerk.user.id,
        email: clerk.user.primaryEmailAddress?.emailAddress,
        name: clerk.user.fullName ?? undefined,
      });
    }
    setPostHogOrganization(clerk.organization?.id);

    // Track the user ID so we only trigger a reload on actual auth state
    // changes (sign-in / sign-out), not on token refreshes which fire the
    // Clerk listener but don't change the user.
    const initialOrg = clerk.organization?.id;
    const initialUser = clerk.user?.id;
    let prevUserId = clerk.user?.id ?? null;
    const unsubscribe = clerk.addListener(() => {
      // Transitive undefined resources do not replace a still-owned session.
      // Request guards read Clerk directly and reject during that transition.
      if (
        clerk.user === null ||
        clerk.organization === null ||
        clerk.session === null ||
        (clerk.user !== undefined &&
          clerk.organization !== undefined &&
          clerk.session !== undefined)
      ) {
        const key = authenticatedSessionKey(clerk);
        const sameMember =
          key &&
          clerk.organization?.id === initialOrg &&
          clerk.user?.id === initialUser;
        set(
          publishSession$,
          key,
          onSessionChanged$,
          sameMember ? "renewed" : "replaced",
        );
      }
      if (clerk.user === undefined) {
        // Clerk's transitive state while `setActive()` navigates: the identity
        // is unknown, not signed out, and the next emit carries the real value.
        return;
      }
      // Update Sentry user context on auth state change
      if (clerk.user) {
        setSentryUser(clerk.user.id);
        setPostHogUser({
          id: clerk.user.id,
          email: clerk.user.primaryEmailAddress?.emailAddress,
          name: clerk.user.fullName ?? undefined,
        });
        setPostHogOrganization(clerk.organization?.id);
      } else {
        clearSentryUser();
        clearPostHogUser();
      }
      // Bump on every clerk event so signals tracking mutable clerk state
      // (e.g. current org's imageUrl after reload()) re-compute and their
      // subscribers re-render.
      set(clerkVersion$, (x) => {
        return x + 1;
      });
      const currentUserId = clerk.user?.id ?? null;
      if (currentUserId !== prevUserId) {
        prevUserId = currentUserId;
        set(reload$, (x) => {
          return x + 1;
        });
      }
    });
    signal.addEventListener("abort", unsubscribe);
  },
);

function createdOrgOnboardingLocation(): string {
  if (!location.pathname.startsWith("/sign-")) {
    return ONBOARDING_PATH;
  }
  const params = readAuthRedirectParams(location.search, location.hash);
  const destination = readAllowedRedirectUrl(params, [location.origin]);
  return destination?.pathname === ROUTES.onboarding &&
    destination.searchParams.has("prefill")
    ? destination.href
    : ONBOARDING_PATH;
}

const createdOrgToOnboard$ = state<string | null>(null);

export const prepareCreatedOrgOnboarding$ = command(
  ({ set }, orgId: string) => {
    set(createdOrgToOnboard$, orgId);
  },
);

// A switch initiated from a review can retry the current document. This is
// a one-time match, never a return URL supplied to the router or Clerk.
const workspaceRetry$ = state<{
  orgId: string;
  userId: string;
  sessionId: string;
  href: string;
} | null>(null);

export const switchWorkspaceAndRetry$ = command(
  async ({ get, set }, orgId: string, signal: AbortSignal) => {
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    if (!clerk.session || !clerk.user) {
      return;
    }
    const retry = {
      orgId,
      userId: clerk.user.id,
      sessionId: clerk.session.id,
      href: location.href,
    };
    set(workspaceRetry$, retry);
    const clear = () => {
      if (get(workspaceRetry$) === retry) {
        set(workspaceRetry$, null);
      }
    };
    signal.addEventListener("abort", clear, { once: true });
    // An accepted switch transfers the retry to the Clerk listener, which
    // can run either before or after setActive returns.
    let activated = false;
    const activate = async () => {
      await clerk.setActive({ organization: orgId });
      signal.throwIfAborted();
      activated = true;
    };
    await activate().finally(() => {
      if (!activated) {
        signal.removeEventListener("abort", clear);
        clear();
      }
    });
  },
);

const consumeWorkspaceRetry$ = command(({ get, set }, clerk: BrowserClerk) => {
  const retry = get(workspaceRetry$);
  if (!retry) {
    return false;
  }
  set(workspaceRetry$, null);
  return (
    retry.orgId === clerk.organization?.id &&
    retry.userId === clerk.user?.id &&
    retry.sessionId === clerk.session?.id &&
    retry.href === location.href
  );
});

function workspaceSwitchLocation(
  orgId: string,
  needsOnboarding: boolean,
): string {
  if (needsOnboarding) {
    return createdOrgOnboardingLocation();
  }
  const automation = automationEventDestination(
    location.pathname,
    location.search,
  );
  return automation?.workspaceId === orgId
    ? automationEventLocation(automation)
    : "/";
}

const sharedResource = match(
  [ROUTES.sharedArtifact, ROUTES.legacySharedArtifact, ROUTES.sharedThread],
  { decode: false },
);

/**
 * Rebootstrap the page when the active workspace member changes.
 */
export const watchOrgSwitch$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const clerk = await get(clerk$);
    signal.throwIfAborted();

    let prevOrgId = clerk.organization?.id;
    let prevUserId = prevOrgId ? clerk.user?.id : undefined;
    setPostHogOrganization(prevOrgId);

    const unsubscribe = clerk.addListener(() => {
      if (clerk.user === null || clerk.session === null) {
        prevOrgId = undefined;
        return;
      }
      const newOrgId = clerk.organization?.id;
      const userId = clerk.user?.id;
      // Clerk can clear these resources during a token refresh or setActive().
      // Only a settled member change needs a fresh document.
      if (
        !newOrgId ||
        !userId ||
        (newOrgId === prevOrgId && userId === prevUserId)
      ) {
        return;
      }
      const needsOnboarding = get(createdOrgToOnboard$) === newOrgId;
      if (needsOnboarding) {
        set(createdOrgToOnboard$, null);
      }
      const workspaceChanged =
        prevOrgId !== undefined && prevOrgId !== newOrgId;
      const hadMember = prevUserId !== undefined;
      prevOrgId = newOrgId;
      prevUserId = userId;
      setPostHogOrganization(newOrgId);
      // Switching back to the initiating account can also change workspaces.
      // The OAuth page rechecks this tab's attempt under the new member.
      const retry =
        set(consumeWorkspaceRetry$, clerk) || canRetryOnWorkspaceChange();
      // The access page owns both Clerk's modal return and setActive navigation.
      // A reload here would race the return and lose the one-use resume marker.
      if (!needsOnboarding && location.pathname === ROUTES.hostedSiteAccess) {
        return;
      }
      if (
        !needsOnboarding &&
        (!workspaceChanged || retry || sharedResource(location.pathname))
      ) {
        // Keep shared links as well as same-workspace changes and explicit retries.
        // Reload so the replacement member starts with a clean in-memory state
        // and database connection.
        if (hadMember) {
          location.reload();
        }
        return;
      }

      if (!signal.aborted) {
        location.href = workspaceSwitchLocation(newOrgId, needsOnboarding);
      }
    });
    signal.addEventListener("abort", unsubscribe);
  },
);

export const user$ = computed(async (get) => {
  get(reload$);
  return (await get(clerkUser$)) ?? undefined;
});

/** Passive readers can remain mounted while the active workspace disappears. */
export const currentWorkspaceIdentity$ = computed(async (get) => {
  // Clerk can replace the active workspace without republishing clerkUser$.
  const sessionKey = get(authenticatedSessionKey$);
  const user = await get(clerkUser$);
  const clerk = await get(clerk$);
  if (!user || !clerk.organization) {
    return null;
  }
  if (sessionKey && sessionKey !== authenticatedSessionKey(clerk)) {
    throw new DOMException("Authenticated session changed", "AbortError");
  }
  return {
    userId: user.id,
    orgId: clerk.organization.id,
    email: user.primaryEmailAddress?.emailAddress,
  };
});

export const authenticatedIdentity$ = computed(async (get) => {
  const identity = await get(currentWorkspaceIdentity$);
  if (!identity) {
    throw new Error("Authenticated user and organization are required");
  }
  return identity;
});

/**
 * Stable cache ownership for authenticated pages.
 *
 * Route setup guarantees both values before page data is loaded. Keeping this
 * invariant here prevents cache-backed data sources from independently
 * treating a missing Clerk value as an empty cache or a remote-only mode.
 */
export const currentUserInfo$ = computed(async (get) => {
  get(clerkVersion$);
  const settled = await get(clerkUser$);
  if (!settled) {
    return undefined;
  }
  // `clerkUser$` only republishes when the account changes, so read the live
  // resource for field values: `clerkVersion$` drives the refresh when Clerk
  // replaces the same account's profile.
  const clerk = await get(clerk$);
  const user = clerk.user ?? settled;
  return {
    id: user.id,
    fullName: user.fullName,
    firstName: user.firstName,
    imageUrl: user.imageUrl,
    primaryEmailAddress: user.primaryEmailAddress
      ? {
          emailAddress: user.primaryEmailAddress.emailAddress,
        }
      : null,
  };
});

/**
 * Snapshot of the Clerk active organization, re-emitted on every clerk
 * event (via clerkVersion$). Read this instead of `clerk.organization.*`
 * directly when you want the UI to react to in-place mutations such as
 * `clerk.organization.reload()` after a logo or name update.
 */
export const currentOrgInfo$ = computed(async (get) => {
  get(clerkVersion$);
  const clerk = await get(clerk$);
  const org = clerk.organization;
  if (!org) {
    return null;
  }
  return {
    id: org.id,
    name: org.name,
    imageUrl: org.imageUrl,
    hasImage: org.hasImage,
  };
});

/**
 * Determines whether the current user needs to select an organization
 * before entering the platform.
 *
 * Returns true when ALL of:
 * - No active organization is set in the Clerk session
 * - AND at least one of:
 *   - User belongs to more than 1 organization
 *   - User has pending organization invitations
 *
 */
export const needsOrgSelection$ = computed(async (get) => {
  get(reload$);
  const clerk = await get(clerk$);
  const user = clerk.user;
  if (!user) {
    return false;
  }

  // If an active organization is already set, no selection needed
  if (clerk.organization) {
    return false;
  }

  // No active organization — user must select or create one
  return true;
});

function canRetryOnWorkspaceChange() {
  return (
    isChatActionLocation(location) ||
    isConnectorOAuthPath(integrationPath(location.pathname))
  );
}
