import { computed } from "ccstate";
import { isIOSDevice } from "../../lib/visual-viewport-keyboard.ts";
import { resolveApiBase } from "../api-base.ts";
import { tapError } from "../utils.ts";

const OKOU_DESKTOP_DMG_DOWNLOAD_PATH =
  "/api/desktop/updates/stable/darwin/arm64/dmg";

export const OKOU_DESKTOP_DOWNLOAD_URL = new URL(
  OKOU_DESKTOP_DMG_DOWNLOAD_PATH,
  resolveApiBase(),
).toString();

type DesktopDownloadSupportStatus = "available" | "unsupported-intel-mac";

interface UserAgentDataValues {
  readonly architecture?: string;
  readonly platform?: string;
}

interface DesktopNavigator {
  readonly platform?: string;
  readonly userAgent?: string;
  readonly userAgentData?: {
    readonly platform?: string;
    readonly getHighEntropyValues?: (
      hints: readonly string[],
    ) => Promise<UserAgentDataValues>;
  };
}

function isMacPlatform(
  platform: string | undefined,
  userAgent: string | undefined,
): boolean {
  return (
    Boolean(platform?.toLowerCase().includes("mac")) ||
    /Macintosh/i.test(userAgent ?? "")
  );
}

function isIntelArchitecture(architecture: string | undefined): boolean {
  const normalized = architecture?.toLowerCase();
  return (
    normalized === "x86" ||
    normalized === "x86_64" ||
    normalized === "amd64" ||
    normalized === "ia32"
  );
}

async function isUnsupportedIntelMacForDesktop(): Promise<boolean> {
  const navigatorRef: DesktopNavigator | undefined =
    typeof navigator === "undefined" ? undefined : navigator;
  const userAgentData = navigatorRef?.userAgentData;
  if (!navigatorRef || !userAgentData?.getHighEntropyValues) {
    return false;
  }

  // eslint-disable-next-line ccstate/no-tap-error -- Legacy use as of 2026/10/21: optional architecture detection must not block Desktop downloads.
  const highEntropyValues = await tapError(
    userAgentData.getHighEntropyValues(["architecture", "platform"]),
  );
  if (!highEntropyValues) {
    return false;
  }

  const platform =
    highEntropyValues.platform ??
    userAgentData.platform ??
    navigatorRef.platform;
  return (
    isMacPlatform(platform, navigatorRef.userAgent) &&
    isIntelArchitecture(highEntropyValues.architecture)
  );
}

type InstallDevice = "desktop-app" | "ios" | "android" | "linux" | "other";

/** What this page runs on, which decides which installer it can use itself. */
export const installDevice$ = computed((): InstallDevice => {
  if (window.okouDesktop) {
    return "desktop-app";
  }
  if (isIOSDevice()) {
    return "ios";
  }
  if (/Android/u.test(navigator.userAgent)) {
    return "android";
  }
  return /Linux/u.test(navigator.userAgent) ? "linux" : "other";
});

export const desktopDownloadSupportStatus$ = computed(
  async (): Promise<DesktopDownloadSupportStatus> => {
    return (await isUnsupportedIntelMacForDesktop())
      ? "unsupported-intel-mac"
      : "available";
  },
);
