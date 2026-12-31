import { observeSubscriptionUsage$ } from "../../external/user-models.ts";
import {
  scheduleUsageResets$,
  watchCodexResets$,
} from "./personal-model-providers.ts";
import { setupMyInstructions$ } from "../../my-okou.ts";
import {
  clearAuditParams,
  refreshAuditHistory$,
} from "../../audit-page/audit-page-signals.ts";
import { reloadQueueData$ } from "../../queue-page/queue-signals.ts";
import { reloadWorkflowData$ } from "../../workflows-page/workflow-reload.ts";
import {
  refreshChannels$,
  watchChannels$,
} from "../../works-page/channel-connections.ts";
import {
  channelDetail$,
  clearChannelDetail$,
  openChannelDetail$,
} from "../feishu.ts";
import { desktopWorkspaceMode$ } from "../workspace-sidebar-mode.ts";
import { clearChannelDetail } from "../feishu-settings-route.ts";
import { resetSettingsSkillsQuery$ } from "./settings-skills-query.ts";
import {
  clearSettingLanding$,
  landOnSetting$,
  resetSettingsSearch$,
  setOpenedSettingsResult$,
  type SettingId,
} from "./settings-search.ts";
import {
  clearBillingEntry$,
  recordBillingEntry$,
  type BillingEntryPoint,
  type BillingUpgradeEntry,
} from "../../billing-attribution.ts";
import { finishBillingUpgrade$ } from "../../billing-feedback-flow.ts";
import { showPendingBillingFeedback$ } from "../../billing-feedback.ts";
import type { UsagePackManagementResponse } from "@okouai/api-contracts/contracts/billing";
import {
  observeWalletConnection$,
  refreshWalletConnection$,
} from "./wallet.ts";
import { command, computed, state } from "ccstate";
import { thisMac$ } from "../../desktop-computer.ts";
import { isOrgAdmin$ } from "../../org.ts";
import { MORNING_BRIEF_PREFERENCES_FOCUS } from "@okouai/api-contracts/validators/morning-brief-preference";
import {
  hash$,
  historyState$,
  replaceSearchParams$,
  searchParams$,
  updateSearchParams$,
  pageRouter,
} from "../../route.ts";
import { resetShortcutEditor$ } from "./shortcut-editor.ts";
import { reloadIndexedDbDiagnostics$ } from "../../chat-database/signals.ts";
import { resetSignal } from "../../utils.ts";
import { usagePackManagementAsync$ } from "../billing.ts";
import { invalidateEmailSubscription$ } from "./email-subscription.ts";
import { reloadConnectorCatalogRelease$ } from "./connector-catalog-release.ts";
import { reloadPaidToolsCatalog$ } from "./paid-tools-catalog.ts";
import {
  markSettingsDialogSessionReleased$,
  markSettingsDialogSessionStarted$,
  settingsDialogSessionActive$,
} from "./settings-dialog-session.ts";
import {
  resetUsagePackPricing$,
  selectUsagePackPlan$,
} from "./usage-pack-pricing-state.ts";
import {
  billingPlansStandalone$,
  billingSubPage$,
  clearBillingScrollTarget$,
  clearPendingLogo$,
  initProfileName$,
  requestBuyCreditsScroll$,
  resetDeleteConfirm$,
  setBillingPlansStandalone$,
  setBillingSubPage$,
  setInviteDialogOpen$,
} from "./workspace-settings-state.ts";

// `usage` is the credit balance surface and keeps its id so existing
// `?settings=usage` links stay valid; `usage-records` is the usage history that
// used to live at the bottom of it.
export const SETTINGS_SECTIONS = [
  "preference",
  "my-okou",
  "chat",
  "shortcuts",
  "this-mac",
  "app-general",
  "computer-use",
  "chrome-extension",
  "tools",
  "model",
  "debug",
  "general",
  "people",
  "computers",
  "billing",
  "usage",
  "usage-records",
  "invoices",
  "wallet",
  "access-history",
  "skills",
  "channels",
] as const;

export type SettingsSection = (typeof SETTINGS_SECTIONS)[number];

// `usage` stays visible to everyone. The rendered label and detail UI depend
// on org role and feature switches.
const ADMIN_ONLY_SETTINGS_SECTIONS_LIST = [
  "general",
  "people",
  "computers",
  "billing",
  "invoices",
] as const satisfies readonly SettingsSection[];

function isAdminOnlySettingsSection(section: SettingsSection): boolean {
  return (
    ADMIN_ONLY_SETTINGS_SECTIONS_LIST as readonly SettingsSection[]
  ).includes(section);
}

export function resolveAvailableSettingsSection(
  section: SettingsSection,
  isAdmin: boolean,
): SettingsSection {
  if (!isAdmin && isAdminOnlySettingsSection(section)) {
    return "preference";
  }
  return section;
}

const internalSettingsDialogOpen$ = state(false);
const internalSettingsVisit$ = state(0);

export const settingsVisit$ = computed((get) => {
  return get(internalSettingsVisit$);
});

const internalSettingsDialogSignal$ = state<AbortSignal | null>(null);
const resetSettingsDialogSignal$ = resetSignal();
const resetSettingsActionSignal$ = resetSignal();
const internalSettingsActionSignal$ = state<AbortSignal | null>(null);

// Actions stop at dismissal; the dialog session survives its closing animation.
export { internalSettingsActionSignal$ as settingsActionSignal$ };

export const settingsDialogOpen$ = computed((get) => {
  return get(internalSettingsDialogOpen$);
});

export { internalSettingsDialogSignal$ as settingsDialogSignal$ };

const internalActiveSection$ = state<SettingsSection>("preference");

export const settingsActiveSection$ = computed((get) => {
  return get(internalActiveSection$);
});

export const myOkouTab$ = computed((get) => {
  const params = get(searchParams$);
  return params.get("settings") === "my-okou" &&
    params.get("focus") === "instructions"
    ? "instructions"
    : "proactive";
});

// History can replace the selected bot without restarting the other cards.
// The section owns the current detail even when navigation came from the router.
const resetChannelDetail$ = resetSignal();
export const syncChannelDetail$ = command(
  ({ get, set }, signal: AbortSignal) => {
    if (
      !get(internalSettingsDialogOpen$) ||
      get(internalActiveSection$) !== "channels" ||
      !get(desktopWorkspaceMode$)
    ) {
      return;
    }
    const params = get(searchParams$);
    const platform = params.get("channelProvider");
    const bot = params.get("channelBot");
    const previous = get(channelDetail$);
    if (previous?.platform === platform && previous.bot === bot) {
      return;
    }
    return set(
      openChannelDetail$,
      platform,
      bot,
      set(resetChannelDetail$, signal),
    );
  },
);

const resetSection$ = resetSignal();
const activeSectionSignal$ = state<AbortSignal | null>(null);
export { activeSectionSignal$ as settingsSectionSignal$ };

const enterSection$ = command(async ({ get, set }, signal: AbortSignal) => {
  signal.throwIfAborted();
  const sectionSignal = set(resetSection$, signal);
  set(activeSectionSignal$, sectionSignal);
  sectionSignal.addEventListener(
    "abort",
    () => {
      set(activeSectionSignal$, null);
    },
    { once: true },
  );
  set(clearChannelDetail$);
  const section = get(internalActiveSection$);
  if (section === "shortcuts") {
    set(resetShortcutEditor$);
  } else if (section === "access-history") {
    set(refreshAuditHistory$);
  } else if (section === "model") {
    set(observeSubscriptionUsage$, scheduleUsageResets$, sectionSignal);
    set(watchCodexResets$, sectionSignal);
  } else if (section === "skills") {
    set(reloadWorkflowData$);
  } else if (section === "channels") {
    set(refreshChannels$);
    sectionSignal.addEventListener(
      "abort",
      () => {
        set(resetChannelDetail$);
      },
      { once: true },
    );
    await Promise.all([
      set(watchChannels$, sectionSignal),
      set(syncChannelDetail$, sectionSignal),
    ]);
  } else if (section === "my-okou" && get(myOkouTab$) === "instructions") {
    return set(setupMyInstructions$, sectionSignal);
  }
});
export const setMyOkouTab$ = command(
  ({ get, set }, tab: "instructions" | "proactive", signal: AbortSignal) => {
    const params = new URLSearchParams(get(searchParams$));
    if (tab === "instructions") {
      params.set("focus", "instructions");
    } else {
      params.delete("focus");
    }
    set(replaceSearchParams$, params, get(historyState$), get(hash$));
    set(clearSettingLanding$);
    return set(enterSection$, signal);
  },
);

function setSettingsSectionParam(
  params: URLSearchParams,
  section: SettingsSection,
) {
  if (section !== "my-okou" && params.get("focus") === "instructions") {
    params.delete("focus");
  }
  if (section !== "access-history") {
    clearAuditParams(params);
  }
  clearChannelDetail(params);
  params.set("settings", section);
}

export const setSettingsActiveSection$ = command(
  ({ get, set }, section: SettingsSection, signal: AbortSignal) => {
    signal.throwIfAborted();
    if (section === "debug" && get(internalActiveSection$) !== "debug") {
      set(reloadIndexedDbDiagnostics$);
      set(reloadConnectorCatalogRelease$);
    }
    const previous = get(internalActiveSection$);
    if (section === "computers" && previous !== section) {
      set(reloadQueueData$);
    }
    if (previous === "billing" && section !== "billing") {
      set(clearBillingEntry$);
    }
    set(internalActiveSection$, section);
    set(clearSettingLanding$);
    if (section !== "billing") {
      set(clearBillingScrollTarget$);
      set(resetUsagePackPricing$);
    }
    const params = new URLSearchParams(get(searchParams$));
    if (params.get("settings") !== section || params.has("channelProvider")) {
      if (
        previous !== section &&
        params.get("focus") === MORNING_BRIEF_PREFERENCES_FOCUS
      ) {
        params.delete("focus");
      }
      setSettingsSectionParam(params, section);
      set(updateSearchParams$, params);
    }
    return set(enterSection$, signal);
  },
);

/** What a search result opens: a page, and the setting on it if it is one. */
export interface SettingsDestination {
  readonly section: SettingsSection;
  readonly setting?: SettingId | null;
  readonly tab?: "instructions" | "proactive";
}

export const openSettingsResult$ = command(
  async (
    { get, set },
    key: string,
    { section, setting, tab }: SettingsDestination,
    signal: AbortSignal,
  ) => {
    set(setOpenedSettingsResult$, key);
    const entering: Promise<void>[] = [];
    // Entering a page resets it, so the page that is open stays as it is. A
    // channel's own page covers the list, so that one is left.
    if (get(internalActiveSection$) !== section || get(channelDetail$)) {
      entering.push(set(setSettingsActiveSection$, section, signal));
    }
    if (tab && get(myOkouTab$) !== tab) {
      entering.push(set(setMyOkouTab$, tab, signal));
    }
    if (section === "shortcuts") {
      // A filter left on that page could be hiding the row.
      set(resetShortcutEditor$);
    }
    if (setting) {
      set(landOnSetting$, setting, entering.length === 0);
    }
    await Promise.all(entering);
  },
);

export const openSettingsBillingPlans$ = command(
  ({ get, set }, entry: BillingUpgradeEntry) => {
    set(setInviteDialogOpen$, false);
    set(resetSection$);
    set(clearChannelDetail$);
    set(internalActiveSection$, "billing");
    set(setBillingSubPage$, true, entry);
    set(clearBillingScrollTarget$);

    const params = new URLSearchParams(get(searchParams$));
    setSettingsSectionParam(params, "billing");
    params.set("billingView", "plans");
    set(updateSearchParams$, params);
  },
);

export const openSettingsBuyCredits$ = command(
  ({ set }, entry: BillingEntryPoint, signal: AbortSignal) => {
    set(recordBillingEntry$, entry);
    set(requestBuyCreditsScroll$);
    return set(setSettingsActiveSection$, "billing", signal);
  },
);

const openSettingsUsagePackPlan$ = command(
  (
    { set },
    management: UsagePackManagementResponse,
    targetTier: UsagePackManagementResponse["tier"],
    entryPoint: BillingEntryPoint,
  ) => {
    set(openSettingsBillingPlans$, entryPoint);
    set(selectUsagePackPlan$, targetTier, management);
  },
);

export const openSettingsUsagePackConfiguration$ = command(
  async ({ get, set }, entryPoint: BillingEntryPoint, signal: AbortSignal) => {
    set(setInviteDialogOpen$, false);
    const management = await get(usagePackManagementAsync$);
    signal.throwIfAborted();
    if (!management) {
      set(openSettingsBillingPlans$, entryPoint);
      return;
    }
    set(openSettingsUsagePackPlan$, management, management.tier, entryPoint);
  },
);

export const openSettingsUsagePackUpgrade$ = command(
  async ({ get, set }, entryPoint: BillingEntryPoint, signal: AbortSignal) => {
    const management = await get(usagePackManagementAsync$);
    signal.throwIfAborted();
    if (!management) {
      set(openSettingsBillingPlans$, entryPoint);
      return;
    }
    set(openSettingsUsagePackPlan$, management, "team", entryPoint);
  },
);

const releaseSettingsDialogSession$ = command(({ set }) => {
  set(resetShortcutEditor$);
  set(resetSettingsSkillsQuery$);
  set(resetSettingsSearch$);
  set(resetSection$);
  // Leave the visible step in place through the dialog exit animation.
  set(clearChannelDetail$);
  set(finishBillingUpgrade$, false);
  set(internalSettingsDialogSignal$, null);
  set(markSettingsDialogSessionReleased$);
  set(clearPendingLogo$);
  set(resetDeleteConfirm$);
  set(resetUsagePackPricing$);
  // The billing sub-page belongs to the session, not to the tab: a closed
  // dialog must not reopen on the plans page the next time it is opened.
  set(setBillingSubPage$, false);
  set(internalSettingsDialogOpen$, false);
});

export const closeSettingsModal$ = command(({ get, set }) => {
  set(finishBillingUpgrade$);
  set(clearBillingEntry$);
  set(resetSection$);
  set(resetSettingsActionSignal$);
  set(internalSettingsDialogOpen$, false);

  const params = new URLSearchParams(get(searchParams$));
  if (params.has("settings") || params.has("billingView")) {
    clearAuditParams(params);
    clearChannelDetail(params);
    params.delete("settings");
    params.delete("billingView");
    const focus = params.get("focus");
    if (focus === MORNING_BRIEF_PREFERENCES_FOCUS || focus === "instructions") {
      params.delete("focus");
    }
    set(updateSearchParams$, params);
  }
});

export const completeSettingsModalClose$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    if (get(internalSettingsDialogOpen$)) {
      return;
    }
    set(resetSettingsDialogSignal$);
    set(releaseSettingsDialogSession$);
    set(clearBillingScrollTarget$);
    await set(showPendingBillingFeedback$, signal);
  },
);

/**
 * Dismiss the billing plans surface. A standalone upgrade flow was launched
 * from outside Settings, so dismissing it closes the whole dialog and returns
 * to the launching screen; a flow reached from inside Settings goes back to the
 * billing tab.
 */
export const dismissBillingPlans$ = command(({ get, set }) => {
  if (get(billingPlansStandalone$)) {
    set(closeSettingsModal$);
    return;
  }
  set(resetUsagePackPricing$);
  set(setBillingSubPage$, false);
});

export const setSettingsDialogOpen$ = command(
  async ({ get, set }, open: boolean, source: AbortSignal) => {
    if (!open) {
      set(closeSettingsModal$);
      return;
    }

    // Settings navigates the page even when opened from a persistent sidebar.
    source.throwIfAborted();
    const pageSignal = set(pageRouter.readSignal$) ?? source;
    set(invalidateEmailSubscription$);
    set(refreshWalletConnection$);
    if (!get(internalSettingsDialogOpen$)) {
      if (get(internalActiveSection$) === "computers") {
        set(reloadQueueData$);
      }
      if (get(internalActiveSection$) === "debug") {
        set(reloadConnectorCatalogRelease$);
      }
      set(internalSettingsVisit$, (visit) => {
        return visit + 1;
      });
      const actionSignal = set(resetSettingsActionSignal$, pageSignal);
      set(internalSettingsActionSignal$, actionSignal);
      set(reloadPaidToolsCatalog$);
    }
    if (get(settingsDialogSessionActive$)) {
      set(internalSettingsDialogOpen$, true);
      await set(
        setSettingsActiveSection$,
        get(internalActiveSection$),
        pageSignal,
      );
      return;
    }

    const modalSignal = set(resetSettingsDialogSignal$, pageSignal);
    modalSignal.addEventListener(
      "abort",
      () => {
        set(releaseSettingsDialogSession$);
      },
      { once: true },
    );
    set(internalSettingsDialogSignal$, modalSignal);
    set(observeWalletConnection$, modalSignal);
    set(markSettingsDialogSessionStarted$);
    // A plans sub-page that is already open when the session starts was opened
    // by an entry point outside Settings, so that flow owns the whole dialog.
    set(setBillingPlansStandalone$, get(billingSubPage$));
    if (get(internalActiveSection$) === "debug") {
      set(reloadIndexedDbDiagnostics$);
    }
    set(internalSettingsDialogOpen$, true);
    await Promise.all([
      set(enterSection$, modalSignal),
      set(initProfileName$, modalSignal),
    ]);
    pageSignal.throwIfAborted();
    modalSignal.throwIfAborted();
    const params = new URLSearchParams(get(searchParams$));
    const section = get(internalActiveSection$);
    if (params.get("settings") !== section) {
      setSettingsSectionParam(params, section);
      set(updateSearchParams$, params);
    }
  },
);

export const openSettingsBillingPlansDialog$ = command(
  async ({ set }, entry: BillingUpgradeEntry, signal: AbortSignal) => {
    set(openSettingsBillingPlans$, entry);
    await set(setSettingsDialogOpen$, true, signal);
  },
);

/**
 * Open the dialog directly on a target section. Used by entry-point components
 * (account dropdown, org switcher) to deep-link into a specific area.
 */
export const openSettingsDialogAt$ = command(
  async ({ set }, section: SettingsSection, signal: AbortSignal) => {
    set(internalActiveSection$, section);
    set(clearBillingScrollTarget$);
    await set(setSettingsDialogOpen$, true, signal);
  },
);

// In the Mac window, the app menu and the account menu resume the same
// settings session. Explicit section links still pick their own destination.
export const openDefaultSettings$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    if (get(settingsDialogOpen$)) {
      return;
    }
    const mac = get(thisMac$);
    const previous = get(internalActiveSection$);
    const section = mac?.settings
      ? get(settingsVisit$) === 0 ||
        previous === "this-mac" ||
        (previous === "chrome-extension" && !mac.chromeAvailable)
        ? "app-general"
        : previous
      : "preference";
    await set(openSettingsDialogAt$, section, signal);
  },
);

function isSettingsSection(value: string): value is SettingsSection {
  return (SETTINGS_SECTIONS as readonly string[]).includes(value);
}

/**
 * Check URL for `?settings=<section>` and auto-open the matching settings
 * surface.
 * Valid settings params stay in the URL while the dialog is open; closing the
 * dialog clears them.
 */
export const checkUnifiedSettingsParam$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const params = get(searchParams$);
    const value = params.get("settings");
    const billingView = params.get("billingView");
    if (!value) {
      set(clearBillingScrollTarget$);
      return;
    }
    if (!isSettingsSection(value)) {
      set(clearBillingScrollTarget$);
      const next = new URLSearchParams(get(searchParams$));
      next.delete("settings");
      next.delete("billingView");
      set(updateSearchParams$, next);
      return;
    }

    // Already-delivered morning brief emails and workflow links use Preference.
    const section =
      value === "preference" &&
      params.get("focus") === MORNING_BRIEF_PREFERENCES_FOCUS
        ? "my-okou"
        : value;
    signal.throwIfAborted();
    const opensBillingPlans = section === "billing" && billingView === "plans";
    const opensBuyCredits = section === "billing" && billingView === "credits";
    const isAdmin = await get(isOrgAdmin$);
    signal.throwIfAborted();
    if (!isAdmin && (opensBillingPlans || opensBuyCredits)) {
      set(setBillingSubPage$, false);
      set(clearBillingScrollTarget$);
      const next = new URLSearchParams(get(searchParams$));
      next.delete("settings");
      next.delete("billingView");
      set(updateSearchParams$, next);
      return;
    }

    const resolved = resolveAvailableSettingsSection(section, isAdmin);
    set(internalActiveSection$, resolved);
    set(
      setBillingSubPage$,
      opensBillingPlans && resolved === "billing",
      "billing_deep_link",
    );
    if (opensBuyCredits && resolved === "billing") {
      set(requestBuyCreditsScroll$);
    } else {
      set(clearBillingScrollTarget$);
    }
    await set(setSettingsDialogOpen$, true, signal);
  },
);

/** Open Settings on the history, filtered to what the caller points at. */
export const openAuditHistory$ = command(
  ({ get, set }, deviceId: string, signal: AbortSignal) => {
    signal.throwIfAborted();
    const params = new URLSearchParams(get(searchParams$));
    clearAuditParams(params);
    setSettingsSectionParam(params, "access-history");
    params.set("auditType", "remote_device");
    params.set("auditResource", "remote_device:" + deviceId);
    set(updateSearchParams$, params);
    return set(openSettingsDialogAt$, "access-history", signal);
  },
);
