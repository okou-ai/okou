import { revealViewTab$ } from "../../signals/view-router.ts";
import { useGet, useLoadable, useLastLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Button,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
  PanelAction,
  Tabs,
  TabsList,
  TabsTrigger,
  cn,
} from "@okouai/ui";
import {
  AppWindow,
  Bot,
  ChevronDown,
  FileText,
  Folder,
  Globe,
  Image,
  Mail,
  MessageSquare,
  Monitor,
  PanelRight,
  Paperclip,
  Pin,
  Terminal,
  X,
  Zap,
} from "lucide-react";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import {
  activatePanelTab$,
  activePanelTab$,
  closePanelTab$,
  hiddenPanelCount$,
  panelLabel,
  panelTitle$,
  savedPanelTabs$,
} from "../../signals/chat-page/panel-tabs.ts";
import type { PanelTab } from "../../signals/external/panel-tab-store.ts";

const icons = {
  start: PanelRight,
  chat: MessageSquare,
  sharedThread: MessageSquare,
  artifact: FileText,
  artifacts: Folder,
  attachment: Paperclip,
  image: Image,
  device: Monitor,
  dashboard: Monitor,
  desktop: Monitor,
  computers: Monitor,
  queue: Monitor,
  terminal: Terminal,
  agent: Bot,
  project: Folder,
  mail: Mail,
  mails: Mail,
  "mail-batch": Mail,
  browser: Globe,
  automations: Zap,
} as const;

function TabName({ tab }: { readonly tab: PanelTab }) {
  const Icon = icons[tab.icon];
  return (
    <>
      <Icon aria-hidden />
      <span className="truncate">{tab.title}</span>
    </>
  );
}

function TabMenu({ tabs }: { readonly tabs: readonly PanelTab[] }) {
  const { t } = useTranslation();
  const count = useLoadable(hiddenPanelCount$);
  const activate = useSet(activatePanelTab$);
  if (!tabs.length) {
    return null;
  }
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <Button
            size="sm"
            variant="quiet"
            className="gap-1 px-2 text-muted-foreground"
            aria-label={t(($) => {
              return $.appShell.panelTabs;
            })}
          />
        }
      >
        <AppWindow aria-hidden />
        {count.state === "hasData" ? count.data : tabs.length}
        <ChevronDown aria-hidden />
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end" className="max-w-72">
        {tabs.map((tab) => {
          return (
            <DropdownMenuItem
              key={tab.id}
              onClick={() => {
                activate(tab);
              }}
            >
              <TabName tab={tab} />
            </DropdownMenuItem>
          );
        })}
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function TabStrip({
  tabs,
  active,
}: {
  readonly tabs: readonly PanelTab[];
  readonly active: PanelTab;
}) {
  const { t } = useTranslation();
  const activate = useSet(activatePanelTab$);
  const close = useSet(closePanelTab$);
  const reveal = useSet(revealViewTab$);
  if (tabs.length < 2) {
    return null;
  }
  return (
    <Tabs
      value={active.id}
      onValueChange={(id) => {
        const next = tabs.find((tab) => {
          return tab.id === id;
        });
        if (next && next.id !== active.id) {
          activate(next);
        }
      }}
      className="shrink-0 border-b border-border bg-background px-2 py-1.5"
    >
      <TabsList
        variant="plain"
        aria-label={t(($) => {
          return $.appShell.panelTabs;
        })}
        className="flex h-8 w-full justify-start overflow-x-auto"
      >
        {tabs.map((tab, index) => {
          const pinned =
            new URLSearchParams(tab.query).get("pnl_pinned") === "1";
          const selected = tab.id === active.id;
          return (
            <div
              key={tab.id}
              ref={selected ? reveal : undefined}
              className="group/tab relative h-full min-w-24 max-w-48 shrink"
            >
              <TabsTrigger
                value={tab.id}
                className="w-full justify-start px-2 pr-8 text-[13px]"
                onKeyDown={(event) => {
                  if (event.key === "Delete") {
                    event.preventDefault();
                    close(tab.id, tabs[index + 1] ?? tabs[index - 1]);
                  }
                }}
              >
                <TabName tab={tab} />
              </TabsTrigger>
              <span className="absolute inset-y-0 right-1 flex items-center">
                {pinned && (
                  <Pin
                    aria-hidden
                    className="pointer-events-none absolute size-3.5 justify-self-center fill-current text-muted-foreground group-focus-within/tab:hidden group-hover/tab:hidden pointer-coarse:hidden left-1"
                  />
                )}
                <PanelAction
                  className={cn(
                    "size-6 text-muted-foreground hover:text-foreground",
                    (pinned || !selected) &&
                      "pointer-fine:opacity-0 pointer-fine:group-hover/tab:opacity-100 pointer-fine:group-focus-within/tab:opacity-100",
                  )}
                  aria-label={t(
                    ($) => {
                      return $.artifacts.actions.closeNamed;
                    },
                    { title: tab.title },
                  )}
                  onClick={() => {
                    close(tab.id, tabs[index + 1] ?? tabs[index - 1]);
                  }}
                >
                  <X />
                </PanelAction>
              </span>
            </div>
          );
        })}
      </TabsList>
    </Tabs>
  );
}

function WorkspaceTabs({
  menu,
  saved,
}: {
  readonly menu: boolean;
  readonly saved: readonly PanelTab[];
}) {
  const current = useGet(activePanelTab$);
  const name = useLoadable(panelTitle$);
  const tabs = [...saved];
  if (current) {
    const index = tabs.findIndex((tab) => {
      return tab.id === current.id;
    });
    const title =
      (name.state === "hasData" && name.data) ||
      tabs[index]?.title ||
      panelLabel(current.icon);
    const active = { ...current, title };
    // Restoring a tab reuses its slot, but the URL owns the live parameters.
    tabs[index === -1 ? tabs.length : index] = active;
    if (!menu) {
      return <TabStrip tabs={tabs} active={active} />;
    }
  }
  return menu ? <TabMenu tabs={tabs} /> : null;
}

function PanelTabList() {
  const saved = useLastLoadable(savedPanelTabs$);
  return saved.state === "hasData" ? (
    <WorkspaceTabs menu={false} saved={saved.data} />
  ) : null;
}

function PanelTabMenu() {
  const saved = useLoadable(savedPanelTabs$);
  return saved.state === "hasData" ? (
    <WorkspaceTabs menu saved={saved.data} />
  ) : null;
}

export function PanelTabs({ menu = false }: { readonly menu?: boolean }) {
  const session = useGet(authenticatedSessionKey$);
  return menu ? <PanelTabMenu key={session} /> : <PanelTabList key={session} />;
}
