import { useNodePanel } from "./use-node-panel.ts";
import {
  Button,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuGroup,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
  PanelActions,
  PanelHeader,
  PanelSeparator,
} from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Bot,
  Check,
  ChevronDown,
  History,
  Laptop,
  LayoutDashboard,
  Monitor,
  Plus,
  Power,
  SlidersHorizontal,
  Smartphone,
  SquareTerminal,
} from "lucide-react";
import type {
  RemoteDirectoryDevice,
  RemoteDeviceConnection,
} from "@okouai/api-contracts/contracts/remote-devices";
import type { NodeTool } from "../../signals/panel-routes.ts";
import { workspaceModeEnabled$ } from "../../signals/external/feature-switch.ts";
import { RemoteDeviceSwitcher } from "./remote-device-switcher.tsx";
import { DesktopMenu, RemotePanelActions } from "./remote-desktop.tsx";
import { SidebarDesktopControls } from "./remote-session-bar.tsx";
import { agentNames } from "../../signals/agent-catalog.ts";
import { AgentIcon, EndedSessionItems } from "./remote-agent.tsx";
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
  readonly onDashboard?: () => void;
}

function RunningSessions({
  tool,
  terminal,
  desktop,
  agent,
  connected,
  label,
}: Pick<Props, "tool" | "terminal" | "desktop" | "agent"> & {
  readonly connected: boolean;
  readonly label: (key: string) => string;
}) {
  const nodePanel = useNodePanel();
  const { t } = useTranslation();
  const select = useSet(nodePanel.select$);
  const { id, ids } = useGet(nodePanel.terminal.terminalView$);
  const { name, sessions } = useGet(nodePanel.agent.view$);
  const liveAgents = agent
    ? sessions.filter((s) => {
        return s.state !== "ended";
      })
    : [];
  const hasRunning =
    (!!terminal && ids.length > 0) ||
    (!!desktop && connected) ||
    liveAgents.length > 0;
  if (!hasRunning) {
    return null;
  }
  return (
    <>
      <DropdownMenuSeparator />
      <DropdownMenuGroup>
        <DropdownMenuLabel>
          {t(($) => {
            return $.remoteDevices.running;
          })}
        </DropdownMenuLabel>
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
                <span className="min-w-0 flex-1 truncate" dir="auto">
                  {label(key)}
                </span>
                {tool === "terminal" && key === id && <Check />}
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
            <span className="min-w-0 flex-1 truncate">
              {t(($) => {
                return $.remoteDesktop.title;
              })}
            </span>
            {tool === "desktop" && <Check />}
          </DropdownMenuItem>
        )}
        {liveAgents.map((s) => {
          return (
            <DropdownMenuItem
              key={s.name}
              title={agentNames[s.agent] + " · " + s.cwd}
              onClick={() => {
                return select("agent", s.name);
              }}
            >
              <AgentIcon agent={s.agent} />
              <span className="min-w-0 flex-1 truncate" dir="auto">
                {s.name}
              </span>
              <AgentStatus session={s} />
              {tool === "agent" && s.name === name && <Check />}
            </DropdownMenuItem>
          );
        })}
      </DropdownMenuGroup>
    </>
  );
}

function Destination({ tool, terminal, desktop, agent }: Props) {
  const nodePanel = useNodePanel();
  const { t } = useTranslation();
  const select = useSet(nodePanel.select$);

  const { id, ids, titles } = useGet(nodePanel.terminal.terminalView$);
  const { name } = useGet(nodePanel.agent.view$);
  const project = useGet(nodePanel.project$);
  const projects = useGet(nodePanel.localProjects$);
  const phase = useGet(nodePanel.desktop.phase$);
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
            highlightWhenOpen
            className="min-w-0 shrink gap-1 px-2"
          >
            <span className="truncate" dir="auto">
              {labels[tool]}
            </span>
            <ChevronDown aria-hidden />
          </Button>
        }
      />
      <DropdownMenuContent align="start" className="w-60">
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
        {agent && (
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
        )}
        <RunningSessions
          tool={tool}
          terminal={terminal}
          desktop={desktop}
          agent={agent}
          connected={connected}
          label={label}
        />
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function CreateMenu({
  tool,
  terminal,
  desktop,
  agent,
  connected,
}: Pick<Props, "tool" | "terminal" | "desktop" | "agent"> & {
  readonly connected: boolean;
}) {
  const nodePanel = useNodePanel();
  const { t } = useTranslation();
  const select = useSet(nodePanel.select$);
  const createTerminal = useSet(nodePanel.newTerminal$);
  const createAgent = useSet(nodePanel.agent.createSession$);
  const { agents } = useGet(nodePanel.agent.view$);
  const canNewDesktop = !!desktop && !connected && tool !== "desktop";
  if (!terminal && !canNewDesktop && !agent) {
    return null;
  }
  const label = t(($) => {
    return $.remoteDevices.new;
  });
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <Button
            variant="quiet"
            size="icon-sm"
            highlightWhenOpen
            showTooltip
            aria-label={label}
          />
        }
      >
        <Plus aria-hidden />
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end" className="w-48">
        <DropdownMenuGroup>
          <DropdownMenuLabel>{label}</DropdownMenuLabel>
          {terminal && (
            <DropdownMenuItem onClick={createTerminal}>
              <SquareTerminal />
              {t(($) => {
                return $.webTerminal.create;
              })}
            </DropdownMenuItem>
          )}
          {canNewDesktop && (
            <DropdownMenuItem
              onClick={() => {
                return select("desktop");
              }}
            >
              <Monitor />
              {t(($) => {
                return $.remoteDevices.newDesktop;
              })}
            </DropdownMenuItem>
          )}
          {agent && (
            <DropdownMenuItem
              disabled={tool === "agent" && agents.length === 0}
              onClick={() => {
                if (agents.length > 0) {
                  createAgent();
                } else {
                  select("agent");
                }
              }}
            >
              <Bot />
              {t(($) => {
                return $.localAgent.create;
              })}
            </DropdownMenuItem>
          )}
        </DropdownMenuGroup>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function EndedSessionsButton() {
  const nodePanel = useNodePanel();
  const { t } = useTranslation();
  const { sessions } = useGet(nodePanel.agent.view$);
  const past = sessions.filter((s) => {
    return s.state === "ended";
  });
  if (past.length === 0) {
    return null;
  }
  const label = t(($) => {
    return $.localAgent.history;
  });
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <Button
            variant="quiet"
            size="icon-sm"
            highlightWhenOpen
            showTooltip
            aria-label={label}
          />
        }
      >
        <History aria-hidden />
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end" className="w-64">
        <DropdownMenuGroup>
          <DropdownMenuLabel className="flex items-center justify-between gap-2">
            <span>{label}</span>
            <span>{past.length}</span>
          </DropdownMenuLabel>
          <EndedSessionItems past={past} panel={nodePanel.agent} />
        </DropdownMenuGroup>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function DesktopOptionsButton({
  connection,
  active,
}: {
  readonly connection: RemoteDeviceConnection;
  readonly active: boolean;
}) {
  const nodePanel = useNodePanel();
  const { t } = useTranslation();
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <Button
            variant="quiet"
            size="icon-sm"
            highlightWhenOpen
            showTooltip
            aria-label={t(($) => {
              return $.remoteDesktop.options;
            })}
          />
        }
      >
        <SlidersHorizontal aria-hidden />
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end" className="w-60">
        <DesktopMenu
          deviceId={connection.id}
          signals={nodePanel.desktop}
          active={active}
        />
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function useEndSessionAction(tool: NodeTool, connected: boolean) {
  const nodePanel = useNodePanel();
  const { t } = useTranslation();
  const { id } = useGet(nodePanel.terminal.terminalView$);
  const { name } = useGet(nodePanel.agent.view$);
  const sendTerminal = useSet(nodePanel.terminal.terminalAction$);
  const confirmEnd = useSet(nodePanel.agent.confirmEnd$);
  const disconnect = useSet(nodePanel.disconnect$);

  if (tool === "agent" && name) {
    return {
      label: t(($) => {
        return $.localAgent.end;
      }),
      run: () => {
        confirmEnd(true);
      },
    };
  }
  if (tool === "terminal" && id) {
    return {
      label: t(($) => {
        return $.webTerminal.end;
      }),
      run: () => {
        sendTerminal({ type: "end", id });
      },
    };
  }
  if (tool === "desktop" && connected) {
    return {
      label: t(($) => {
        return $.remoteDesktop.disconnect;
      }),
      run: disconnect,
    };
  }
  return null;
}

function HeaderActions({
  tool,
  connection,
  terminal,
  desktop,
  agent,
  hasPopout,
}: Pick<Props, "tool" | "terminal" | "desktop" | "agent"> & {
  readonly connection: RemoteDeviceConnection;
  readonly hasPopout: boolean;
}) {
  const nodePanel = useNodePanel();
  const phase = useGet(nodePanel.desktop.phase$);
  const { sessions } = useGet(nodePanel.agent.view$);
  const connected = phase === "watching" || phase === "controlling";
  const canCreate =
    !!terminal || (!!desktop && !connected && tool !== "desktop") || !!agent;
  const hasEnded =
    !!agent &&
    tool === "agent" &&
    sessions.some((s) => {
      return s.state === "ended";
    });
  const showDesktopOptions = tool === "desktop" && connected;
  const endAction = useEndSessionAction(tool, connected);

  if (!canCreate && !hasEnded && !showDesktopOptions && !endAction) {
    return null;
  }

  return (
    <>
      <PanelActions>
        {canCreate && (
          <CreateMenu
            tool={tool}
            terminal={terminal}
            desktop={desktop}
            agent={agent}
            connected={connected}
          />
        )}
        {hasEnded && <EndedSessionsButton />}
        {showDesktopOptions && (
          <DesktopOptionsButton
            connection={connection}
            active={phase === "controlling"}
          />
        )}
        {endAction && (
          <Button
            variant="quiet"
            size="icon-sm"
            showTooltip
            aria-label={endAction.label}
            className="hover:bg-destructive/10 hover:text-destructive"
            onClick={endAction.run}
          >
            <Power aria-hidden />
          </Button>
        )}
      </PanelActions>
      <PanelSeparator
        className={
          hasPopout
            ? undefined
            : "group-has-[[data-panel-tab-row]]/panel-frame:hidden"
        }
      />
    </>
  );
}

function DesktopInput() {
  const { desktop } = useNodePanel();
  const phase = useGet(desktop.phase$);
  return phase === "watching" || phase === "controlling" ? (
    <SidebarDesktopControls
      signals={desktop}
      controlling={phase === "controlling"}
    />
  ) : null;
}

export function WorkspaceDeviceControls(props: Props) {
  const {
    device,
    connection,
    tool,
    terminal,
    desktop,
    agent,
    popout,
    onClose,
  } = props;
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
              onClick={props.onDashboard}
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
      {tool === "desktop" && <DesktopInput />}
      {connection && (
        <HeaderActions
          tool={tool}
          connection={connection}
          terminal={terminal}
          desktop={desktop}
          agent={agent}
          hasPopout={Boolean(popout)}
        />
      )}
      <RemotePanelActions sidebar popout={popout} onClose={onClose} />
    </PanelHeader>
  );
}
