import { agentNames as providers } from "../../signals/agent-catalog.ts";
import { RemoteViewport } from "./remote-viewport.tsx";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { localAgent, type AgentCatalog } from "@okouai/core/node-tunnel/agent";
import {
  Button,
  Card,
  cn,
  Dialog,
  DialogBody,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
  DropdownMenuItem,
  DropdownMenuSub,
  DropdownMenuSubContent,
  DropdownMenuSubTrigger,
  Input,
  PanelBody,
  ScrollArea,
  ScrollBar,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import {
  Bot,
  ChevronRight,
  Download,
  FolderOpen,
  History,
  Plus,
  RotateCw,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { ProviderIcon } from "./components/settings/provider-icons.tsx";
import {
  remoteDeviceDirectory$,
  terminalDevice,
} from "../../signals/remote-device-directory.ts";
import { standaloneAgent } from "../../signals/remote-agent.ts";
import { nodePanel } from "../../signals/remote-node.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { DesktopFolderPicker } from "../components/desktop-folder-picker.tsx";
import { closeRemotePanel$ } from "../../signals/remote-desktop.ts";
import { StandaloneSessionHeader } from "./standalone-session-header.tsx";
import { TerminalLink } from "./terminal-link.tsx";

type AgentSignals = typeof standaloneAgent;

type Session = AgentCatalog["sessions"][number];

export function AgentIcon({
  agent,
  size = 16,
}: {
  readonly agent: Session["agent"];
  readonly size?: number;
}) {
  const type =
    agent === "codex"
      ? "codex-oauth-token"
      : agent === "claude"
        ? "claude-code-oauth-token"
        : "antigravity";
  return <ProviderIcon type={type} size={size} />;
}

export function Status({
  session,
}: {
  readonly session: Pick<Session, "state">;
}) {
  const { t } = useTranslation();
  const state = session.state;
  const label =
    state === "blocked"
      ? t(($) => {
          return $.localAgent.blocked;
        })
      : state === "working"
        ? t(($) => {
            return $.localAgent.working;
          })
        : state === "done"
          ? t(($) => {
              return $.localAgent.done;
            })
          : state === "error"
            ? t(($) => {
                return $.localAgent.error;
              })
            : state === "idle"
              ? t(($) => {
                  return $.localAgent.idle;
                })
              : null;
  return (
    label && (
      <span
        className={cn(
          "shrink-0 text-xs text-muted-foreground",
          state === "blocked" && "text-amber-700 dark:text-amber-400",
          state === "working" && "text-sky-700 dark:text-sky-400",
          state === "done" && "text-emerald-700 dark:text-emerald-400",
          state === "error" && "text-destructive",
        )}
      >
        {label}
      </span>
    )
  );
}

export function AgentList({ full = false }: { readonly full?: boolean }) {
  const { t } = useTranslation();
  const { sessions, agents, phase } = useGet(nodePanel.agent.view$);
  const select = useSet(nodePanel.select$);
  const send = useSet(nodePanel.agent.action$);
  const live = sessions
    .filter((s) => {
      return s.state !== "ended";
    })
    .sort((a, b) => {
      return Number(b.state === "blocked") - Number(a.state === "blocked");
    });
  const ended = sessions.filter((s) => {
    return s.state === "ended";
  });
  function row(s: (typeof sessions)[number]) {
    const past = s.state === "ended";
    return (
      <button
        key={s.name}
        type="button"
        disabled={past && (!s.resumable || !agents.includes(s.agent))}
        className="flex h-14 w-full items-center gap-3 rounded-lg text-start hover:bg-muted disabled:opacity-50"
        onClick={() => {
          if (past) {
            send({ type: "resume", name: s.name });
          } else {
            select("agent", s.name);
          }
        }}
      >
        <AgentIcon agent={s.agent} size={20} />
        <span className="grid min-w-0 flex-1 gap-0.5">
          <span className="truncate text-sm font-medium" dir="auto">
            {s.name}
          </span>
          <span className="truncate text-xs text-muted-foreground" dir="auto">
            {providers[s.agent]} · {s.cwd}
          </span>
        </span>
        <Status session={s} />
        <ChevronRight
          aria-hidden
          className="size-4 shrink-0 text-muted-foreground"
        />
      </button>
    );
  }
  return (
    <section className="min-w-0">
      {!full && (
        <div className="flex h-8 items-center gap-2">
          <h2 className="text-sm font-semibold">
            {t(($) => {
              return $.remoteDevices.localAgents;
            })}
          </h2>
          <span className="text-xs text-muted-foreground">{live.length}</span>
          <Button
            size="xs"
            variant="quiet"
            className="ms-auto"
            onClick={() => {
              return select("agent");
            }}
          >
            {t(($) => {
              return $.localAgent.home.all;
            })}
            <ChevronRight />
          </Button>
        </div>
      )}
      {live.map(row)}
      {!live.length && (
        <p className="py-3 text-sm text-muted-foreground">
          {t(($) => {
            return phase === "denied"
              ? $.webTerminal.denied
              : phase === "disconnected"
                ? $.localAgent.home.failed
                : $.remoteDevices.noAgents;
          })}
        </p>
      )}
      {!!ended.length && (
        <details className="group">
          <summary className="flex h-8 cursor-default list-none items-center gap-1 rounded-lg text-xs text-muted-foreground hover:bg-muted">
            <ChevronRight className="size-3.5 group-open:rotate-90" />
            {t(($) => {
              return $.localAgent.history;
            })}{" "}
            ({ended.length})
          </summary>
          {ended.map(row)}
        </details>
      )}
    </section>
  );
}

export function AgentActions({ panel }: { readonly panel: AgentSignals }) {
  const { t } = useTranslation();
  const view = useGet(panel.view$);
  const show = useSet(panel.showDialog$);
  const past = view.sessions.filter((s) => {
    return s.state === "ended";
  });
  return (
    <>
      <DropdownMenuItem
        disabled={view.agents.length === 0}
        onClick={() => {
          show("new");
        }}
      >
        <Plus />
        {t(($) => {
          return $.localAgent.create;
        })}
      </DropdownMenuItem>
      {past.length > 0 && <EndedSessions past={past} panel={panel} />}
      {view.name && (
        <DropdownMenuItem
          onClick={() => {
            show("end");
          }}
        >
          <X />
          {t(($) => {
            return $.localAgent.end;
          })}
        </DropdownMenuItem>
      )}
    </>
  );
}

function EndedSessions({
  past,
  panel,
}: {
  readonly past: Session[];
  readonly panel: AgentSignals;
}) {
  const { t } = useTranslation();
  const view = useGet(panel.view$);
  const send = useSet(panel.action$);
  return (
    <DropdownMenuSub>
      <DropdownMenuSubTrigger>
        <History />
        {t(($) => {
          return $.localAgent.history;
        })}
        <span className="ml-auto text-xs text-muted-foreground">
          {past.length}
        </span>
      </DropdownMenuSubTrigger>
      <DropdownMenuSubContent className="w-64">
        {past.map((s) => {
          return (
            <DropdownMenuItem
              key={s.name}
              disabled={!s.resumable || !view.agents.includes(s.agent)}
              onClick={() => {
                send({ type: "resume", name: s.name });
              }}
            >
              <RotateCw />
              <span className="truncate">
                {t(
                  ($) => {
                    return $.localAgent.resume;
                  },
                  { name: s.name },
                )}
              </span>
            </DropdownMenuItem>
          );
        })}
      </DropdownMenuSubContent>
    </DropdownMenuSub>
  );
}

type SetupSignals = Pick<
  AgentSignals,
  | "cwd$"
  | "setCwd$"
  | "folderBrowser"
  | "chooseAgent$"
  | "view$"
  | "dialog$"
  | "showDialog$"
  | "defaultName$"
  | "action$"
  | "checkAgents$"
  | "requestInstall$"
>;
interface SetupProps {
  readonly onInstall?: () => void;
  readonly panel: SetupSignals;
  readonly connectionId: string;
}

interface AgentPanelProps {
  readonly panel: AgentSignals;
  readonly connectionId: string;
}

function WorkingFolder({ panel, connectionId }: SetupProps) {
  const { t } = useTranslation();
  const signal = useViewSignal();
  const cwd = useGet(panel.cwd$);
  const setCwd = useSet(panel.setCwd$);
  const browser = panel.folderBrowser;
  const open = useGet(browser.step$) === "folders";
  const selectDevice = useSet(browser.selectDevice$);
  const cancel = useSet(browser.reset$);
  const pathEditing = useGet(browser.pathEditing$);
  const cancelPathEdit = useSet(browser.cancelPathEdit$);
  const selectFolder = t(($) => {
    return $.projects.selectFolder;
  });
  return (
    <div className="relative min-w-0">
      <label className="grid gap-1.5 text-sm">
        {t(($) => {
          return $.localAgent.cwd;
        })}
        <Input
          name="cwd"
          placeholder={selectFolder}
          className="pr-10"
          value={cwd}
          onChange={(event) => {
            setCwd(event.target.value);
          }}
          required
          pattern="(?:/.*|~(?:/.*)?)"
          autoComplete="off"
        />
      </label>
      <Dialog
        open={open}
        onOpenChange={(next, details) => {
          if (next) {
            detach(
              selectDevice(connectionId, cwd || null, signal),
              Reason.DomCallback,
            );
          } else if (pathEditing && details.reason === "escape-key") {
            details.cancel();
            cancelPathEdit();
          } else {
            cancel();
          }
        }}
      >
        <DialogTrigger
          render={
            <Button
              type="button"
              variant="quiet"
              size="icon-sm"
              className="absolute bottom-0.5 right-0.5"
              aria-label={selectFolder}
              showTooltip
            />
          }
        >
          <FolderOpen />
        </DialogTrigger>
        <DialogContent maxWidth={420} contentClassName="grid-cols-1">
          <DialogHeader>
            <DialogTitle>{selectFolder}</DialogTitle>
          </DialogHeader>
          <DesktopFolderPicker
            browser={browser}
            connectionId={connectionId}
            onConfirm={setCwd}
          />
        </DialogContent>
      </Dialog>
    </div>
  );
}

function useComputerName(connectionId: string) {
  const devices = useLastResolved(remoteDeviceDirectory$);
  return terminalDevice(devices, connectionId).device?.displayName;
}

function NewSessionFields({
  agents,
  selected,
  panel,
  connectionId,
  defaultName,
  onInstall,
}: SetupProps & {
  readonly agents: AgentCatalog["agents"];
  readonly selected: Session["agent"] | null;
  readonly defaultName: string;
}) {
  const { t } = useTranslation();
  const choose = useSet(panel.chooseAgent$);
  const options = agents.map((agent) => {
    return {
      value: agent,
      label: providers[agent],
    };
  });
  return (
    <DialogBody className="grid gap-4">
      <div className="grid gap-1.5 text-sm">
        <div className="flex items-center justify-between">
          {t(($) => {
            return $.localAgent.title;
          })}
          {onInstall && (
            <Button variant="quiet" type="button" size="sm" onClick={onInstall}>
              {t(($) => {
                return $.localAgent.installAnother;
              })}
            </Button>
          )}
        </div>
        <Select
          name="agent"
          items={options}
          value={selected}
          required
          onValueChange={(value) => {
            if (value) {
              choose(value);
            }
          }}
        >
          <SelectTrigger
            aria-label={t(($) => {
              return $.localAgent.title;
            })}
          >
            <SelectValue />
          </SelectTrigger>
          <SelectContent>
            {options.map((o) => {
              return (
                <SelectItem key={o.value} value={o.value}>
                  {o.label}
                </SelectItem>
              );
            })}
          </SelectContent>
        </Select>
      </div>
      <WorkingFolder panel={panel} connectionId={connectionId} />
      <label className="grid gap-1.5 text-sm">
        {t(($) => {
          return $.localAgent.name;
        })}
        <Input
          name="name"
          className="peer"
          placeholder={defaultName}
          autoComplete="off"
          maxLength={32}
          pattern="(?!t[0-9]+$)[a-z][a-z0-9_\-]{0,31}"
          title={t(($) => {
            return $.localAgent.format;
          })}
        />
        <span className="hidden text-xs text-muted-foreground peer-invalid:block peer-focus:block">
          {t(($) => {
            return $.localAgent.format;
          })}
        </span>
      </label>
    </DialogBody>
  );
}

function SessionDialog({ panel, connectionId }: AgentPanelProps) {
  const { t } = useTranslation();
  const dialog = useGet(panel.dialog$);
  const { name } = useGet(panel.view$);
  const show = useSet(panel.showDialog$);
  const ending = dialog?.kind === "end";
  const title = ending
    ? t(($) => {
        return $.localAgent.end;
      })
    : t(($) => {
        return $.localAgent.create;
      });
  return (
    <Dialog
      open={dialog !== null}
      onOpenChange={(open) => {
        if (!open) {
          show(null);
        }
      }}
    >
      <DialogContent maxWidth="sm" hideWhenNestedOpen>
        <DialogHeader>
          <DialogTitle>{title}</DialogTitle>
          {ending && (
            <DialogDescription>
              {t(
                ($) => {
                  return $.localAgent.confirm;
                },
                { name },
              )}
            </DialogDescription>
          )}
        </DialogHeader>
        <SessionForm panel={panel} connectionId={connectionId} />
      </DialogContent>
    </Dialog>
  );
}

export function SessionForm({
  panel,
  connectionId,
  pending = false,
  failed = false,
  onInstall,
}: SetupProps & { readonly pending?: boolean; readonly failed?: boolean }) {
  const { t } = useTranslation();
  const dialog = useGet(panel.dialog$);
  const cwd = useGet(panel.cwd$);
  const defaultName = useGet(panel.defaultName$);
  const { agents, name } = useGet(panel.view$);
  const send = useSet(panel.action$);
  const selected =
    dialog?.agent && agents.includes(dialog.agent) ? dialog.agent : null;
  const ending = dialog?.kind === "end";
  return (
    <form
      className="flex flex-col gap-4"
      onSubmit={(event) => {
        event.preventDefault();
        if (pending) {
          return;
        }
        if (ending) {
          if (name) {
            send({ type: "stop", name });
          }
          return;
        }
        if (!selected) {
          return;
        }
        const fields = new FormData(event.currentTarget);
        send({
          type: "start",
          agent: selected,
          name: String(fields.get("name")) || defaultName,
          cwd: String(fields.get("cwd")),
        });
      }}
    >
      {!ending && (
        <fieldset disabled={pending} className="min-w-0">
          <NewSessionFields
            agents={agents}
            selected={selected}
            panel={panel}
            connectionId={connectionId}
            defaultName={defaultName}
            onInstall={onInstall}
          />
        </fieldset>
      )}
      {failed && (
        <p role="alert" className="text-sm text-destructive">
          {t(($) => {
            return $.localAgent.launchFailed;
          })}
        </p>
      )}
      <DialogFooter>
        <DialogClose
          render={<Button type="button" disabled={pending} variant="outline" />}
        >
          {t(($) => {
            return $.remoteDevices.cancel;
          })}
        </DialogClose>
        <Button
          type="submit"
          pending={pending}
          disabled={!ending && (!selected || !cwd.trim())}
          variant={ending ? "destructive" : "default"}
        >
          {ending
            ? t(($) => {
                return $.localAgent.end;
              })
            : t(($) => {
                return $.localAgent.start;
              })}
        </Button>
      </DialogFooter>
    </form>
  );
}

const vendors = Object.freeze({
  codex: "OpenAI",
  claude: "Anthropic",
  antigravity: "Google",
});

export function CheckAgents({ panel }: Pick<SetupProps, "panel">) {
  const { t } = useTranslation();
  const { checking, installation, canInstall } = useGet(panel.view$);
  const check = useSet(panel.checkAgents$);
  return (
    <Button
      variant={canInstall ? "quiet" : "outline"}
      size="sm"
      pending={checking}
      disabled={installation?.status === "pending"}
      onClick={() => {
        check();
      }}
    >
      <RotateCw />
      {t(($) => {
        return $.localAgent.check;
      })}
    </Button>
  );
}

function AgentSetupPanel({ panel, connectionId }: AgentPanelProps) {
  const { t } = useTranslation();
  const computer = useComputerName(connectionId);
  return (
    <div className="m-auto w-full max-w-sm text-center">
      <h2 className="text-xl font-semibold tracking-tight">
        {t(($) => {
          return $.localAgent.setup;
        })}
      </h2>
      <p className="mt-1.5 wrap-anywhere text-muted-foreground">
        {t(
          ($) => {
            return $.localAgent.choose;
          },
          { computer },
        )}
      </p>
      <div className="mt-6">
        <AgentChoices panel={panel} />
      </div>
    </div>
  );
}

export function AgentChoices({ panel }: Pick<SetupProps, "panel">) {
  const { t } = useTranslation();
  const { agents, installation, checking } = useGet(panel.view$);
  const send = useSet(panel.requestInstall$);
  const show = useSet(panel.showDialog$);
  const busy = installation?.status === "pending";
  const hasMissingAgent = localAgent.options.some((agent) => {
    return !agents.includes(agent);
  });
  return (
    <div>
      <Card className="divide-y divide-divider px-4 text-left">
        {localAgent.options.map((agent) => {
          const installed = agents.includes(agent);
          const install =
            installation?.agent === agent ? installation.status : undefined;
          return (
            <div key={agent} className="flex items-center gap-3 py-4">
              <AgentIcon agent={agent} size={24} />
              <div className="min-w-0 flex-1">
                <div className="font-medium wrap-anywhere">
                  {providers[agent]}
                </div>
                <div
                  role="status"
                  className={cn(
                    "text-xs text-muted-foreground",
                    install === "failed" && "text-destructive",
                  )}
                >
                  {installed
                    ? t(($) => {
                        return $.localAgent.installed;
                      })
                    : install === "pending"
                      ? t(($) => {
                          return $.localAgent.installing;
                        })
                      : install === "failed"
                        ? t(($) => {
                            return $.localAgent.installFailed;
                          })
                        : vendors[agent]}
                </div>
              </div>
              {installed ? (
                <Button
                  variant="neutral"
                  size="sm"
                  disabled={busy}
                  onClick={() => {
                    show("new", agent);
                  }}
                >
                  <Plus />
                  {t(($) => {
                    return $.localAgent.create;
                  })}
                </Button>
              ) : (
                <Button
                  variant="outline"
                  size="sm"
                  aria-label={
                    install === "failed"
                      ? undefined
                      : t(
                          ($) => {
                            return $.localAgent.installAgent;
                          },
                          { agent: providers[agent] },
                        )
                  }
                  disabled={busy || checking}
                  pending={install === "pending"}
                  onClick={() => {
                    send(agent);
                  }}
                >
                  {install === "failed" ? <RotateCw /> : <Download />}
                  {install === "failed"
                    ? t(($) => {
                        return $.remoteDevices.retry;
                      })
                    : t(($) => {
                        return $.localAgent.installButton;
                      })}
                </Button>
              )}
            </div>
          );
        })}
      </Card>
      {hasMissingAgent && (
        <div className="mt-4 flex flex-wrap items-center justify-center text-muted-foreground">
          {agents.length === 0 &&
            t(($) => {
              return $.localAgent.alreadyInstalled;
            })}
          <CheckAgents panel={panel} />
        </div>
      )}
    </div>
  );
}

export function AgentPanel({ panel, connectionId }: AgentPanelProps) {
  const { t } = useTranslation();
  const { phase, agents, canInstall, sessions } = useGet(panel.view$);
  const mount = useSet(panel.mount$);
  const signal = useViewSignal();
  const show = useSet(panel.showDialog$);
  const reconnect = useSet(panel.reconnect$);
  const connecting = phase === "connecting" || phase === "pending";
  const empty = phase === "empty";
  const info = connecting
    ? t(($) => {
        return $.webTerminal.connecting;
      })
    : phase === "denied"
      ? t(($) => {
          return $.webTerminal.denied;
        })
      : phase === "disconnected"
        ? t(($) => {
            return $.webTerminal.disconnected;
          })
        : empty
          ? agents.length
            ? t(($) => {
                return $.localAgent.empty;
              })
            : t(($) => {
                return $.localAgent.install;
              })
          : t(($) => {
              return $.localAgent.unavailable;
            });
  return (
    <section className="flex min-h-0 flex-1 flex-col h-full">
      {phase === "ready" && <TerminalLink signals={panel} />}
      <div
        ref={mount}
        className={cn(
          "min-h-0 flex-1 overflow-hidden",
          phase !== "ready" && "hidden",
        )}
      />
      {panel === nodePanel.agent && empty && sessions.length ? (
        <PanelBody contentClassName="p-4">
          <AgentList full />
        </PanelBody>
      ) : empty && canInstall ? (
        <ScrollArea.Root className="min-h-0 min-w-0 flex-1">
          <ScrollArea.Viewport focusable={false} className="size-full">
            <ScrollArea.Content className="flex min-h-full flex-col p-4 text-sm">
              <AgentSetupPanel panel={panel} connectionId={connectionId} />
            </ScrollArea.Content>
          </ScrollArea.Viewport>
          <ScrollBar />
        </ScrollArea.Root>
      ) : (
        phase !== "ready" && (
          <div className="flex min-h-0 flex-1 flex-col items-center justify-center gap-4 p-6 text-center text-sm">
            <p role="status" className="text-muted-foreground">
              {info}
            </p>
            {!connecting &&
              (empty && agents.length ? (
                <Button
                  variant="outline"
                  onClick={() => {
                    show("new");
                  }}
                >
                  <Plus />
                  {t(($) => {
                    return $.localAgent.create;
                  })}
                </Button>
              ) : empty ? (
                <CheckAgents panel={panel} />
              ) : (
                <Button
                  variant="outline"
                  onClick={() => {
                    reconnect(connectionId, signal);
                  }}
                >
                  {t(($) => {
                    return $.webTerminal.retry;
                  })}
                </Button>
              ))}
          </div>
        )
      )}
      <SessionDialog panel={panel} connectionId={connectionId} />
    </section>
  );
}

export function StandaloneAgent({
  connectionId,
}: {
  readonly connectionId: string;
}) {
  const { t } = useTranslation();
  const close = useSet(closeRemotePanel$);
  const { sessions, name, agents, phase, latency } = useGet(
    standaloneAgent.view$,
  );
  const send = useSet(standaloneAgent.action$);
  const show = useSet(standaloneAgent.showDialog$);
  const title = t(($) => {
    return $.localAgent.title;
  });
  const tabs = sessions
    .filter((session) => {
      return session.state !== "ended";
    })
    .map((session) => {
      return {
        id: session.name,
        title: session.name,
        icon: <AgentIcon agent={session.agent} />,
        detail: <Status session={session} />,
        select: () => {
          if (session.name !== name) {
            send({ type: "attach", name: session.name });
          }
        },
      };
    });
  return (
    <RemoteViewport label={title}>
      <StandaloneSessionHeader
        connectionId={connectionId}
        icon={
          <Bot
            size={16}
            aria-hidden
            className="shrink-0 text-muted-foreground"
          />
        }
        label={title}
        latency={latency}
        online={
          phase === "ready" || phase === "empty" || phase === "unavailable"
        }
        current={name}
        tabs={tabs}
        createLabel={t(($) => {
          return $.localAgent.create;
        })}
        create={
          agents.length
            ? () => {
                show("new");
              }
            : undefined
        }
        chooseLabel={title}
        optionsLabel={t(($) => {
          return $.settings.shared.moreOptions;
        })}
        options={<AgentActions panel={standaloneAgent} />}
        onClose={close}
      />
      <AgentPanel panel={standaloneAgent} connectionId={connectionId} />
    </RemoteViewport>
  );
}
