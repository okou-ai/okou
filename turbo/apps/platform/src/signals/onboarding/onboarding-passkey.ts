import {
  isClerkRuntimeError,
  isReverificationCancelledError,
} from "@clerk/shared/error";
import type { PasskeyResource } from "@clerk/shared/types";
import {
  isWebAuthnPlatformAuthenticatorSupported,
  isWebAuthnSupported,
} from "@clerk/shared/webauthn";
import { orgContract } from "@okouai/api-contracts/client/org-routes";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed, state } from "ccstate";
import { delay } from "signal-timers";
import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import {
  authenticatedSessionGuard$,
  authenticatedSessionKey$,
  clerk$,
  ensureClerkUiLoaded$,
} from "../auth.ts";
import { updateDocumentTitle$ } from "../document-title.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { onboardingStatus$ } from "../okou-page/onboarding.ts";
import { pageVersion$ } from "../page-signal.ts";
import { detachedNavigateTo$, searchParams$ } from "../route.ts";
import { ROUTES } from "../route-paths.ts";

// Remember a skip or registration through Back within this session only.
const finishedSession$ = state<string | null>(null);
export const onboardingPasskeyFinished$ = computed((get) => {
  const session = get(authenticatedSessionKey$);
  return session !== null && get(finishedSession$) === session;
});

const finishPasskey$ = command(({ get, set }) => {
  set(finishedSession$, get(authenticatedSessionKey$));
  set(detachedNavigateTo$, ROUTES.onboardingReady, {
    searchParams: new URLSearchParams(get(searchParams$)),
  });
});

// Check alongside the capabilities list. A failed optional check must not
// block the first task or participate in the protected-action preflight.
export const onboardingPasskeyEligible$ = computed(async (get) => {
  get(pageVersion$);
  if (
    !get(authenticatedSessionKey$) ||
    get(onboardingPasskeyFinished$) ||
    !isWebAuthnSupported()
  ) {
    return false;
  }
  const status = await get(onboardingStatus$);
  if (!status.needsOnboarding || !status.hasOrg || status.isAdmin) {
    return false;
  }
  const switches = await get(featureSwitches$);
  if (!switches[FeatureSwitchKey.OnboardingPasskey]) {
    return false;
  }
  const clerk = await get(clerk$);
  if (
    clerk.session?.status !== "active" ||
    clerk.isSatellite ||
    clerk.user?.passkeys.length !== 0 ||
    !(await isWebAuthnPlatformAuthenticatorSupported())
  ) {
    return false;
  }

  const assertCurrent = await get(authenticatedSessionGuard$);
  const client = get(apiClient$)(orgContract, {
    getTokenGuard: () => {
      assertCurrent();
      return assertCurrent;
    },
  });
  const policy = await accept(client.reverification(), [200], undefined, {
    showErrorToast: false,
  });
  assertCurrent();
  // A freshly signed-in member is usually still in the verification window.
  // Only enabled reflects the plan entitlement and the administrator's choice.
  return policy.body.enabled && clerk.user?.passkeys.length === 0;
});

type CreatePasskey = (
  create: () => Promise<PasskeyResource>,
) => Promise<PasskeyResource>;

// The offer belongs to this visit, never to the saved onboarding draft.
// A new page or Clerk session must not inherit an open prompt or a success.
export const onboardingPasskey$ = computed((get) => {
  get(pageVersion$);
  get(authenticatedSessionKey$);
  return createPasskeyStep();
});

function createPasskeyStep() {
  const stage$ = state<"capabilities" | "offer" | "added">("capabilities");
  return {
    stage$: computed((get) => {
      return get(stage$);
    }),
    open$: command(({ set }) => {
      set(stage$, "offer");
      set(
        updateDocumentTitle$,
        i18n.t(($) => {
          return $.onboarding.sourcesFirst.passkey.title;
        }),
      );
    }),
    skip$: finishPasskey$,
    back$: command(({ set }) => {
      set(stage$, "capabilities");
      set(
        updateDocumentTitle$,
        i18n.t(($) => {
          return $.onboarding.sourcesFirst.capabilities.title;
        }),
      );
    }),
    register$: command(
      async ({ get, set }, create: CreatePasskey, signal: AbortSignal) => {
        const [assertCurrent, clerk, eligible] = await Promise.all([
          get(authenticatedSessionGuard$),
          get(clerk$),
          get(onboardingPasskeyEligible$),
        ]);
        signal.throwIfAborted();
        assertCurrent();
        if (!eligible) {
          return;
        }
        if (clerk.user?.passkeys.length) {
          set(finishPasskey$);
          return;
        }
        await set(ensureClerkUiLoaded$, signal);
        // Clerk can call this twice when it needs fresh proof of identity.
        const [result] = await Promise.allSettled([
          create(() => {
            signal.throwIfAborted();
            assertCurrent();
            const user = clerk.user;
            if (!user) {
              throw new DOMException("Session changed", "AbortError");
            }
            return user.createPasskey();
          }),
        ]);
        signal.throwIfAborted();
        assertCurrent();
        if (result.status === "rejected") {
          const error: unknown = result.reason;
          if (
            isClerkRuntimeError(error) &&
            (isReverificationCancelledError(error) ||
              error.code === "passkey_registration_cancelled" ||
              error.code === "passkey_operation_aborted")
          ) {
            return;
          }
          throw error;
        }

        set(stage$, "added");
        await delay(1500, { signal });
        assertCurrent();
        set(finishPasskey$);
      },
    ),
  };
}
