import { agentLauncher } from "../../signals/agent-launcher.ts";
import { useNodePanel } from "./use-node-panel.ts";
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
  Radio,
  RadioGroup,
  ScrollArea,
  ScrollBar,
} from "@okouai/ui";
import type { Computed } from "ccstate";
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
import {
  DesktopFolderPicker,
  useFolderBrowser,
} from "../components/desktop-folder-picker.tsx";
import { closeRemotePanel$ } from "../../signals/remote-desktop.ts";
import { AgentStatus } from "./agent-status.tsx";
import {
  agentConnectEverythingImg,
  agentSessionUnavailableImg,
  deviceOfflineImg,
} from "./platform-assets.ts";
import { StandaloneSessionHeader } from "./standalone-session-header.tsx";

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

function AgentSessionRow({
  session,
  disabled,
  onSelect,
}: {
  readonly session: Session;
  readonly disabled: boolean;
  readonly onSelect: () => void;
}) {
  return (
    <button
      type="button"
      disabled={disabled}
      className="flex h-14 w-full items-center gap-1.5 rounded-lg px-2 text-start hover:bg-state-hover disabled:opacity-50"
      onClick={onSelect}
    >
      <AgentIcon agent={session.agent} />
      <span className="grid min-w-0 flex-1 gap-0.5">
        <span className="truncate text-sm font-medium" dir="auto">
          {session.name}
        </span>
        <span className="truncate text-xs text-muted-foreground" dir="auto">
          {providers[session.agent]} · {session.cwd}
        </span>
      </span>
      <AgentStatus session={session} />
      <ChevronRight
        aria-hidden
        className="size-4 shrink-0 text-muted-foreground"
      />
    </button>
  );
}

function AgentListEmpty({
  full,
  phase,
  missingAgents,
  onSetup,
  onCreate,
}: {
  readonly full: boolean;
  readonly phase: ReturnType<AgentSignals["view$"]["read"]>["phase"];
  readonly missingAgents: boolean;
  readonly onSetup: () => void;
  readonly onCreate: () => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex items-center justify-between gap-2 px-2 py-2.5">
      <p className="text-sm text-muted-foreground">
        {t(($) => {
          return phase === "denied"
            ? $.webTerminal.denied
            : phase === "disconnected"
              ? $.localAgent.home.failed
              : missingAgents
                ? $.localAgent.noAgentsInstalled
                : $.remoteDevices.noAgents;
        })}
      </p>
      {!full && phase === "empty" && (
        <Button
          size="xs"
          variant="outline"
          onClick={missingAgents ? onSetup : onCreate}
        >
          {missingAgents ? (
            t(($) => {
              return $.localAgent.setupAction;
            })
          ) : (
            <>
              <Plus />
              {t(($) => {
                return $.localAgent.create;
              })}
            </>
          )}
        </Button>
      )}
    </div>
  );
}

export function AgentList({ full = false }: { readonly full?: boolean }) {
  const nodePanel = useNodePanel();
  const { t } = useTranslation();
  const { sessions, agents, phase } = useGet(nodePanel.agent.view$);
  const select = useSet(nodePanel.select$);
  const send = useSet(nodePanel.agent.action$);
  const create = useSet(nodePanel.agent.createSession$);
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
  const missingAgents = phase === "empty" && agents.length === 0;
  function renderRow(s: Session) {
    const past = s.state === "ended";
    return (
      <AgentSessionRow
        key={s.name}
        session={s}
        disabled={past && (!s.resumable || !agents.includes(s.agent))}
        onSelect={() => {
          if (past) {
            send({ type: "resume", name: s.name });
          } else {
            select("agent", s.name);
          }
        }}
      />
    );
  }
  return (
    <section className="-mx-2 min-w-0">
      <div className="flex h-8 items-center gap-2 ps-2">
        <h2 className="text-sm font-semibold">
          {t(($) => {
            return full ? $.localAgent.sessions : $.remoteDevices.localAgents;
          })}
        </h2>
        <span className="text-xs text-muted-foreground">{live.length}</span>
        {full ? (
          <Button
            size="xs"
            variant="quiet"
            className="ms-auto gap-1 px-2"
            onClick={() => {
              create();
            }}
          >
            <Plus />
            {t(($) => {
              return $.localAgent.create;
            })}
          </Button>
        ) : (
          <Button
            size="xs"
            variant="quiet"
            className="ms-auto gap-1.5 px-2"
            onClick={() => {
              return select("agent");
            }}
          >
            {t(($) => {
              return $.localAgent.home.all;
            })}
            <ChevronRight />
          </Button>
        )}
      </div>
      {live.map(renderRow)}
      {!live.length && (
        <AgentListEmpty
          full={full}
          phase={phase}
          missingAgents={missingAgents}
          onSetup={() => {
            select("agent");
          }}
          onCreate={() => {
            create();
          }}
        />
      )}
      {!!ended.length && (
        <details className="group">
          <summary className="flex h-8 cursor-default list-none items-center gap-1.5 rounded-lg px-2 text-xs text-muted-foreground hover:bg-state-hover">
            <ChevronRight className="size-4 shrink-0 group-open:rotate-90" />
            {t(($) => {
              return $.localAgent.history;
            })}{" "}
            ({ended.length})
          </summary>
          {ended.map(renderRow)}
        </details>
      )}
    </section>
  );
}

export function AgentActions({ panel }: { readonly panel: AgentSignals }) {
  const { t } = useTranslation();
  const view = useGet(panel.view$);
  const create = useSet(panel.createSession$);
  const confirmEnd = useSet(panel.confirmEnd$);
  const past = view.sessions.filter((s) => {
    return s.state === "ended";
  });
  return (
    <>
      <DropdownMenuItem
        onClick={() => {
          create();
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
            confirmEnd(true);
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

export function EndedSessionItems({
  past,
  panel,
}: {
  readonly past: Session[];
  readonly panel: AgentSignals;
}) {
  const { t } = useTranslation();
  const view = useGet(panel.view$);
  const send = useSet(panel.action$);
  return past.map((s) => {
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
  });
}

function EndedSessions({
  past,
  panel,
}: {
  readonly past: Session[];
  readonly panel: AgentSignals;
}) {
  const { t } = useTranslation();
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
        <EndedSessionItems past={past} panel={panel} />
      </DropdownMenuSubContent>
    </DropdownMenuSub>
  );
}

interface SetupProps {
  readonly deviceId: string;
}
interface ChoicesProps {
  readonly panel: Pick<
    AgentSignals,
    "createSession$" | "requestInstall$" | "checkAgents$" | "view$"
  >;
}
interface AgentPanelProps {
  readonly panel: AgentSignals;
  readonly deviceId: string;
}

export function WorkingFolder({ deviceId }: SetupProps) {
  const { t } = useTranslation();
  const signal = useViewSignal();
  const cwd = useGet(agentLauncher.draft$)?.cwd ?? "";
  const setCwd = useSet(agentLauncher.setCwd$);
  const browser = agentLauncher.folderBrowser;
  const open = useGet(browser.step$) === "folders";
  const folders = useFolderBrowser(browser, signal);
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
            folders.open(deviceId, cwd || null);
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
          <DesktopFolderPicker folders={folders} onConfirm={setCwd} />
        </DialogContent>
      </Dialog>
    </div>
  );
}

export function useComputerName(deviceId: string) {
  const devices = useLastResolved(remoteDeviceDirectory$);
  return terminalDevice(devices, deviceId).device?.displayName;
}

function AgentSelectorRow({
  agent,
  installed,
  status,
  canInstall,
  busy,
  checking,
  onInstall,
}: {
  readonly agent: Session["agent"];
  readonly installed: boolean;
  readonly status: "pending" | "failed" | undefined;
  readonly canInstall: boolean | undefined;
  readonly busy: boolean;
  readonly checking: boolean;
  readonly onInstall: () => void;
}) {
  const { t } = useTranslation();
  const subtitle = installed
    ? t(($) => {
        return $.localAgent.installed;
      })
    : status === "pending"
      ? t(($) => {
          return $.localAgent.installing;
        })
      : status === "failed"
        ? t(($) => {
            return $.localAgent.installFailed;
          })
        : canInstall
          ? vendors[agent]
          : t(($) => {
              return $.localAgent.notInstalled;
            });
  if (installed) {
    return (
      <label className="flex items-center gap-3 py-2.5">
        <Radio value={agent} />
        <AgentIcon agent={agent} size={20} />
        <div className="min-w-0 flex-1">
          <div className="font-medium wrap-anywhere">{providers[agent]}</div>
          <div className="text-xs text-muted-foreground">{subtitle}</div>
        </div>
      </label>
    );
  }
  return (
    <div className="flex items-center gap-3 py-2.5">
      <Radio value={agent} disabled />
      <AgentIcon agent={agent} size={20} />
      <div className="min-w-0 flex-1">
        <div className="font-medium text-muted-foreground wrap-anywhere">
          {providers[agent]}
        </div>
        <div
          role="status"
          className={cn(
            "text-xs text-muted-foreground",
            status === "failed" && "text-destructive",
          )}
        >
          {subtitle}
        </div>
      </div>
      {canInstall && (
        <Button
          type="button"
          variant="outline"
          size="sm"
          aria-label={
            status === "failed"
              ? undefined
              : t(
                  ($) => {
                    return $.localAgent.installAgent;
                  },
                  { agent: providers[agent] },
                )
          }
          disabled={busy || checking}
          pending={status === "pending"}
          onClick={onInstall}
        >
          {status === "failed" ? <RotateCw /> : <Download />}
          {status === "failed"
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
}

function AgentSelector({
  selected,
}: {
  readonly selected: Session["agent"] | null;
}) {
  const { t } = useTranslation();
  const { agents, installation, checking, canInstall } = useGet(
    agentLauncher.view$,
  );
  const choose = useSet(agentLauncher.chooseAgent$);
  const install = useSet(agentLauncher.requestInstall$);
  const busy = installation?.status === "pending";
  const hasMissingAgent = localAgent.options.some((agent) => {
    return !agents.includes(agent);
  });
  return (
    <div className="grid gap-2 text-sm">
      {agents.length === 0 && (
        <div className="flex items-center gap-3 rounded-xl bg-muted p-3">
          <img
            src={agentConnectEverythingImg}
            alt=""
            role="presentation"
            width={96}
            height={64}
            className="h-16 w-24 shrink-0 object-contain"
          />
          <div className="min-w-0">
            <p className="text-sm font-medium text-foreground">
              {t(($) => {
                return $.localAgent.setupBannerTitle;
              })}
            </p>
            <p className="mt-0.5 text-xs text-muted-foreground">
              {t(($) => {
                return $.localAgent.setupBannerDescription;
              })}
            </p>
          </div>
        </div>
      )}
      <div className="flex items-center justify-between gap-2">
        <span>
          {t(($) => {
            return $.localAgent.title;
          })}
        </span>
        {hasMissingAgent && <CheckAgents compact panel={agentLauncher} />}
      </div>
      <RadioGroup
        aria-label={t(($) => {
          return $.localAgent.title;
        })}
        value={selected ?? ""}
        disabled={busy}
        onValueChange={(value) => {
          if (
            (value === "codex" ||
              value === "claude" ||
              value === "antigravity") &&
            agents.includes(value)
          ) {
            choose(value);
          }
        }}
      >
        <Card className="divide-y divide-divider px-3">
          {localAgent.options.map((agent) => {
            return (
              <AgentSelectorRow
                key={agent}
                agent={agent}
                installed={agents.includes(agent)}
                status={
                  installation?.agent === agent
                    ? installation.status
                    : undefined
                }
                canInstall={canInstall}
                busy={busy}
                checking={checking}
                onInstall={() => {
                  install(agent);
                }}
              />
            );
          })}
        </Card>
      </RadioGroup>
    </div>
  );
}

function NewSessionFields({
  selected,
  deviceId,
  defaultName,
  focusName = false,
}: SetupProps & {
  readonly selected: Session["agent"] | null;
  readonly defaultName: string;
  readonly focusName?: boolean;
}) {
  const { t } = useTranslation();
  return (
    <DialogBody className="grid gap-4">
      <AgentSelector selected={selected} />
      <WorkingFolder deviceId={deviceId} />
      <label className="grid gap-1.5 text-sm">
        {t(($) => {
          return $.localAgent.name;
        })}
        <Input
          name="name"
          placeholder={defaultName}
          autoFocus={focusName}
          autoComplete="off"
          maxLength={32}
          pattern="(?!t[1-9][0-9bcdfghjkmnpqrstvwxyz]*$)[a-z][a-z0-9_\-]{0,31}"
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
    </DialogBody>
  );
}

function EndSessionDialog({ panel }: Pick<AgentPanelProps, "panel">) {
  const { t } = useTranslation();
  const name = useGet(panel.ending$);
  const confirm = useSet(panel.confirmEnd$);
  const send = useSet(panel.action$);
  const title = t(($) => {
    return $.localAgent.end;
  });
  return (
    <Dialog open={name !== null} onOpenChange={confirm}>
      <DialogContent maxWidth="sm">
        <DialogHeader>
          <DialogTitle>{title}</DialogTitle>
          <DialogDescription>
            {t(
              ($) => {
                return $.localAgent.confirm;
              },
              { name: name ?? "" },
            )}
          </DialogDescription>
        </DialogHeader>
        <DialogFooter>
          <DialogClose render={<Button variant="outline" />}>
            {t(($) => {
              return $.remoteDevices.cancel;
            })}
          </DialogClose>
          <Button
            variant="destructive"
            onClick={() => {
              if (name) {
                send({ type: "stop", name });
              }
            }}
          >
            {title}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

export function SessionForm({
  deviceId,
  pending = false,
  failed = false,
}: SetupProps & { readonly pending?: boolean; readonly failed?: boolean }) {
  const { t } = useTranslation();
  const draft = useGet(agentLauncher.draft$);
  const defaultName = useGet(agentLauncher.defaultName$);
  const { agents, installation, failedStart } = useGet(agentLauncher.view$);
  const send = useSet(agentLauncher.action$);
  const installing = installation?.status === "pending";
  const selected =
    draft?.agent && agents.includes(draft.agent) ? draft.agent : null;
  return (
    <form
      className="flex flex-col gap-4"
      onSubmit={(event) => {
        event.preventDefault();
        if (pending || installing) {
          return;
        }
        if (!selected) {
          return;
        }
        const fields = new FormData(event.currentTarget);
        const rawName = fields.get("name");
        const rawCwd = fields.get("cwd");
        send({
          type: "start",
          agent: selected,
          name: (typeof rawName === "string" ? rawName : "") || defaultName,
          cwd: typeof rawCwd === "string" ? rawCwd : "",
        });
      }}
    >
      <fieldset disabled={pending} className="min-w-0">
        <NewSessionFields
          selected={selected}
          deviceId={deviceId}
          defaultName={defaultName}
          focusName={Boolean(draft?.focusName)}
        />
      </fieldset>
      {failed && (
        <p role="alert" className="text-sm text-destructive">
          {failedStart?.reason === "alreadyExists" && failedStart.name
            ? t(
                ($) => {
                  return $.localAgent.nameExists;
                },
                { name: failedStart.name },
              )
            : t(($) => {
                return $.localAgent.launchFailed;
              })}
        </p>
      )}
      <DialogFooter>
        <DialogClose
          render={
            <Button
              type="button"
              disabled={pending || installing}
              variant="outline"
            />
          }
        >
          {t(($) => {
            return $.remoteDevices.cancel;
          })}
        </DialogClose>
        <Button
          type="submit"
          pending={pending}
          disabled={installing || !selected || !draft?.cwd.trim()}
        >
          {t(($) => {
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

export function CheckAgents({
  panel,
  compact = false,
}: {
  readonly panel: Pick<AgentSignals, "checkAgents$"> & {
    readonly view$: Computed<
      Pick<
        ReturnType<AgentSignals["view$"]["read"]>,
        "checking" | "installation" | "canInstall"
      >
    >;
  };
  readonly compact?: boolean;
}) {
  const { t } = useTranslation();
  const { checking, installation, canInstall } = useGet(panel.view$);
  const check = useSet(panel.checkAgents$);
  return (
    <Button
      type="button"
      variant={compact || canInstall ? "quiet" : "outline"}
      size={compact ? "xs" : "sm"}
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

function AgentSetupPanel({ panel, deviceId }: AgentPanelProps) {
  const { t } = useTranslation();
  const computer = useComputerName(deviceId);
  return (
    <div className="m-auto w-full max-w-sm text-center">
      <img
        src={agentConnectEverythingImg}
        alt=""
        role="presentation"
        width={192}
        height={128}
        className="mx-auto mb-3 h-32 w-48 object-contain"
      />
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

export function AgentChoices({ panel }: ChoicesProps) {
  const { t } = useTranslation();
  const { agents, installation, checking, canInstall } = useGet(panel.view$);
  const send = useSet(panel.requestInstall$);
  const create = useSet(panel.createSession$);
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
                        : canInstall
                          ? vendors[agent]
                          : t(($) => {
                              return $.localAgent.notInstalled;
                            })}
                </div>
              </div>
              {installed ? (
                <Button
                  variant="neutral"
                  size="sm"
                  disabled={busy}
                  onClick={() => {
                    create(agent);
                  }}
                >
                  <Plus />
                  {t(($) => {
                    return $.localAgent.create;
                  })}
                </Button>
              ) : canInstall ? (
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
              ) : null}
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

function AgentUnavailableStatus({
  panel,
  showBack,
}: {
  readonly panel: AgentSignals;
  readonly showBack: boolean;
}) {
  const { t } = useTranslation();
  const { failedLaunch } = useGet(panel.view$);
  const reconnect = useSet(panel.retry$);
  const retryLaunch = useSet(panel.retryLaunch$);
  const showSessions = useSet(panel.showSessions$);
  const duplicate = failedLaunch?.reason === "alreadyExists";
  return (
    <div className="flex min-h-0 flex-1 flex-col items-center justify-center gap-4 p-6 text-center text-sm">
      <img
        src={agentSessionUnavailableImg}
        alt=""
        role="presentation"
        width={192}
        height={128}
        className="h-32 w-48 object-contain"
      />
      {duplicate ? (
        <div className="grid max-w-sm gap-1.5">
          <p role="status" className="font-medium text-foreground">
            {t(
              ($) => {
                return $.localAgent.nameExists;
              },
              { name: failedLaunch.name },
            )}
          </p>
          <p className="text-balance text-muted-foreground">
            {t(($) => {
              return $.localAgent.nameExistsHint;
            })}
          </p>
        </div>
      ) : (
        <p
          role="status"
          className="max-w-sm text-balance text-muted-foreground"
        >
          {t(($) => {
            return failedLaunch
              ? $.localAgent.launchFailed
              : $.localAgent.unavailable;
          })}
        </p>
      )}
      <div className="flex flex-wrap items-center justify-center gap-2">
        {failedLaunch ? (
          <>
            <Button
              variant="neutral"
              onClick={() => {
                retryLaunch();
              }}
            >
              {t(($) => {
                return duplicate
                  ? $.localAgent.chooseAnotherName
                  : $.localAgent.editSession;
              })}
            </Button>
            {showBack && (
              <Button
                variant="outline"
                onClick={() => {
                  showSessions();
                }}
              >
                {t(($) => {
                  return $.localAgent.backToSessions;
                })}
              </Button>
            )}
          </>
        ) : showBack ? (
          <Button
            variant="outline"
            onClick={() => {
              showSessions();
            }}
          >
            {t(($) => {
              return $.localAgent.backToSessions;
            })}
          </Button>
        ) : (
          <Button variant="outline" onClick={reconnect}>
            {t(($) => {
              return $.webTerminal.retry;
            })}
          </Button>
        )}
      </div>
    </div>
  );
}

function AgentPanelStatus({
  panel,
  showBack,
}: {
  readonly panel: AgentSignals;
  readonly showBack: boolean;
}) {
  const { t } = useTranslation();
  const { phase, agents } = useGet(panel.view$);
  const create = useSet(panel.createSession$);
  const reconnect = useSet(panel.retry$);
  if (phase === "connecting" || phase === "pending") {
    return (
      <div className="flex min-h-0 flex-1 flex-col items-center justify-center gap-4 p-6 text-center text-sm">
        <p role="status" className="text-muted-foreground">
          {t(($) => {
            return $.webTerminal.connecting;
          })}
        </p>
      </div>
    );
  }
  if (phase === "empty") {
    return (
      <div className="flex min-h-0 flex-1 flex-col items-center justify-center gap-4 p-6 text-center text-sm">
        <p role="status" className="text-muted-foreground">
          {t(($) => {
            return agents.length ? $.localAgent.empty : $.localAgent.install;
          })}
        </p>
        {agents.length ? (
          <Button
            variant="outline"
            onClick={() => {
              create();
            }}
          >
            <Plus />
            {t(($) => {
              return $.localAgent.create;
            })}
          </Button>
        ) : (
          <CheckAgents panel={panel} />
        )}
      </div>
    );
  }
  if (phase === "unavailable") {
    return <AgentUnavailableStatus panel={panel} showBack={showBack} />;
  }
  return (
    <div className="flex min-h-0 flex-1 flex-col items-center justify-center gap-4 p-6 text-center text-sm">
      <img
        src={deviceOfflineImg}
        alt=""
        role="presentation"
        width={192}
        height={128}
        className="h-32 w-48 object-contain"
      />
      <p role="status" className="max-w-sm text-balance text-muted-foreground">
        {t(($) => {
          return phase === "denied"
            ? $.webTerminal.denied
            : $.webTerminal.disconnected;
        })}
      </p>
      <Button variant="outline" onClick={reconnect}>
        {t(($) => {
          return $.webTerminal.retry;
        })}
      </Button>
    </div>
  );
}

export function AgentPanel({ panel, deviceId }: AgentPanelProps) {
  const { t } = useTranslation();
  const { phase, agents, canInstall, sessions } = useGet(panel.view$);
  const mount = useSet(panel.mount$);
  const empty = phase === "empty";
  return (
    <section className="flex min-h-0 flex-1 flex-col h-full">
      <div
        ref={mount}
        className={cn(
          "min-h-0 flex-1 overflow-hidden",
          phase !== "ready" && "hidden",
        )}
      />
      {panel !== standaloneAgent && empty && sessions.length ? (
        <PanelBody contentClassName="flex flex-col gap-6 p-4">
          <AgentList full />
          <section className="grid gap-3 text-sm">
            <h2 className="font-semibold">
              {t(($) => {
                return $.localAgent.codingAgents;
              })}
            </h2>
            <AgentChoices panel={panel} />
          </section>
        </PanelBody>
      ) : empty &&
        (canInstall || (panel !== standaloneAgent && agents.length > 0)) ? (
        <ScrollArea.Root className="min-h-0 min-w-0 flex-1">
          <ScrollArea.Viewport focusable={false} className="size-full">
            <ScrollArea.Content className="flex min-h-full flex-col p-4 text-sm">
              <AgentSetupPanel panel={panel} deviceId={deviceId} />
            </ScrollArea.Content>
          </ScrollArea.Viewport>
          <ScrollBar />
        </ScrollArea.Root>
      ) : (
        phase !== "ready" && (
          <AgentPanelStatus
            panel={panel}
            showBack={panel !== standaloneAgent}
          />
        )
      )}
      <EndSessionDialog panel={panel} />
    </section>
  );
}

export function StandaloneAgent({ deviceId }: { readonly deviceId: string }) {
  const { t } = useTranslation();
  const close = useSet(closeRemotePanel$);
  const { sessions, name, phase, latency } = useGet(standaloneAgent.view$);
  const send = useSet(standaloneAgent.action$);
  const create = useSet(standaloneAgent.createSession$);
  const title = t(($) => {
    return $.localAgent.home.title;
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
        detail: <AgentStatus session={session} />,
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
        deviceId={deviceId}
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
        create={() => {
          create();
        }}
        chooseLabel={title}
        optionsLabel={t(($) => {
          return $.settings.shared.moreOptions;
        })}
        options={<AgentActions panel={standaloneAgent} />}
        onClose={close}
      />
      <AgentPanel panel={standaloneAgent} deviceId={deviceId} />
    </RemoteViewport>
  );
}
