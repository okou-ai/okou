import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Bot, ChevronRight, History, Laptop, Plus } from "lucide-react";
import { localAgent } from "@okouai/core/node-tunnel/agent";
import {
  Button,
  Card,
  Dialog,
  DialogBody,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
  Skeleton,
} from "@okouai/ui";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { agentLauncher } from "../../signals/agent-launcher.ts";
import {
  agentSearch$,
  catalogHosts,
  localAgents$,
  pendingAgentHosts$,
  searchAgents$,
} from "../../signals/agent-catalog.ts";
import { computerCatalog$ } from "../../signals/remote-device-directory.ts";
import {
  AgentChoices,
  AgentIcon,
  SessionForm,
  CheckAgents,
} from "./remote-agent.tsx";
import {
  useDeviceHost,
  RemoteDeviceLoadError,
} from "./remote-device-directory.tsx";
import { AddNodeDialog } from "./computer-use-download-dialog.tsx";
import { ComputerPresenceBadge } from "./computer-identity.tsx";

export function AgentShortcuts() {
  const { t } = useTranslation();
  const show = useSet(agentLauncher.show$);
  const rows = useGet(localAgents$);
  const pending = useGet(pendingAgentHosts$);
  const term = useGet(agentSearch$);
  if (!rows.length && !pending.length && !term.trim()) {
    return null;
  }
  return (
    <>
      <Button
        variant="quiet"
        size="icon-sm"
        showTooltip
        aria-label={t(($) => {
          return $.localAgent.sessionHistory;
        })}
        onClick={() => {
          return show("history");
        }}
      >
        <History />
      </Button>
      <Button
        variant="quiet"
        size="icon-sm"
        showTooltip
        aria-label={t(($) => {
          return $.localAgent.create;
        })}
        onClick={() => {
          return show("new");
        }}
      >
        <Plus />
      </Button>
    </>
  );
}

export function AgentEmpty() {
  const { t } = useTranslation();
  const search = useSet(searchAgents$);
  const query = useGet(agentSearch$);
  if (query.trim()) {
    return (
      <div className="flex flex-col items-center gap-2 p-4 text-center text-sm">
        <p role="status">
          {t(($) => {
            return $.localAgent.home.noResults;
          })}
        </p>
        <Button
          size="sm"
          variant="outline"
          onClick={() => {
            return search("");
          }}
        >
          {t(($) => {
            return $.artifacts.library.clearSearch;
          })}
        </Button>
      </div>
    );
  }
  return <AgentWelcome />;
}

function AgentWelcome() {
  const { t } = useTranslation();
  const show = useSet(agentLauncher.show$);
  const devices = useLastLoadable(computerCatalog$);
  if (devices.state === "loading") {
    return <Skeleton className="m-3 h-9" />;
  }
  if (devices.state === "hasError") {
    return <RemoteDeviceLoadError />;
  }
  const supported = devices.data.some((d) => {
    return catalogHosts(d).length > 0;
  });
  return (
    <div className="flex flex-col items-center gap-2 px-4 py-8 text-center text-sm">
      <div className="rounded-xl bg-muted p-2">
        <Bot size={20} />
      </div>
      <h3 className="font-medium">
        {t(($) => {
          return $.localAgent.workOnFiles;
        })}
      </h3>
      <p className="mb-2 text-sm text-muted-foreground">
        {t(($) => {
          return supported
            ? $.localAgent.workOnFilesHint
            : $.localAgent.connectHint;
        })}
      </p>
      {supported ? (
        <>
          <Button
            className="w-full"
            onClick={() => {
              return show("new");
            }}
          >
            <Plus />
            {t(($) => {
              return $.localAgent.create;
            })}
          </Button>
          <Button
            variant="quiet"
            size="sm"
            onClick={() => {
              return show("history");
            }}
          >
            <History />
            {t(($) => {
              return $.localAgent.sessionHistory;
            })}
          </Button>
        </>
      ) : (
        <AddNodeDialog trigger={<Button variant="neutral" />} />
      )}
    </div>
  );
}

function ComputerRow({
  target,
}: {
  readonly target: ReturnType<typeof catalogHosts>[number];
}) {
  const { t } = useTranslation();
  const host = useDeviceHost(target.connection);
  const offline = host?.status === "offline";
  const pick = useSet(agentLauncher.pick$);
  const signal = useViewSignal();
  return (
    <Button
      variant="quiet"
      className="h-auto w-full justify-start gap-3 py-3 text-start text-foreground"
      onClick={() => {
        return pick({ id: target.id, name: target.name }, signal);
      }}
      disabled={offline}
    >
      <span className="grid shrink-0">
        <Laptop className="col-start-1 row-start-1" />
        {host && <ComputerPresenceBadge online={!offline} />}
      </span>
      <span className="min-w-0 flex-1 truncate">{target.name}</span>
      {host && (
        <span className="text-xs text-muted-foreground" aria-hidden>
          {t(($) => {
            return offline ? $.remoteDevices.offline : $.remoteDevices.online;
          })}
        </span>
      )}
      {!offline && <ChevronRight />}
    </Button>
  );
}
function ComputerPicker() {
  const devices = useLastLoadable(computerCatalog$);
  if (devices.state === "loading") {
    return <Skeleton className="h-12" />;
  }
  if (devices.state === "hasError") {
    return <RemoteDeviceLoadError />;
  }
  const hosts = devices.data.flatMap(catalogHosts);
  return hosts.length ? (
    <DialogBody>
      <Card className="divide-y divide-divider">
        {hosts.map((host) => {
          return <ComputerRow key={host.id} target={host} />;
        })}
      </Card>
    </DialogBody>
  ) : (
    <AddNodeDialog trigger={<Button variant="neutral" />} />
  );
}

function SessionHistory() {
  const { t } = useTranslation();
  const { sessions, agents, phase, failed } = useGet(agentLauncher.view$);
  const send = useSet(agentLauncher.action$);
  const create = useSet(agentLauncher.create$);
  const ended = sessions.filter((s) => {
    return s.state === "ended";
  });
  return (
    <DialogBody className="grid gap-3">
      {!ended.length && (
        <p className="text-sm text-muted-foreground">
          {t(($) => {
            return $.localAgent.noHistory;
          })}
        </p>
      )}
      {ended.map((s) => {
        const installed = agents.includes(s.agent);
        return (
          <div key={s.name} className="flex min-w-0 items-center gap-3">
            <AgentIcon agent={s.agent} size={20} />
            <div className="min-w-0 flex-1 text-sm">
              <div className="truncate font-medium">{s.name}</div>
              <p
                className="truncate text-xs text-muted-foreground"
                title={s.cwd}
              >
                {s.cwd}
              </p>
              {(!installed || !s.resumable) && (
                <p className="text-xs text-muted-foreground">
                  {t(($) => {
                    return s.resumable
                      ? $.localAgent.agentMissing
                      : $.localAgent.notResumable;
                  })}
                </p>
              )}
            </div>
            <Button
              size="sm"
              variant="outline"
              aria-label={t(
                ($) => {
                  return $.localAgent.resume;
                },
                { name: s.name },
              )}
              disabled={phase !== "empty" || !s.resumable || !installed}
              onClick={() => {
                return send({ type: "resume", name: s.name });
              }}
            >
              {t(($) => {
                return $.localAgent.resumeAction;
              })}
            </Button>
          </div>
        );
      })}
      {failed && (
        <p role="alert" className="text-sm text-destructive">
          {t(($) => {
            return $.localAgent.launchFailed;
          })}
        </p>
      )}
      <Button
        variant="neutral"
        disabled={phase !== "empty"}
        onClick={() => {
          return create();
        }}
      >
        <Plus />
        {t(($) => {
          return $.localAgent.create;
        })}
      </Button>
    </DialogBody>
  );
}

function Preparation() {
  const { t } = useTranslation();
  const { phase, intent, target, canInstall, agents, failed } = useGet(
    agentLauncher.view$,
  );
  const dialog = useGet(agentLauncher.dialog$);
  const setup = useSet(agentLauncher.showDialog$);
  const pick = useSet(agentLauncher.pick$);
  const signal = useViewSignal();
  if (!target) {
    return <ComputerPicker />;
  }
  if (phase === "connecting") {
    return (
      <p role="status" className="text-sm text-muted-foreground">
        {t(($) => {
          return $.webTerminal.connecting;
        })}
      </p>
    );
  }
  if (phase === "denied" || phase === "disconnected") {
    return (
      <DialogBody className="grid gap-3">
        <p role="alert" className="text-sm">
          {t(($) => {
            return phase === "denied"
              ? $.webTerminal.denied
              : $.webTerminal.disconnected;
          })}
        </p>
        <Button
          variant="outline"
          onClick={() => {
            return pick(target, signal);
          }}
        >
          {t(($) => {
            return $.webTerminal.retry;
          })}
        </Button>
      </DialogBody>
    );
  }
  if (intent === "history") {
    return <SessionHistory />;
  }
  if (!dialog || !agents.length) {
    return canInstall ? (
      <AgentChoices panel={agentLauncher} />
    ) : (
      <DialogBody className="grid gap-3">
        <p>
          {t(($) => {
            return $.localAgent.install;
          })}
        </p>
        <CheckAgents panel={agentLauncher} />
      </DialogBody>
    );
  }
  return (
    <SessionForm
      panel={agentLauncher}
      connectionId={target.id}
      pending={phase !== "empty"}
      failed={failed}
      onInstall={
        canInstall && agents.length < localAgent.options.length
          ? () => {
              setup(null);
            }
          : undefined
      }
    />
  );
}

export function AgentLauncher() {
  const { t } = useTranslation();
  const mount = useSet(agentLauncher.mount$);
  const { intent, target, phase, installation } = useGet(agentLauncher.view$);
  const show = useSet(agentLauncher.show$);
  const busy = phase === "pending" || installation?.status === "pending";
  return (
    <div ref={mount} className="contents">
      <Dialog
        open={intent !== null}
        onOpenChange={(open, details) => {
          if (!open) {
            if (busy) {
              details.cancel();
              return;
            }
            show(null);
          }
        }}
      >
        <DialogContent
          maxWidth="sm"
          hideWhenNestedOpen
          showCloseButton={!busy}
          contentClassName="ph-no-capture"
        >
          <DialogHeader>
            <DialogTitle>
              {t(($) => {
                return intent === "history"
                  ? $.localAgent.sessionHistory
                  : $.localAgent.create;
              })}
            </DialogTitle>
            {!target && (
              <DialogDescription>
                {t(($) => {
                  return intent === "history"
                    ? $.localAgent.historyHint
                    : $.localAgent.pickComputer;
                })}
              </DialogDescription>
            )}
          </DialogHeader>
          {target && (
            <div className="flex min-w-0 items-center gap-2 border-b border-divider pb-2 text-sm">
              <Laptop size={16} />
              <span className="min-w-0 flex-1 truncate font-medium">
                {target.name}
              </span>
              <Button
                variant="quiet"
                size="sm"
                disabled={busy}
                onClick={() => {
                  return show(intent);
                }}
              >
                {t(($) => {
                  return $.localAgent.change;
                })}
              </Button>
            </div>
          )}
          {intent && <Preparation />}
        </DialogContent>
      </Dialog>
    </div>
  );
}
