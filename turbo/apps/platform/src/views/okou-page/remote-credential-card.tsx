import {
  RemoteActionsMenu,
  RemoteDeleteMenuItem,
} from "./remote-actions-menu.tsx";
import { remoteResourceSearchParams } from "../../signals/remote-resource-detail.ts";
import {
  RemoteCancelButton,
  RemoteEditButton,
  RemoteDialogFooter,
} from "./remote-form-footer.tsx";
import { useGet, useSet } from "ccstate-react";
import {
  credentialDetailsParams,
  openDirectoryCredential$,
  type DirectoryCredential,
} from "../../signals/okou-page/settings/remote-control-directory.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { searchParams$ } from "../../signals/route.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { VncAuthenticationLabel } from "./vnc-authentication-label.tsx";
import { RemoteDirectoryCard } from "./remote-directory-card.tsx";
import { Link } from "../router/link.tsx";
import { useTranslation } from "react-i18next";
import {
  KeyRound,
  Link2,
  Lock,
  ChevronRight,
  Monitor,
  Pencil,
  Terminal,
  Trash2,
} from "lucide-react";
import {
  Button,
  Dialog,
  DialogBody,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
  DropdownMenuItem,
  DropdownMenuSeparator,
} from "@okouai/ui";

export function RemoteCredentialReplacement({
  checked,
  disabled,
  onCheckedChange,
}: {
  readonly checked: boolean;
  readonly disabled: boolean;
  readonly onCheckedChange: (checked: boolean) => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="grid gap-2">
      <div className="flex items-center justify-between gap-3 rounded-xl border border-divider bg-gray-50 px-3.5 py-2.5">
        <div className="flex min-w-0 items-center gap-2 text-sm text-foreground">
          <Lock
            size={14}
            className="shrink-0 text-muted-foreground"
            aria-hidden
          />
          <span className="truncate">
            {t(($) => {
              return $.remoteControlSetup.securelySaved;
            })}
          </span>
        </div>
        <Button
          type="button"
          variant="quiet"
          size="xs"
          disabled={disabled}
          aria-pressed={checked}
          className="text-brand-text hover:text-brand-text"
          onClick={() => {
            onCheckedChange(!checked);
          }}
        >
          {t(($) => {
            return checked
              ? $.privateNetworkSettings.cancelReplacement
              : $.remoteCredentials.changeLogin;
          })}
        </Button>
      </div>
      {!checked && (
        <p className="text-xs leading-5 text-muted-foreground">
          {t(($) => {
            return $.remoteCredentials.keepLogin;
          })}
        </p>
      )}
    </div>
  );
}

function Method({ record }: { readonly record: DirectoryCredential }) {
  const { t } = useTranslation();
  if (record.protocol === "vnc") {
    return <VncAuthenticationLabel method={record.credential.authMethod} />;
  }
  return t(($) => {
    return record.credential.authMethod === "password"
      ? $.ssh.credential.password
      : $.ssh.privateKey;
  });
}

function useCredentialActions(record: DirectoryCredential) {
  const open = useSet(openDirectoryCredential$);
  const signal = useGet(pageSignal$);
  return (kind: "edit-credential" | "delete-credential") => {
    detach(open({ ...record, kind }, signal), Reason.DomCallback);
  };
}

function CredentialActionsMenu({
  record,
  includeEdit = false,
}: {
  readonly record: DirectoryCredential;
  readonly includeEdit?: boolean;
}) {
  const { t } = useTranslation();
  const action = useCredentialActions(record);
  return (
    <RemoteActionsMenu name={record.credential.name}>
      {includeEdit && (
        <>
          <DropdownMenuItem
            aria-label={t(($) => {
              return $.remoteCredentials.edit;
            })}
            onClick={() => {
              return action("edit-credential");
            }}
          >
            <Pencil size={14} aria-hidden />
            {t(($) => {
              return $.connectors.actions.edit;
            })}
          </DropdownMenuItem>
          <DropdownMenuSeparator />
        </>
      )}
      <RemoteDeleteMenuItem
        label={t(($) => {
          return $.remoteCredentials.delete;
        })}
        disabled={record.credential.hosts.length > 0}
        disabledReason={t(($) => {
          return $.remoteCredentials.inUseHelp;
        })}
        onClick={() => {
          return action("delete-credential");
        }}
      />
    </RemoteActionsMenu>
  );
}

export function RemoteCredentialCard({
  record,
}: {
  readonly record: DirectoryCredential;
}) {
  const { t } = useTranslation();
  const { credential, protocol } = record;
  const params = credentialDetailsParams(useGet(searchParams$), record);
  const username = "username" in credential ? credential.username : undefined;
  const count = credential.hosts.length;
  return (
    <RemoteDirectoryCard
      name={credential.name}
      linkLabel={credential.name}
      linkId={`remote-credential-${protocol}-${credential.id}`}
      params={params}
      icon={
        protocol === "ssh" ? (
          <KeyRound size={18} aria-hidden />
        ) : (
          <Monitor size={18} aria-hidden />
        )
      }
      description={
        <>
          <Method record={record} />
          {username && (
            <>
              {" "}
              · <span>{username}</span>
            </>
          )}
        </>
      }
      summary={
        <span className="inline-flex items-center gap-1.5">
          <Link2 size={14} aria-hidden />
          {count
            ? t(
                ($) => {
                  return $.remoteDevices.connectionCount;
                },
                { count },
              )
            : t(($) => {
                return $.remoteCredentials.unused;
              })}
        </span>
      }
      actions={<CredentialActionsMenu record={record} includeEdit />}
    />
  );
}

export function RemoteCredentialDetails({
  record,
  onClose,
}: {
  readonly record: DirectoryCredential;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation();
  const action = useCredentialActions(record);
  const { credential, protocol } = record;
  const username = "username" in credential ? credential.username : undefined;
  const Icon = protocol === "ssh" ? Terminal : Monitor;
  const params = useGet(searchParams$);
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) {
          onClose();
        }
      }}
    >
      <DialogContent
        maxWidth="lg"
        scrollable={false}
        contentClassName="flex min-h-0 flex-col"
        finalFocus={() => {
          return document.getElementById(
            `remote-credential-${protocol}-${credential.id}`,
          );
        }}
      >
        <DialogHeader className="shrink-0 pr-8">
          <DialogTitle className="min-w-0 break-words">
            {credential.name}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return protocol === "ssh" ? $.ssh.label : $.vnc.label;
            })}{" "}
            · <Method record={record} />
          </DialogDescription>
        </DialogHeader>
        <DialogBody className="grid content-start gap-4 text-sm">
          {username && (
            <div className="grid gap-1">
              <span className="text-sm font-medium text-foreground">
                {t(($) => {
                  return $.vnc.credential.username;
                })}
              </span>
              <span className="break-all text-sm text-muted-foreground">
                {username}
              </span>
            </div>
          )}
          <div className="flex items-center gap-2 rounded-xl border border-divider bg-gray-50 px-3.5 py-2.5 text-sm text-foreground">
            <Lock
              size={14}
              className="shrink-0 text-muted-foreground"
              aria-hidden
            />
            <span>
              {t(($) => {
                return $.remoteControlSetup.securelySaved;
              })}
            </span>
          </div>
          <section className="grid gap-2 border-t border-divider pt-4">
            <h3 className="text-sm font-medium text-foreground">
              {t(($) => {
                return $.remoteCredentials.usedBy;
              })}
            </h3>
            {credential.hosts.length ? (
              <>
                <ul className="divide-y divide-divider overflow-hidden rounded-xl border border-divider bg-card">
                  {credential.hosts.map((host) => {
                    return (
                      <li key={host.id} className="px-1.5 py-1">
                        <Link
                          pathname="/connectors"
                          options={{
                            searchParams: remoteResourceSearchParams(
                              params,
                              protocol,
                              host.id,
                            ),
                          }}
                          className="flex min-w-0 items-center gap-3 rounded-lg px-2.5 py-2 hover:bg-state-hover focus-visible:ring-2 focus-visible:ring-ring"
                        >
                          <span className="grid size-8 shrink-0 place-items-center rounded-lg border border-divider/60 bg-gray-50">
                            <Icon size={16} aria-hidden />
                          </span>
                          <span className="min-w-0 flex-1">
                            <span className="block truncate text-sm font-medium">
                              {host.displayName}
                            </span>
                            <span className="text-xs text-muted-foreground">
                              {t(($) => {
                                return protocol === "ssh"
                                  ? $.ssh.label
                                  : $.vnc.label;
                              })}
                            </span>
                          </span>
                          <ChevronRight
                            size={14}
                            aria-hidden
                            className="shrink-0 text-muted-foreground"
                          />
                        </Link>
                      </li>
                    );
                  })}
                </ul>
                <p className="text-xs leading-5 text-muted-foreground">
                  {t(($) => {
                    return $.remoteCredentials.inUseHelp;
                  })}
                </p>
              </>
            ) : (
              <p className="rounded-xl border border-dashed border-divider bg-gray-50 px-4 py-5 text-center text-sm text-muted-foreground">
                {t(($) => {
                  return $.remoteCredentials.unused;
                })}
              </p>
            )}
          </section>
        </DialogBody>
        <RemoteDialogFooter>
          <Button
            type="button"
            variant="quiet"
            size="sm"
            disabled={credential.hosts.length > 0}
            className="mr-auto -ml-2 px-2 text-muted-foreground hover:bg-destructive/10 hover:text-destructive"
            onClick={() => {
              return action("delete-credential");
            }}
          >
            <Trash2 size={14} aria-hidden />
            {t(($) => {
              return $.remoteCredentials.delete;
            })}
          </Button>
          <RemoteCancelButton onClick={onClose} />
          <RemoteEditButton
            aria-label={t(($) => {
              return $.remoteCredentials.edit;
            })}
            onClick={() => {
              return action("edit-credential");
            }}
          />
        </RemoteDialogFooter>
      </DialogContent>
    </Dialog>
  );
}
