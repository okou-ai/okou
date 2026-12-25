import { isClerkAPIResponseError } from "@clerk/shared/error";
import type {
  BrowserClerk,
  SignedInSessionResource,
} from "@clerk/shared/types";
import { i18n } from "../i18n/index.ts";
import { createDeferredPromise } from "./utils.ts";

type SettledClerkSession = SignedInSessionResource | null;

interface TokenOptions {
  readonly session?: SignedInSessionResource;
  readonly organizationId?: string;
  readonly skipCache?: true;
  readonly refreshOwner?: string;
}

/** A provider shares only forced refreshes for the same authenticated member. */
export function createSessionTokenReader() {
  const pending = new Map<string, Promise<string | null>>();
  return async (
    clerk: BrowserClerk,
    signal?: AbortSignal,
    options?: TokenOptions,
  ) => {
    signal?.throwIfAborted();
    const {
      session: pinned,
      refreshOwner: owner,
      ...tokenOptions
    } = options ?? {};
    const session =
      pinned ??
      (signal ? await waitForClerkSession(clerk, signal) : clerk.session);
    signal?.throwIfAborted();
    if (!session) {
      return null;
    }

    const request = owner
      ? (pending.get(owner) ??
        session.getToken({ ...tokenOptions, skipCache: true }))
      : session.getToken(options ? tokenOptions : undefined);
    if (owner) {
      pending.set(owner, request);
    }
    const [result] = await Promise.allSettled([request]);
    if (owner && pending.get(owner) === request) {
      pending.delete(owner);
    }
    signal?.throwIfAborted();
    if (result.status === "fulfilled") {
      return result.value;
    }
    if (isMissingSession(result.reason)) {
      await recoverMissingSession(clerk, session);
    }
    // When refresh fails for another reason, callers keep their original 401.
    if (owner) {
      return null;
    }
    throw result.reason;
  };
}

/** One-off reads have no shared refresh owner. */
export function readClerkToken(
  clerk: BrowserClerk,
  signal: AbortSignal,
  options?: { readonly skipCache?: true },
): Promise<string | null> {
  return createSessionTokenReader()(clerk, signal, options);
}

export function waitForClerkSession(
  clerk: BrowserClerk,
  signal: AbortSignal,
): Promise<SettledClerkSession> {
  signal.throwIfAborted();

  if (clerk.session !== undefined) {
    return Promise.resolve(clerk.session);
  }

  const deferred = createDeferredPromise<SettledClerkSession>(signal);
  const resolveIfSettled = (session: BrowserClerk["session"]): void => {
    if (session === undefined) {
      return;
    }
    signal.removeEventListener("abort", unsubscribe);
    unsubscribe();
    deferred.resolve(session);
  };
  const unsubscribe = clerk.addListener(
    ({ session }) => {
      resolveIfSettled(session);
    },
    { skipInitialEmit: true },
  );
  signal.addEventListener("abort", unsubscribe, { once: true });

  // Close the race between the initial read and listener registration.
  resolveIfSettled(clerk.session);

  return deferred.promise;
}

function isMissingSession(error: unknown): boolean {
  return (
    error instanceof Error &&
    isClerkAPIResponseError(error) &&
    error.status === 404 &&
    error.errors.some((detail) => {
      return (
        detail.code === "session_not_found" ||
        (detail.code === "resource_not_found" &&
          /no session was found|session not found/iu.test(
            [detail.message, detail.longMessage, error.message].join(" "),
          ))
      );
    })
  );
}

async function recoverMissingSession(
  clerk: BrowserClerk,
  session: SignedInSessionResource,
): Promise<never> {
  // Never interrupt a new session for a late rejection from the previous one.
  if (clerk.session?.id === session.id) {
    await window._okou?.recoverClerkSession(
      session.user.id,
      session.lastActiveOrganizationId,
      {
        title: i18n.t(($) => {
          return $.global.sessionChanged.title;
        }),
        description: i18n.t(($) => {
          return $.global.sessionChanged.description;
        }),
        refresh: i18n.t(($) => {
          return $.global.sessionChanged.refresh;
        }),
      },
    );
  }
  throw new DOMException("Session no longer available", "AbortError");
}
