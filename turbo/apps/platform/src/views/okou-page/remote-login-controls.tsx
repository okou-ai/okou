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
import {
  RemoteCancelButton,
  RemoteDialogFooter,
} from "./remote-form-footer.tsx";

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
      className="h-auto min-h-14 justify-start gap-3 whitespace-normal rounded-lg border-divider p-3 text-left"
      onClick={choose}
    >
      <span className="grid size-8 shrink-0 place-items-center rounded-lg border border-divider/60 bg-gray-50">
        <KeyRound size={16} aria-hidden />
      </span>
      <span className="grid min-w-0 flex-1 gap-0.5 break-words">
        <span className="text-sm font-medium">{item.name}</span>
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
      <ChevronRight
        size={14}
        className="shrink-0 text-muted-foreground"
        aria-hidden
      />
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
            size="xs"
            className="text-brand-text hover:text-brand-text"
            disabled={disabled}
          />
        }
      >
        {t(($) => {
          return $.remoteControlSetup.useSavedLogin;
        })}
        <ChevronRight size={14} aria-hidden />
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
        <DialogBody className="-m-1 grid content-start gap-2 p-1">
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
          <RemoteCancelButton
            onClick={() => {
              setOpen(null);
            }}
          />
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
      <DialogContent scrollable={false} contentClassName="flex flex-col">
        <DialogHeader className="shrink-0">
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
        <DialogBody>
          <ul className="grid gap-2 rounded-xl border border-divider bg-gray-50 p-4">
            {sortRemoteHosts(impact?.hosts ?? [], collator).map((host) => {
              return (
                <li key={host.id} className="text-sm">
                  {host.displayName}
                </li>
              );
            })}
          </ul>
        </DialogBody>
        <RemoteDialogFooter>
          <RemoteCancelButton onClick={cancel} />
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
    <div className="flex flex-wrap items-center gap-3 rounded-xl border border-divider bg-gray-50 px-3.5 py-2.5">
      <Check size={16} className="shrink-0 text-muted-foreground" aria-hidden />
      <div className="grid min-w-0 flex-1 gap-0.5 break-words">
        <span className="text-sm font-medium">{label}</span>
        <span className="text-xs text-muted-foreground">{description}</span>
      </div>
      <Button
        type="button"
        variant="quiet"
        size="xs"
        className="text-brand-text hover:text-brand-text"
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
