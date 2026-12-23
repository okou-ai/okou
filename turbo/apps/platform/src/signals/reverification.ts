import { orgContract } from "@okouai/api-contracts/client/org-routes";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { readClerkToken } from "./clerk-token.ts";
import { command, computed, state } from "ccstate";
import { clerk$, ensureClerkUiLoaded$ } from "./auth.ts";

/** Resolves `false` when the user dismisses verification. */
type Prompt = () => Promise<boolean>;
const presenter$ = state<{ prompt: Prompt } | null>(null);
const pending$ = state<{ sessionId: string; result: Promise<boolean> } | null>(
  null,
);

/** Covers the shared Clerk prompt only, excluding policy checks and token refresh. */
export const reverificationPending$ = computed((get) => {
  return get(pending$) !== null;
});

type HostRef = (node: HTMLSpanElement | null) => void | (() => void);
// Clerk keeps its callback stable for the lifetime of its presenter. Retain
// only the committed ref, scoped to this store, until React detaches it.
export const reverificationHostRefs$ = computed(() => {
  return new WeakMap<object, HostRef>();
});

export const registerReverification$ = command(
  ({ set }, prompt: Prompt | null) => {
    set(presenter$, prompt ? { prompt } : null);
  },
);

const policyEnabled$ = state(false);

/**
 * Whether the last policy read found verification enabled for the workspace.
 * A click reads it synchronously to decide whether a window it would open
 * might end up covering the prompt; the next policy read corrects it.
 */
export const reverificationExpected$ = computed((get) => {
  return get(policyEnabled$);
});

// Verification is a preflight only. Never hand an application mutation to
// Clerk's retry handler, especially when several grants share one prompt.
// Resolves `false` when the user dismisses verification; callers then stop
// without running the protected operation.
export const reverify$ = command(({ set }, signal: AbortSignal) => {
  return set(reverifyWithPrompt$, null, signal);
});

/** Runs `beforePrompt` only when the prompt is about to be shown. */
export const reverifyWithPrompt$ = command(
  async (
    { get, set },
    beforePrompt: (() => void) | null,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    const session = clerk.session;
    const orgId = clerk.organization?.id;
    if (!session) {
      throw new Error("Sign in to verify your identity");
    }
    const assertSameSession = () => {
      if (
        clerk.session?.id !== session.id ||
        clerk.organization?.id !== orgId
      ) {
        throw new DOMException("Session changed", "AbortError");
      }
    };
    // Clerk's in-memory factor age can be stale in a long-lived tab. Use
    // the API's policy decision for this request, including direct consent links.
    const policy = await accept(
      get(apiClient$)(orgContract).reverification({ fetchOptions: { signal } }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    assertSameSession();
    set(policyEnabled$, policy.body.enabled);
    if (!policy.body.required) {
      return true;
    }
    beforePrompt?.();
    await set(ensureClerkUiLoaded$, signal);
    signal.throwIfAborted();
    assertSameSession();
    let pending = get(pending$);
    if (!pending || pending.sessionId !== session.id) {
      const presenter = get(presenter$);
      if (!presenter) {
        throw new Error("Clerk verification is unavailable");
      }
      const show = async () => {
        const [outcome] = await Promise.allSettled([presenter.prompt()]);
        if (get(pending$)?.sessionId === session.id) {
          set(pending$, null);
        }
        if (outcome.status === "rejected") {
          throw outcome.reason;
        }
        return outcome.value;
      };
      const result = show();
      pending = { sessionId: session.id, result };
      set(pending$, pending);
    }
    const verified = await pending.result;
    signal.throwIfAborted();
    assertSameSession();
    if (!verified) {
      return false;
    }
    if (!(await readClerkToken(clerk, signal, { skipCache: true }))) {
      throw new Error("Session unavailable after verification");
    }
    signal.throwIfAborted();
    assertSameSession();
    return true;
  },
);
