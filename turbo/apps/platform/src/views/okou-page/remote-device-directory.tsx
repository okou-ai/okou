import type { ConnectorAccountPolicyChoice } from "@okouai/api-contracts/contracts/chat-connector-access";
import type {
  RemoteDeviceAccess,
  RemoteDeviceConnection,
  RemoteDeviceConnectionKind,
  RemoteDeviceDirectoryItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import {
  IconButton,
  Button,
  Dialog,
  DialogBody,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
  Input,
  Skeleton,
  cn,
} from "@okouai/ui";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import {
  MoreHorizontal,
  Shield,
  ChevronRight,
  KeyRound,
  Laptop,
  Monitor,
  Pencil,
  Plus,
  Smartphone,
  Terminal,
  Trash2,
} from "lucide-react";
import type { FormEvent } from "react";
import { i18n } from "../../i18n/index.ts";
import { useTranslation } from "react-i18next";
import { formatRelativeTimestamp } from "../../i18n/format.ts";
import { now } from "../../lib/time.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { permissionGrantExpiryText } from "../../signals/permission-allow/permission-grant-expiration.ts";
import { enterRemoteSetup$ } from "../../signals/remote-control-setup.ts";
import {
  closeDeviceDetails$,
  deviceAccessAllowed,
  deviceConnectionSearch$,
  setDeviceConnectionSearch$,
  composerRemoteDeviceClock$,
  mountComposerRemoteDeviceExpiry$,
  closeRemoteDeviceRename$,
  createRemoteDevice$,
  deleteRemoteDevice$,
  finishRemoteDeviceRenameClose$,
  invalidateRemoteDeviceDirectory$,
  mountRemoteDeviceCreation$,
  mountRemoteDeviceRename$,
  openRemoteDeviceRename$,
  remoteDeviceCreation$,
  remoteDeviceDirectory$,
  remoteDeviceRenameDraft$,
  remoteDeviceRenameRequest$,
  renameRemoteDevice$,
  selectedRemoteDeviceId$,
  setRemoteDeviceCreationOpen$,
  updateRemoteDeviceAccess$,
  remoteDeviceAccessPending$,
  updateRemoteDeviceName$,
  updateRemoteDeviceRename$,
} from "../../signals/remote-devices.ts";
import { remoteResourceSearchParams } from "../../signals/remote-resource-detail.ts";
import { searchParams$ } from "../../signals/route.ts";
import { detach, onDomEventFn, Reason } from "../../signals/utils.ts";
import { AccessPolicyDropdown } from "./components/settings/connector-account-policy-control.tsx";
import { connectorsSearch$ } from "../../signals/okou-page/settings/connectors.ts";
import { ConnectorDirectorySearch } from "./connector-directory-search.tsx";
import { RemoteDeviceConnectionActions } from "./remote-device-connection-actions.tsx";
import { RemoteDirectoryCard } from "./remote-directory-card.tsx";
import { RemoteEditorFrame } from "./remote-editor-frame.tsx";
import { Link } from "../router/link.tsx";

export const directoryParams = Object.freeze({ scope: "remote-control" });

export function deviceLink(deviceId?: string, keywords?: string) {
  const searchParams = new URLSearchParams(directoryParams);
  if (deviceId) {
    searchParams.set("remoteDevice", deviceId);
  }
  if (keywords) {
    searchParams.set("keywords", keywords);
  }
  return { searchParams };
}

export function connectionKindLabel(kind: RemoteDeviceConnectionKind) {
  switch (kind) {
    case "desktop": {
      return i18n.t(($) => {
        return $.remoteControlSetup.computerUse;
      });
    }
    case "ios": {
      return i18n.t(($) => {
        return $.remoteDevices.ios;
      });
    }
    case "ssh": {
      return i18n.t(($) => {
        return $.ssh.label;
      });
    }
    case "vnc": {
      return i18n.t(($) => {
        return $.vnc.label;
      });
    }
  }
}

export const connectionIcons = {
  desktop: Laptop,
  ios: Smartphone,
  ssh: Terminal,
  vnc: Monitor,
} as const;

function matchesConnection(connection: RemoteDeviceConnection, term: string) {
  return [
    connection.displayName,
    connection.kind,
    connectionKindLabel(connection.kind),
  ].some((text) => {
    return text.toLocaleLowerCase().includes(term);
  });
}
export function matchesRemoteDevice(
  device: Pick<RemoteDeviceDirectoryItem, "displayName" | "connections">,
  term: string,
) {
  return (
    device.displayName.toLocaleLowerCase().includes(term) ||
    device.connections.some((connection) => {
      return matchesConnection(connection, term);
    })
  );
}

const devicePolicies: Record<ConnectorAccountPolicyChoice, RemoteDeviceAccess> =
  Object.freeze({
    "allow-always": { mode: "always" },
    "allow-1h": { mode: "for", hours: 1 },
    "allow-24h": { mode: "for", hours: 24 },
    "allow-7d": { mode: "for", hours: 168 },
    deny: { mode: "denied" },
  });

export function RemoteDevicePolicyControl({
  device,
  enabled,
}: {
  readonly device: RemoteDeviceDirectoryItem;
  readonly enabled: boolean;
}) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const [saving, save] = useLoadableSet(updateRemoteDeviceAccess$);
  const pending = useGet(remoteDeviceAccessPending$).has(device.id);
  return (
    <AccessPolicyDropdown
      policy={{ enabled, expiresAt: enabled ? device.accessExpiresAt : null }}
      accessLabel={t(
        ($) => {
          return $.connectorChatAccess.accountAccess;
        },
        { account: device.displayName },
      )}
      pending={pending}
      error={
        saving.state === "hasError"
          ? t(($) => {
              return $.remoteDevices.saveFailed;
            })
          : undefined
      }
      onChange={(choice) => {
        detach(
          save(device.id, devicePolicies[choice], signal),
          Reason.DomCallback,
        );
      }}
    />
  );
}

export function RemoteDeviceLoadError() {
  const { t } = useTranslation();
  const retry = useSet(invalidateRemoteDeviceDirectory$);
  return (
    <div
      role="alert"
      className="flex items-center justify-between gap-3 py-2 text-sm"
    >
      <span>
        {t(($) => {
          return $.remoteDevices.loadFailed;
        })}
      </span>
      <Button size="sm" variant="outline" onClick={retry}>
        {t(($) => {
          return $.remoteDevices.retry;
        })}
      </Button>
    </div>
  );
}

const deviceNameLimit = 120;

function RemoteDeviceNameField({
  name,
  onChange,
  readOnly,
}: {
  readonly name: string;
  readonly onChange: (name: string) => void;
  readonly readOnly?: boolean;
}) {
  const { t } = useTranslation();
  return (
    <label className="grid gap-2 text-sm font-medium">
      {t(($) => {
        return $.remoteDevices.name;
      })}
      <Input
        value={name}
        onChange={(event) => {
          onChange(event.target.value);
        }}
        onKeyDown={(event) => {
          if (
            event.key === "Enter" &&
            (event.nativeEvent.isComposing || event.nativeEvent.keyCode === 229)
          ) {
            event.preventDefault();
          }
        }}
        readOnly={readOnly}
        required
        maxLength={deviceNameLimit}
      />
    </label>
  );
}

function AddRemoteDeviceForm() {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const draft = useGet(remoteDeviceCreation$);
  const setName = useSet(updateRemoteDeviceName$);
  const setOpen = useSet(setRemoteDeviceCreationOpen$);
  const [saving, save] = useLoadableSet(createRemoteDevice$);
  return (
    <form
      className="grid gap-4"
      onSubmit={onDomEventFn(async (event: FormEvent<HTMLFormElement>) => {
        event.preventDefault();
        await save(signal);
      })}
    >
      <RemoteDeviceNameField name={draft?.name ?? ""} onChange={setName} />
      {saving.state === "hasError" && (
        <p role="alert" className="text-sm text-destructive">
          {t(($) => {
            return $.remoteDevices.saveFailed;
          })}
        </p>
      )}
      <div className="flex justify-end gap-2">
        <Button
          type="button"
          variant="outline"
          onClick={() => {
            setOpen(false);
          }}
          disabled={saving.state === "loading"}
        >
          {t(($) => {
            return $.remoteDevices.cancel;
          })}
        </Button>
        <Button
          type="submit"
          disabled={!draft?.name.trim()}
          pending={saving.state === "loading"}
        >
          {t(($) => {
            return $.remoteDevices.create;
          })}
        </Button>
      </div>
    </form>
  );
}

export function AddEmptyRemoteDeviceDialog() {
  const { t } = useTranslation();
  const draft = useGet(remoteDeviceCreation$);
  const setOpen = useSet(setRemoteDeviceCreationOpen$);
  const mount = useSet(mountRemoteDeviceCreation$);
  return (
    <Dialog open={draft !== null} onOpenChange={setOpen}>
      <DialogTrigger
        ref={mount}
        render={<Button size="sm" variant="outline" />}
      >
        {t(($) => {
          return $.remoteDevices.createEmpty;
        })}
      </DialogTrigger>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>
            {t(($) => {
              return $.remoteDevices.createEmpty;
            })}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.remoteDevices.addDescription;
            })}
          </DialogDescription>
        </DialogHeader>
        <DialogBody>
          <AddRemoteDeviceForm />
        </DialogBody>
      </DialogContent>
    </Dialog>
  );
}

function RemoteDeviceConnectionRow({
  device,
  connection,
  destinations,
}: {
  readonly device: RemoteDeviceDirectoryItem;
  readonly connection: RemoteDeviceConnection;
  readonly destinations: readonly RemoteDeviceDirectoryItem[];
}) {
  const { t } = useTranslation();
  const params = useGet(searchParams$);
  const Icon = connectionIcons[connection.kind];
  const kind = connectionKindLabel(connection.kind);
  const content = (
    <>
      <span className="grid size-8 shrink-0 place-items-center rounded-lg bg-nested-fill">
        <Icon size={16} aria-hidden />
      </span>
      <span className="min-w-0 flex-1">
        <span className="block truncate text-sm font-medium">
          {connection.displayName}
        </span>
        <span className="text-xs text-muted-foreground">
          {kind}
          {connection.lastSeenAt && (
            <>
              {" "}
              ·{" "}
              {t(
                ($) => {
                  return $.remoteDevices.lastSeen;
                },
                { time: formatRelativeTimestamp(connection.lastSeenAt) },
              )}
            </>
          )}
        </span>
      </span>
      <ChevronRight
        size={14}
        aria-hidden
        className="shrink-0 text-muted-foreground"
      />
    </>
  );
  const rowClass =
    "flex min-w-0 flex-1 items-center gap-3 rounded-lg p-2 text-left hover:bg-state-hover";
  return (
    <li className="flex items-center gap-1 px-2 py-1">
      {connection.kind === "ssh" || connection.kind === "vnc" ? (
        <Link
          pathname="/connectors"
          options={{
            searchParams: remoteResourceSearchParams(
              params,
              connection.kind,
              connection.id,
            ),
          }}
          className={rowClass}
        >
          {content}
        </Link>
      ) : (
        <Dialog>
          <DialogTrigger className={rowClass}>{content}</DialogTrigger>
          <DialogContent hideWhenNestedOpen>
            <DialogHeader>
              <DialogTitle>{connection.displayName}</DialogTitle>
              <DialogDescription>
                {device.displayName} · {kind}
              </DialogDescription>
            </DialogHeader>
            {connection.lastSeenAt && (
              <p className="text-sm text-muted-foreground">
                {t(
                  ($) => {
                    return $.remoteDevices.lastSeen;
                  },
                  { time: formatRelativeTimestamp(connection.lastSeenAt) },
                )}
              </p>
            )}
            <DialogFooter>
              <RemoteDeviceConnectionActions
                device={device}
                connection={connection}
                destinations={destinations}
              />
            </DialogFooter>
          </DialogContent>
        </Dialog>
      )}
      <RemoteDeviceConnectionActions
        device={device}
        connection={connection}
        destinations={destinations}
        inMenu
      />
    </li>
  );
}

function RenameRemoteDevice({
  device,
}: {
  readonly device: RemoteDeviceDirectoryItem;
}) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const draft = useGet(remoteDeviceRenameDraft$);
  const saving = useLoadable(remoteDeviceRenameRequest$);
  const closeRename = useSet(closeRemoteDeviceRename$);
  const finishClose = useSet(finishRemoteDeviceRenameClose$);
  const setName = useSet(updateRemoteDeviceRename$);
  const rename = useSet(renameRemoteDevice$);
  const pending = saving.state === "loading";
  const name = draft?.name?.trim() ?? "";
  const canSave =
    name.length > 0 &&
    name.length <= deviceNameLimit &&
    name !== device.displayName;
  return (
    <Dialog
      open={draft?.deviceId === device.id && draft.open}
      onOpenChange={(open, details) => {
        if (open) {
          return;
        }
        if (pending) {
          details.cancel();
        } else {
          closeRename();
        }
      }}
      onOpenChangeComplete={(open) => {
        if (!open) {
          finishClose();
        }
      }}
    >
      <DialogContent
        maxWidth="md"
        showCloseButton={false}
        finalFocus={() => {
          return document.getElementById(`device-options-${device.id}`);
        }}
      >
        <DialogHeader>
          <DialogTitle>
            {t(($) => {
              return $.remoteDevices.renameDevice;
            })}
          </DialogTitle>
        </DialogHeader>
        <form
          className="grid gap-4"
          aria-busy={pending}
          onSubmit={onDomEventFn(async (event: FormEvent<HTMLFormElement>) => {
            event.preventDefault();
            if (canSave && !pending) {
              await rename(signal);
            }
          })}
        >
          <RemoteDeviceNameField
            name={draft?.name ?? device.displayName}
            onChange={setName}
            readOnly={pending}
          />
          {saving.state === "hasError" && (
            <p role="alert" className="text-sm text-destructive">
              {t(($) => {
                return $.remoteDevices.saveFailed;
              })}
            </p>
          )}
          <DialogFooter>
            <DialogClose
              render={<Button variant="outline" disabled={pending} />}
            >
              {t(($) => {
                return $.remoteDevices.cancel;
              })}
            </DialogClose>
            <Button type="submit" disabled={!canSave} pending={pending}>
              {t(($) => {
                return $.remoteDevices.save;
              })}
            </Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}

function DeviceOptions({
  device,
  detailsLink,
}: {
  readonly device: RemoteDeviceDirectoryItem;
  readonly detailsLink?: URLSearchParams;
}) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const mount = useSet(mountRemoteDeviceRename$);
  const openRename = useSet(openRemoteDeviceRename$);
  const [deleting, remove] = useLoadableSet(deleteRemoteDevice$);
  const pending = deleting.state === "loading";
  const label = t(($) => {
    return $.remoteDevices.deleteDevice;
  });
  return (
    <Dialog
      onOpenChange={(open, details) => {
        if (!open && pending) {
          details.cancel();
        }
      }}
    >
      <DropdownMenu>
        <DropdownMenuTrigger
          ref={mount}
          data-device-id={device.id}
          id={`device-options-${device.id}`}
          render={
            <IconButton
              className="size-7"
              aria-label={t(
                ($) => {
                  return $.remoteDevices.moreOptions;
                },
                { name: device.displayName },
              )}
            />
          }
        >
          <MoreHorizontal size={16} aria-hidden />
        </DropdownMenuTrigger>
        <DropdownMenuContent align="end">
          {detailsLink && (
            <DropdownMenuItem
              nativeButton={false}
              render={
                <Link
                  pathname="/connectors"
                  options={{ searchParams: detailsLink }}
                />
              }
            >
              {t(($) => {
                return $.remoteNetworkScope.manage;
              })}
            </DropdownMenuItem>
          )}
          <DropdownMenuItem
            onClick={() => {
              openRename(device.id);
            }}
          >
            <Pencil size={14} aria-hidden />
            {t(($) => {
              return $.remoteDevices.rename;
            })}
          </DropdownMenuItem>
          <DialogTrigger
            nativeButton={false}
            role="menuitem"
            render={
              <DropdownMenuItem className="text-destructive focus:text-destructive" />
            }
          >
            <Trash2 size={14} aria-hidden />
            {label}
          </DialogTrigger>
        </DropdownMenuContent>
      </DropdownMenu>
      <DialogContent
        maxWidth="md"
        showCloseButton={false}
        finalFocus={() => {
          return document.getElementById(`device-options-${device.id}`);
        }}
      >
        <DialogHeader>
          <DialogTitle>
            {t(
              ($) => {
                return $.remoteDevices.deleteTitle;
              },
              {
                device: device.displayName,
              },
            )}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.remoteDevices.deleteDescription;
            })}
          </DialogDescription>
        </DialogHeader>
        <DialogFooter>
          <DialogClose render={<Button variant="outline" disabled={pending} />}>
            {t(($) => {
              return $.remoteDevices.cancel;
            })}
          </DialogClose>
          <Button
            variant="destructive"
            pending={pending}
            onClick={() => {
              detach(remove(device.id, signal), Reason.DomCallback);
            }}
          >
            {label}
          </Button>
        </DialogFooter>
      </DialogContent>
      <RenameRemoteDevice device={device} />
    </Dialog>
  );
}

function RemoteDeviceDetails({
  device,
  devices,
  time,
}: {
  readonly device: RemoteDeviceDirectoryItem;
  readonly devices: readonly RemoteDeviceDirectoryItem[];
  readonly time: number;
}) {
  const { t } = useTranslation();
  const start = useSet(enterRemoteSetup$);
  const close = useSet(closeDeviceDetails$);
  const search = useGet(deviceConnectionSearch$);
  const setSearch = useSet(setDeviceConnectionSearch$);
  const term = search.trim().toLocaleLowerCase();
  const visible = device.connections.filter((c) => {
    return matchesConnection(c, term);
  });
  const destinations = devices.filter((d) => {
    return d.id !== device.id;
  });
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
        maxWidth="xl"
        hideWhenNestedOpen
        finalFocus={() => {
          return (
            document.getElementById(`remote-device-${device.id}`) ??
            document.getElementById("connector-directory-search")
          );
        }}
      >
        <DialogHeader className="pr-7">
          <div className="flex items-center justify-between gap-3">
            <DialogTitle className="break-words">
              {device.displayName}
            </DialogTitle>
            <DeviceOptions device={device} />
          </div>
        </DialogHeader>
        <DialogBody className="grid gap-4">
          <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-nested-fill px-3 py-2">
            <span className="inline-flex items-center gap-2 text-sm">
              <Shield size={15} aria-hidden />
              {t(($) => {
                return $.activity.context.access;
              })}
            </span>
            <div className="ml-auto max-w-full shrink-0">
              {" "}
              <RemoteDevicePolicyControl
                device={device}
                enabled={deviceAccessAllowed(device, time)}
              />
            </div>
          </div>
          <section className="grid gap-2">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <h3 className="text-sm font-semibold">
                {t(($) => {
                  return $.remoteDevices.connections;
                })}{" "}
                <span className="font-normal tabular-nums text-muted-foreground">
                  {device.connections.length}
                </span>
              </h3>
              <Button
                size="sm"
                variant="outline"
                onClick={() => {
                  start();
                }}
              >
                <Plus size={14} aria-hidden />
                {t(($) => {
                  return $.remoteDevices.addConnection;
                })}
              </Button>
            </div>
            <ConnectorDirectorySearch
              label={t(($) => {
                return $.remoteDevices.findConnections;
              })}
              value={search}
              onChange={setSearch}
            />
            {visible.length ? (
              <ul className="divide-y divide-divider rounded-xl border border-divider">
                {visible.map((connection) => {
                  return (
                    <RemoteDeviceConnectionRow
                      key={`${connection.kind}:${connection.id}`}
                      device={device}
                      connection={connection}
                      destinations={destinations}
                    />
                  );
                })}
              </ul>
            ) : (
              <p role="status" className="py-3 text-sm text-muted-foreground">
                {t(($) => {
                  return device.connections.length
                    ? $.remoteDevices.noMatchingConnections
                    : $.remoteDevices.noConnections;
                })}
              </p>
            )}
          </section>
        </DialogBody>
      </DialogContent>
    </Dialog>
  );
}

function DeviceCard({
  device,
  selected,
  search,
  time,
}: {
  readonly device: RemoteDeviceDirectoryItem;
  readonly selected: boolean;
  readonly search: string;
  readonly time: number;
}) {
  const { t } = useTranslation();
  const paired = device.connections.find(({ kind }) => {
    return kind === "desktop" || kind === "ios";
  });
  const Icon =
    connectionIcons[paired?.kind ?? device.connections[0]?.kind ?? "desktop"];
  const allowed = deviceAccessAllowed(device, time);
  const kinds = [
    ...new Set(
      device.connections.map(({ kind }) => {
        return connectionKindLabel(kind);
      }),
    ),
  ];
  const summary = allowed
    ? (permissionGrantExpiryText(device.accessExpiresAt, time, "compact") ??
      t(($) => {
        return $.connectors.permissions.always;
      }))
    : t(($) => {
        return $.remoteDevices.off;
      });
  return (
    <RemoteDirectoryCard
      linkId={`remote-device-${device.id}`}
      name={device.displayName}
      linkLabel={device.displayName}
      params={deviceLink(device.id, search).searchParams}
      icon={<Icon size={18} aria-hidden />}
      description={
        kinds.length ? (
          <>
            {t(
              ($) => {
                return $.remoteDevices.connectionCount;
              },
              { count: device.connections.length },
            )}{" "}
            · {kinds.join(" · ")}
          </>
        ) : (
          t(($) => {
            return $.remoteDevices.noConnections;
          })
        )
      }
      summary={
        <span
          className="flex min-w-0 items-center gap-1.5"
          aria-label={t(
            ($) => {
              return $.remoteDevices.policy;
            },
            { device: device.displayName, status: summary },
          )}
        >
          <span
            aria-hidden
            className={cn(
              "size-1.5 shrink-0 rounded-full",
              allowed ? "bg-emerald-500" : "bg-muted-foreground/50",
            )}
          />
          {t(($) => {
            return $.activity.context.access;
          })}{" "}
          · {summary}
        </span>
      }
      actions={
        selected ? null : (
          <DeviceOptions
            device={device}
            detailsLink={deviceLink(device.id, search).searchParams}
          />
        )
      }
    />
  );
}

export function RemoteDeviceDirectory({
  covered,
}: {
  readonly covered: boolean;
}) {
  const { t } = useTranslation();
  const id = useGet(selectedRemoteDeviceId$);
  const close = useSet(closeDeviceDetails$);
  const load = useLoadable(remoteDeviceDirectory$);
  const devices = useLastResolved(remoteDeviceDirectory$);
  const search = useGet(connectorsSearch$);
  const term = search.trim().toLocaleLowerCase();
  const visible = devices?.filter((d) => {
    return matchesRemoteDevice(d, term);
  });
  const active = devices?.find((d) => {
    return d.id === id;
  });
  const mountExpiry = useSet(mountComposerRemoteDeviceExpiry$);
  useGet(composerRemoteDeviceClock$);
  const time = now();
  const nextExpiry = devices
    ?.flatMap((d) => {
      return d.accessExpiresAt && deviceAccessAllowed(d, time)
        ? [d.accessExpiresAt]
        : [];
    })
    .sort()[0];
  const loading = load.state === "loading" && !devices;
  return (
    <section
      className="grid gap-4"
      aria-label={t(($) => {
        return $.remoteDevices.title;
      })}
    >
      {nextExpiry && (
        <time key={nextExpiry} dateTime={nextExpiry} ref={mountExpiry} hidden />
      )}
      {loading ? (
        <Skeleton className="h-28 w-full" />
      ) : load.state === "hasError" ? (
        <RemoteDeviceLoadError />
      ) : visible?.length ? (
        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3">
          {visible.map((device) => {
            return (
              <DeviceCard
                key={device.id}
                device={device}
                selected={id === device.id}
                search={search}
                time={time}
              />
            );
          })}
        </div>
      ) : (
        <p
          role="status"
          className="rounded-xl border border-dashed border-divider px-4 py-8 text-center text-sm text-muted-foreground"
        >
          {t(($) => {
            return devices?.length
              ? $.remoteDevices.noMatches
              : $.remoteDevices.empty;
          })}
        </p>
      )}
      <Link
        pathname="/connectors"
        options={{
          searchParams: new URLSearchParams({
            ...directoryParams,
            remoteView: "credentials",
          }),
        }}
        className="inline-flex items-center gap-2 justify-self-start text-sm text-muted-foreground hover:underline"
      >
        <KeyRound size={16} aria-hidden />
        {t(($) => {
          return $.remoteControlSetup.manageCredentials;
        })}
      </Link>
      {id &&
        !covered &&
        (active && devices && load.state !== "hasError" ? (
          <RemoteDeviceDetails
            key={active.id}
            device={active}
            devices={devices}
            time={time}
          />
        ) : (
          <RemoteEditorFrame
            title={t(($) => {
              return $.remoteDevices.title;
            })}
            onClose={close}
          >
            {load.state === "loading" ? (
              <Skeleton className="h-24 w-full" />
            ) : load.state === "hasError" ? (
              <RemoteDeviceLoadError />
            ) : (
              <p role="status">
                {t(($) => {
                  return $.remoteDevices.unavailable;
                })}
              </p>
            )}
          </RemoteEditorFrame>
        ))}
    </section>
  );
}
