import { command, state } from "ccstate";
import { clerk$, ensureClerkUiLoaded$ } from "./auth.ts";
import { waitForToken } from "./utils.ts";
import { now } from "../lib/time.ts";

type Prompt = () => Promise<void>;
const presenter$ = state<{ prompt: Prompt } | null>(null);
const pending$ = state<{ sessionId: string; result: Promise<void> } | null>(
  null,
);

export const registerReverification$ = command(
  ({ set }, prompt: Prompt | null) => {
    set(presenter$, prompt ? { prompt } : null);
  },
);

// Verification is a preflight only. Never hand an application mutation to
// Clerk's retry handler, especially when several grants share one prompt.
export const reverify$ = command(async ({ get, set }, signal: AbortSignal) => {
  signal.throwIfAborted();
  const clerk = await get(clerk$);
  signal.throwIfAborted();
  const session = clerk.session;
  const orgId = clerk.organization?.id;
  if (!session) {
    throw new Error("Sign in to verify your identity");
  }
  const assertActive = () => {
    signal.throwIfAborted();
    if (clerk.session?.id !== session.id || clerk.organization?.id !== orgId) {
      throw new DOMException("Session changed", "AbortError");
    }
  };
  assertActive();
  if (session.checkAuthorization({ reverification: "strict" })) {
    return;
  }
  await set(ensureClerkUiLoaded$, signal);
  assertActive();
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
    };
    const result = show();
    pending = { sessionId: session.id, result };
    set(pending$, pending);
  }
  await waitForToken(pending.result, signal);
  assertActive();
});

const hours = Object.freeze({ "1h": 1, "2h": 2, "24h": 24, "7d": 168 });
export function expandsAccess(
  previous: { action: string; expiresAt: string | null } | undefined,
  duration: keyof typeof hours | "always" = "always",
) {
  if (previous?.action !== "allow") {
    return true;
  }
  if (previous.expiresAt === null) {
    return false;
  }
  return (
    duration === "always" ||
    Date.parse(previous.expiresAt) < now() + hours[duration] * 3_600_000
  );
}
