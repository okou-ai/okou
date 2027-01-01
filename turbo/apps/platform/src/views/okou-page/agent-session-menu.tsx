import { useGet, useLoadable, useSet } from "ccstate-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import {
  Bot,
  CircleAlert,
  Ellipsis,
  PanelRightOpen,
  ShieldCheck,
} from "lucide-react";
import type { RemoteDirectoryDevice } from "@okouai/api-contracts/contracts/remote-devices";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import {
  Button,
  cn,
  RunningIndicator,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuTrigger,
  DropdownMenuGroup,
  DropdownMenuItem,
  DropdownMenuLabel,
} from "@okouai/ui";
import { NodeActions } from "./remote-node-actions.tsx";
import { useDeviceAccessTime } from "./device-access-expiry.tsx";
import { SIDEBAR_MENU_REVEAL_CLASS } from "./sidebar-surface.ts";
import {
  remoteDeviceDirectory$,
  terminalDevice,
} from "../../signals/remote-device-directory.ts";
import { AgentIcon } from "./remote-agent.tsx";
import type { AgentSessionSignals } from "../../signals/agent-device.ts";
import { AgentStatus } from "./agent-status.tsx";
import {
  openPanelRemote$,
  openThreadRemote$,
} from "../../signals/chat-page/panel-coordinator.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  catalogRows,
  catalogHosts,
  catalogComputers$,
  openCatalogSession$,
  verifyCatalog$,
} from "../../signals/agent-catalog.ts";

// The popup is portaled outside the sidebar's autocapture boundary.
function AgentMenuContent({
  children,
  className,
}: {
  readonly children: ReactNode;
  readonly className: string;
}) {
  return (
    <DropdownMenuContent
      align="end"
      className={cn("ph-no-capture max-w-[var(--available-width)]", className)}
    >
      {children}
    </DropdownMenuContent>
  );
}

export function AgentSessionMenu({
  device,
  offline,
}: {
  readonly device: RemoteDirectoryDevice;
  readonly offline: boolean;
}) {
  const { t } = useTranslation();
  const hosts = catalogHosts(device);
  if (!hosts.length) {
    return null;
  }
  const title = t(($) => {
    return $.localAgent.home.title;
  });
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <Button
            variant="quiet"
            size="icon-sm"
            className="@xl:col-start-2"
            aria-label={`${title} · ${device.displayName}`}
            showTooltip
            highlightWhenOpen
          />
        }
      >
        <Bot aria-hidden />
      </DropdownMenuTrigger>
      <AgentMenuContent className="w-72">
        {hosts.map((host) => {
          return (
            <AgentSessionGroup
              key={host.id}
              id={host.id}
              label={hosts.length > 1 ? host.name : title}
              offline={offline}
            />
          );
        })}
      </AgentMenuContent>
    </DropdownMenu>
  );
}

function useComputerSessions(id: string) {
  const computer = useGet(catalogComputers$)?.find((host) => {
    return host.id === id;
  });
  const reading = computer?.reading;
  const sessions = computer ? catalogRows(computer) : [];
  return { reading, sessions };
}

function AgentSessionGroup({
  id,
  label,
  offline: directoryOffline,
}: {
  readonly id: string;
  readonly label: string;
  readonly offline: boolean;
}) {
  const { t } = useTranslation();
  const signal = useViewSignal();
  const verify = useSet(verifyCatalog$);
  const open = useSet(openCatalogSession$);
  const panel = useSet(openThreadRemote$);
  const { reading, sessions } = useComputerSessions(id);
  const offline =
    reading === "offline" || (reading === undefined && directoryOffline);
  return (
    <DropdownMenuGroup>
      <DropdownMenuLabel className="truncate">{label}</DropdownMenuLabel>
      {sessions.map((session) => {
        return (
          <DropdownMenuItem
            key={session.key}
            onClick={() => {
              open(session);
            }}
          >
            <AgentIcon agent={session.agent} />
            <span className="flex-1 truncate">{session.name}</span>
            <AgentStatus session={session} />
          </DropdownMenuItem>
        );
      })}
      {!sessions.length && !offline && (
        <DropdownMenuItem
          onClick={() => {
            panel(undefined, { type: "agent", deviceId: id });
          }}
        >
          <PanelRightOpen />
          {t(($) => {
            return $.chat.sidebar.openInSidePanel;
          })}
        </DropdownMenuItem>
      )}
      {reading === "subscribing" && (
        <DropdownMenuItem disabled>
          {t(($) => {
            return $.localAgent.home.syncing;
          })}
        </DropdownMenuItem>
      )}
      {reading === "disconnected" && !offline && (
        <DropdownMenuItem disabled>
          {t(($) => {
            return $.localAgent.home.failed;
          })}
        </DropdownMenuItem>
      )}
      {reading === "verify" && (
        <DropdownMenuItem
          onClick={() => {
            detach(verify(id, signal), Reason.DomCallback);
          }}
        >
          <ShieldCheck />
          {t(($) => {
            return $.localAgent.home.verify;
          })}
        </DropdownMenuItem>
      )}
      {offline && !sessions.length && (
        <DropdownMenuItem disabled>
          {t(($) => {
            return $.localAgent.home.offline;
          })}
        </DropdownMenuItem>
      )}
    </DropdownMenuGroup>
  );
}

export function AgentRowMenu({
  session,
}: {
  readonly session: AgentSessionSignals;
}) {
  const { t } = useTranslation();
  const row = useGet(session.row$);
  const indicator =
    row.state === "working" ? (
      <RunningIndicator />
    ) : row.state === "blocked" || row.state === "error" ? (
      <CircleAlert
        className={
          row.state === "error"
            ? "text-destructive"
            : "text-amber-700 dark:text-amber-400"
        }
      />
    ) : null;
  return (
    <div className="relative flex items-center">
      {row.computer && (
        <span
          aria-hidden
          className={cn(
            "pointer-events-none max-w-24 truncate text-xs text-nav-copy-muted",
            indicator
              ? "pr-1"
              : "pr-2 md:[@media(hover:hover)_and_(pointer:fine)]:-mr-7 md:[@media(hover:hover)_and_(pointer:fine)]:group-hover:opacity-0 md:[@media(hover:hover)_and_(pointer:fine)]:group-focus-within:opacity-0 md:[@media(hover:hover)_and_(pointer:fine)]:group-has-[[data-popup-open]]:opacity-0",
          )}
        >
          {row.computer}
        </span>
      )}
      <DropdownMenu>
        <DropdownMenuTrigger
          render={
            <Button
              variant="quiet"
              size="icon-sm"
              iconSize="md"
              highlightWhenOpen
              className={cn(
                "group/agent-menu shrink-0 pointer-coarse:size-11 pointer-coarse:before:inset-0",
                !indicator && SIDEBAR_MENU_REVEAL_CLASS,
              )}
              aria-label={t(
                ($) => {
                  return $.appShell.sidebar.workspace.more;
                },
                { name: row.name + " · " + row.computer },
              )}
            />
          }
        >
          {indicator && (
            <span
              aria-hidden
              className="flex group-hover:hidden group-focus-visible/agent-menu:hidden group-data-[popup-open]/agent-menu:hidden"
            >
              {indicator}
            </span>
          )}
          <Ellipsis
            aria-hidden
            className={
              indicator
                ? "hidden group-hover:block group-focus-visible/agent-menu:block group-data-[popup-open]/agent-menu:block"
                : undefined
            }
          />
        </DropdownMenuTrigger>
        <AgentMenuContent className="w-60">
          <DropdownMenuGroup>
            <DropdownMenuLabel>
              <span className="flex items-center gap-2">
                <span
                  dir="auto"
                  className="min-w-0 flex-1 wrap-anywhere text-sm text-foreground"
                >
                  {row.computer}
                </span>
                <AgentStatus session={row} />
              </span>
              {row.folderLabel && (
                <span dir="auto" className="block wrap-anywhere">
                  {row.folderLabel}
                </span>
              )}
            </DropdownMenuLabel>
            <AgentDeviceActions session={session} />
          </DropdownMenuGroup>
        </AgentMenuContent>
      </DropdownMenu>
    </div>
  );
}

// Resolve capabilities only inside the open menu. Listing sessions needs
// only the lightweight Agent host index, even with many computers.
function AgentDeviceActions({
  session,
}: {
  readonly session: AgentSessionSignals;
}) {
  const directory = useLoadable(remoteDeviceDirectory$);
  const time = useDeviceAccessTime();
  const open = useSet(openPanelRemote$);
  if (directory.state !== "hasData") {
    return null;
  }
  const { device, connection, agent } = terminalDevice(
    directory.data,
    session.deviceId,
  );
  if (!device || device.sharedWithMe || !connection || !agent) {
    return null;
  }
  return (
    <NodeActions device={device} connection={connection} time={time}>
      {(type, Icon, label) => {
        return (
          <DropdownMenuItem
            key={type}
            onClick={() => {
              open({ type, deviceId: session.deviceId });
            }}
          >
            <Icon aria-hidden />
            {label}
          </DropdownMenuItem>
        );
      }}
    </NodeActions>
  );
}
