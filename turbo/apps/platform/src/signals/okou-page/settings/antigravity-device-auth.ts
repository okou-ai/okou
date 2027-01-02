import { antigravityDeviceAuthContract } from "@okouai/api-contracts/client/antigravity-device-auth";
import { ANTIGRAVITY_DEVICE_AUTH_ERROR_CODES } from "@okouai/api-contracts/validators/antigravity-device-auth";
import { toast } from "@okouai/ui/components/ui/sonner";
import { command, computed, state } from "ccstate";

import { i18n } from "../../../i18n/index.ts";
import { accept } from "../../../lib/accept.ts";
import { checkGeminiCallback } from "../../../lib/gemini-callback.ts";
import { now } from "../../../lib/time.ts";
import { apiClient$ } from "../../api-client.ts";
import { reloadThirdPartySubscriptions$ } from "../../external/third-party-subscriptions.ts";
import { cancelPersonalSignIn$ } from "../personal-accounts.ts";

interface SignInDialog {
  readonly mode: "connect" | "reconnect";
  readonly modelProviderId: string | null;
}

interface SignInSession {
  readonly sessionToken: string;
  readonly browserUrl: string;
  readonly expiresAtMs: number;
  readonly submitted: boolean;
}

const internalDialog$ = state<SignInDialog | null>(null);
const internalSession$ = state<SignInSession | null>(null);
const internalStep$ = state<"start" | "paste" | "manual">("start");
const internalAddress$ = state("");
const internalError$ = state<string | null>(null);
const internalStart$ = state<Promise<void> | null>(null);
const internalSubmission$ = state<Promise<void> | null>(null);

export const antigravitySignInDialog$ = computed((get) => {
  return get(internalDialog$);
});
export const antigravitySignInSession$ = computed((get) => {
  return get(internalSession$);
});
export const antigravitySignInStep$ = computed((get) => {
  return get(internalStep$);
});
export const showAntigravitySignInAddress$ = command(({ get, set }) => {
  if (get(internalStep$) === "start") {
    set(internalStep$, "paste");
  }
});
export const antigravitySignInAddress$ = computed((get) => {
  return get(internalAddress$);
});
export const antigravitySignInError$ = computed((get) => {
  return get(internalError$);
});
export const antigravitySignInStart$ = computed((get) => {
  return get(internalStart$);
});
export const antigravitySignInSubmission$ = computed((get) => {
  return get(internalSubmission$);
});

const cancelSession$ = command(
  async ({ get }, sessionToken: string, signal: AbortSignal) => {
    const client = get(apiClient$)(antigravityDeviceAuthContract);
    await accept(
      client.cancel({
        body: { sessionToken },
        fetchOptions: { signal },
      }),
      [200, 400, 404],
    );
    signal.throwIfAborted();
  },
);

const startSession$ = command(
  async ({ get, set }, dialog: SignInDialog, signal: AbortSignal) => {
    const client = get(apiClient$)(antigravityDeviceAuthContract);
    const started = await accept(
      client.start({
        body: {
          mode: dialog.mode === "reconnect" ? "reconnect" : "add",
          ...(dialog.modelProviderId
            ? { modelProviderId: dialog.modelProviderId }
            : {}),
        },
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    // Closing, reopening, or restarting the dialog supersedes this start.
    if (get(internalDialog$) !== dialog) {
      await set(cancelSession$, started.body.sessionToken, signal);
      return;
    }
    set(internalSession$, {
      sessionToken: started.body.sessionToken,
      browserUrl: started.body.browserUrl,
      expiresAtMs: now() + started.body.expiresIn * 1000,
      submitted: false,
    });
  },
);

const beginSession$ = command(
  async (
    { set },
    current: SignInDialog | null,
    signal: AbortSignal,
  ): Promise<void> => {
    set(internalError$, null);
    if (!current) {
      return;
    }
    const dialog = { ...current };
    set(internalDialog$, dialog);
    set(internalSession$, null);
    set(internalStep$, "start");
    set(internalAddress$, "");
    set(internalSubmission$, null);
    const started = set(startSession$, dialog, signal);
    set(internalStart$, started);
    await started;
  },
);

export const openAntigravitySignIn$ = command(
  async (
    { set },
    args:
      | { readonly mode: "connect" }
      | { readonly mode: "reconnect"; readonly modelProviderId: string },
    signal: AbortSignal,
  ) => {
    await set(
      beginSession$,
      {
        mode: args.mode,
        modelProviderId:
          args.mode === "reconnect" ? args.modelProviderId : null,
      },
      signal,
    );
  },
);

/** Start a fresh sign-in after the previous one expired or failed. */
export const restartAntigravitySignIn$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    await set(beginSession$, get(internalDialog$), signal);
  },
);

export const setAntigravitySignInAddress$ = command(
  ({ set }, address: string) => {
    set(internalAddress$, address);
    set(internalError$, null);
    set(internalSubmission$, null);
  },
);

const clearSignIn$ = command(({ set }) => {
  set(internalDialog$, null);
  set(internalSession$, null);
  set(internalStep$, "start");
  set(internalAddress$, "");
  set(internalError$, null);
  set(internalStart$, null);
  set(internalSubmission$, null);
});

const checkSession$ = command(({ get, set }, session: SignInSession) => {
  if (get(internalSession$) !== session) {
    return false;
  }
  if (session.expiresAtMs > now()) {
    return true;
  }
  set(internalSession$, null);
  set(internalAddress$, "");
  set(
    internalError$,
    i18n.t(($) => {
      return $.settings.models.deviceAuth.antigravity.expired;
    }),
  );
  return false;
});

/** The one-screen form explains a bad address in its own words. */
type SubmitSource = "paste" | "manual" | "form";

const completeSignIn$ = command(
  async ({ get, set }, source: SubmitSource, signal: AbortSignal) => {
    const session = get(internalSession$);
    if (!session || !set(checkSession$, session)) {
      return;
    }
    let address = get(internalAddress$).trim();
    if (source === "paste") {
      // A denied read is surfaced by the form's submission loadable.
      const read = await navigator.clipboard.readText();
      signal.throwIfAborted();
      if (!set(checkSession$, session)) {
        return;
      }
      address = read.trim();
    }
    const problem = checkGeminiCallback(address, session.browserUrl);
    if (problem) {
      set(internalStep$, "manual");
      set(
        internalError$,
        problem === "wrongSession"
          ? i18n.t(($) => {
              return $.settings.models.deviceAuth.antigravity.wrongSession;
            })
          : problem === "notApproved"
            ? i18n.t(($) => {
                return $.settings.models.deviceAuth.antigravity.notApproved;
              })
            : i18n.t(($) => {
                return source === "form"
                  ? $.settings.models.deviceAuth.antigravity.codeForm
                      .invalidAddress
                  : $.settings.models.deviceAuth.antigravity.invalidAddress;
              }),
      );
      return;
    }
    set(internalAddress$, address);
    set(internalError$, null);
    const submitted = { ...session, submitted: true };
    set(internalSession$, submitted);
    const client = get(apiClient$)(antigravityDeviceAuthContract);
    const completed = await accept(
      client.complete({
        body: {
          sessionToken: session.sessionToken,
          authorizationCode: address,
        },
        fetchOptions: { signal },
      }),
      [200, 400, 404, 409, 503],
    );
    signal.throwIfAborted();
    if (
      completed.status === 200 ||
      completed.status === 404 ||
      completed.status === 409
    ) {
      set(reloadThirdPartySubscriptions$);
    }
    if (get(internalSession$) !== submitted) {
      return;
    }
    if (completed.status !== 200) {
      const sessionEnded =
        completed.status !== 400 ||
        completed.body.error.code ===
          ANTIGRAVITY_DEVICE_AUTH_ERROR_CODES.SESSION_ENDED;
      if (sessionEnded) {
        // The server ended this sign-in; the member starts a new one.
        set(internalSession$, null);
      }
      set(internalError$, completed.body.error.message);
      return;
    }
    set(clearSignIn$);
    toast.success(
      i18n.t(($) => {
        return $.settings.models.deviceAuth.antigravity.connectedToast;
      }),
    );
  },
);

// The form observes this promise with useLoadable. Editing the URL or
// restarting the session clears both the request and any prior rejection.
export const submitAntigravitySignIn$ = command(
  ({ set }, source: SubmitSource, signal: AbortSignal) => {
    set(internalSubmission$, set(completeSignIn$, source, signal));
  },
);

export const closeAntigravitySignIn$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const session = get(internalSession$);
    set(clearSignIn$);
    if (!session) {
      return;
    }
    await set(
      cancelPersonalSignIn$,
      "antigravity",
      cancelSession$,
      session,
      signal,
    );
  },
);
