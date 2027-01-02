import type { ShortcutAction } from "@okouai/api-contracts/validators/keyboard-shortcuts";
import { command, computed, state } from "ccstate";
import { delay } from "signal-timers";
import { onRef } from "../../utils.ts";

export type ChannelId =
  | "slack"
  | "teams"
  | "discord"
  | "github"
  | "feishu"
  | "lark"
  | "telegram"
  | "agentphone"
  | "email"
  | "whatsapp"
  | "wechat";

/** One setting that search can land on. Its row carries the same id. */
export type SettingId =
  | "theme"
  | "color-theme"
  | "language"
  | "timezone"
  | "email-updates"
  | "morning-brief"
  | "proactive-suggestions"
  | "default-model"
  | "send-mode"
  | "image-preview"
  | "build-info"
  | "connector-catalog"
  | "openrouter-preset"
  | "welcome-thread"
  | "run-logs"
  | "indexed-db"
  | "wallet-connection"
  | "wallet-transactions"
  | "keep-awake"
  | "command-logs"
  | "app-version"
  | "computer-access"
  | "accessibility"
  | "screen-recording"
  | "workspace-logo"
  | "workspace-name"
  | "verification"
  | "computer-limit"
  | "workspace-exit"
  | "model-accounts"
  | "current-plan"
  | "payment-methods"
  | "buy-credits"
  | "auto-recharge"
  | "concurrency"
  | "ios-app"
  | "desktop-app"
  | "linux-app"
  | `source:${"whatsNew" | "offers" | "systemUpdates"}`
  | `shortcut:${ShortcutAction | "sendMessage"}`
  | `channel:${ChannelId}`
  // Router owns the list of tools, so their names are only known at run time.
  | `tool:${string}`;

const internalQuery$ = state("");

// Keep search-only reads idle while the navigation replaces the result list.
export const inactiveSearchFact$ = computed(() => {
  return undefined;
});

export const settingsSearchQuery$ = computed((get) => {
  return get(internalQuery$);
});

export const setSettingsSearchQuery$ = command(({ set }, query: string) => {
  set(internalQuery$, query);
  set(internalOpenedResult$, null);
  // A row that is still loading must not take focus from someone typing.
  set(internalLanding$, null);
});

/** The result opened last, so the list shows where the reader is. */
const internalOpenedResult$ = state<string | null>(null);

export const openedSettingsResult$ = computed((get) => {
  return get(internalOpenedResult$);
});

export const setOpenedSettingsResult$ = command(({ set }, key: string) => {
  set(internalOpenedResult$, key);
});

interface SettingLanding {
  readonly id: SettingId;
  readonly revision: number;
  /** The page was already open, so the way to the row can be shown. */
  readonly smooth: boolean;
}

const internalLanding$ = state<SettingLanding | null>(null);
const internalRevision$ = state(0);

export const settingLanding$ = computed((get) => {
  return get(internalLanding$);
});

export const landOnSetting$ = command(
  ({ get, set }, id: SettingId, smooth: boolean) => {
    const revision = get(internalRevision$) + 1;
    set(internalRevision$, revision);
    set(internalLanding$, { id, revision, smooth });
  },
);

export const clearSettingLanding$ = command(({ set }) => {
  set(internalLanding$, null);
});

export const resetSettingsSearch$ = command(({ set }) => {
  set(setSettingsSearchQuery$, "");
});

/** As long as the mark takes to fade, see `okou-setting-landed`. */
const LANDING_MS = 1600;

/**
 * The mark mounts inside the row it marks, whenever that row arrives: some
 * pages load first. Focus moves with it, so the next Tab reaches the control.
 */
export const settingLandingRef$ = onRef(
  command(async ({ get, set }, mark: HTMLElement, signal: AbortSignal) => {
    const landing = get(internalLanding$);
    const row = mark.parentElement;
    if (!landing || !row) {
      return;
    }
    const smooth =
      landing.smooth &&
      !window.matchMedia("(prefers-reduced-motion: reduce)").matches;
    row.scrollIntoView({
      block: "center",
      behavior: smooth ? "smooth" : "instant",
    });
    row.focus({ preventScroll: true });
    await delay(LANDING_MS, { signal });
    if (get(internalLanding$)?.revision === landing.revision) {
      set(clearSettingLanding$);
    }
  }),
);
