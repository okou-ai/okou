import { isClerkAPIResponseError } from "@clerk/shared/error";
import type {
  BrowserClerk,
  SignedInSessionResource,
} from "@clerk/shared/types";
import { computed } from "ccstate";
import { i18n } from "../i18n/index.ts";
import { authenticatedSessionKey } from "./auth.ts";
import { rootVersion$ } from "./root-signal.ts";
import { createDeferredPromise } from "./utils.ts";

type SettledClerkSession = SignedInSessionResource | null;

interface TokenOptions {
  readonly session?: SignedInSessionResource;
  readonly organizationId?: string;
  readonly skipCache?: true;
  readonly refreshOwner?: string;
}

/** Share a forced refresh across the app and workspace-pinned chat clients. */
export const sessionTokenReader$ = computed((get) => {
  get(rootVersion$);
  return createSessionTokenReader();
});

function createSessionTokenReader() {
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

    const lifecycle = window._okou;
    if (!lifecycle) {
      throw new Error("Platform lifecycle was not initialized");
    }
    // A workspace switch can retain the same Clerk session ID. Check the
    // pinned member both when joining a refresh and before retiring a tab.
    const organizationId =
      tokenOptions.organizationId ?? clerk.organization?.id;
    const validateOwner = () => {
      if (
        clerk.session?.id !== session.id ||
        clerk.user?.id !== session.user.id ||
        clerk.organization?.id !== organizationId ||
        (owner && authenticatedSessionKey(clerk) !== owner)
      ) {
        throw new DOMException("Authenticated session changed", "AbortError");
      }
    };
    if (owner) {
      validateOwner();
    }
    const request = owner
      ? (pending.get(owner) ??
        session.getToken({ ...tokenOptions, skipCache: true }))
      : session.getToken(options ? tokenOptions : undefined);
    if (owner) {
      pending.set(owner, request);
    }
    const guarded = lifecycle.guardClerkSession(request, (error) => {
      signal?.throwIfAborted();
      if (!isMissingSession(error)) {
        return null;
      }
      validateOwner();
      return missingSessionDetails(session);
    });
    const token = await guarded.finally(() => {
      if (owner && pending.get(owner) === request) {
        pending.delete(owner);
      }
    });
    signal?.throwIfAborted();
    return token;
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

function missingSessionDetails(session: SignedInSessionResource) {
  return {
    userId: session.user.id,
    orgId: session.lastActiveOrganizationId,
    prompt: {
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
  };
}
