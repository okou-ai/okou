import { localAgent, type AgentCatalog } from "@okouai/core/node-tunnel/agent";
import {
  Button,
  cn,
  Dialog,
  DialogBody,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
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
} from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import {
  Bot,
  Check,
  ChevronDown,
  History,
  Plus,
  RotateCw,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { ProviderIcon } from "./components/settings/provider-icons.tsx";
import type { NodeSidebarSignals } from "../../signals/remote-node.ts";

type AgentSignals = NodeSidebarSignals["agent"];
interface Props {
  readonly signals: AgentSignals;
}
const providers = Object.freeze({
  codex: "Codex",
  claude: "Claude Code",
  antigravity: "Antigravity",
});
type Session = AgentCatalog["sessions"][number];

function AgentIcon({ agent }: { readonly agent: Session["agent"] }) {
  const type =
    agent === "codex"
      ? "codex-oauth-token"
      : agent === "claude"
        ? "claude-code-oauth-token"
        : "antigravity";
  return <ProviderIcon type={type} size={16} />;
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

export function AgentTab({
  signals,
  active,
}: Props & { readonly active: boolean }) {
  const { t } = useTranslation();
  const view = useGet(signals.view$);
  const send = useSet(signals.action$);
  const show = useSet(signals.showDialog$);
  const name = t(($) => {
    return $.localAgent.title;
  });
  const label = (
    <>
      <Bot size={15} />
      <span>{name}</span>
    </>
  );
  if (!active) {
    return <TabsTrigger value="agent">{label}</TabsTrigger>;
  }
  const live = view.sessions.filter((s) => {
    return s.state !== "ended";
  });
  const past = view.sessions.filter((s) => {
    return s.state === "ended";
  });
  const pending = live.some((s) => {
    return s.name !== view.name && s.state === "blocked";
  });
  return (
    <DropdownMenu
      onOpenChange={(open) => {
        if (open) {
          send({ type: "list" });
        }
      }}
    >
      <DropdownMenuTrigger
        render={
          <TabsTrigger
            value="agent"
            className="min-w-20 shrink data-active:hover:bg-state-hover"
          />
        }
        disabled={
          view.phase !== "ready" &&
          view.phase !== "empty" &&
          view.phase !== "unavailable"
        }
      >
        {label}
        {view.name && (
          <span className="hidden max-w-36 truncate font-normal text-muted-foreground @2xl:inline">
            {" "}
            · {view.name}
          </span>
        )}
        {pending && (
          <span
            aria-label={t(($) => {
              return $.localAgent.blocked;
            })}
            className="size-1.5 rounded-full bg-amber-500"
          />
        )}
        <ChevronDown size={14} />
      </DropdownMenuTrigger>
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
        {past.length > 0 && <EndedSessions signals={signals} past={past} />}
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
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function EndedSessions({
  signals,
  past,
}: Props & { readonly past: Session[] }) {
  const { t } = useTranslation();
  const view = useGet(signals.view$);
  const send = useSet(signals.action$);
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

function NewSessionFields({
  agents,
  cwd,
}: {
  readonly agents: AgentCatalog["agents"];
  readonly cwd?: string;
}) {
  const { t } = useTranslation();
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
        <Select name="agent" items={options} defaultValue={agents[0]} required>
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
      <label className="grid gap-1.5 text-sm">
        {t(($) => {
          return $.localAgent.name;
        })}
        <Input
          name="name"
          required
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
      <label className="grid gap-1.5 text-sm">
        {t(($) => {
          return $.localAgent.cwd;
        })}
        <Input
          name="cwd"
          defaultValue={cwd ?? "~"}
          required
          pattern="(?:/.*|~(?:/.*)?)"
          autoComplete="off"
        />
      </label>
    </DialogBody>
  );
}

function SessionDialog({ signals, cwd }: Props & { readonly cwd?: string }) {
  const { t } = useTranslation();
  const dialog = useGet(signals.dialog$);
  const { agents, name } = useGet(signals.view$);
  const send = useSet(signals.action$);
  const show = useSet(signals.showDialog$);
  const ending = dialog === "end";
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
      <DialogContent maxWidth="sm">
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
              name: String(fields.get("name")),
              cwd: String(fields.get("cwd")),
            });
          }}
        >
          {!ending && <NewSessionFields agents={agents} cwd={cwd} />}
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

export function AgentPanel({
  signals,
  cwd,
}: Props & { readonly cwd?: string }) {
  const { t } = useTranslation();
  const { phase, name, agents, sessions } = useGet(signals.view$);
  const current = sessions.find((s) => {
    return s.name === name;
  });
  const mount = useSet(signals.mount$);
  const attempt = useGet(signals.attempt$);
  const show = useSet(signals.showDialog$);
  const reconnect = useSet(signals.reconnect$);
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
    <section className="flex h-full min-h-0 flex-col">
      {phase === "ready" && current && (
        <div className="flex items-center gap-2 px-4 py-2 text-sm">
          <AgentIcon agent={current.agent} />
          <span className="sr-only @2xl:not-sr-only @2xl:font-medium">
            {providers[current.agent]}
          </span>
          <span className="max-w-[45%] truncate font-medium @2xl:hidden">
            {current.name}
          </span>
          <span aria-hidden="true" className="text-muted-foreground">
            /
          </span>
          <span
            className="flex-1 truncate font-mono text-xs text-muted-foreground"
            title={current.cwd}
          >
            {current.cwd}
          </span>
          <Status session={current} />
        </div>
      )}
      <div
        key={attempt}
        ref={mount}
        className={cn(
          "min-h-0 flex-1 overflow-hidden",
          phase !== "ready" && "hidden",
        )}
      />
      {phase !== "ready" && (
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
            ) : (
              <Button
                variant="outline"
                onClick={() => {
                  reconnect();
                }}
              >
                {t(($) => {
                  return $.webTerminal.retry;
                })}
              </Button>
            ))}
        </div>
      )}
      <SessionDialog signals={signals} cwd={cwd} />
    </section>
  );
}
