import { useGet, useLoadableState, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { Bot, Link2, PanelRightOpen, RotateCw } from "lucide-react";
import type { RemoteDirectoryDevice } from "@okouai/api-contracts/contracts/remote-devices";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import {
  Button,
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
  DialogDescription,
  DialogBody,
  DialogFooter,
  Input,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuTrigger,
  DropdownMenuGroup,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuSeparator,
} from "@okouai/ui";
import { AgentIcon, Status } from "./remote-agent.tsx";
import { openThreadRemote$ } from "../../signals/chat-page/panel-coordinator.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  type PairDialog,
  catalogRows,
  catalogHosts,
  ensureCatalogHosts$,
  catalogPairDialog$,
  catalogComputers$,
  openCatalogSession$,
  catalogLease$,
  pairCatalog$,
  closePairing$,
  saveCatalogPair$,
  retryCatalog$,
} from "../../signals/agent-catalog.ts";

export function AgentSessionMenu({
  device,
  offline,
}: {
  readonly device: RemoteDirectoryDevice;
  readonly offline: boolean;
}) {
  const { t } = useTranslation();
  const ensureHosts = useSet(ensureCatalogHosts$);
  const hosts = catalogHosts(device);
  if (!hosts.length) {
    return null;
  }
  const title = t(($) => {
    return $.localAgent.home.title;
  });
  return (
    <DropdownMenu
      onOpenChange={(open) => {
        if (open) {
          ensureHosts(hosts);
        }
      }}
    >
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
      <DropdownMenuContent
        align="end"
        className="ph-no-capture w-72 max-w-[var(--available-width)]"
      >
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
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function useComputerSessions(id: string) {
  const lease = useLoadableState(catalogLease$);
  const computer = useGet(catalogComputers$)?.find((host) => {
    return host.id === id;
  });
  const reading =
    lease === "hasError" && computer?.reading !== "unpaired"
      ? "disconnected"
      : (computer?.reading ?? "subscribing");
  const sessions =
    computer && reading !== "disconnected" ? catalogRows(computer) : [];
  return { reading, sessions };
}

function AgentSessionGroup({
  id,
  label,
  offline,
}: {
  readonly id: string;
  readonly label: string;
  readonly offline: boolean;
}) {
  const { t } = useTranslation();
  const signal = useViewSignal();
  const [, pair] = useLoadableSet(pairCatalog$);
  const [, retry] = useLoadableSet(retryCatalog$);
  const open = useSet(openCatalogSession$);
  const panel = useSet(openThreadRemote$);
  const { reading, sessions } = useComputerSessions(id);
  return (
    <DropdownMenuGroup>
      <DropdownMenuLabel className="truncate">{label}</DropdownMenuLabel>
      {sessions.map((session) => {
        return (
          <DropdownMenuItem
            key={session.instanceId}
            disabled={session.renewing}
            onClick={() => {
              open(session);
            }}
          >
            <AgentIcon agent={session.agent} />
            <span className="flex-1 truncate">{session.name}</span>
            <Status session={session} />
          </DropdownMenuItem>
        );
      })}
      {sessions.length > 0 && <DropdownMenuSeparator />}
      {!sessions.length && !offline && reading !== "offline" && (
        <DropdownMenuItem
          onClick={() => {
            panel(undefined, { type: "agent", connectionId: id });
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
      {(reading === "disconnected" ||
        reading === "offline" ||
        reading === "verify") && (
        <DropdownMenuItem
          onClick={() => {
            detach(retry(id, reading === "verify", signal), Reason.DomCallback);
          }}
        >
          <RotateCw />
          {reading === "verify"
            ? t(($) => {
                return $.localAgent.home.verify;
              })
            : t(($) => {
                return $.localAgent.home.retry;
              })}
          {reading !== "verify" && (
            <span className="ml-auto text-xs text-muted-foreground">
              {reading === "offline"
                ? t(($) => {
                    return $.localAgent.home.offline;
                  })
                : t(($) => {
                    return $.localAgent.home.failed;
                  })}
            </span>
          )}
        </DropdownMenuItem>
      )}
      {reading !== "subscribing" && reading !== "verify" && (
        <DropdownMenuItem
          onClick={() => {
            detach(pair(id, signal), Reason.DomCallback);
          }}
        >
          <Link2 />
          {reading === "unpaired"
            ? t(($) => {
                return $.localAgent.home.pair;
              })
            : t(($) => {
                return $.localAgent.home.manage;
              })}
        </DropdownMenuItem>
      )}
    </DropdownMenuGroup>
  );
}

export function AgentPairingDialog() {
  const dialog = useGet(catalogPairDialog$);
  if (!dialog) {
    return null;
  }
  return <PairingForm key={dialog.host} dialog={dialog} />;
}

function PairingForm({ dialog }: { readonly dialog: PairDialog }) {
  const signal = useViewSignal();
  const { t } = useTranslation();
  const close = useSet(closePairing$);
  const [saved, save] = useLoadableSet(saveCatalogPair$);
  const { paired, host, code, name } = dialog;
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) {
          close();
        }
      }}
    >
      <DialogContent
        maxWidth="sm"
        contentClassName="ph-no-capture min-w-0 grid-cols-1"
      >
        <DialogHeader>
          <DialogTitle>
            {paired
              ? t(($) => {
                  return $.localAgent.home.manage;
                })
              : t(($) => {
                  return $.localAgent.home.pair;
                })}{" "}
            · {name}
          </DialogTitle>
          <DialogDescription>
            {paired
              ? t(($) => {
                  return $.localAgent.home.revokeHelp;
                })
              : t(($) => {
                  return $.localAgent.home.instructions;
                })}
          </DialogDescription>
        </DialogHeader>
        <form
          onSubmit={(event) => {
            event.preventDefault();
            detach(
              save(
                String(
                  new FormData(event.currentTarget).get("publicKey") ?? "",
                ),
                signal,
              ),
              Reason.DomCallback,
            );
          }}
        >
          <DialogBody className="grid min-w-0 gap-3">
            <code className="rounded-lg bg-muted p-3 text-xs break-all select-all">{`okou-node agent-pair ${host} ${code}${paired ? " --revoke" : ""}`}</code>
            {!paired && (
              <Input
                name="publicKey"
                autoComplete="off"
                required
                aria-label={t(($) => {
                  return $.localAgent.home.key;
                })}
                placeholder={t(($) => {
                  return $.localAgent.home.key;
                })}
              />
            )}
            {saved.state === "hasError" && (
              <p role="alert" className="text-sm text-destructive">
                {t(($) => {
                  return $.localAgent.home.invalid;
                })}
              </p>
            )}
          </DialogBody>
          <DialogFooter>
            <Button disabled={saved.state === "loading"} type="submit">
              {paired
                ? t(($) => {
                    return $.localAgent.home.forget;
                  })
                : t(($) => {
                    return $.localAgent.home.pair;
                  })}
            </Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}
