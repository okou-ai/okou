import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogTitle,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
  cn,
} from "@okouai/ui";
import { ViewLifetime } from "@okouai/ui/components/ui/view-lifetime";
import { useLastResolved, useGet, useSet } from "ccstate-react";
import {
  Bug,
  Building,
  Cloud,
  Coins,
  Cpu,
  CreditCard,
  History,
  Laptop,
  Keyboard,
  MessageCircle,
  MousePointer2,
  Puzzle,
  Radio,
  Settings,
  ReceiptText,
  ShieldCheck,
  SlidersHorizontal,
  UserRound,
  Users,
  Wrench,
  Wallet,
} from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";

import { ASSISTANT_NAME } from "../../../../signals/branding.ts";
import { desktopWorkspaceMode$ } from "../../../../signals/okou-page/workspace-sidebar-mode.ts";
import { i18n } from "../../../../i18n/index.ts";
import { thisMac$ } from "../../../../signals/desktop-computer.ts";
import type { DesktopComputer } from "../../../../lib/desktop-chat.ts";
import {
  MacGeneral,
  ComputerUse,
  ChromeExtension,
} from "./sections/mac-settings.tsx";
import { ThisMacSection } from "./sections/this-mac-section.tsx";
import { ComputersSection } from "./sections/computers-section.tsx";
import {
  customShortcutsEnabled$,
  featureSwitches$,
} from "../../../../signals/external/feature-switch.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import {
  closeSettingsModal$,
  completeSettingsModalClose$,
  resolveAvailableSettingsSection,
  setSettingsActiveSection$,
  settingsActiveSection$,
  settingsDialogOpen$,
  type SettingsSection,
} from "../../../../signals/okou-page/settings/settings-dialog.ts";
import { settingsDialogSessionActive$ } from "../../../../signals/okou-page/settings/settings-dialog-session.ts";
import { billingPlansStandalone$ } from "../../../../signals/okou-page/settings/workspace-settings-state.ts";
import { isOrgAdmin$ } from "../../../../signals/org.ts";
import { BillingSection } from "./sections/billing-section.tsx";
import { ShortcutsSection } from "./sections/shortcuts-section.tsx";
import { editableShortcutPlatform$ } from "../../../../signals/okou-page/settings/user-preferences.ts";
import { shortcutSystemName } from "../../../../lib/global-keyboard-shortcuts.ts";
import { ChatSection } from "./sections/chat-section.tsx";
import { CreditBalanceSection } from "./sections/credit-balance-section.tsx";
import { DebugSection } from "./sections/debug-section.tsx";
import { ToolsSection, ToolUsageLink } from "./sections/paid-tools-section.tsx";
import { PreferenceSection } from "./sections/preference-section.tsx";
import { WalletSection } from "./sections/wallet-section.tsx";
import { UsageRecordsSection } from "./sections/usage-records-section.tsx";
import { MyOkouSection } from "./sections/my-okou-section.tsx";
import { SkillsSection } from "../../../workflows-page/workflow-directory-page.tsx";
import { FeishuSettingsPage, FeishuSetupPage } from "../../feishu-card.tsx";
import {
  channelDetail$,
  feishuGuideCanvas,
  reviewingChannelBot$,
} from "../../../../signals/okou-page/feishu.ts";
import { ChannelsSection } from "../../works-page.tsx";
import { AuditHistorySection } from "../../../audit-page/audit-history-page.tsx";
import { OrgGeneralTab } from "../org-manage/org-general-tab.tsx";
import { OrgInvoicesTab } from "../org-manage/org-invoices-tab.tsx";
import { OrgMembersTab } from "../org-manage/org-members-tab.tsx";
import { PersonalProvidersTab } from "../preferences/personal-providers-tab.tsx";

type NavIcon = (props: { size?: number; className?: string }) => ReactNode;

interface SettingsDialogProps {
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
  readonly onOpenChangeComplete: (open: boolean) => void;
}

interface SidebarGroup {
  readonly label: string;
  readonly sections: readonly SettingsSection[];
}

const SECTION_CONFIG = {
  preference: { Component: PreferenceSection, icon: SlidersHorizontal },
  "my-okou": { Component: MyOkouSection, icon: UserRound },
  chat: { Component: ChatSection, icon: MessageCircle },
  shortcuts: { Component: ShortcutsSection, icon: Keyboard },
  "this-mac": { Component: ThisMacSection, icon: Laptop },
  "app-general": { Component: MacGeneral, icon: Settings },
  "computer-use": { Component: ComputerUse, icon: MousePointer2 },
  "chrome-extension": { Component: ChromeExtension, icon: Puzzle },
  tools: { Component: ToolsSection, icon: Wrench },
  model: { Component: PersonalProvidersTab, icon: Cpu },
  debug: { Component: DebugSection, icon: Bug },
  general: { Component: OrgGeneralTab, icon: Building },
  people: { Component: OrgMembersTab, icon: Users },
  computers: { Component: ComputersSection, icon: Cloud },
  billing: { Component: BillingSection, icon: CreditCard },
  usage: { Component: CreditBalanceSection, icon: Coins },
  "usage-records": { Component: UsageRecordsSection, icon: History },
  invoices: { Component: OrgInvoicesTab, icon: ReceiptText },
  wallet: { Component: WalletSection, icon: Wallet },
  "access-history": { Component: AuditHistorySection, icon: ShieldCheck },
  skills: { Component: SkillsSection, icon: Puzzle },
  channels: { Component: ChannelsSection, icon: Radio },
} as const satisfies Record<
  SettingsSection,
  {
    readonly Component: (props: Record<string, never>) => ReactNode;
    readonly icon: NavIcon;
  }
>;

const STATIC_SECTION_META = {
  "my-okou": () => {
    return {
      title: i18n.t(($) => {
        return $.myOkou.title;
      }),
      description: i18n.t(($) => {
        return $.myOkou.proactiveSettings.description;
      }),
    };
  },
  preference: () => {
    return {
      title: i18n.t(($) => {
        return $.settings.dialog.sections.preference.title;
      }),
      description: i18n.t(($) => {
        return $.settings.dialog.sections.preference.description;
      }),
    };
  },
  shortcuts: (system: string | null) => {
    return {
      title: i18n.t(($) => {
        return $.settings.shortcuts.title;
      }),
      description: system
        ? i18n.t(
            ($) => {
              return $.settings.shortcuts.description;
            },
            { system },
          )
        : i18n.t(($) => {
            return $.settings.shortcuts.web;
          }),
    };
  },
  chat: () => {
    return {
      title: i18n.t(($) => {
        return $.settings.preferences.chat.sectionTitle;
      }),
      description: i18n.t(($) => {
        return $.settings.preferences.chat.description;
      }),
    };
  },
  "app-general": () => {
    return {
      title: i18n.t(($) => {
        return $.settings.dialog.sections.general.title;
      }),
      description: i18n.t(($) => {
        return $.thisMac.generalDescription;
      }),
    };
  },
  "computer-use": () => {
    return {
      title: i18n.t(($) => {
        return $.remoteControlSetup.computerUse;
      }),
      description: i18n.t(($) => {
        return $.thisMac.description;
      }),
    };
  },
  "chrome-extension": () => {
    return {
      title: i18n.t(($) => {
        return $.thisMac.chrome;
      }),
      description: i18n.t(($) => {
        return $.thisMac.chromeHint;
      }),
    };
  },
  "this-mac": () => {
    return {
      title: i18n.t(($) => {
        return $.thisMac.title;
      }),
      description: i18n.t(($) => {
        return $.thisMac.description;
      }),
    };
  },
  model: () => {
    return {
      title: i18n.t(($) => {
        return $.settings.dialog.sections.model.title;
      }),
      description: i18n.t(($) => {
        return $.settings.dialog.sections.model.autoDescription;
      }),
    };
  },
  debug: () => {
    return {
      title: i18n.t(($) => {
        return $.settings.dialog.sections.debug.title;
      }),
      description: i18n.t(($) => {
        return $.settings.dialog.sections.debug.description;
      }),
    };
  },
  general: () => {
    return {
      title: i18n.t(($) => {
        return $.settings.dialog.sections.general.title;
      }),
      description: i18n.t(($) => {
        return $.settings.dialog.sections.general.description;
      }),
    };
  },
  computers: () => {
    return {
      title: i18n.t(($) => {
        return $.computers.settings;
      }),
      description: i18n.t(($) => {
        return $.computers.rule;
      }),
    };
  },
  people: () => {
    return {
      title: i18n.t(($) => {
        return $.settings.dialog.sections.people.title;
      }),
      description: i18n.t(($) => {
        return $.settings.dialog.sections.people.description;
      }),
    };
  },
  billing: () => {
    return {
      title: i18n.t(($) => {
        return $.settings.dialog.sections.billing.title;
      }),
      description: i18n.t(($) => {
        return $.settings.dialog.sections.billing.description;
      }),
    };
  },
  usage: () => {
    return {
      title: i18n.t(($) => {
        return $.settings.dialog.sections.usage.balanceTitle;
      }),
      description: i18n.t(($) => {
        return $.settings.dialog.sections.usage.balanceDescription;
      }),
    };
  },
  wallet: () => {
    return {
      title: i18n.t(($) => {
        return $.settings.wallet.title;
      }),
      description: i18n.t(($) => {
        return $.settings.wallet.scope;
      }),
    };
  },
  invoices: () => {
    return {
      title: i18n.t(($) => {
        return $.settings.dialog.sections.invoices.title;
      }),
      description: i18n.t(($) => {
        return $.settings.dialog.sections.invoices.description;
      }),
    };
  },
  "access-history": () => {
    return {
      title: i18n.t(($) => {
        return $.auditHistory.title;
      }),
      description: i18n.t(($) => {
        return $.auditHistory.description;
      }),
    };
  },
  skills: () => {
    return {
      title: i18n.t(($) => {
        return $.appShell.sidebar.workspace.skills;
      }),
      description: i18n.t(($) => {
        return $.workflows.list.directoryDescription;
      }),
    };
  },
  channels: () => {
    return {
      title: i18n.t(($) => {
        return $.appShell.sidebar.rail.works;
      }),
      description: i18n.t(
        ($) => {
          return $.works.apps.description;
        },
        { displayName: ASSISTANT_NAME },
      ),
    };
  },
} as const satisfies Record<
  Exclude<SettingsSection, "usage-records" | "tools">,
  (system: string | null) => { title: string; description: string }
>;

function sectionMetaFor(
  section: SettingsSection,
  showUsageDashboard: boolean,
  system: string | null = null,
): { title: string; description: string } {
  if (section === "tools") {
    return {
      title: i18n.t(($) => {
        return $.settings.dialog.sections.tools.title;
      }),
      description: i18n.t(($) => {
        return $.settings.paidTools.description;
      }),
    };
  }
  if (section !== "usage-records") {
    return STATIC_SECTION_META[section](system);
  }
  return {
    title: showUsageDashboard
      ? i18n.t(($) => {
          return $.settings.dialog.sections.usage.usageDashboardTitle;
        })
      : i18n.t(($) => {
          return $.settings.dialog.sections.usage.usageTitle;
        }),
    description: showUsageDashboard
      ? i18n.t(($) => {
          return $.settings.dialog.sections.usage.usageDashboardDescription;
        })
      : i18n.t(($) => {
          return $.settings.dialog.sections.usage.usageDescription;
        }),
  };
}

// Unavailable sections stay out of navigation and their links open Preference.
function switchedOffSections(
  showShortcuts: boolean,
  showDebug: boolean,
  workspaceMode: boolean,
  mac: DesktopComputer | null | undefined,
): ReadonlySet<SettingsSection> {
  const hidden = new Set<SettingsSection>();
  // Elsewhere the navigation rail and Me lead to these pages.
  if (!workspaceMode) {
    hidden.add("skills");
    hidden.add("channels");
  }
  if (!showShortcuts) {
    hidden.add("shortcuts");
  }
  // Older Desktop builds expose only the original native panel shortcuts.
  if (!mac || mac.settings) {
    hidden.add("this-mac");
  }
  if (!mac?.settings) {
    hidden.add("app-general");
    hidden.add("computer-use");
  }
  if (!mac?.settings || !mac.chromeAvailable) {
    hidden.add("chrome-extension");
  }
  if (!showDebug) {
    hidden.add("debug");
  }
  return hidden;
}

function buildSidebarGroups(
  hiddenSections: ReadonlySet<SettingsSection>,
  isAdmin: boolean,
): readonly SidebarGroup[] {
  const personalSections = (
    [
      "preference",
      "my-okou",
      "chat",
      "this-mac",
      "tools",
      "access-history",
      "debug",
      "wallet",
      "skills",
      "channels",
    ] as const
  ).filter((section) => {
    return !hiddenSections.has(section);
  });
  const groups: SidebarGroup[] = [
    {
      label: i18n.t(($) => {
        return $.settings.dialog.groups.personal;
      }),
      sections: personalSections,
    },
  ];
  const appSections = (
    ["app-general", "shortcuts", "computer-use", "chrome-extension"] as const
  ).filter((section) => {
    return !hiddenSections.has(section);
  });
  if (appSections.length) {
    groups.push({
      label: i18n.t(($) => {
        return $.settings.dialog.groups.app;
      }),
      sections: appSections,
    });
  }
  if (isAdmin) {
    groups.push({
      label: i18n.t(($) => {
        return $.settings.dialog.groups.workspace;
      }),
      sections: ["general", "people", "computers"],
    });
  }
  groups.push(
    {
      label: i18n.t(($) => {
        return $.settings.dialog.groups.models;
      }),
      sections: ["model"],
    },
    {
      label: i18n.t(($) => {
        return $.settings.dialog.groups.billing;
      }),
      sections: isAdmin
        ? ["usage", "usage-records", "billing", "invoices"]
        : ["usage", "usage-records"],
    },
  );
  return groups;
}

export function SettingsDialogMount() {
  const sessionActive = useGet(settingsDialogSessionActive$);
  if (!sessionActive) {
    return null;
  }
  return <SettingsDialogSession />;
}

function SettingsDialogSession() {
  const open = useGet(settingsDialogOpen$);
  const standalonePlans = useGet(billingPlansStandalone$);
  const close = useSet(closeSettingsModal$);
  const completeClose = useSet(completeSettingsModalClose$);
  const signal = useGet(pageSignal$);
  const onOpenChange = (nextOpen: boolean) => {
    if (!nextOpen) {
      close();
    }
  };
  const onOpenChangeComplete = (nextOpen: boolean) => {
    if (!nextOpen) {
      detach(completeClose(signal), Reason.DomCallback);
    }
  };

  if (standalonePlans) {
    return (
      <BillingSection
        standalonePlans
        standaloneOpen={open}
        onStandaloneOpenChangeComplete={onOpenChangeComplete}
      />
    );
  }

  return (
    <SettingsDialog
      open={open}
      onOpenChange={onOpenChange}
      onOpenChangeComplete={onOpenChangeComplete}
    />
  );
}

function SettingsDialogNavigation({
  groups,
  resolvedSection,
  showUsageDashboard,
  onSectionChange,
}: {
  readonly groups: readonly SidebarGroup[];
  readonly resolvedSection: SettingsSection;
  readonly showUsageDashboard: boolean;
  readonly onSectionChange: (section: SettingsSection) => void;
}) {
  const { t } = useTranslation();
  const navigationLabel = t(($) => {
    return $.settings.dialog.sectionNavigation;
  });
  const hasAppGeneral = groups.some((group) => {
    return group.sections.includes("app-general");
  });
  const sectionItems = groups.flatMap((group) => {
    return group.sections.map((section) => {
      const title = sectionMetaFor(section, showUsageDashboard).title;
      return {
        value: section,
        label:
          hasAppGeneral && (section === "app-general" || section === "general")
            ? group.label + " · " + title
            : title,
      };
    });
  });

  return (
    <>
      <div className="sm:hidden shrink-0 px-4 pr-14 pt-4 pb-4 border-b border-border/50 bg-[hsl(var(--gray-0))]">
        <Select
          items={sectionItems}
          value={resolvedSection}
          onValueChange={(value, details) => {
            const section = sectionItems.find((item) => {
              return item.value === value;
            });
            if (!section) {
              details.cancel();
              return;
            }
            if (section.value !== resolvedSection) {
              onSectionChange(section.value);
            }
          }}
        >
          <SelectTrigger className="h-9 w-full" aria-label={navigationLabel}>
            <SelectValue />
          </SelectTrigger>
          <SelectContent>
            {sectionItems.map((item) => {
              return (
                <SelectItem key={item.value} value={item.value}>
                  {item.label}
                </SelectItem>
              );
            })}
          </SelectContent>
        </Select>
      </div>

      <nav
        aria-label={navigationLabel}
        className="hidden sm:flex sm:flex-col w-52 shrink-0 p-3 pt-3 pb-4 gap-4 overflow-y-auto border-r border-r-gray-300 bg-[hsl(var(--gray-0))]"
      >
        {groups.map((group) => {
          return (
            <div
              key={group.label}
              role="group"
              aria-label={group.label}
              className="shrink-0"
            >
              <div className="h-7 flex items-center pl-2">
                <span className="text-[13px] leading-4 text-sidebar-foreground/50 font-medium">
                  {group.label}
                </span>
              </div>
              <div className="flex flex-col gap-1">
                {group.sections.map((section) => {
                  const Icon = SECTION_CONFIG[section].icon;
                  const isActive = resolvedSection === section;
                  const wrapTitle = section === "computer-use";
                  return (
                    <button
                      key={section}
                      type="button"
                      aria-current={isActive ? "page" : undefined}
                      onClick={() => {
                        onSectionChange(section);
                      }}
                      className={cn(
                        "flex w-full h-8 items-center gap-2 rounded-lg p-2 text-left text-sm leading-5 transition-colors duration-200 focus-visible:bg-state-hover focus-visible:outline-none",
                        wrapTitle && "h-auto min-h-8 py-1",
                        isActive
                          ? "bg-state-selected text-foreground font-medium"
                          : "text-sidebar-foreground hover:bg-state-hover",
                      )}
                    >
                      <Icon
                        size={16}
                        className={cn(
                          "shrink-0",
                          isActive ? "opacity-100" : "opacity-50",
                        )}
                      />
                      <span
                        className={
                          wrapTitle ? "min-w-0 wrap-anywhere" : "truncate"
                        }
                      >
                        {sectionMetaFor(section, showUsageDashboard).title}
                      </span>
                    </button>
                  );
                })}
              </div>
            </div>
          );
        })}
      </nav>
    </>
  );
}

function useSettingsNavigation() {
  const activeSection = useGet(settingsActiveSection$);
  const features = useLastResolved(featureSwitches$);
  const isAdmin = useLastResolved(isOrgAdmin$) ?? false;
  const showDebug = features?.[FeatureSwitchKey.OkouDebug] ?? false;
  const showUsageDashboard =
    features?.[FeatureSwitchKey.UsageSubscriptionTokens] ?? false;
  const mac = useGet(thisMac$);
  const hiddenSections = switchedOffSections(
    useGet(customShortcutsEnabled$),
    showDebug,
    useGet(desktopWorkspaceMode$),
    mac,
  );

  // If the user lost admin while the dialog is open, fall back to a safe section
  const availableSection = resolveAvailableSettingsSection(
    mac?.settings &&
      (activeSection === "this-mac" ||
        (activeSection === "chrome-extension" && !mac.chromeAvailable))
      ? "app-general"
      : activeSection,
    isAdmin,
  );
  const resolvedSection: SettingsSection = hiddenSections.has(availableSection)
    ? "preference"
    : availableSection;
  return {
    hiddenSections,
    isAdmin,
    showUsageDashboard,
    resolvedSection,
  };
}

function SettingsDialog({
  open,
  onOpenChange,
  onOpenChangeComplete,
}: SettingsDialogProps) {
  const { t } = useTranslation();
  const { hiddenSections, isAdmin, showUsageDashboard, resolvedSection } =
    useSettingsNavigation();
  const setActiveSection = useSet(setSettingsActiveSection$);
  const signal = useGet(pageSignal$);
  const syncGuide = useSet(feishuGuideCanvas.syncLayout$);
  const system = shortcutSystemName(useGet(editableShortcutPlatform$));
  const meta = sectionMetaFor(resolvedSection, showUsageDashboard, system);
  const SectionComponent = SECTION_CONFIG[resolvedSection].Component;
  const detail = useGet(channelDetail$);
  const channel = resolvedSection === "channels" ? detail : null;
  const reviewing = useLastResolved(reviewingChannelBot$);
  const expanded = !!channel?.bot && reviewing === true;

  return (
    <Dialog
      open={open}
      onOpenChange={onOpenChange}
      onOpenChangeComplete={onOpenChangeComplete}
    >
      <DialogContent
        closeLabel={t(($) => {
          return $.settings.shared.close;
        })}
        maxWidth={expanded ? 1440 : 1200}
        animateWidth
        onTransitionEnd={(event) => {
          if (
            expanded &&
            event.currentTarget === event.target &&
            event.propertyName === "max-width"
          ) {
            syncGuide();
          }
        }}
        height="fill"
        contentClassName="flex flex-col p-0 gap-0 overflow-hidden bg-card"
      >
        <DialogTitle className="sr-only">
          {t(($) => {
            return $.settings.dialog.title;
          })}
        </DialogTitle>
        <DialogDescription className="sr-only">
          {t(($) => {
            return $.settings.dialog.description;
          })}
        </DialogDescription>

        <div className="flex flex-col sm:flex-row h-full min-h-0">
          <div hidden={expanded} className={expanded ? "hidden" : "contents"}>
            <SettingsDialogNavigation
              groups={buildSidebarGroups(hiddenSections, isAdmin)}
              resolvedSection={resolvedSection}
              showUsageDashboard={showUsageDashboard}
              onSectionChange={(section) => {
                detach(setActiveSection(section, signal), Reason.DomCallback);
              }}
            />
          </div>
          {/* Keep the channel grid and bot FAQ mounted across a guide visit. */}
          <div
            hidden={!!channel}
            className={cn(
              "relative flex-1 min-w-0 min-h-0 flex flex-col overflow-hidden bg-background",
              channel && "hidden",
            )}
          >
            {resolvedSection !== "model" && (
              <header className="shrink-0 px-4 sm:px-10 pt-6 sm:pt-8 pb-1">
                <div
                  className={cn(
                    "flex min-h-7 items-center gap-2",
                    (resolvedSection === "my-okou" ||
                      resolvedSection === "tools" ||
                      resolvedSection === "computers") &&
                      "max-sm:hidden",
                  )}
                >
                  <h2 className="hidden h-7 items-center text-xl font-semibold tracking-tight text-foreground sm:flex">
                    {meta.title}
                  </h2>
                </div>
                <p className="mt-1 max-w-3xl text-sm text-muted-foreground">
                  {meta.description}
                  {resolvedSection === "tools" && (
                    <>
                      {" "}
                      <ToolUsageLink />
                    </>
                  )}
                </p>
              </header>
            )}
            <div
              className={cn(
                "flex-1 overflow-y-auto px-4 sm:px-10 pt-4 sm:pt-6 pb-10 [scrollbar-gutter:stable]",
                resolvedSection === "model" && "pt-6 sm:pt-8",
                (resolvedSection === "invoices" ||
                  resolvedSection === "people") &&
                  "flex min-h-0 flex-col overflow-hidden",
              )}
            >
              <SectionComponent />
            </div>
          </div>
          {channel && (
            <ViewLifetime key={channel.platform} value={channel.signal}>
              <div className="flex min-h-0 min-w-0 flex-1 flex-col overflow-hidden bg-background">
                <div
                  hidden={!!channel.bot}
                  className={channel.bot ? "hidden" : "contents"}
                >
                  <FeishuSettingsPage />
                </div>
                {channel.bot && <FeishuSetupPage />}
              </div>
            </ViewLifetime>
          )}
        </div>
      </DialogContent>
    </Dialog>
  );
}
