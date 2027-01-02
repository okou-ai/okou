import type {
  DesktopApplicationMenu,
  DesktopMenu,
} from "./lib/desktop-menu.ts";
import type { DesktopComputerBridge } from "./lib/desktop-chat.ts";
import type { ClerkUIConstructor } from "@clerk/shared/ui";
import type { ClerkOptions } from "@clerk/shared/types";
import type { ui } from "@clerk/ui";
import type { DebugLoggers } from "./types/global-method";

interface OkouClerkBootstrapRuntime {
  readonly clerk: unknown;
  readonly loaded: Promise<void>;
}

interface OkouClerkBootstrap {
  readonly runtime: Promise<OkouClerkBootstrapRuntime>;
  uiLoaded?: Promise<typeof ui>;
  /**
   * Resolves the hosted UI constructor promise the page passed to its early
   * `clerk.load`. The app calls it once the UI script is available.
   */
  readonly resolveClerkUI: (ui: ClerkUIConstructor) => void;
}

/**
 * Google SDKs started by `index.html` on the first read of each promise. A
 * promise resolves false when its SDK cannot load.
 */
export interface OkouGoogleSdkBootstrap {
  readonly picker: Promise<boolean>;
  readonly identity: Promise<boolean>;
}

type OkouClerkRouter = NonNullable<ClerkOptions["routerPush"]>;

interface OkouClerkRouterHandlers {
  readonly push: OkouClerkRouter;
  readonly replace: OkouClerkRouter;
}

interface OkouGlobal {
  readonly rootSignal: AbortSignal;
  readonly switchClerkSession: (sessionId: string) => Promise<void>;
  readonly guardClerkSession: (
    request: Promise<string | null>,
    missingSession: (error: unknown) => {
      readonly userId: string;
      readonly orgId: string | null;
      readonly prompt: {
        readonly title: string;
        readonly description: string;
        readonly refresh: string;
      };
    } | null,
  ) => Promise<string | null>;
  readonly requireForceUpgrade: () => void;
  loggers?: DebugLoggers;
  getBuildCommitSha?: () => string | null;
  getBuildVersion?: () => string | null;
}

declare global {
  const __OKOU_APP_VERSION__: string;

  interface Window {
    readonly okouDesktop?: {
      readonly usePreviewGateway?: boolean;
      readonly onWindowVisibilityChange?: (
        listener: (visible: boolean) => void,
      ) => () => void;
      readonly connector?: {
        readonly open: (
          attemptId: string,
          url: string,
        ) => Promise<string | null>;
        readonly cancel: (attemptId: string) => void;
      };
      readonly computer?: DesktopComputerBridge;
      readonly contextMenu?: DesktopMenu;
      readonly applicationMenu?: DesktopApplicationMenu;
      readonly verify: (userId: string, orgId: string) => Promise<boolean>;
      readonly failed: () => void;
      readonly manageAccount: (
        ...request:
          | []
          | [action: "switchWorkspace", organizationId: string]
          | [action: "signOut"]
      ) => void;
      readonly onRefreshCheck: (check: () => Promise<boolean>) => () => void;
    };
    readonly okouDesktopApproval?: {
      readonly dismiss: () => void;
      readonly settled: (actionId: string) => void;
      readonly openThread: (threadId: string) => void;
    };
    _okou: OkouGlobal | undefined;
    __okouClerkBootstrap?: OkouClerkBootstrap;
    /** Route-owned handlers used by the callbacks captured during Clerk load. */
    __okouClerkRouter?: OkouClerkRouterHandlers;
    __okouClerkUI?: typeof ui;
    __okouGoogleSdk?: OkouGoogleSdkBootstrap;
    /**
     * Set inline in `index.html` at the start of `<head>` parsing. Used by
     * `captureFirstSkeletonHide` to measure total time from page entry to
     * the first time the app skeleton is dismissed.
     */
    __appBootstrapStart?: number;
    /** Set when the entry module graph has finished evaluating. */
    __appBootstrapModuleReady?: number;
    /**
     * Reports whether the main stylesheet became active after crossing a
     * rendering opportunity or failed to load.
     */
    __mainStylesheetLoaded?: Promise<"failed" | "loaded">;
  }
}
