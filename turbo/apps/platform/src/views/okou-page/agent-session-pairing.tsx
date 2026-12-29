import { useGet, useLoadableState, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { Link2, RotateCw } from "lucide-react";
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
  DropdownMenuGroup,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuSeparator,
} from "@okouai/ui";
import { detach, Reason } from "../../signals/utils.ts";
import {
  type PairDialog,
  catalogPairDialog$,
  catalogComputers$,
  catalogLease$,
  pairCatalog$,
  closePairing$,
  saveCatalogPair$,
  retryCatalog$,
} from "../../signals/agent-catalog.ts";

export function AgentSessionMenu({
  device,
}: {
  readonly device: RemoteDirectoryDevice;
}) {
  const { t } = useTranslation();
  const signal = useViewSignal();
  const computers = useGet(catalogComputers$);
  const lease = useLoadableState(catalogLease$);
  const [, pair] = useLoadableSet(pairCatalog$);
  const [, retry] = useLoadableSet(retryCatalog$);
  if (!computers || device.sharedWithMe) {
    return null;
  }
  return (
    <>
      {device.connections.map((connection) => {
        const computer = computers.find((item) => {
          return item.id === connection.id;
        });
        if (!computer) {
          return null;
        }
        const { id, name } = computer;
        const reading =
          lease === "hasError" && computer.reading !== "unpaired"
            ? "disconnected"
            : computer.reading;
        return (
          <DropdownMenuGroup key={id} className="ph-no-capture">
            <DropdownMenuSeparator />
            <DropdownMenuLabel>
              {t(($) => {
                return $.localAgent.home.title;
              })}
              {device.connections.length > 1 && (
                <span className="ml-1 truncate">· {name}</span>
              )}
            </DropdownMenuLabel>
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
                  detach(
                    retry(id, reading === "verify", signal),
                    Reason.DomCallback,
                  );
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
      })}
    </>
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
