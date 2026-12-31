import { WorkspaceTabs } from "./workspace-tabs.tsx";
import { useGet, useLoadable, useLastLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Button,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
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
  Terminal,
  Route,
  Zap,
} from "lucide-react";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import {
  activatePanelTab$,
  activePanelTabId$,
  closePanelTab$,
  hiddenPanelCount$,
  panelTabs$,
} from "../../signals/chat-page/panel-tabs.ts";
import type { PanelTab } from "../../signals/external/panel-tab-store.ts";

const icons = {
  start: PanelRight,
  skill: Route,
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

function TabStrip({ tabs }: { readonly tabs: readonly PanelTab[] }) {
  const { t } = useTranslation();
  const activeId = useGet(activePanelTabId$);
  const activate = useSet(activatePanelTab$);
  const close = useSet(closePanelTab$);
  if (!activeId || tabs.length < 2) {
    return null;
  }
  return (
    <WorkspaceTabs
      placement="panel"
      tabs={tabs}
      activeId={activeId}
      label={t(($) => {
        return $.appShell.panelTabs;
      })}
      activate={activate}
      close={close}
      renderName={(tab) => {
        return <TabName tab={tab} />;
      }}
      pinned={(tab) => {
        return new URLSearchParams(tab.query).get("pnl_pinned") === "1";
      }}
    />
  );
}

function PanelTabList() {
  const result = useLastLoadable(panelTabs$);
  return result.state === "hasData" ? (
    <TabStrip tabs={result.data.tabs} />
  ) : null;
}

function PanelTabMenu() {
  const result = useLoadable(panelTabs$);
  return result.state === "hasData" ? (
    <TabMenu tabs={result.data.tabs} />
  ) : null;
}

export function PanelTabs({ menu = false }: { readonly menu?: boolean }) {
  const session = useGet(authenticatedSessionKey$);
  return menu ? <PanelTabMenu key={session} /> : <PanelTabList key={session} />;
}
