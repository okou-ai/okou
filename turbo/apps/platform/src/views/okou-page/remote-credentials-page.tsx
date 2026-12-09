import type { ReactNode } from "react";
import { CreateRemoteCredentialDialog } from "./remote-credential-create.tsx";
import {
  RemoteCancelButton,
  RemoteDialogFooter,
} from "./remote-form-footer.tsx";
import {
  type LoadableState,
  useGet,
  useLastLoadable,
  useLastResolved,
  useSet,
} from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Dialog,
  DialogContent,
  DialogHeader,
  DialogBody,
  DialogTitle,
} from "@okouai/ui";
import { sshCredentials$, sshDialog$ } from "../../signals/ssh.ts";
import { vncCredentials$, vncDialog$ } from "../../signals/vnc.ts";
import {
  connectorsSearch$,
  setConnectorsSearch$,
} from "../../signals/okou-page/settings/connectors.ts";
import {
  directoryCredentialCreation$,
  mountRemoteCredentialDirectory$,
  openDirectoryCredential$,
  credentialDetailsParams,
  type DirectoryCredential,
} from "../../signals/okou-page/settings/remote-control-directory.ts";
import { searchParams$, updateSearchParams$ } from "../../signals/route.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { numberFormat$ } from "../../signals/locale-formatters.ts";
import {
  ConnectorDirectorySearch,
  DirectoryAddButton,
} from "./connector-directory-controls.tsx";
import {
  RemoteCredentialCard,
  RemoteCredentialDetails,
} from "./remote-credential-card.tsx";
import { SshDialog } from "./ssh-management.tsx";
import { VncDialog } from "./vnc-dialog.tsx";
import { SshLoadError } from "./ssh-load-error.tsx";
import { VncLoadError } from "./vnc-load-error.tsx";
import { LoadingSkeleton } from "../components/loading-skeleton.tsx";

function matchesCredential(
  { protocol, credential }: DirectoryCredential,
  search: string,
) {
  return [
    credential.name,
    protocol,
    "username" in credential ? credential.username : "",
    credential.authMethod.replaceAll("_", " "),
    ...credential.hosts.map((host) => {
      return host.displayName;
    }),
  ].some((field) => {
    return field?.toLocaleLowerCase().includes(search);
  });
}

interface CredentialInventory {
  readonly protocol: DirectoryCredential["protocol"];
  readonly state: LoadableState;
  readonly available: boolean;
  readonly records: readonly DirectoryCredential[];
}

function useCredentialInventories(): readonly CredentialInventory[] {
  const ssh = useLastLoadable(sshCredentials$);
  const vnc = useLastLoadable(vncCredentials$);
  const sshItems = ssh.state === "hasData" ? ssh.data : null;
  const vncItems = vnc.state === "hasData" ? vnc.data : null;
  return [
    {
      protocol: "ssh",
      state: ssh.state,
      available: Boolean(sshItems),
      records: (sshItems ?? []).map((credential) => {
        return { protocol: "ssh", credential };
      }),
    },
    {
      protocol: "vnc",
      state: vnc.state,
      available: Boolean(vncItems),
      records: (vncItems ?? []).map((credential) => {
        return { protocol: "vnc", credential };
      }),
    },
  ];
}

function CredentialGroup({
  protocol,
  state,
  available,
  records: rows,
}: CredentialInventory) {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);
  if (state === "hasError") {
    return protocol === "ssh" ? <SshLoadError /> : <VncLoadError />;
  }
  if (state === "hasData" && !available) {
    return (
      <p className="text-sm text-muted-foreground">
        {t(($) => {
          return protocol === "ssh" ? $.ssh.unavailable : $.vnc.unavailable;
        })}
      </p>
    );
  }
  if (!rows.length) {
    return null;
  }
  return (
    <section
      className="grid gap-2"
      aria-label={t(($) => {
        return protocol === "ssh" ? $.ssh.label : $.vnc.label;
      })}
    >
      <h3 className="flex items-center gap-1.5 text-xs font-medium text-muted-foreground">
        {t(($) => {
          return protocol === "ssh" ? $.ssh.label : $.vnc.label;
        })}
        <span className="text-xs font-normal tabular-nums text-muted-foreground/70">
          {numberFormat.format(rows.length)}
        </span>
      </h3>
      <div className="grid min-w-0 grid-cols-1 gap-3 @md:grid-cols-2 @2xl:grid-cols-3">
        {rows.map((row) => {
          return <RemoteCredentialCard key={row.credential.id} record={row} />;
        })}
      </div>
    </section>
  );
}

function UnavailableCredential({
  selected,
  onClose,
}: {
  readonly selected: string;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation();
  const ssh = useLastLoadable(sshCredentials$);
  const vnc = useLastLoadable(vncCredentials$);
  const inventory = selected.startsWith("ssh:")
    ? ssh
    : selected.startsWith("vnc:")
      ? vnc
      : undefined;
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) {
          onClose();
        }
      }}
    >
      <DialogContent>
        <DialogHeader>
          <DialogTitle>
            {t(($) => {
              return $.connectors.catalog.remoteControl.credentials;
            })}
          </DialogTitle>
        </DialogHeader>
        <DialogBody>
          {inventory?.state === "loading" ? (
            <LoadingSkeleton
              variant="cards"
              count={1}
              label={t(($) => {
                return $.remoteControlSetup.loading;
              })}
            />
          ) : inventory?.state === "hasError" ? (
            selected.startsWith("ssh:") ? (
              <SshLoadError />
            ) : (
              <VncLoadError />
            )
          ) : (
            <p className="text-sm text-muted-foreground">
              {t(($) => {
                return $.remoteControlSetup.resourceUnavailable;
              })}
            </p>
          )}
        </DialogBody>
        <RemoteDialogFooter>
          <RemoteCancelButton onClick={onClose} />
        </RemoteDialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function CredentialDirectoryDialogs({
  records,
}: {
  readonly records: readonly DirectoryCredential[];
}) {
  const creating = useGet(directoryCredentialCreation$);
  const params = useGet(searchParams$);
  const update = useSet(updateSearchParams$);
  const ssh = useLastResolved(sshDialog$);
  const vnc = useLastResolved(vncDialog$);
  const selected = params.get("remoteCredential");
  const record = selected
    ? records.find((item) => {
        return item.protocol + ":" + item.credential.id === selected;
      })
    : undefined;
  const close = () => {
    update(credentialDetailsParams(params));
  };
  return (
    <>
      {selected &&
        !ssh &&
        !vnc &&
        (record ? (
          <RemoteCredentialDetails record={record} onClose={close} />
        ) : (
          <UnavailableCredential selected={selected} onClose={close} />
        ))}
      {creating ? (
        <CreateRemoteCredentialDialog protocol={creating} />
      ) : (
        <>
          {ssh?.kind !== "create-credential" && (
            <SshDialog
              inline={Boolean(record && ssh?.kind === "edit-credential")}
            />
          )}
          {vnc?.kind !== "create-credential" && (
            <VncDialog
              inline={Boolean(record && vnc?.kind === "edit-credential")}
            />
          )}
        </>
      )}
    </>
  );
}

function useFirstAvailableCredential(
  inventories: readonly CredentialInventory[],
) {
  // Existing protocol-specific bookmarks still open their preferred credential editor.
  const preferred = useGet(searchParams$).get("type");
  const available = inventories.filter((group) => {
    return group.available;
  });
  return (
    available.find((group) => {
      return group.protocol === preferred;
    }) ?? available[0]
  );
}

/**
 * The saved-login toolbar. It is rendered by the Remote access directory in the
 * same slot as the other resources' toolbars, so the section tabs beside it keep
 * one place in the tree while the resource changes.
 */
export function RemoteCredentialsToolbar({
  leading,
}: {
  readonly leading?: ReactNode;
}) {
  const { t } = useTranslation();
  const search = useGet(connectorsSearch$);
  const setSearch = useSet(setConnectorsSearch$);
  const firstAvailable = useFirstAvailableCredential(
    useCredentialInventories(),
  );
  const open = useSet(openDirectoryCredential$);
  const signal = useGet(pageSignal$);
  return (
    <div className="flex min-w-0 flex-1 basis-72 items-center justify-end gap-2">
      {leading}
      <div className="min-w-0 max-w-64 flex-1">
        <ConnectorDirectorySearch
          id="connector-directory-search"
          value={search}
          onChange={setSearch}
          label={t(($) => {
            return $.remoteAccessDirectory.searchCredentials;
          })}
        />
      </div>
      <div className="shrink-0">
        <DirectoryAddButton
          primary
          label={t(($) => {
            return $.ssh.credential.add;
          })}
          disabled={!firstAvailable}
          onClick={() => {
            if (!firstAvailable) {
              return;
            }
            detach(
              open(
                {
                  kind: "create-credential",
                  protocol: firstAvailable.protocol,
                },
                signal,
              ),
              Reason.DomCallback,
            );
          }}
        />
      </div>
    </div>
  );
}

export function RemoteCredentialsPanel() {
  const { t } = useTranslation();
  const mount = useSet(mountRemoteCredentialDirectory$);
  const search = useGet(connectorsSearch$);
  const term = search.trim().toLocaleLowerCase();
  const inventories = useCredentialInventories();
  const groups = inventories.map((group) => {
    return {
      ...group,
      records: group.records.filter((row) => {
        return matchesCredential(row, term);
      }),
    };
  });
  const firstAvailable = useFirstAvailableCredential(inventories);
  const pending = groups.some((group) => {
    return group.state === "loading";
  });
  const empty =
    firstAvailable &&
    groups.every((group) => {
      return group.state === "hasData" && group.records.length === 0;
    });
  return (
    <div ref={mount} className="grid min-w-0 gap-5">
      {groups.map((group) => {
        return <CredentialGroup key={group.protocol} {...group} />;
      })}
      {pending && (
        <LoadingSkeleton
          label={t(($) => {
            return $.remoteControlSetup.loading;
          })}
          variant="cards"
          count={2}
        />
      )}
      {empty && (
        <p
          role="status"
          className="rounded-xl border border-dashed border-divider px-4 py-8 text-center text-sm text-muted-foreground"
        >
          {t(($) => {
            return term
              ? $.remoteAccessDirectory.noMatchingCredentials
              : $.remoteAccessDirectory.noCredentials;
          })}
        </p>
      )}
      <CredentialDirectoryDialogs
        records={inventories.flatMap((inventory) => {
          return inventory.records;
        })}
      />
    </div>
  );
}
