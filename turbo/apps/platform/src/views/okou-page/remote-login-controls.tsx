import type { ReactNode } from "react";
import { useGet, useSet } from "ccstate-react";
import {
  sortByName,
  sortRemoteHosts,
} from "../../lib/remote-resource-order.ts";
import { locale$ } from "../../signals/locale.ts";
import { useTranslation } from "react-i18next";
import {
  KeyRound,
  ChevronRight,
  Check,
  Plus,
  MoreHorizontal,
  Pencil,
  Trash2,
} from "lucide-react";
import {
  Button,
  Dialog,
  DialogContent,
  DialogBody,
  DialogTrigger,
  DropdownMenu,
  DropdownMenuTrigger,
  DropdownMenuContent,
  DropdownMenuItem,
  IconButton,
  DialogHeader,
  DialogTitle,
  DialogDescription,
} from "@okouai/ui";
import {
  remoteLoginPicker$,
  savedLoginAction$,
  setSavedLoginAction$,
  type SavedLoginRecord,
  setRemoteLoginPicker$,
  remoteLoginImpact$,
  confirmRemoteLoginSave$,
  cancelRemoteLoginSave$,
  type RemoteLoginProtocol,
} from "../../signals/remote-login.ts";
import { SavedLoginActionDialog } from "./saved-login-action-dialog.tsx";

interface SavedLoginChoice {
  readonly credential: SavedLoginRecord;
  readonly label: string;
  readonly description: ReactNode;
}

function SavedLoginRow({
  item,
  choose,
  menuId,
}: {
  readonly item: SavedLoginChoice;
  readonly choose: () => void;
  readonly menuId: string;
}) {
  const { t } = useTranslation();
  const edit = useSet(setSavedLoginAction$);
  const { credential } = item;
  const inUse = credential.hosts.length > 0;
  const usageHelpId = `${menuId}-in-use`;
  return (
    <div className="flex min-w-0 items-center gap-1 rounded-lg border border-divider pr-1">
      <Button
        type="button"
        variant="quiet"
        className="h-auto min-h-14 min-w-0 flex-1 justify-start whitespace-normal p-3 text-left"
        onClick={choose}
      >
        <KeyRound size={17} aria-hidden />
        <span className="grid min-w-0 flex-1 gap-1 break-words">
          <span>{item.label}</span>
          <span className="text-sm font-normal text-muted-foreground">
            {credential.name !== item.label && <>{credential.name} · </>}
            {item.description}
          </span>
        </span>
        <ChevronRight size={15} aria-hidden />
      </Button>
      <DropdownMenu>
        <DropdownMenuTrigger
          id={menuId}
          render={
            <IconButton
              aria-label={t(
                ($) => {
                  return $.remoteDevices.moreOptions;
                },
                { name: credential.name },
              )}
            />
          }
        >
          <MoreHorizontal size={16} aria-hidden />
        </DropdownMenuTrigger>
        <DropdownMenuContent align="end">
          <DropdownMenuItem
            onClick={() => {
              edit({ kind: "rename", credential });
            }}
          >
            <Pencil size={14} aria-hidden />
            {t(($) => {
              return $.remoteDevices.rename;
            })}
          </DropdownMenuItem>
          <DropdownMenuItem
            className="text-destructive focus:text-destructive"
            disabled={inUse}
            aria-describedby={inUse ? usageHelpId : undefined}
            onClick={() => {
              edit({ kind: "delete", credential });
            }}
          >
            <Trash2 size={14} aria-hidden />
            {t(($) => {
              return $.remoteCredentials.delete;
            })}
          </DropdownMenuItem>
          {inUse && (
            <p
              id={usageHelpId}
              className="max-w-64 px-2 pb-1.5 pt-1 text-xs text-muted-foreground"
            >
              {t(($) => {
                return $.remoteCredentials.inUseHelp;
              })}
            </p>
          )}
        </DropdownMenuContent>
      </DropdownMenu>
    </div>
  );
}

export function RemoteLoginPicker({
  protocol,
  items,
  choose,
  disabled,
  createFields,
}: {
  readonly protocol: RemoteLoginProtocol;
  readonly items: readonly SavedLoginChoice[];
  readonly choose: (value: string) => void;
  readonly disabled: boolean;
  readonly createFields: ReactNode;
}) {
  const { t } = useTranslation();
  const locale = useGet(locale$);
  const open = useGet(remoteLoginPicker$) === protocol;
  const setOpen = useSet(setRemoteLoginPicker$);
  const action = useGet(savedLoginAction$);
  const edit = useSet(setSavedLoginAction$);
  const addId = `saved-login-${protocol}-add`;
  return (
    <Dialog
      open={open}
      onOpenChange={(value) => {
        setOpen(value ? protocol : null);
      }}
    >
      <DialogTrigger
        disabled={disabled}
        render={
          <Button
            type="button"
            variant="quiet"
            size="sm"
            className="h-auto min-h-9 whitespace-normal text-left text-sm"
            disabled={disabled}
          />
        }
      >
        {t(($) => {
          return $.remoteControlSetup.useSavedLogin;
        })}
      </DialogTrigger>
      <DialogContent
        hideWhenNestedOpen
        maxWidth="lg"
        contentClassName="flex flex-col"
      >
        <DialogHeader className="pr-7">
          <DialogTitle>
            {t(($) => {
              return $.remoteControlSetup.useSavedLogin;
            })}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.remoteControlSetup.compatibleLoginOnly;
            })}
          </DialogDescription>
        </DialogHeader>
        <DialogBody className="grid gap-3">
          <Button
            id={addId}
            type="button"
            size="sm"
            variant="outline"
            className="justify-self-end"
            onClick={() => {
              edit({ kind: "create" });
            }}
          >
            <Plus size={15} aria-hidden />
            {t(($) => {
              return protocol === "ssh"
                ? $.ssh.credential.add
                : $.vnc.credential.add;
            })}
          </Button>
          {items.length === 0 && (
            <p className="rounded-xl border border-dashed border-divider p-5 text-center text-sm text-muted-foreground">
              {t(($) => {
                return $.remoteControlSetup.noCompatibleSavedLogins;
              })}
            </p>
          )}
          {sortByName(items, locale, (item) => {
            return { name: item.label, id: item.credential.id };
          }).map((item) => {
            return (
              <SavedLoginRow
                key={item.credential.id}
                item={item}
                menuId={`saved-login-${protocol}-${item.credential.id}`}
                choose={() => {
                  choose(item.credential.id);
                  setOpen(null);
                }}
              />
            );
          })}
        </DialogBody>
        {open && action && (
          <SavedLoginActionDialog
            key={action.instanceId}
            protocol={protocol}
            action={action}
            finalFocus={() => {
              return (
                (action.kind !== "create"
                  ? document.getElementById(
                      `saved-login-${protocol}-${action.credential.id}`,
                    )
                  : null) ?? document.getElementById(addId)
              );
            }}
          >
            {createFields}
          </SavedLoginActionDialog>
        )}
      </DialogContent>
    </Dialog>
  );
}
export function RemoteLoginConfirmation({
  protocol,
}: {
  readonly protocol: RemoteLoginProtocol;
}) {
  const { t } = useTranslation();
  const locale = useGet(locale$);
  const impact = useGet(remoteLoginImpact$);
  const confirm = useSet(confirmRemoteLoginSave$);
  const cancel = useSet(cancelRemoteLoginSave$);
  return (
    <Dialog
      open={impact?.protocol === protocol}
      onOpenChange={(open) => {
        if (!open) {
          cancel();
        }
      }}
    >
      <DialogContent>
        <DialogHeader>
          <DialogTitle>
            {t(($) => {
              return $.remoteControlSetup.sharedLoginTitle;
            })}
          </DialogTitle>
          <DialogDescription>
            {t(
              ($) => {
                return $.remoteControlSetup.sharedLoginHelp;
              },
              { connectionCount: impact?.hosts.length ?? 0 },
            )}
          </DialogDescription>
        </DialogHeader>
        <ul className="grid gap-2 rounded-lg bg-gray-50 p-4">
          {sortRemoteHosts(impact?.hosts ?? [], locale).map((host) => {
            return (
              <li key={host.id} className="text-sm">
                {host.displayName}
              </li>
            );
          })}
        </ul>
        <div className="flex justify-end gap-2">
          <Button type="button" variant="outline" onClick={cancel}>
            {t(($) => {
              return $.remoteControlSetup.continueEditing;
            })}
          </Button>
          <Button
            type="submit"
            form={`remote-${protocol}-edit-form`}
            onClick={() => {
              confirm(protocol);
            }}
          >
            {t(($) => {
              return $.remoteControlSetup.sharedLoginConfirm;
            })}
          </Button>
        </div>
      </DialogContent>
    </Dialog>
  );
}

export function RemoteSelectedLogin({
  label,
  description,
  disabled,
  chooseNew,
}: {
  readonly label: string | undefined;
  readonly description: ReactNode;
  readonly disabled: boolean;
  readonly chooseNew: () => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex flex-wrap items-center gap-3 rounded-lg border border-divider bg-gray-50 p-4">
      <Check size={20} className="shrink-0" aria-hidden />
      <div className="grid min-w-0 flex-1 gap-1 break-words">
        <span className="font-medium">{label}</span>
        <span className="text-sm text-muted-foreground">{description}</span>
      </div>
      <Button
        type="button"
        variant="outline"
        size="sm"
        className="h-auto min-h-9 whitespace-normal text-left"
        disabled={disabled}
        onClick={chooseNew}
      >
        {t(($) => {
          return $.remoteControlSetup.newLogin;
        })}
      </Button>
    </div>
  );
}
