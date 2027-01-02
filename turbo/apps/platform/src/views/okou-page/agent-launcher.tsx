import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useSet,
} from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Laptop, Plug, Plus, Terminal } from "lucide-react";
import {
  Button,
  Card,
  Dialog,
  DialogBody,
  DialogContent,
  DialogHeader,
  DialogTitle,
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
  Skeleton,
} from "@okouai/ui";
import { agentLauncher } from "../../signals/agent-launcher.ts";
import {
  agentSearch$,
  catalogHosts,
  searchAgents$,
} from "../../signals/agent-catalog.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { ownedComputerCatalog$ } from "../../signals/remote-device-directory.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { AgentIcon, SessionForm, useComputerName } from "./remote-agent.tsx";
import {
  useDeviceOnline,
  RemoteDeviceLoadError,
} from "./remote-device-directory.tsx";
import {
  ConnectDeviceButton,
  DeviceSetupMount,
} from "./device-setup-dialog.tsx";
import { ComputerPresenceBadge } from "./computer-identity.tsx";
import {
  DialogIllustrationBand,
  DialogIllustrationClose,
} from "../components/dialog-illustration.tsx";
import { ProductIllustration } from "../components/product-illustration.tsx";

export function AgentShortcuts() {
  const { t } = useTranslation();
  const open = useSet(agentLauncher.openFromDirectory$);
  const signal = useGet(pageSignal$);
  return (
    <Button
      variant="quiet"
      size="icon-sm"
      showTooltip
      aria-label={t(($) => {
        return $.localAgent.create;
      })}
      onClick={() => {
        detach(open(signal), Reason.DomCallback);
      }}
    >
      <Plus />
    </Button>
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

function ComputerOption({
  target,
}: {
  readonly target: ReturnType<typeof catalogHosts>[number];
}) {
  const { t } = useTranslation();
  const online = useDeviceOnline(target.connection);
  const offline = online === false;
  return (
    <span className="flex w-full min-w-0 items-center gap-2">
      <span className="grid shrink-0">
        <Laptop size={16} className="col-start-1 row-start-1" aria-hidden />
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
    </span>
  );
}

function NoComputersEmpty() {
  const { t } = useTranslation();
  return (
    <DialogBody className="grid gap-4">
      <div className="grid gap-1.5">
        <h3 className="text-lg font-semibold tracking-tight">
          {t(($) => {
            return $.localAgent.noComputersTitle;
          })}
        </h3>
        <p className="text-sm text-muted-foreground">
          {t(($) => {
            return $.localAgent.noComputersDescription;
          })}
        </p>
      </div>
      <Card className="divide-y divide-divider px-3.5 text-sm">
        <div className="flex items-start gap-3 py-2.5">
          <Terminal
            size={16}
            aria-hidden
            className="mt-0.5 shrink-0 text-muted-foreground"
          />
          <div className="min-w-0 flex-1">
            <div className="flex items-center justify-between gap-2">
              <span className="font-medium">
                {t(($) => {
                  return $.localAgent.highlightAgentsTitle;
                })}
              </span>
              <span className="flex shrink-0 items-center gap-1.5" aria-hidden>
                <AgentIcon agent="codex" size={14} />
                <AgentIcon agent="claude" size={14} />
                <AgentIcon agent="antigravity" size={14} />
              </span>
            </div>
            <div className="text-xs text-muted-foreground">
              {t(($) => {
                return $.localAgent.highlightAgentsDescription;
              })}
            </div>
          </div>
        </div>
        <div className="flex items-start gap-3 py-2.5">
          <Plug
            size={16}
            aria-hidden
            className="mt-0.5 shrink-0 text-muted-foreground"
          />
          <div className="min-w-0">
            <div className="font-medium">
              {t(($) => {
                return $.localAgent.highlightMcpTitle;
              })}
            </div>
            <div className="text-xs text-muted-foreground">
              {t(($) => {
                return $.localAgent.highlightMcpDescription;
              })}
            </div>
          </div>
        </div>
        <div className="flex items-start gap-3 py-2.5">
          <Laptop
            size={16}
            aria-hidden
            className="mt-0.5 shrink-0 text-muted-foreground"
          />
          <div className="min-w-0">
            <div className="font-medium">
              {t(($) => {
                return $.localAgent.highlightControlTitle;
              })}
            </div>
            <div className="text-xs text-muted-foreground">
              {t(($) => {
                return $.localAgent.highlightControlDescription;
              })}
            </div>
          </div>
        </div>
      </Card>
      <ConnectDeviceButton surface="launcher" className="w-full" />
    </DialogBody>
  );
}

function ComputerSelector({ disabled }: { readonly disabled: boolean }) {
  const { t } = useTranslation();
  const devices = useLastLoadable(ownedComputerCatalog$);
  const { target } = useGet(agentLauncher.view$);
  const pick = useSet(agentLauncher.pick$);
  const signal = useGet(pageSignal$);
  if (devices.state === "loading") {
    return <Skeleton className="h-9" />;
  }
  if (devices.state === "hasError") {
    return <RemoteDeviceLoadError />;
  }
  const hosts = devices.data.flatMap(catalogHosts);
  if (!hosts.length) {
    return <NoComputersEmpty />;
  }
  const options = hosts.map((host) => {
    return {
      value: host.id,
      label: host.name,
    };
  });
  const allOffline = hosts.every((host) => {
    return host.connection.presence === null;
  });
  const label = t(($) => {
    return $.localAgent.computer;
  });
  return (
    <div className="grid gap-1.5 text-sm">
      <span>{label}</span>
      <Select
        items={options}
        value={target?.id ?? null}
        disabled={disabled || allOffline}
        onValueChange={(value) => {
          const next = hosts.find((host) => {
            return host.id === value;
          });
          if (next && next.id !== target?.id) {
            pick({ id: next.id, name: next.name }, signal);
          }
        }}
      >
        <SelectTrigger aria-label={label}>
          <SelectValue />
        </SelectTrigger>
        <SelectContent>
          {hosts.map((host) => {
            return (
              <SelectItem
                key={host.id}
                value={host.id}
                disabled={host.connection.presence === null}
              >
                <ComputerOption target={host} />
              </SelectItem>
            );
          })}
        </SelectContent>
      </Select>
      {allOffline && (
        <div className="mt-2 flex flex-col items-center gap-3 rounded-xl bg-muted p-5 text-center">
          <ProductIllustration
            name="device-offline"
            className="h-24 w-36 object-contain"
          />
          <div className="grid gap-1">
            <p role="status" className="text-sm font-medium text-foreground">
              {t(($) => {
                return $.localAgent.noOnlineComputers;
              })}
            </p>
            <p className="text-xs text-balance text-muted-foreground">
              {t(($) => {
                return $.computers.reconnect;
              })}
            </p>
          </div>
          <ConnectDeviceButton surface="launcher" variant="outline" size="sm" />
        </div>
      )}
    </div>
  );
}

function LockedComputer({ deviceId }: { readonly deviceId: string }) {
  const name = useComputerName(deviceId);
  if (!name) {
    return null;
  }
  return (
    <div className="flex min-w-0 items-center gap-2 text-sm text-muted-foreground">
      <Laptop size={16} aria-hidden className="shrink-0" />
      <span className="min-w-0 flex-1 truncate">{name}</span>
    </div>
  );
}

function Preparation() {
  const { t } = useTranslation();
  const { phase, target, failed } = useGet(agentLauncher.view$);
  const retry = useSet(agentLauncher.retry$);
  const signal = useGet(pageSignal$);
  if (!target) {
    return null;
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
      <DialogBody className="flex flex-col items-center gap-3 rounded-xl bg-muted p-5 text-center">
        <ProductIllustration
          name="device-offline"
          className="h-24 w-36 object-contain"
        />
        <p role="alert" className="text-sm font-medium text-foreground">
          {t(($) => {
            return phase === "denied"
              ? $.webTerminal.denied
              : $.webTerminal.disconnected;
          })}
        </p>
        <Button
          variant="outline"
          size="sm"
          onClick={() => {
            retry(signal);
          }}
        >
          {t(($) => {
            return $.webTerminal.retry;
          })}
        </Button>
      </DialogBody>
    );
  }
  return (
    <SessionForm
      key={target.id}
      deviceId={target.id}
      pending={phase === "pending"}
      failed={failed}
    />
  );
}

export function AgentLauncher() {
  const { t } = useTranslation();
  const { open, target, locked, phase, installation } = useGet(
    agentLauncher.view$,
  );
  const noComputers = useLastResolved(agentLauncher.noComputers$) ?? false;
  const show = useSet(agentLauncher.show$);
  const busy = phase === "pending" || installation?.status === "pending";
  return (
    <Dialog
      open={open}
      onOpenChange={(nextOpen, details) => {
        if (!nextOpen) {
          if (busy) {
            details.cancel();
            return;
          }
          show(false);
        }
      }}
    >
      <DialogContent
        maxWidth="lg"
        hideWhenNestedOpen
        showCloseButton={!busy && !noComputers}
        contentClassName="ph-no-capture"
      >
        {noComputers && <DialogIllustrationBand name="agent-no-computer" />}
        {/* Without a computer the empty state's own title is the one to read. */}
        <DialogHeader className={noComputers ? "sr-only" : undefined}>
          <DialogTitle>
            {t(($) => {
              return $.localAgent.create;
            })}
          </DialogTitle>
          {locked && target && <LockedComputer deviceId={target.id} />}
        </DialogHeader>
        {open && !locked && <ComputerSelector disabled={busy} />}
        {open && <Preparation />}
        <DeviceSetupMount surface="launcher" />
        {noComputers && <DialogIllustrationClose />}
      </DialogContent>
    </Dialog>
  );
}
