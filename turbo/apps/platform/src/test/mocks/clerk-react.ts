// Mock for @clerk/react
import {
  createContext,
  createElement,
  Fragment,
  type ReactNode,
  useSyncExternalStore,
  useContext,
} from "react";
import { vi } from "vitest";
import type { BrowserClerk, ClerkAppearanceTheme } from "@clerk/shared/types";

const MockClerkContext = createContext<BrowserClerk | null>(null);

function useClerk(): BrowserClerk {
  const clerk = useContext(MockClerkContext);
  if (!clerk) {
    throw new Error("Clerk hook requires its provider");
  }
  return clerk;
}

export function Show({
  children,
  fallback = null,
  when,
}: {
  readonly children: ReactNode;
  readonly fallback?: ReactNode;
  readonly when: "signed-in" | "signed-out";
}) {
  const clerk = useClerk();
  const signedIn = Boolean(clerk.user);
  const visible = when === "signed-in" ? signedIn : !signedIn;
  return visible ? children : fallback;
}

const CLERK_AUTH_COMPONENT_MOUNT_EVENT = "okou:test-clerk-auth-component-mount";
const getClerkAuthComponentMounted = vi.fn<() => boolean>(() => {
  return true;
});

export function setMockClerkAuthComponentMounted(mounted: boolean): void {
  if (getClerkAuthComponentMounted() === mounted) {
    return;
  }
  getClerkAuthComponentMounted.mockReturnValue(mounted);
  window.dispatchEvent(new Event(CLERK_AUTH_COMPONENT_MOUNT_EVENT));
}

export function resetMockClerkAuthComponentMounted(): void {
  getClerkAuthComponentMounted.mockReturnValue(true);
}

function subscribeToClerkAuthComponent(listener: () => void): () => void {
  const handleMountChange = () => {
    listener();
  };
  window.addEventListener(CLERK_AUTH_COMPONENT_MOUNT_EVENT, handleMountChange);
  return () => {
    window.removeEventListener(
      CLERK_AUTH_COMPONENT_MOUNT_EVENT,
      handleMountChange,
    );
  };
}

interface ClerkProviderProps {
  Clerk: BrowserClerk;
  children: ReactNode;
  allowedRedirectOrigins?: readonly (string | RegExp)[];
}

export function ClerkProvider({
  Clerk,
  allowedRedirectOrigins,
  children,
}: ClerkProviderProps) {
  return createElement(
    MockClerkContext.Provider,
    { value: Clerk },
    createElement("span", {
      "data-clerk-allowed-redirect-origins": JSON.stringify(
        allowedRedirectOrigins?.map(String),
      ),
      "data-testid": "clerk-provider-config",
      hidden: true,
    }),
    children,
  );
}

interface ClerkAuthComponentProps {
  fallback?: ReactNode;
  forceRedirectUrl?: string;
  path?: string;
  signInForceRedirectUrl?: string;
  signInUrl?: string;
  signUpForceRedirectUrl?: string;
  withSignUp?: boolean;
}

function ClerkAuthComponent({
  fallback,
  forceRedirectUrl,
  path,
  signInForceRedirectUrl,
  signInUrl,
  signUpForceRedirectUrl,
  withSignUp,
  testId,
}: ClerkAuthComponentProps & {
  testId: string;
}) {
  const mounted = useSyncExternalStore(
    subscribeToClerkAuthComponent,
    getClerkAuthComponentMounted,
  );

  return createElement(
    Fragment,
    null,
    mounted ? null : fallback,
    createElement(
      "div",
      {
        "data-clerk-force-redirect-url": forceRedirectUrl,
        "data-clerk-sign-in-url": signInUrl,
        "data-clerk-sign-in-force-redirect-url": signInForceRedirectUrl,
        "data-clerk-sign-up-force-redirect-url": signUpForceRedirectUrl,
        "data-clerk-with-sign-up": withSignUp,
        "data-testid": testId,
      },
      mounted ? createElement("span", null, path) : null,
    ),
  );
}

export function SignIn(props: ClerkAuthComponentProps) {
  return createElement(ClerkAuthComponent, {
    ...props,
    testId: "clerk-sign-in",
  });
}

export function SignUp(props: ClerkAuthComponentProps) {
  return createElement(ClerkAuthComponent, {
    ...props,
    testId: "clerk-sign-up",
  });
}

export const useOAuthConsent = vi.fn<
  () => {
    data?: {
      clientId: string;
      oauthApplicationName: string;
      oauthApplicationLogoUrl: string;
    };
  }
>(() => {
  return {};
});

export function OAuthConsent({
  appearance,
  fallback,
}: {
  appearance?: ClerkAppearanceTheme;
  fallback?: ReactNode;
}) {
  const mounted = useSyncExternalStore(
    subscribeToClerkAuthComponent,
    getClerkAuthComponentMounted,
  );
  return createElement(
    Fragment,
    null,
    mounted ? null : fallback,
    createElement("div", {
      "data-client-id": new URLSearchParams(location.search).get("client_id"),
      "data-clerk-logo-link-url": appearance?.options?.logoLinkUrl,
      "data-clerk-primary-color": appearance?.variables?.colorPrimary,
      "data-clerk-primary-foreground":
        appearance?.variables?.colorPrimaryForeground,
      "data-clerk-theme": appearance?.theme,
      "data-testid": "clerk-oauth-consent",
      hidden: !mounted,
    }),
  );
}

interface GoogleOneTapProps {
  signInForceRedirectUrl?: string;
  signUpForceRedirectUrl?: string;
}

export function GoogleOneTap({
  signInForceRedirectUrl,
  signUpForceRedirectUrl,
}: GoogleOneTapProps) {
  return createElement("div", {
    "data-testid": "clerk-google-one-tap",
    "data-sign-in-force-redirect-url": signInForceRedirectUrl,
    "data-sign-up-force-redirect-url": signUpForceRedirectUrl,
  });
}

export const verifySession = vi.fn<() => Promise<void>>();
export function useReverification<T, R>(fetcher: (arg: T) => Promise<R>) {
  return async (arg: T) => {
    const first = await fetcher(arg);
    if (first && typeof first === "object" && "clerk_error" in first) {
      await verifySession();
      return fetcher(arg);
    }
    return first;
  };
}
