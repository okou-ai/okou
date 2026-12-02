import type { ReactNode } from "react";
import { useGet, useSet } from "ccstate-react";
import {
  sortByName,
  sortRemoteHosts,
} from "../../lib/remote-resource-order.ts";
import { nameCollator$ } from "../../signals/locale-formatters.ts";
import { useTranslation } from "react-i18next";
import { KeyRound, ChevronRight, Check } from "lucide-react";
import {
  Button,
  Dialog,
  DialogBody,
  DialogContent,
  DialogTrigger,
  DialogHeader,
  DialogTitle,
  DialogDescription,
} from "@okouai/ui";
import {
  remoteLoginPicker$,
  setRemoteLoginPicker$,
  remoteLoginSearch$,
  setRemoteLoginSearch$,
  remoteLoginImpact$,
  confirmRemoteLoginSave$,
  cancelRemoteLoginSave$,
  type RemoteLoginProtocol,
} from "../../signals/remote-login.ts";
import { ConnectorDirectorySearch } from "./connector-directory-controls.tsx";
import { RemoteDialogFooter } from "./remote-form-footer.tsx";

interface SavedLoginChoice {
  readonly value: string;
  readonly name: string;
  readonly hosts: string;
  readonly username: string;
  readonly description: ReactNode;
}
function SavedCredentialChoice({
  item,
  choose,
}: {
  readonly item: SavedLoginChoice;
  readonly choose: () => void;
}) {
  return (
    <Button
      type="button"
      variant="outline"
      className="h-auto min-h-14 justify-start whitespace-normal px-3 py-2 text-left"
      onClick={choose}
    >
      <KeyRound size={17} aria-hidden />
      <span className="grid min-w-0 flex-1 gap-0.5 break-words">
        <span>{item.name}</span>
        <span className="text-xs font-normal text-muted-foreground">
          {item.description}
          {item.hosts && (
            <>
              {" "}
              · <span>{item.hosts}</span>
            </>
          )}
        </span>
      </span>
      <ChevronRight size={15} aria-hidden />
    </Button>
  );
}

export function RemoteLoginPicker({
  protocol,
  items,
  choose,
  disabled,
}: {
  readonly protocol: RemoteLoginProtocol;
  readonly items: readonly SavedLoginChoice[];
  readonly choose: (value: string) => void;
  readonly disabled: boolean;
}) {
  const { t } = useTranslation();
  const collator = useGet(nameCollator$);
  const open = useGet(remoteLoginPicker$) === protocol;
  const setOpen = useSet(setRemoteLoginPicker$);
  const search = useGet(remoteLoginSearch$);
  const setSearch = useSet(setRemoteLoginSearch$);
  const term = search.trim().toLocaleLowerCase();
  const rows = sortByName(
    items.filter((item) => {
      return [item.name, item.hosts, item.username].some((value) => {
        return value.toLocaleLowerCase().includes(term);
      });
    }),
    collator,
    (item) => {
      return { name: item.name, id: item.value };
    },
  );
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
        maxWidth="lg"
        scrollable={false}
        contentClassName="flex min-h-0 flex-col"
      >
        <DialogHeader className="shrink-0 pr-7">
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
        <div className="shrink-0">
          <ConnectorDirectorySearch
            label={t(($) => {
              return $.remoteAccessDirectory.searchCredentials;
            })}
            value={search}
            onChange={setSearch}
          />
        </div>
        <DialogBody className="grid content-start gap-2">
          {rows.length === 0 && (
            <p
              role="status"
              className="rounded-xl border border-dashed border-divider p-5 text-center text-sm text-muted-foreground"
            >
              {t(($) => {
                return term
                  ? $.remoteAccessDirectory.noMatchingCredentials
                  : $.remoteControlSetup.noCompatibleSavedLogins;
              })}
            </p>
          )}
          {rows.map((item) => {
            return (
              <SavedCredentialChoice
                key={item.value}
                item={item}
                choose={() => {
                  choose(item.value);
                  setOpen(null);
                }}
              />
            );
          })}
        </DialogBody>
        <RemoteDialogFooter>
          <Button
            type="button"
            variant="outline"
            onClick={() => {
              setOpen(null);
            }}
          >
            {t(($) => {
              return $.remoteDevices.cancel;
            })}
          </Button>
        </RemoteDialogFooter>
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
  const collator = useGet(nameCollator$);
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
          {sortRemoteHosts(impact?.hosts ?? [], collator).map((host) => {
            return (
              <li key={host.id} className="text-sm">
                {host.displayName}
              </li>
            );
          })}
        </ul>
        <RemoteDialogFooter>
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
        </RemoteDialogFooter>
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
