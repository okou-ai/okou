import type { BrowserClerk } from "@clerk/shared/types";

export interface MacSettings {
  readonly keepAwake: boolean;
  readonly accessibility: boolean;
  readonly screenRecording: boolean;
  readonly accessUpdating: boolean;
  readonly accessError?: string;
  readonly profiles: readonly {
    readonly profileId: string;
    readonly name: string;
    readonly version: string;
    readonly active: number;
    readonly compatible: boolean;
  }[];
  readonly chromeNotice?: string;
  readonly antigravity: boolean;
  readonly syncing: boolean;
  readonly syncMessage?: string;
  readonly syncError?: string;
}

export interface DesktopComputer {
  readonly settings?: MacSettings;
  readonly name: string;
  readonly version: string;
  readonly connectionId?: string;
  readonly status: string;
  readonly permissionsReady: boolean;
  readonly chromeAvailable: boolean;
  readonly chromeProfiles: number;
  readonly computersAvailable: boolean;
  readonly supportsLocalTerminal?: boolean;
  readonly supportsAgentViewer?: boolean;
  readonly supportsTerminalSession?: boolean;
  readonly supportsInWindowSettings?: boolean;
  readonly canCheckForUpdates: boolean;
  readonly availableUpdateVersion?: string;
  readonly busy: boolean;
  readonly access?: string;
}

export type MacPanel =
  | "permissions"
  | "chrome"
  | "logs"
  | "settings"
  | "updates"
  | "online"
  | "offline"
  | "keepAwake"
  | "allowSleep"
  | "accessMenu"
  | "enableAccessibility"
  | "enableScreenRecording"
  | "accessibilitySettings"
  | "recordingSettings"
  | "installChrome"
  | "stopAllProfiles"
  | "confirmSync";

export type MacConfirmation =
  | {
      readonly action: "goOnline" | "goOffline" | "stopAllChrome";
    }
  | { readonly action: "stopChromeProfile"; readonly profileId: string };

export type MacSetting =
  | MacConfirmation
  | { readonly action: "revealChrome" }
  | {
      readonly action: "saveChromeName";
      readonly profileId: string;
      readonly profileName: string;
    };

export interface DesktopComputerBridge {
  readonly applySetting?: (request: MacSetting) => boolean;
  readonly subscribe: (
    onChange: (mac: DesktopComputer) => void,
    onThread: (threadId: string) => void,
    onSettings: () => void,
  ) => () => void;
  readonly open: (
    ...request:
      | [action: MacPanel]
      | [action: "renameProfile" | "stopProfile", profileId: string]
      | [action: "agent", connectionId: string, name: string]
      | [action: "terminal" | "desktop", connectionId: string]
      | [action: "terminal", connectionId: string, sessionId: string]
  ) => void;
}

type Desktop = NonNullable<Window["okouDesktop"]>;

/** A Web session has its own ID. Pin it only after the native owner agrees. */
export async function verifyDesktopSession(
  clerk: BrowserClerk,
  loaded: Promise<void>,
  desktop: Desktop,
): Promise<void> {
  await loaded;
  const { session, user, organization } = clerk;
  if (
    !user ||
    !organization ||
    session?.status !== "active" ||
    session.currentTask ||
    new URLSearchParams(location.search).get("__clerk_status") ===
      "session_transfer_failed"
  ) {
    desktop.failed();
    throw new Error("Desktop sign-in did not complete");
  }
  const check = (
    snapshot: Partial<Pick<BrowserClerk, "session" | "user" | "organization">>,
  ) => {
    // An in-flight token refresh transiently clears resources to undefined.
    if (
      snapshot.session === undefined ||
      snapshot.user === undefined ||
      snapshot.organization === undefined
    ) {
      return;
    }
    if (
      snapshot.session?.id !== session.id ||
      snapshot.session?.status !== "active" ||
      snapshot.user?.id !== user.id ||
      snapshot.organization?.id !== organization.id
    ) {
      desktop.failed();
    }
  };
  const unsubscribe = clerk.addListener(check);
  window.addEventListener("pagehide", unsubscribe, { once: true });
  if (!(await desktop.verify(user.id, organization.id))) {
    throw new Error("Desktop identity changed");
  }
  check(clerk);
}

/** Switching the host workspace can stop live work. Only Native may do it. */
export function managedByDesktop(
  ...request: Parameters<Desktop["manageAccount"]>
): boolean {
  if (!window.okouDesktop) {
    return false;
  }
  // Older helpers ignore arguments and open their existing account panel.
  window.okouDesktop.manageAccount(...request);
  return true;
}
