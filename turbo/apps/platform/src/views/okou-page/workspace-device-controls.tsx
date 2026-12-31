import {
  Button,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuTrigger,
  DropdownMenuItem,
  DropdownMenuSeparator,
  PanelHeader,
} from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Check,
  ChevronDown,
  Laptop,
  LayoutDashboard,
  Monitor,
  MousePointer2,
  Plus,
  Smartphone,
  SquareTerminal,
  X,
  Bot,
} from "lucide-react";
import type {
  RemoteDirectoryDevice,
  RemoteDeviceConnection,
} from "@okouai/api-contracts/contracts/remote-devices";
import type { NodeTool } from "../../signals/panel-routes.ts";
import { nodePanel } from "../../signals/remote-node.ts";
import { workspaceModeEnabled$ } from "../../signals/external/feature-switch.ts";
import { RemoteDeviceSwitcher } from "./remote-device-switcher.tsx";
import { DesktopMenu, RemotePanelActions } from "./remote-desktop.tsx";
import { SidebarDesktopControls } from "./remote-session-bar.tsx";
import { agentNames } from "../../signals/agent-catalog.ts";
import { AgentIcon, AgentActions } from "./remote-agent.tsx";
import { AgentStatus } from "./agent-status.tsx";
import { ProjectMenu } from "../projects/project-git.tsx";

interface Props {
  readonly device: RemoteDirectoryDevice;
  readonly connection?: RemoteDeviceConnection;
  readonly tool: NodeTool;
  readonly terminal?: boolean;
  readonly desktop?: boolean;
  readonly agent?: boolean;
  readonly popout?: string | (() => void);
  readonly onClose: () => void;
}

function ShellActions({ id }: { readonly id: string }) {
  const { t } = useTranslation();
  const send = useSet(nodePanel.terminal.terminalAction$);
  const take = useSet(nodePanel.terminal.take$);
  const stop = useSet(nodePanel.terminal.stopInput$);
  const input = useGet(nodePanel.terminal.inputEnabled$);
  return (
    <>
      <DropdownMenuSeparator />
      <DropdownMenuItem
        onClick={() => {
          if (input) {
            stop();
          } else {
            take();
          }
        }}
      >
        <MousePointer2 />
        {t(($) => {
          return input ? $.remoteDesktop.release : $.remoteDesktop.control;
        })}
      </DropdownMenuItem>
      <DropdownMenuItem
        onClick={() => {
          return send({ type: "end", id });
        }}
      >
        <X />
        {t(($) => {
          return $.webTerminal.end;
        })}
      </DropdownMenuItem>
    </>
  );
}
function AgentMenu({ tool }: Pick<Props, "tool">) {
  const { t } = useTranslation();
  const select = useSet(nodePanel.select$);
  const { name, sessions } = useGet(nodePanel.agent.view$);
  return (
    <>
      <DropdownMenuSeparator />
      <DropdownMenuItem
        onClick={() => {
          return select("agent");
        }}
      >
        <Bot />
        {t(($) => {
          return $.remoteDevices.localAgents;
        })}
        {tool === "agent" && !name && <Check className="ms-auto" />}
      </DropdownMenuItem>
      {sessions
        .filter((s) => {
          return s.state !== "ended";
        })
        .map((s) => {
          return (
            <DropdownMenuItem
              key={s.name}
              title={agentNames[s.agent] + " · " + s.cwd}
              onClick={() => {
                return select("agent", s.name);
              }}
            >
              <AgentIcon agent={s.agent} />
              <span className="truncate" dir="auto">
                {s.name}
              </span>
              <AgentStatus session={s} />
              {tool === "agent" && s.name === name && (
                <Check className="ms-auto" />
              )}
            </DropdownMenuItem>
          );
        })}
      {tool === "agent" && <AgentActions panel={nodePanel.agent} />}
    </>
  );
}
function LiveSessions({
  tool,
  terminal,
  desktop,
  connected,
  label,
}: Pick<Props, "tool" | "terminal" | "desktop"> & {
  readonly connected: boolean;
  readonly label: (id: string) => string;
}) {
  const { t } = useTranslation();
  const select = useSet(nodePanel.select$);
  const create = useSet(nodePanel.newTerminal$);
  const { id, ids } = useGet(nodePanel.terminal.terminalView$);
  return (
    <>
      {" "}
      {(terminal || desktop) && <DropdownMenuSeparator />}
      {terminal &&
        ids.map((key) => {
          return (
            <DropdownMenuItem
              key={key}
              onClick={() => {
                return select("terminal", key);
              }}
            >
              <SquareTerminal />
              <span className="truncate" dir="auto">
                {label(key)}
              </span>
              {tool === "terminal" && key === id && (
                <Check className="ms-auto" />
              )}
            </DropdownMenuItem>
          );
        })}
      {desktop && connected && (
        <DropdownMenuItem
          onClick={() => {
            return select("desktop");
          }}
        >
          <Monitor />
          {t(($) => {
            return $.remoteDesktop.title;
          })}
          {tool === "desktop" && <Check className="ms-auto" />}
        </DropdownMenuItem>
      )}
      {terminal && (
        <DropdownMenuItem onClick={create}>
          <Plus />
          {t(($) => {
            return $.webTerminal.create;
          })}
        </DropdownMenuItem>
      )}
      {desktop && !connected && tool !== "desktop" && (
        <DropdownMenuItem
          onClick={() => {
            return select("desktop");
          }}
        >
          <Plus />
          {t(($) => {
            return $.remoteDevices.newDesktop;
          })}
        </DropdownMenuItem>
      )}
    </>
  );
}
function Destination({ tool, terminal, desktop, agent, connection }: Props) {
  const { t } = useTranslation();
  const select = useSet(nodePanel.select$);

  const { id, ids, titles } = useGet(nodePanel.terminal.terminalView$);
  const { name } = useGet(nodePanel.agent.view$);
  const project = useGet(nodePanel.project$);
  const projects = useGet(nodePanel.localProjects$);
  const phase = useGet(nodePanel.desktop.phase$);
  const disconnect = useSet(nodePanel.disconnect$);
  const connected = phase === "watching" || phase === "controlling";
  const label = (key: string) => {
    return (
      titles?.[key]?.trim() ||
      t(
        ($) => {
          return $.webTerminal.numbered;
        },
        { number: ids.indexOf(key) + 1 },
      )
    );
  };
  const labels = {
    dashboard: t(($) => {
      return $.remoteDevices.dashboard;
    }),
    agent:
      name ??
      t(($) => {
        return $.remoteDevices.localAgents;
      }),
    project:
      project?.name ??
      t(($) => {
        return $.projects.projects;
      }),
    desktop: t(($) => {
      return $.remoteDesktop.title;
    }),
    terminal:
      id && ids.includes(id)
        ? label(id)
        : t(($) => {
            return $.webTerminal.title;
          }),
  };
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <Button
            size="sm"
            variant="quiet"
            className="min-w-0 shrink gap-1 px-2"
          >
            <span className="truncate" dir="auto">
              {labels[tool]}
            </span>
            <ChevronDown />
          </Button>
        }
      />
      <DropdownMenuContent localPortal align="start" className="w-60">
        <DropdownMenuItem
          onClick={() => {
            return select("dashboard");
          }}
        >
          <LayoutDashboard />
          {labels.dashboard}
          {tool === "dashboard" && <Check className="ms-auto" />}
        </DropdownMenuItem>
        {tool !== "project" && projects.length > 0 && (
          <DropdownMenuItem
            onClick={() => {
              select("project");
            }}
          >
            {t(($) => {
              return $.projects.projects;
            })}
          </DropdownMenuItem>
        )}
        {tool === "project" && (
          <>
            <DropdownMenuSeparator />
            <ProjectMenu />
          </>
        )}
        <LiveSessions
          tool={tool}
          terminal={terminal}
          desktop={desktop}
          connected={connected}
          label={label}
        />
        {agent && <AgentMenu tool={tool} />}
        {tool === "desktop" && connected && connection && (
          <>
            <DropdownMenuSeparator />
            <DesktopMenu
              connectionId={connection.id}
              signals={nodePanel.desktop}
              active={phase === "controlling"}
              onClose={disconnect}
            />
          </>
        )}
        {tool === "terminal" && id && <ShellActions id={id} />}
      </DropdownMenuContent>
    </DropdownMenu>
  );
}
export function WorkspaceDeviceControls(props: Props) {
  const { device, connection, tool, popout, onClose } = props;
  const { t } = useTranslation();
  const select = useSet(nodePanel.select$);
  const phase = useGet(nodePanel.desktop.phase$);
  const input = useGet(nodePanel.terminal.inputEnabled$);
  const stop = useSet(nodePanel.terminal.stopInput$);
  const unified = useGet(workspaceModeEnabled$);
  const Device = connection?.kind === "android" ? Smartphone : Laptop;
  const identity = (
    <>
      <Device className="shrink-0 @max-sm:hidden" />
      <span className="truncate" dir="auto">
        {device.displayName}
      </span>
    </>
  );
  return (
    <PanelHeader className="relative z-10 gap-0 border-divider px-2 py-1">
      <div className="flex min-w-0 flex-1 items-center">
        <h2 className="flex min-w-0 max-w-[48%] shrink items-center text-sm font-normal">
          {unified ? (
            <RemoteDeviceSwitcher
              currentId={device.id}
              trigger={
                <Button
                  size="sm"
                  variant="quiet"
                  className="min-w-0 shrink gap-1 px-2"
                >
                  {identity}
                  <ChevronDown />
                </Button>
              }
            />
          ) : tool === "dashboard" ? (
            <span className="truncate px-2 text-sm">{device.displayName}</span>
          ) : (
            <Button
              variant="quiet"
              size="sm"
              className="min-w-0 shrink gap-1.5 px-2 font-normal text-muted-foreground"
              onClick={() => {
                return select("dashboard");
              }}
            >
              {identity}
            </Button>
          )}
        </h2>
        {connection && (
          <>
            <span aria-hidden className="text-muted-foreground">
              /
            </span>
            <Destination {...props} />
          </>
        )}
      </div>
      {tool === "desktop" &&
        (phase === "watching" || phase === "controlling") && (
          <SidebarDesktopControls
            signals={nodePanel.desktop}
            controlling={phase === "controlling"}
          />
        )}
      {tool === "terminal" && input && (
        <Button
          size="icon-sm"
          variant="quiet"
          aria-label={t(($) => {
            return $.remoteDesktop.release;
          })}
          onClick={stop}
        >
          <MousePointer2 />
        </Button>
      )}
      <RemotePanelActions sidebar popout={popout} onClose={onClose} />
    </PanelHeader>
  );
}
