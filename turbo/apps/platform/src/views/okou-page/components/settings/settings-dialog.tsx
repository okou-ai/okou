// oxlint-disable max-lines-per-function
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
import { useLastResolved, useGet, useSet } from "ccstate-react";
import {
  Bug,
  Building,
  Coins,
  Cpu,
  CreditCard,
  History,
  MessageCircle,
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

import { featureSwitches$ } from "../../../../signals/external/feature-switch.ts";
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
import { ChatSection } from "./sections/chat-section.tsx";
import { CreditBalanceSection } from "./sections/credit-balance-section.tsx";
import { DebugSection } from "./sections/debug-section.tsx";
import { GeneralSection } from "./sections/general-section.tsx";
import { InvoicesSection } from "./sections/invoices-section.tsx";
import { ModelSection } from "./sections/model-section.tsx";
import { ToolsSection } from "./sections/paid-tools-section.tsx";
import { PeopleSection } from "./sections/people-section.tsx";
import { PreferenceSection } from "./sections/preference-section.tsx";
import { WalletSection } from "./sections/wallet-section.tsx";
import { UsageRecordsSection } from "./sections/usage-records-section.tsx";
import { MyOkouSection } from "./sections/my-okou-section.tsx";
import { AuditHistorySection } from "../../../audit-page/audit-history-page.tsx";

type NavIcon = (props: { size?: number; className?: string }) => ReactNode;

interface SettingsDialogProps {
  readonly open: boolean;
  readonly onOpenChange: (open: boolean) => void;
  readonly onOpenChangeComplete: (open: boolean) => void;
}

interface SidebarItem {
  id: SettingsSection;
  label: string;
  icon: NavIcon;
}

interface SidebarGroup {
  label: string;
  items: readonly SidebarItem[];
}

const SECTION_COMPONENTS = {
  preference: PreferenceSection,
  "my-okou": MyOkouSection,
  chat: ChatSection,
  tools: ToolsSection,
  model: ModelSection,
  debug: DebugSection,
  general: GeneralSection,
  people: PeopleSection,
  billing: () => {
    return <BillingSection />;
  },
  usage: CreditBalanceSection,
  "usage-records": UsageRecordsSection,
  invoices: InvoicesSection,
  wallet: WalletSection,
  "access-history": AuditHistorySection,
} as const satisfies Record<SettingsSection, () => ReactNode>;

function SectionContent({ section }: { section: SettingsSection }) {
  const Component = SECTION_COMPONENTS[section];
  return <Component />;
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

// A section whose feature switch is off is left out of the sidebar, and a link
// that names it opens Preference instead.
function switchedOffSections(
  showDebug: boolean,
  showAccessHistory: boolean,
): ReadonlySet<SettingsSection> {
  const hidden = new Set<SettingsSection>();
  if (!showDebug) {
    hidden.add("debug");
  }
  if (!showAccessHistory) {
    hidden.add("access-history");
  }
  return hidden;
}

function SettingsDialog({
  open,
  onOpenChange,
  onOpenChangeComplete,
}: SettingsDialogProps) {
  const { t } = useTranslation();
  const activeSection = useGet(settingsActiveSection$);
  const setActiveSection = useSet(setSettingsActiveSection$);
  const signal = useGet(pageSignal$);
  const features = useLastResolved(featureSwitches$);
  const isAdmin = useLastResolved(isOrgAdmin$) ?? false;
  const showDebug = features?.[FeatureSwitchKey.OkouDebug] ?? false;
  const showUsageDashboard =
    features?.[FeatureSwitchKey.UsageSubscriptionTokens] ?? false;
  const hiddenSections = switchedOffSections(
    showDebug,
    features?.[FeatureSwitchKey.AuditEvents] ?? false,
  );

  const sectionMeta = {
    "my-okou": {
      title: t(($) => {
        return $.myOkou.title;
      }),
      description: t(($) => {
        return $.myOkou.proactiveSettings.description;
      }),
    },
    preference: {
      title: t(($) => {
        return $.settings.dialog.sections.preference.title;
      }),
      description: t(($) => {
        return $.settings.dialog.sections.preference.description;
      }),
    },
    chat: {
      title: t(($) => {
        return $.settings.preferences.chat.sectionTitle;
      }),
      description: t(($) => {
        return $.settings.preferences.chat.description;
      }),
    },
    tools: {
      title: t(($) => {
        return $.settings.dialog.sections.tools.title;
      }),
      description: t(($) => {
        return $.settings.paidTools.description;
      }),
    },
    model: {
      title: t(($) => {
        return $.settings.dialog.sections.model.title;
      }),
      description: t(($) => {
        return $.settings.dialog.sections.model.autoDescription;
      }),
    },
    debug: {
      title: t(($) => {
        return $.settings.dialog.sections.debug.title;
      }),
      description: t(($) => {
        return $.settings.dialog.sections.debug.description;
      }),
    },
    general: {
      title: t(($) => {
        return $.settings.dialog.sections.general.title;
      }),
      description: t(($) => {
        return $.settings.dialog.sections.general.description;
      }),
    },
    people: {
      title: t(($) => {
        return $.settings.dialog.sections.people.title;
      }),
      description: t(($) => {
        return $.settings.dialog.sections.people.description;
      }),
    },
    billing: {
      title: t(($) => {
        return $.settings.dialog.sections.billing.title;
      }),
      description: t(($) => {
        return $.settings.dialog.sections.billing.description;
      }),
    },
    usage: {
      title: t(($) => {
        return $.settings.dialog.sections.usage.balanceTitle;
      }),
      description: t(($) => {
        return $.settings.dialog.sections.usage.balanceDescription;
      }),
    },
    "usage-records": {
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
    },
    wallet: {
      title: t(($) => {
        return $.settings.wallet.title;
      }),
      description: t(($) => {
        return $.settings.wallet.scope;
      }),
    },
    invoices: {
      title: t(($) => {
        return $.settings.dialog.sections.invoices.title;
      }),
      description: t(($) => {
        return $.settings.dialog.sections.invoices.description;
      }),
    },
    "access-history": {
      title: t(($) => {
        return $.auditHistory.title;
      }),
      description: t(($) => {
        return $.auditHistory.description;
      }),
    },
  } satisfies Record<SettingsSection, { title: string; description: string }>;
  const personalItems: readonly SidebarItem[] = [
    {
      id: "preference",
      label: sectionMeta.preference.title,
      icon: SlidersHorizontal,
    },
    {
      id: "my-okou",
      label: sectionMeta["my-okou"].title,
      icon: UserRound,
    },
    {
      id: "chat",
      label: sectionMeta.chat.title,
      icon: MessageCircle,
    },
    {
      id: "tools",
      label: sectionMeta.tools.title,
      icon: Wrench,
    },
    {
      id: "access-history",
      label: sectionMeta["access-history"].title,
      icon: ShieldCheck,
    },
    { id: "debug", label: sectionMeta.debug.title, icon: Bug },
    {
      id: "wallet",
      label: sectionMeta.wallet.title,
      icon: Wallet,
    },
  ];
  const personalGroup: SidebarGroup = {
    label: t(($) => {
      return $.settings.dialog.groups.personal;
    }),
    items: personalItems.filter((item) => {
      return !hiddenSections.has(item.id);
    }),
  };
  const workspaceGroup: SidebarGroup = {
    label: t(($) => {
      return $.settings.dialog.groups.workspace;
    }),
    items: [
      {
        id: "general",
        label: sectionMeta.general.title,
        icon: Building,
      },
      { id: "people", label: sectionMeta.people.title, icon: Users },
    ],
  };
  const modelsGroup: SidebarGroup = {
    label: t(($) => {
      return $.settings.dialog.groups.models;
    }),
    items: [{ id: "model", label: sectionMeta.model.title, icon: Cpu }],
  };
  const billingGroup: SidebarGroup = {
    label: t(($) => {
      return $.settings.dialog.groups.billing;
    }),
    items: [
      {
        id: "usage" as const,
        label: sectionMeta.usage.title,
        icon: Coins,
      },
      {
        id: "usage-records" as const,
        label: sectionMeta["usage-records"].title,
        icon: History,
      },
      ...(isAdmin
        ? [
            {
              id: "billing" as const,
              label: sectionMeta.billing.title,
              icon: CreditCard,
            },
            {
              id: "invoices" as const,
              label: sectionMeta.invoices.title,
              icon: ReceiptText,
            },
          ]
        : []),
    ],
  };
  const sidebarGroups: readonly SidebarGroup[] = [
    personalGroup,
    ...(isAdmin ? [workspaceGroup] : []),
    modelsGroup,
    ...(billingGroup.items.length > 0 ? [billingGroup] : []),
  ];

  const sectionItems = sidebarGroups.flatMap((group) => {
    return group.items.map((item) => {
      return { value: item.id, label: item.label };
    });
  });

  // If the user lost admin while the dialog is open, fall back to a safe section
  const availableSection = resolveAvailableSettingsSection(
    activeSection,
    isAdmin,
  );
  const resolvedSection: SettingsSection = hiddenSections.has(availableSection)
    ? "preference"
    : availableSection;
  const meta = sectionMeta[resolvedSection];

  const handleSectionChange = (section: SettingsSection) => {
    setActiveSection(section, signal);
  };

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
        maxWidth={1200}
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
          {/* Mobile: dropdown nav */}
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
                  handleSectionChange(section.value);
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

          {/* Desktop: sidebar nav */}
          <nav className="hidden sm:flex sm:flex-col w-52 shrink-0 p-3 pt-3 pb-4 gap-4 overflow-y-auto border-r border-r-gray-300 bg-[hsl(var(--gray-0))]">
            {sidebarGroups.map((group) => {
              return (
                <div key={group.label} className="shrink-0">
                  <div className="h-7 flex items-center pl-2">
                    <span className="text-[13px] leading-4 text-sidebar-foreground/50 font-medium">
                      {group.label}
                    </span>
                  </div>
                  <div className="flex flex-col gap-1">
                    {group.items.map((item) => {
                      const Icon = item.icon;
                      const isActive = resolvedSection === item.id;
                      return (
                        <button
                          key={item.id}
                          type="button"
                          onClick={() => {
                            handleSectionChange(item.id);
                          }}
                          className={cn(
                            "flex w-full h-8 items-center gap-2 rounded-lg p-2 text-left text-sm leading-5 transition-colors duration-200 focus-visible:bg-state-hover focus-visible:outline-none",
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
                          <span className="truncate">{item.label}</span>
                        </button>
                      );
                    })}
                  </div>
                </div>
              );
            })}
          </nav>

          {/* Content area */}
          <div className="relative flex-1 min-w-0 min-h-0 flex flex-col overflow-hidden bg-background">
            {resolvedSection !== "model" && (
              <header className="shrink-0 px-4 sm:px-10 pt-6 sm:pt-8 pb-1">
                <div
                  className={cn(
                    "flex min-h-7 items-center gap-2",
                    resolvedSection === "my-okou" && "max-sm:hidden",
                  )}
                >
                  <h2 className="hidden h-7 items-center text-xl font-semibold tracking-tight text-foreground sm:flex">
                    {meta.title}
                  </h2>
                </div>
                <p className="mt-1 max-w-3xl text-sm text-muted-foreground">
                  {meta.description}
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
              <SectionContent section={resolvedSection} />
            </div>
          </div>
        </div>
      </DialogContent>
    </Dialog>
  );
}
