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
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuSub,
  DropdownMenuSubContent,
  DropdownMenuSubTrigger,
  DropdownMenuTrigger,
  Input,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
  TabsTrigger,
  TooltipHint,
} from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import {
  Bot,
  Check,
  ChevronDown,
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

type AgentSignals = typeof standaloneAgent;

const providers = Object.freeze({
  codex: "Codex",
  claude: "Claude Code",
  antigravity: "Antigravity",
});
type Session = AgentCatalog["sessions"][number];

function AgentIcon({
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

function Status({ session }: { readonly session: Session }) {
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

export function AgentTab({ active }: { readonly active: boolean }) {
  const { t } = useTranslation();
  const view = useGet(nodePanel.agent.view$);
  const send = useSet(nodePanel.agent.action$);
  const name = t(($) => {
    return $.localAgent.title;
  });
  const live = active
    ? view.sessions.filter((s) => {
        return s.state !== "ended";
      })
    : [];
  const pending = live.some((s) => {
    return s.name !== view.name && s.state === "blocked";
  });
  const trigger = (
    <TabsTrigger
      value="agent"
      className="min-w-16 gap-1 data-active:hover:bg-state-hover @max-sm:shrink"
    >
      <Bot size={15} className="hidden @xl:block" />
      <span className="truncate">{name}</span>
      {active && view.name && (
        <TooltipHint
          delay={300}
          className="wrap-anywhere"
          render={
            <span className="hidden max-w-24 truncate font-normal text-muted-foreground @2xl:inline @3xl:max-w-36">
              {" "}
              · {view.name}
            </span>
          }
        >
          {view.name}
        </TooltipHint>
      )}
      {pending && (
        <span
          aria-label={t(($) => {
            return $.localAgent.blocked;
          })}
          className="size-1.5 shrink-0 rounded-full bg-amber-500"
        />
      )}
      <ChevronDown size={14} className={cn("-mr-1", !active && "invisible")} />
    </TabsTrigger>
  );
  if (!active) {
    return trigger;
  }
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={trigger}
        disabled={
          view.phase !== "ready" &&
          view.phase !== "empty" &&
          view.phase !== "unavailable"
        }
      />
      <DropdownMenuContent align="start" localPortal className="w-72">
        {live.map((s) => {
          return (
            <DropdownMenuItem
              key={s.name}
              title={providers[s.agent] + " · " + s.cwd}
              onClick={() => {
                if (s.name !== view.name) {
                  send({ type: "attach", name: s.name });
                }
              }}
            >
              <AgentIcon agent={s.agent} />
              <span className="flex-1 truncate">{s.name}</span>
              <Status session={s} />
              {s.name === view.name ? <Check /> : <span className="size-4" />}
            </DropdownMenuItem>
          );
        })}
        {live.length > 0 && <DropdownMenuSeparator />}
        <AgentActions panel={nodePanel.agent} />
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function AgentActions({ panel }: { readonly panel: AgentSignals }) {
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

interface AgentPanelProps {
  readonly panel: AgentSignals;
  readonly connectionId: string;
}

function WorkingFolder({ panel, connectionId }: AgentPanelProps) {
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

function AgentLogin({
  panel,
  connectionId,
  agent,
}: AgentPanelProps & { readonly agent: Session["agent"] }) {
  const { t } = useTranslation();
  const { setup, checking } = useGet(panel.view$);
  const send = useSet(panel.requestSetup$);
  const computer = useComputerName(connectionId);
  const login =
    setup?.action === "login" && setup.agent === agent
      ? setup.status
      : undefined;
  return (
    <div className="flex items-center gap-2 text-xs text-muted-foreground">
      <span
        role="status"
        className={cn(
          "flex-1 wrap-anywhere",
          login === "failed" && "text-destructive",
        )}
      >
        {login === "done"
          ? t(($) => {
              return $.localAgent.signedIn;
            })
          : login === "failed"
            ? t(($) => {
                return $.localAgent.loginFailed;
              })
            : t(
                ($) => {
                  return $.localAgent.loginHint;
                },
                { computer },
              )}
      </span>
      {login !== "done" && (
        <Button
          type="button"
          variant="outline"
          size="sm"
          pending={login === "pending"}
          disabled={checking || setup?.status === "pending"}
          onClick={() => {
            send({ type: "setup", action: "login", agent });
          }}
        >
          {t(($) => {
            return $.localAgent.signIn;
          })}
        </Button>
      )}
    </div>
  );
}

function NewSessionFields({
  agents,
  panel,
  connectionId,
  defaultName,
}: AgentPanelProps & {
  readonly agents: AgentCatalog["agents"];
  readonly defaultName: string;
}) {
  const { t } = useTranslation();
  const dialog = useGet(panel.dialog$);
  const { canSetup } = useGet(panel.view$);
  const choose = useSet(panel.chooseAgent$);
  const selected =
    dialog?.agent && agents.includes(dialog.agent) ? dialog.agent : agents[0];
  const options = agents.map((agent) => {
    return {
      value: agent,
      label: providers[agent],
    };
  });
  return (
    <DialogBody className="grid gap-4">
      <div className="grid gap-1.5 text-sm">
        {t(($) => {
          return $.localAgent.title;
        })}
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
        {canSetup && selected && (
          <AgentLogin
            agent={selected}
            panel={panel}
            connectionId={connectionId}
          />
        )}
      </div>
      <label className="grid gap-1.5 text-sm">
        {t(($) => {
          return $.localAgent.name;
        })}
        <Input
          name="name"
          placeholder={defaultName}
          autoComplete="off"
          maxLength={32}
          pattern="(?!t[0-9]+$)[a-z][a-z0-9_\-]{0,31}"
          title={t(($) => {
            return $.localAgent.format;
          })}
        />
        <span className="text-xs text-muted-foreground">
          {t(($) => {
            return $.localAgent.format;
          })}
        </span>
      </label>
      <WorkingFolder panel={panel} connectionId={connectionId} />
    </DialogBody>
  );
}

function SessionDialog({ panel, connectionId }: AgentPanelProps) {
  const { t } = useTranslation();
  const dialog = useGet(panel.dialog$);
  const defaultName = useGet(panel.defaultName$);
  const { agents, name } = useGet(panel.view$);
  const send = useSet(panel.action$);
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
        <form
          className="flex flex-col gap-4"
          onSubmit={(event) => {
            event.preventDefault();
            if (ending) {
              if (name) {
                send({ type: "stop", name });
              }
              return;
            }
            const fields = new FormData(event.currentTarget);
            const agent = localAgent.parse(fields.get("agent"));
            send({
              type: "start",
              agent,
              name: String(fields.get("name")) || defaultName,
              cwd: String(fields.get("cwd")),
            });
          }}
        >
          {!ending && (
            <NewSessionFields
              agents={agents}
              panel={panel}
              connectionId={connectionId}
              defaultName={defaultName}
            />
          )}
          <DialogFooter>
            <DialogClose render={<Button type="button" variant="outline" />}>
              {t(($) => {
                return $.remoteDevices.cancel;
              })}
            </DialogClose>
            <Button type="submit" variant={ending ? "destructive" : "default"}>
              {ending
                ? title
                : t(($) => {
                    return $.localAgent.start;
                  })}
            </Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}

const vendors = Object.freeze({
  codex: "OpenAI",
  claude: "Anthropic",
  antigravity: "Google",
});

function CheckAgents({ panel }: Pick<AgentPanelProps, "panel">) {
  const { t } = useTranslation();
  const { checking, setup, canSetup } = useGet(panel.view$);
  const check = useSet(panel.checkAgents$);
  return (
    <Button
      variant={canSetup ? "quiet" : "outline"}
      size="sm"
      pending={checking}
      disabled={setup?.status === "pending"}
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
  const { agents, setup, checking } = useGet(panel.view$);
  const send = useSet(panel.requestSetup$);
  const show = useSet(panel.showDialog$);
  const computer = useComputerName(connectionId);
  const busy = setup?.status === "pending";
  return (
    <div className="flex min-h-0 flex-1 overflow-y-auto p-4 text-sm">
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
        <Card className="mt-6 divide-y divide-divider px-4 text-left">
          {localAgent.options.map((agent) => {
            const installed = agents.includes(agent);
            const install =
              setup?.action === "install" && setup.agent === agent
                ? setup.status
                : undefined;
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
                      send({ type: "setup", action: "install", agent });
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
        <div className="mt-4 flex flex-wrap items-center justify-center text-muted-foreground">
          {agents.length === 0 &&
            t(($) => {
              return $.localAgent.alreadyInstalled;
            })}
          <CheckAgents panel={panel} />
        </div>
      </div>
    </div>
  );
}

export function AgentPanel({ panel, connectionId }: AgentPanelProps) {
  const { t } = useTranslation();
  const { phase, agents, canSetup } = useGet(panel.view$);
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
      <div
        ref={mount}
        className={cn(
          "min-h-0 flex-1 overflow-hidden",
          phase !== "ready" && "hidden",
        )}
      />
      {empty && canSetup ? (
        <AgentSetupPanel panel={panel} connectionId={connectionId} />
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
