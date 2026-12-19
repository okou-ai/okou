import { loadScript } from "@clerk/shared/loadScript";
import type { BrowserClerk } from "@clerk/shared/types";
import type { ui } from "@clerk/ui";
import { CLERK_UI_VERSION } from "./clerk-versions.ts";
import {
  createNativeWebBridge,
  isNativeWebEmbedded,
  type NativeWebBridge,
  type NativeWebSessionData,
} from "./native-web-bridge.ts";

interface ClerkBrowserRuntime {
  readonly clerk: BrowserClerk;
  /**
   * Loads the installed Clerk UI export and hands it to the shared core.
   * Auth pages and account switching request it; other app routes keep the
   * core-only download.
   */
  readonly ensureUiLoaded: () => Promise<typeof ui>;
  readonly loaded: Promise<void>;
  /** Present only when running inside an embedded native WebView bridge. */
  readonly nativeBridge?: NativeWebBridge;
}

const NATIVE_CLERK_UI_STUB = {
  ClerkUI: function NativeClerkUIStub() {
    return undefined;
  },
  version: CLERK_UI_VERSION,
} as unknown as typeof ui;

interface NativeBridgeClerkOrganization {
  readonly id: string;
  readonly name: string;
  readonly imageUrl: string;
  readonly hasImage: boolean;
  readonly reload: () => Promise<NativeBridgeClerkOrganization>;
}

interface NativeBridgeClerkMembership {
  readonly id: string;
  readonly organization: NativeBridgeClerkOrganization;
}

interface NativeBridgeClerkUser {
  readonly id: string;
  readonly fullName: string | null;
  readonly firstName: string | null;
  readonly imageUrl: string;
  readonly primaryEmailAddress: { readonly emailAddress: string } | null;
  readonly organizationMemberships: readonly NativeBridgeClerkMembership[];
  readonly publicMetadata: Readonly<Record<string, unknown>>;
  readonly getOrganizationInvitations: () => Promise<{
    readonly data: readonly [];
    readonly total_count: 0;
  }>;
  readonly getOrganizationMemberships: () => Promise<{
    readonly data: readonly NativeBridgeClerkMembership[];
    readonly total_count: number;
  }>;
}

interface NativeBridgeClerkSession {
  readonly id: string;
  readonly status: "active";
  readonly currentTask: null;
  readonly lastActiveOrganizationId: string | null;
  readonly user: NativeBridgeClerkUser;
  readonly getToken: (options?: {
    readonly skipCache?: boolean;
    readonly organizationId?: string;
  }) => Promise<string | null>;
  readonly touch: () => Promise<void>;
}

interface NativeBridgeClerkResources {
  readonly client: { readonly sessions: readonly [] };
  readonly session: NativeBridgeClerkSession;
  readonly user: NativeBridgeClerkUser;
  readonly organization: NativeBridgeClerkOrganization | null;
}

type NativeBridgeClerkListener = (
  resources: NativeBridgeClerkResources,
) => void;

interface NativeBridgeClerkShape {
  readonly loaded: true;
  readonly client: { readonly sessions: readonly [] };
  readonly session: NativeBridgeClerkSession;
  readonly user: NativeBridgeClerkUser;
  readonly organization: NativeBridgeClerkOrganization | null;
  readonly addListener: (
    listener: NativeBridgeClerkListener,
    options?: { readonly skipInitialEmit?: boolean },
  ) => () => void;
  readonly setActive: (params?: {
    readonly organization?: string | null;
  }) => Promise<void>;
  readonly buildUserProfileUrl: () => string;
  readonly buildUrlWithAuth: (to: string) => string;
  readonly buildSignInUrl: () => string;
  readonly openUserProfile: () => void;
  readonly on: () => void;
  readonly off: () => void;
  readonly load: () => Promise<void>;
}

function createNativeBridgeClerk(
  bridge: NativeWebBridge,
  sessionData: NativeWebSessionData,
): BrowserClerk {
  const listeners = new Set<NativeBridgeClerkListener>();

  let organization: NativeBridgeClerkOrganization | null = null;
  if (sessionData.organization) {
    const activeOrg: NativeBridgeClerkOrganization = {
      id: sessionData.organization.id,
      name: sessionData.organization.name,
      imageUrl: sessionData.organization.imageUrl,
      hasImage: sessionData.organization.hasImage,
      reload: () => {
        bridge.notifyWorkspaceUpdated();
        return Promise.resolve(activeOrg);
      },
    };
    organization = activeOrg;
  }

  const memberships: readonly NativeBridgeClerkMembership[] = organization
    ? [{ id: organization.id, organization }]
    : [];

  const user: NativeBridgeClerkUser = {
    id: sessionData.user.id,
    fullName: sessionData.user.fullName,
    firstName: sessionData.user.firstName,
    imageUrl: sessionData.user.imageUrl,
    primaryEmailAddress:
      sessionData.user.email !== null
        ? { emailAddress: sessionData.user.email }
        : null,
    organizationMemberships: memberships,
    publicMetadata: {},
    getOrganizationInvitations: () => {
      return Promise.resolve({ data: [], total_count: 0 });
    },
    getOrganizationMemberships: () => {
      return Promise.resolve({
        data: memberships,
        total_count: memberships.length,
      });
    },
  };

  const session: NativeBridgeClerkSession = {
    id: sessionData.sessionId,
    status: "active",
    currentTask: null,
    lastActiveOrganizationId: organization?.id ?? null,
    user,
    getToken: (options) => {
      return bridge.getToken({
        forceRefresh: options?.skipCache === true,
        organizationId: options?.organizationId,
      });
    },
    touch: () => {
      return Promise.resolve();
    },
  };

  const client = { sessions: [] as const };

  const resources = (): NativeBridgeClerkResources => {
    return { client, session, user, organization };
  };

  const clerk: NativeBridgeClerkShape = {
    loaded: true,
    client,
    session,
    user,
    organization,
    addListener: (listener, options) => {
      listeners.add(listener);
      if (options?.skipInitialEmit !== true) {
        listener(resources());
      }
      return () => {
        listeners.delete(listener);
      };
    },
    setActive: (params) => {
      if (params && "organization" in params && params.organization === null) {
        bridge.notifyClose("workspace_exited");
      }
      return Promise.resolve();
    },
    buildUserProfileUrl: () => {
      return "";
    },
    buildUrlWithAuth: (to: string) => {
      return to;
    },
    buildSignInUrl: () => {
      return "";
    },
    openUserProfile: () => {},
    on: () => {},
    off: () => {},
    load: () => {
      return Promise.resolve();
    },
  };

  return clerk as unknown as BrowserClerk;
}

type ClerkBootstrap = NonNullable<Window["__okouClerkBootstrap"]>;
type ResolveClerkUI = ClerkBootstrap["resolveClerkUI"];

/**
 * Installs route-owned handlers behind the callbacks Clerk captured at load.
 * Cleanup only removes the same registration, so a newer route cannot be
 * detached by an older React ref callback.
 */
export function registerClerkRouter(
  router: NonNullable<Window["__okouClerkRouter"]>,
): () => void {
  window.__okouClerkRouter = router;
  return () => {
    if (window.__okouClerkRouter === router) {
      Reflect.deleteProperty(window, "__okouClerkRouter");
    }
  };
}

function isBrowserClerk(value: unknown): value is BrowserClerk {
  return (
    (typeof value === "object" || typeof value === "function") &&
    value !== null &&
    typeof Reflect.get(value, "load") === "function" &&
    typeof Reflect.get(value, "on") === "function"
  );
}

function createClerkUiLoader(
  resolveClerkUI: ResolveClerkUI,
  earlyUi: Promise<typeof ui> | undefined,
): () => Promise<typeof ui> {
  let loadPromise: Promise<typeof ui> | undefined;
  return () => {
    loadPromise ??= (async () => {
      if (earlyUi) {
        await earlyUi;
      } else if (!window.__okouClerkUI) {
        const src = document.querySelector<HTMLMetaElement>(
          'meta[name="okou-clerk-ui-script"]',
        )?.content;
        if (!src) {
          throw new Error("Clerk UI asset URL is missing");
        }
        await loadScript(src, {
          async: true,
          crossOrigin: "anonymous",
          beforeLoad(script) {
            script.type = "module";
          },
        });
      }
      const loadedUi = window.__okouClerkUI;
      if (
        !loadedUi ||
        typeof loadedUi.ClerkUI !== "function" ||
        loadedUi.version !== CLERK_UI_VERSION
      ) {
        throw new Error(
          "Clerk UI entry is missing or has an incompatible version",
        );
      }
      resolveClerkUI(loadedUi.ClerkUI);
      return loadedUi;
    })();
    return loadPromise;
  };
}

/** Read the browser runtime initialized by the inline page bootstrap. */
export async function readClerkBrowserRuntime(): Promise<ClerkBrowserRuntime> {
  if (isNativeWebEmbedded()) {
    const nativeBridge = createNativeWebBridge();
    const session = await nativeBridge.getSession();
    return {
      clerk: createNativeBridgeClerk(nativeBridge, session),
      ensureUiLoaded: () => {
        return Promise.resolve(NATIVE_CLERK_UI_STUB);
      },
      loaded: Promise.resolve(),
      nativeBridge,
    };
  }

  const bootstrap = window.__okouClerkBootstrap;
  if (!bootstrap) {
    throw new Error("Clerk bootstrap is unavailable");
  }

  const { clerk, loaded } = await bootstrap.runtime;
  if (!isBrowserClerk(clerk)) {
    throw new Error("Clerk bootstrap did not expose a valid runtime");
  }

  return {
    clerk,
    ensureUiLoaded: createClerkUiLoader(
      bootstrap.resolveClerkUI,
      bootstrap.uiLoaded,
    ),
    loaded,
  };
}
