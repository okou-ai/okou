import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { ChevronRight, History, Laptop, Plus } from "lucide-react";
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
  searchAgents$,
} from "../../signals/agent-catalog.ts";
import { ownedComputerCatalog$ } from "../../signals/remote-device-directory.ts";
import {
  AgentChoices,
  AgentIcon,
  SessionForm,
  CheckAgents,
} from "./remote-agent.tsx";
import {
  useDeviceOnline,
  RemoteDeviceLoadError,
} from "./remote-device-directory.tsx";
import { AddNodeDialog } from "./computer-use-download-dialog.tsx";
import { ComputerPresenceBadge } from "./computer-identity.tsx";

export function AgentShortcuts() {
  const { t } = useTranslation();
  const show = useSet(agentLauncher.show$);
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
      <div className="flex flex-col items-center gap-1.5 px-3 py-3 text-center text-xs text-muted-foreground">
        <p role="status">
          {t(($) => {
            return $.localAgent.home.noResults;
          })}
        </p>
        <Button
          size="xs"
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
  return (
    <p
      role="status"
      className="px-3 py-3 text-center text-xs text-muted-foreground"
    >
      {t(($) => {
        return $.localAgent.empty;
      })}
    </p>
  );
}

function ComputerRow({
  target,
}: {
  readonly target: ReturnType<typeof catalogHosts>[number];
}) {
  const { t } = useTranslation();
  const online = useDeviceOnline(target.connection);
  const offline = online === false;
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
        {online !== null && <ComputerPresenceBadge online={online} />}
      </span>
      <span className="min-w-0 flex-1 truncate">{target.name}</span>
      {online !== null && (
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
  const devices = useLastLoadable(ownedComputerCatalog$);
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
  const create = useSet(agentLauncher.createSession$);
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
  const dialog = useGet(agentLauncher.draft$);
  const setup = useSet(agentLauncher.installOptions$);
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
            if ("name" in target) {
              return pick(target, signal);
            }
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
  if (!dialog || ("name" in target && !agents.length)) {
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
      deviceId={target.id}
      pending={phase !== "empty"}
      failed={failed}
      onInstall={
        "name" in target &&
        canInstall &&
        agents.length < localAgent.options.length
          ? () => {
              setup();
            }
          : undefined
      }
    />
  );
}

export function AgentLauncher() {
  const { t } = useTranslation();
  const { intent, target, phase, installation } = useGet(agentLauncher.view$);
  const show = useSet(agentLauncher.show$);
  const busy = phase === "pending" || installation?.status === "pending";
  return (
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
        {target && "name" in target && (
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
  );
}
