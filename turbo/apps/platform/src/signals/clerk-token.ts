import { createDeferredPromise } from "./utils.ts";

interface ClerkTokenSession {
  getToken(options?: { readonly skipCache?: boolean }): Promise<string | null>;
}

interface ClerkTokenResources {
  readonly session?: ClerkTokenSession | null;
}

interface ClerkTokenSource {
  readonly session: ClerkTokenSession | null | undefined;
  addListener(
    listener: (resources: ClerkTokenResources) => void,
    options?: { readonly skipInitialEmit?: boolean },
  ): () => void;
}

type SettledClerkSession = Exclude<ClerkTokenSource["session"], undefined>;

/** Coalesce forced refreshes for one provider and active Clerk identity. */
export function createSessionTokenRefresh() {
  const pending = new Map<string, Promise<string | null>>();
  return async (owner: string, refresh: () => Promise<string | null>) => {
    const request = pending.get(owner) ?? refresh();
    pending.set(owner, request);
    const [result] = await Promise.allSettled([request]);
    if (pending.get(owner) === request) {
      pending.delete(owner);
    }
    // If Clerk is unavailable, every caller keeps its original 401.
    return result.status === "fulfilled" ? result.value : null;
  };
}

export function waitForClerkSession(
  clerk: ClerkTokenSource,
  signal: AbortSignal,
): Promise<SettledClerkSession> {
  signal.throwIfAborted();

  if (clerk.session !== undefined) {
    return Promise.resolve(clerk.session);
  }

  const deferred = createDeferredPromise<SettledClerkSession>(signal);
  const resolveIfSettled = (session: ClerkTokenSource["session"]): void => {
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

export async function readClerkToken(
  clerk: ClerkTokenSource,
  signal?: AbortSignal,
  options: { readonly skipCache?: true } = {},
): Promise<string | null> {
  if (!signal) {
    const session = clerk.session;
    if (!session) {
      return null;
    }
    return await session.getToken(
      options.skipCache ? { skipCache: true } : undefined,
    );
  }

  const session = await waitForClerkSession(clerk, signal);
  signal.throwIfAborted();
  if (session === null) {
    return null;
  }
  const token = await session.getToken(
    options.skipCache ? { skipCache: true } : undefined,
  );
  signal.throwIfAborted();
  return token;
}
