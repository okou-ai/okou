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
import type { TFunction } from "i18next";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";

import { ASSISTANT_NAME } from "../../../../signals/branding.ts";
import { desktopWorkspaceMode$ } from "../../../../signals/okou-page/workspace-sidebar-mode.ts";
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
import { SettingsSearch, type SettingsPage } from "./settings-search.tsx";
import { PageScrollArea } from "../../../components/page-scroll-area.tsx";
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
  "my-okou": (t: TFunction<"common">) => {
    return {
      title: t(($) => {
        return $.myOkou.title;
      }),
      description: t(($) => {
        return $.myOkou.proactiveSettings.description;
      }),
    };
  },
  preference: (t: TFunction<"common">) => {
    return {
      title: t(($) => {
        return $.settings.dialog.sections.preference.title;
      }),
      description: t(($) => {
        return $.settings.dialog.sections.preference.description;
      }),
    };
  },
  shortcuts: (t: TFunction<"common">, system) => {
    return {
      title: t(($) => {
        return $.settings.shortcuts.title;
      }),
      description: system
        ? t(
            ($) => {
              return $.settings.shortcuts.description;
            },
            { system },
          )
        : t(($) => {
            return $.settings.shortcuts.web;
          }),
    };
  },
  chat: (t: TFunction<"common">) => {
    return {
      title: t(($) => {
        return $.settings.preferences.chat.sectionTitle;
      }),
      description: t(($) => {
        return $.settings.preferences.chat.description;
      }),
    };
  },
  "app-general": (t: TFunction<"common">) => {
    return {
      title: t(($) => {
        return $.settings.dialog.sections.general.title;
      }),
      description: t(($) => {
        return $.thisMac.generalDescription;
      }),
    };
  },
  "computer-use": (t: TFunction<"common">) => {
    return {
      title: t(($) => {
        return $.remoteControlSetup.computerUse;
      }),
      description: t(($) => {
        return $.thisMac.description;
      }),
    };
  },
  "chrome-extension": (t: TFunction<"common">) => {
    return {
      title: t(($) => {
        return $.thisMac.chrome;
      }),
      description: t(($) => {
        return $.thisMac.chromeHint;
      }),
    };
  },
  "this-mac": (t: TFunction<"common">) => {
    return {
      title: t(($) => {
        return $.thisMac.title;
      }),
      description: t(($) => {
        return $.thisMac.description;
      }),
    };
  },
  model: (t: TFunction<"common">) => {
    return {
      title: t(($) => {
        return $.settings.dialog.sections.model.title;
      }),
      description: t(($) => {
        return $.settings.dialog.sections.model.autoDescription;
      }),
    };
  },
  debug: (t: TFunction<"common">) => {
    return {
      title: t(($) => {
        return $.settings.dialog.sections.debug.title;
      }),
      description: t(($) => {
        return $.settings.dialog.sections.debug.description;
      }),
    };
  },
  general: (t: TFunction<"common">) => {
    return {
      title: t(($) => {
        return $.settings.dialog.sections.general.title;
      }),
      description: t(($) => {
        return $.settings.dialog.sections.general.description;
      }),
    };
  },
  computers: (t: TFunction<"common">) => {
    return {
      title: t(($) => {
        return $.computers.settings;
      }),
      description: t(($) => {
        return $.computers.rule;
      }),
    };
  },
  people: (t: TFunction<"common">) => {
    return {
      title: t(($) => {
        return $.settings.dialog.sections.people.title;
      }),
      description: t(($) => {
        return $.settings.dialog.sections.people.description;
      }),
    };
  },
  billing: (t: TFunction<"common">) => {
    return {
      title: t(($) => {
        return $.settings.dialog.sections.billing.title;
      }),
      description: t(($) => {
        return $.settings.dialog.sections.billing.description;
      }),
    };
  },
  usage: (t: TFunction<"common">) => {
    return {
      title: t(($) => {
        return $.settings.dialog.sections.usage.balanceTitle;
      }),
      description: t(($) => {
        return $.settings.dialog.sections.usage.balanceDescription;
      }),
    };
  },
  wallet: (t: TFunction<"common">) => {
    return {
      title: t(($) => {
        return $.settings.wallet.title;
      }),
      description: t(($) => {
        return $.settings.wallet.scope;
      }),
    };
  },
  invoices: (t: TFunction<"common">) => {
    return {
      title: t(($) => {
        return $.settings.dialog.sections.invoices.title;
      }),
      description: t(($) => {
        return $.settings.dialog.sections.invoices.description;
      }),
    };
  },
  "access-history": (t: TFunction<"common">) => {
    return {
      title: t(($) => {
        return $.auditHistory.title;
      }),
      description: t(($) => {
        return $.auditHistory.description;
      }),
    };
  },
  skills: (t: TFunction<"common">) => {
    return {
      title: t(($) => {
        return $.appShell.sidebar.workspace.skills;
      }),
      description: t(($) => {
        return $.workflows.list.directoryDescription;
      }),
    };
  },
  channels: (t: TFunction<"common">) => {
    return {
      title: t(($) => {
        return $.appShell.sidebar.rail.works;
      }),
      description: t(
        ($) => {
          return $.works.apps.description;
        },
        { displayName: ASSISTANT_NAME },
      ),
    };
  },
} as const satisfies Record<
  Exclude<SettingsSection, "usage-records" | "tools">,
  (
    t: TFunction<"common">,
    system: string | null,
  ) => { title: string; description: string }
>;

function sectionMetaFor(
  t: TFunction<"common">,
  section: SettingsSection,
  showUsageDashboard: boolean,
  system: string | null = null,
): { title: string; description: string } {
  if (section === "tools") {
    return {
      title: t(($) => {
        return $.settings.dialog.sections.tools.title;
      }),
      description: t(($) => {
        return $.settings.paidTools.description;
      }),
    };
  }
  if (section !== "usage-records") {
    return STATIC_SECTION_META[section](t, system);
  }
  return {
    title: showUsageDashboard
      ? t(($) => {
          return $.settings.dialog.sections.usage.usageDashboardTitle;
        })
      : t(($) => {
          return $.settings.dialog.sections.usage.usageTitle;
        }),
    description: showUsageDashboard
      ? t(($) => {
          return $.settings.dialog.sections.usage.usageDashboardDescription;
        })
      : t(($) => {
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
  t: TFunction<"common">,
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
      label: t(($) => {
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
      label: t(($) => {
        return $.settings.dialog.groups.app;
      }),
      sections: appSections,
    });
  }
  if (isAdmin) {
    groups.push({
      label: t(($) => {
        return $.settings.dialog.groups.workspace;
      }),
      sections: ["general", "people", "computers"],
    });
  }
  groups.push(
    {
      label: t(($) => {
        return $.settings.dialog.groups.models;
      }),
      sections: ["model"],
    },
    {
      label: t(($) => {
        return $.settings.dialog.groups.billing;
      }),
      sections: isAdmin
        ? ["usage", "usage-records", "billing", "invoices"]
        : ["usage", "usage-records"],
    },
  );
  return groups;
}

/** Every page in the navigation, in its order. */
function settingsPages(
  t: TFunction<"common">,
  english: TFunction<"common">,
  groups: readonly SidebarGroup[],
  showUsageDashboard: boolean,
  system: string | null,
): readonly SettingsPage[] {
  const hasAppGeneral = groups.some((group) => {
    return group.sections.includes("app-general");
  });
  return groups.flatMap((group) => {
    return group.sections.map((section) => {
      const meta = sectionMetaFor(t, section, showUsageDashboard, system);
      // Both groups have a General page, so those two also name their group.
      const shared =
        hasAppGeneral && (section === "app-general" || section === "general");
      return {
        ...meta,
        section,
        icon: SECTION_CONFIG[section].icon,
        label: shared ? group.label + " · " + meta.title : meta.title,
        englishTitle: sectionMetaFor(
          english,
          section,
          showUsageDashboard,
          system,
        ).title,
      };
    });
  });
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

/** On a phone the section list folds into one select. */
function SettingsSectionPicker({
  pages,
  resolvedSection,
  onSectionChange,
}: {
  readonly pages: readonly SettingsPage[];
  readonly resolvedSection: SettingsSection;
  readonly onSectionChange: (section: SettingsSection) => void;
}) {
  const { t } = useTranslation();
  const sectionItems = pages.map(({ section, label }) => {
    return { value: section, label };
  });

  return (
    <div className="sm:hidden shrink-0 px-4 pr-14 pt-4 pb-4 border-b border-b-gray-400 bg-background">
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
        <SelectTrigger
          className="h-9 w-full"
          aria-label={t(($) => {
            return $.settings.dialog.sectionNavigation;
          })}
        >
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
  );
}

function SettingsNavigation({
  groups,
  pages,
  resolvedSection,
  onSectionChange,
}: {
  readonly groups: readonly SidebarGroup[];
  readonly pages: readonly SettingsPage[];
  readonly resolvedSection: SettingsSection;
  readonly onSectionChange: (section: SettingsSection) => void;
}) {
  const { t } = useTranslation();
  return (
    <nav
      data-slot="settings-navigation"
      aria-label={t(($) => {
        return $.settings.dialog.sectionNavigation;
      })}
      className="relative isolate flex flex-col gap-4 [anchor-scope:--settings-section]"
    >
      {/* One selection travels between the rows, as it does in Tabs. Without
          anchor positioning the current row keeps its own fill. */}
      <span
        aria-hidden="true"
        className="pointer-events-none absolute top-[anchor(top)] left-[anchor(left)] -z-10 hidden h-[anchor-size(height)] w-[anchor-size(width)] rounded-lg bg-state-selected [position-anchor:--settings-section] supports-[anchor-scope:--settings-section]:block motion-safe:transition-[top,height] motion-safe:duration-250 motion-safe:ease-[cubic-bezier(0.32,0.72,0,1)]"
      />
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
              {pages
                .filter(({ section }) => {
                  return group.sections.includes(section);
                })
                .map(({ section, title, icon: Icon }) => {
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
                        "flex w-full h-8 items-center gap-2 rounded-lg p-2 text-left text-sm leading-5 transition-colors duration-200 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring",
                        wrapTitle && "h-auto min-h-8 py-1",
                        isActive
                          ? "bg-state-selected font-medium text-foreground [anchor-name:--settings-section] supports-[anchor-scope:--settings-section]:bg-transparent"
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
                        {title}
                      </span>
                    </button>
                  );
                })}
            </div>
          </div>
        );
      })}
    </nav>
  );
}

/**
 * One page under its title. The search field, the title and the close button
 * share one line, and both columns scroll from the same height under it. On a
 * phone the section picker already names the page.
 */
function SettingsPagePane({
  section,
  title,
  description,
  hidden,
}: {
  readonly section: SettingsSection;
  readonly title: string;
  readonly description: string;
  readonly hidden: boolean;
}) {
  const SectionComponent = SECTION_CONFIG[section].Component;
  return (
    <div
      hidden={hidden}
      className={cn(
        "relative flex min-h-0 min-w-0 flex-1 flex-col overflow-hidden bg-background",
        hidden && "hidden",
      )}
    >
      <h2 className="hidden h-14 shrink-0 truncate pt-5 pr-16 pl-10 text-xl font-semibold tracking-tight text-foreground sm:block">
        {title}
      </h2>
      <PageScrollArea
        key={section}
        className="scroll-pt-6 px-4 pt-6 pb-10 sm:px-10 sm:pt-0"
      >
        {/* A new page starts at its own top with one short entrance. */}
        <div className="motion-safe:animate-template-page-in">
          <p className="max-w-3xl pb-5 text-sm text-muted-foreground sm:pb-7">
            {description}
            {section === "tools" && (
              <>
                {" "}
                <ToolUsageLink />
              </>
            )}
          </p>
          <SectionComponent />
        </div>
      </PageScrollArea>
    </div>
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
  const { t, i18n } = useTranslation();
  const { hiddenSections, isAdmin, showUsageDashboard, resolvedSection } =
    useSettingsNavigation();
  const setActiveSection = useSet(setSettingsActiveSection$);
  const signal = useGet(pageSignal$);
  const syncGuide = useSet(feishuGuideCanvas.syncLayout$);
  const system = shortcutSystemName(useGet(editableShortcutPlatform$));
  const meta = sectionMetaFor(t, resolvedSection, showUsageDashboard, system);
  const groups = buildSidebarGroups(t, hiddenSections, isAdmin);
  const pages = settingsPages(
    t,
    i18n.getFixedT("en-US", "common"),
    groups,
    showUsageDashboard,
    system,
  );
  const onSectionChange = (section: SettingsSection) => {
    detach(setActiveSection(section, signal), Reason.DomCallback);
  };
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
        data-settings-dialog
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
        // Open on the dialog itself: focusing the first section would paint it
        // like a second selection next to the open one.
        initialFocus={() => {
          return document.querySelector<HTMLElement>("[data-settings-dialog]");
        }}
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
            <SettingsSectionPicker
              pages={pages}
              resolvedSection={resolvedSection}
              onSectionChange={onSectionChange}
            />
            <SettingsSearch pages={pages}>
              <SettingsNavigation
                groups={groups}
                pages={pages}
                resolvedSection={resolvedSection}
                onSectionChange={onSectionChange}
              />
            </SettingsSearch>
          </div>

          {/* Keep the channel grid and bot FAQ mounted across a guide visit. */}
          <SettingsPagePane
            section={resolvedSection}
            title={meta.title}
            description={meta.description}
            hidden={!!channel}
          />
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
