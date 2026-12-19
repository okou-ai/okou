import { reverificationError } from "@clerk/shared/authorization-errors";
import { isReverificationCancelledError } from "@clerk/shared/error";
import { registerReverification$ } from "../signals/reverification.ts";
import {
  ClerkProvider as BaseClerkProvider,
  useReverification,
} from "@clerk/react";
import { useGet, useLoadable, useSet } from "ccstate-react";
import type { ReactNode } from "react";
import {
  clerkLocalizationForLocale,
  clerkLocalizations$,
} from "../i18n/clerk-localization.ts";
import {
  isNativeWebEmbedded,
  type NativeWebBridge,
} from "../lib/native-web-bridge.ts";
import { resolvePlatformRuntimeConfig } from "../lib/platform-host.ts";
import {
  clerk$,
  getAllowedAuthRedirectOriginsForCurrentPage,
  nativeWebBridge$,
  resolveAppAuthUrl,
  resolveAppUrl,
} from "../signals/auth.ts";
import { locale$ } from "../signals/locale.ts";
import { rootSignal$ } from "../signals/root-signal.ts";
import { theme$ } from "../signals/theme.ts";
import { AuthV1LoadError } from "./auth-v1/auth-v1-load-error.tsx";
import { getAuthV1ProviderAppearance } from "./auth-v1/provider-appearance.ts";

/**
 * The single Clerk provider for the whole app.
 *
 * Clerk accepts `localization` and `appearance` only as global options and
 * pushes them into the runtime from this provider, so components it opens
 * outside the React tree — the hosted Add account dialog above all — follow the
 * selected language only while this is mounted. `@clerk/react` throws on a
 * second provider, so the auth route consumes this one instead of creating its
 * own.
 *
 * Children stay unmounted until the runtime resolves. Mounting them earlier
 * would move the whole tree under the provider once Clerk arrives, and every
 * route already waits for the same runtime before it publishes a page, so the
 * bootstrap skeleton from `index.html` covers this gap.
 */
export function ClerkOptionsProvider({ children }: { children: ReactNode }) {
  if (isNativeWebEmbedded()) {
    return <NativeClerkOptionsProvider>{children}</NativeClerkOptionsProvider>;
  }
  return <BrowserClerkOptionsProvider>{children}</BrowserClerkOptionsProvider>;
}

function NativeClerkOptionsProvider({ children }: { children: ReactNode }) {
  const clerkLoadable = useLoadable(clerk$);
  const bridgeLoadable = useLoadable(nativeWebBridge$);

  if (
    clerkLoadable.state === "hasError" ||
    bridgeLoadable.state === "hasError"
  ) {
    return <AuthV1LoadError />;
  }
  if (clerkLoadable.state === "loading" || bridgeLoadable.state === "loading") {
    return null;
  }

  return (
    <>
      {bridgeLoadable.data ? (
        <NativeReverificationHost bridge={bridgeLoadable.data} />
      ) : null}
      {children}
    </>
  );
}

function NativeReverificationHost({ bridge }: { bridge: NativeWebBridge }) {
  const rootSignal = useGet(rootSignal$);
  const register = useSet(registerReverification$);
  const mount = (node: HTMLSpanElement | null) => {
    if (!node) {
      return;
    }
    register(() => {
      return bridge.reverify(rootSignal);
    });
    return () => {
      register(null);
    };
  };
  return <span hidden ref={mount} />;
}

function BrowserClerkOptionsProvider({ children }: { children: ReactNode }) {
  const clerkLoadable = useLoadable(clerk$);
  const clerkLocalizations = useGet(clerkLocalizations$);
  const locale = useGet(locale$);
  const theme = useGet(theme$);

  if (clerkLoadable.state === "hasError") {
    return <AuthV1LoadError />;
  }
  if (clerkLoadable.state === "loading") {
    return null;
  }

  const clerk = clerkLoadable.data;
  const appUrl = resolveAppUrl();
  return (
    <BaseClerkProvider
      Clerk={clerk}
      afterSignOutUrl={resolveAppAuthUrl("/sign-in")}
      allowedRedirectOrigins={getAllowedAuthRedirectOriginsForCurrentPage()}
      appearance={getAuthV1ProviderAppearance(theme)}
      localization={clerkLocalizationForLocale(clerkLocalizations, locale)}
      // The runtime already holds the deferred hosted UI handle from its own
      // `load()`, so this must not request a second download.
      prefetchUI={false}
      publishableKey={resolvePlatformRuntimeConfig().clerkPublishableKey}
      signInFallbackRedirectUrl={appUrl}
      signInUrl={resolveAppAuthUrl("/sign-in")}
      signUpFallbackRedirectUrl={appUrl}
      signUpUrl={resolveAppAuthUrl("/sign-up")}
    >
      <ReverificationHost />
      {children}
    </BaseClerkProvider>
  );
}

function ReverificationHost() {
  const register = useSet(registerReverification$);
  const verify = useReverification((attempt: { prompted: boolean }) => {
    if (attempt.prompted) {
      return Promise.resolve(true);
    }
    attempt.prompted = true;
    return Promise.resolve(reverificationError("moderate"));
  });
  const mount = (node: HTMLSpanElement | null) => {
    if (!node) {
      return;
    }
    register(async () => {
      const [outcome] = await Promise.allSettled([verify({ prompted: false })]);
      if (outcome.status === "rejected") {
        // Closing Clerk's dialog is the user's choice, not a failure.
        if (
          outcome.reason instanceof Error &&
          isReverificationCancelledError(outcome.reason)
        ) {
          return false;
        }
        throw outcome.reason;
      }
      if (outcome.value !== true) {
        throw new Error("Verification did not complete");
      }
      return true;
    });
    return () => {
      register(null);
    };
  };
  return <span hidden ref={mount} />;
}
