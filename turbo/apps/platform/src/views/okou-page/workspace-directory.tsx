import type { ReactNode } from "react";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Button, cn, ScrollArea, ScrollBar, Skeleton } from "@okouai/ui";
import { CircleAlert, Laptop, Smartphone, ArrowUpCircle } from "lucide-react";
import { hasComputerUpdate } from "@okouai/api-contracts/validators/computer-version";
import { computerReleases$ } from "../../signals/computer-updates.ts";
import { WorkspaceConnectorPicker } from "./workspace-connector-picker.tsx";
import {
  AccountSummary,
  BuiltinMenu,
  CustomMenu,
} from "./workspace-connector-actions.tsx";
import { customConnectorTarget } from "./components/settings/custom-connector-display.ts";
import { ArtifactCatalogRowActions } from "../artifacts-page/artifact-catalog-row-actions.tsx";
import type { CatalogRow } from "../../signals/artifacts-page/create-artifact-catalog-signals.ts";
import type { ArtifactSummary } from "@okouai/api-contracts/contracts/artifact-catalog";
import { ArtifactFavoriteButton } from "./artifact-favorite-menu-item.tsx";
import { ArtifactDeleteDialog } from "./artifact-deletion.tsx";
import { useTranslation } from "react-i18next";
import type { RemoteDirectoryDevice } from "@okouai/api-contracts/contracts/remote-devices";
import { now } from "../../lib/time.ts";
import { panelCollapsed$ } from "../../signals/chat-page/panel-location.ts";
import { panelSearchParams$ } from "../../signals/route.ts";
import { computerCatalog$ } from "../../signals/remote-device-directory.ts";
import {
  displayCalendarDayFormat$,
  monthDayTimeFormat$,
  timeFormat$,
} from "../../signals/locale-formatters.ts";
import { connectedConnectorTargetKeys$ } from "../../signals/okou-page/connector-accounts.ts";
import { matchesConnectorSearch } from "../../signals/okou-page/settings/connectors.ts";
import {
  directoryFilter$,
  directorySearch$,
  openDirectoryResource$,
  sidebarCatalog,
  sidebarConnectorList$,
  sidebarCustomConnectors$,
} from "../../signals/okou-page/workspace-directory.ts";
import type { SidebarSection } from "../../signals/okou-page/workspace-sidebar-mode.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { calendarDay } from "../artifacts-page/calendar-day.ts";
import {
  artifactGalleryKind,
  artifactKindIcon,
  useArtifactKindLabel,
} from "../artifacts-page/artifact-catalog-cover.tsx";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import { CustomConnectorIcon } from "./components/settings/custom-connector-icon.tsx";
import {
  DeviceAccessSummary,
  DeviceOptions,
  useDeviceRow,
  matchesRemoteDevice,
  useDeviceHost,
} from "./remote-device-directory.tsx";

function DirectoryRow({
  icon,
  title,
  subtitle,
  selected,
  onClick,
  actions,
  artifact = false,
}: {
  readonly artifact?: boolean;
  readonly icon: ReactNode;
  readonly title: string;
  readonly subtitle: ReactNode;
  readonly selected: boolean;
  readonly onClick: () => void;
  readonly actions?: ReactNode;
}) {
  return (
    <div
      className={cn(
        "flex min-w-0 shrink-0 items-center rounded-lg pr-1 hover:bg-state-hover focus-within:bg-state-hover",
        artifact && "group/artifact",
        selected && "bg-state-selected",
      )}
    >
      <Button
        type="button"
        data-directory-item=""
        variant="quiet"
        aria-label={title}
        aria-current={selected ? "true" : undefined}
        className="h-auto min-w-0 flex-1 justify-start gap-2.5 rounded-lg px-2 py-2 text-left font-normal"
        onClick={onClick}
      >
        <span className="relative flex size-8 shrink-0 items-center justify-center overflow-hidden rounded-lg bg-nested-fill text-muted-foreground">
          {icon}
        </span>
        <span className="min-w-0 flex-1">
          <span
            className="block truncate text-sm font-medium text-foreground"
            title={title}
          >
            {title}
          </span>
          <span className="block truncate text-xs text-muted-foreground">
            {subtitle}
          </span>
        </span>
      </Button>
      {actions}
    </div>
  );
}

function DirectoryScroll({ children }: { readonly children: ReactNode }) {
  const { t } = useTranslation();
  return (
    <ScrollArea.Root className="min-h-0 flex-1">
      <ScrollArea.Viewport
        focusable={false}
        className="h-full overscroll-contain"
      >
        <ScrollArea.Content className="@container flex w-full flex-col px-2 pb-2 [&>button]:shrink-0 [&:not(:has(button))>p:only-of-type]:block">
          {children}
          <p
            role="status"
            className="hidden px-3 py-6 text-center text-sm text-muted-foreground only:block"
          >
            {t(($) => {
              return $.sidebar.noResults;
            })}
          </p>
        </ScrollArea.Content>
      </ScrollArea.Viewport>
      <ScrollBar />
    </ScrollArea.Root>
  );
}

function DirectoryStatus({ failed }: { readonly failed: boolean }) {
  const { t } = useTranslation();
  return failed ? (
    <p
      role="status"
      className="px-3 py-6 text-center text-sm text-muted-foreground"
    >
      {t(($) => {
        return $.appShell.sidebar.workspace.unavailable;
      })}
    </p>
  ) : (
    <Skeleton className="mx-3 h-14 rounded-lg" />
  );
}

function GroupLabel({ children }: { readonly children: ReactNode }) {
  return (
    <h3 className="px-2 pt-3 pb-1 text-xs font-medium text-muted-foreground">
      {children}
    </h3>
  );
}

function ReconnectLabel() {
  const { t } = useTranslation();
  return (
    <span className="flex items-center gap-1 text-warning">
      <CircleAlert size={13} />
      {t(($) => {
        return $.connectors.actions.reconnect;
      })}
    </span>
  );
}

function ConnectorRows() {
  const { t } = useTranslation();
  const custom = useLoadable(sidebarCustomConnectors$);
  const catalog = useLoadable(sidebarConnectorList$);
  const accounts = useLoadable(connectedConnectorTargetKeys$);
  const selection = useGet(panelSearchParams$);
  const visible =
    !useGet(panelCollapsed$) && selection.get("pnl_type") === "connector";
  const open = useSet(openDirectoryResource$);
  const search = useGet(directorySearch$).trim().toLowerCase();
  const filter = useGet(directoryFilter$);
  if (
    catalog.state === "loading" ||
    accounts.state === "loading" ||
    custom.state === "loading"
  ) {
    return <DirectoryStatus failed={false} />;
  }
  const targets = accounts.state === "hasData" ? accounts.data : null;
  const saved =
    catalog.state === "hasData" && filter !== "custom"
      ? catalog.data.filter((item) => {
          return (
            targets?.has("builtin:" + item.slug) &&
            matchesConnectorSearch(search, item)
          );
        })
      : [];
  const personal =
    custom.state === "hasData" && filter !== "attention"
      ? custom.data.filter((item) => {
          return (
            (filter !== "connected" || targets?.has("custom:" + item.id)) &&
            item.displayName.toLowerCase().includes(search)
          );
        })
      : [];
  return (
    <DirectoryScroll>
      {(!targets ||
        catalog.state === "hasError" ||
        custom.state === "hasError") && <DirectoryStatus failed />}
      {saved.length > 0 && (
        <GroupLabel>
          {t(($) => {
            return filter === "attention"
              ? $.appShell.sidebar.workspace.attention
              : $.connectors.accounts.connected;
          })}{" "}
          {saved.length}
        </GroupLabel>
      )}
      {saved.map((item) => {
        return (
          <DirectoryRow
            key={item.slug}
            title={item.label}
            icon={<ConnectorIcon icon={item.icon} size={20} />}
            subtitle={
              filter === "attention" ? (
                <ReconnectLabel />
              ) : (
                <AccountSummary target={"builtin:" + item.slug} />
              )
            }
            actions={<BuiltinMenu connector={item} />}
            selected={
              visible && selection.get("pnl_connectorSlug") === item.slug
            }
            onClick={() => {
              open({ type: "connector", connectorSlug: item.slug });
            }}
          />
        );
      })}
      {personal.length > 0 && (
        <GroupLabel>
          {t(($) => {
            return $.connectors.catalog.directory.custom;
          })}{" "}
          {personal.length}
        </GroupLabel>
      )}
      {personal.map((item) => {
        const key = "custom:" + item.id;
        const connected = !!targets?.has(key);
        return (
          <DirectoryRow
            key={key}
            title={item.displayName}
            icon={
              <CustomConnectorIcon
                id={item.id}
                iconDataUrl={item.iconDataUrl}
                displayName={item.displayName}
                size={20}
              />
            }
            subtitle={
              <>
                {t(($) => {
                  return item.kind === "mcp"
                    ? $.connectors.custom.mcpType
                    : $.connectors.custom.create.httpType;
                })}{" "}
                · {customConnectorTarget(item)}
              </>
            }
            actions={
              targets && <CustomMenu connector={item} saved={connected} />
            }
            selected={
              visible && selection.get("pnl_customConnectorId") === item.id
            }
            onClick={() => {
              open({ type: "connector", customConnectorId: item.id });
            }}
          />
        );
      })}
      {(search || (!personal.length && !saved.length)) && (
        <WorkspaceConnectorPicker search />
      )}
    </DirectoryScroll>
  );
}

function useDeviceUpdate(device: RemoteDirectoryDevice) {
  const releases = useLastResolved(computerReleases$);
  return (
    !device.sharedWithMe &&
    device.software &&
    hasComputerUpdate(
      device.software.version,
      releases?.[device.software.product],
    )
  );
}

function DeviceRow({ device }: { readonly device: RemoteDirectoryDevice }) {
  const { t } = useTranslation();
  const filter = useGet(directoryFilter$);
  const paired = device.connections[0];
  const host = useDeviceHost(paired);
  const showDetails = useSet(openDirectoryResource$);
  const params = useGet(panelSearchParams$);
  const collapsed = useGet(panelCollapsed$);
  const row = useDeviceRow(device, now());
  const update = useDeviceUpdate(device);
  const online = host?.status === "online";
  const offline = !paired || host?.status === "offline";
  if (
    (filter === "online" && !online) ||
    (filter === "offline" && !offline) ||
    (filter === "updates" && !update)
  ) {
    return null;
  }
  const Icon = paired?.kind === "android" ? Smartphone : Laptop;
  return (
    <DirectoryRow
      icon={<Icon size={18} />}
      title={device.displayName}
      subtitle={
        <span className="flex min-w-0 items-center gap-1.5">
          {update && (
            <ArrowUpCircle
              size={13}
              className="shrink-0 text-primary"
              aria-label={t(($) => {
                return $.appShell.sidebar.workspace.updates;
              })}
            />
          )}
          {(online || offline) && (
            <>
              <span
                aria-hidden
                className={cn(
                  "size-1.5 shrink-0 rounded-full",
                  online ? "bg-emerald-500" : "bg-muted-foreground/60",
                )}
              />
              {t(($) => {
                return !paired
                  ? $.appShell.sidebar.workspace.unpaired
                  : online
                    ? $.remoteDevices.online
                    : $.remoteDevices.offline;
              })}
            </>
          )}
          <DeviceAccessSummary device={device} row={row} />
        </span>
      }
      actions={<DeviceOptions device={device} row={row} surface="sidebar" />}
      selected={
        !collapsed &&
        (params.get("pnl_deviceId") === device.id ||
          params.get("pnl_connectionId") === paired?.id)
      }
      onClick={() => {
        if (offline) {
          showDetails({ type: "device", deviceId: device.id });
        } else {
          showDetails({ type: "dashboard", connectionId: paired.id });
        }
      }}
    />
  );
}

function DeviceRows() {
  const filter = useGet(directoryFilter$);
  const { t } = useTranslation();
  const list = useLoadable(computerCatalog$);
  const term = useGet(directorySearch$).trim().toLocaleLowerCase();
  if (list.state !== "hasData") {
    return <DirectoryStatus failed={list.state === "hasError"} />;
  }
  const devices = list.data.filter((item) => {
    if (
      (filter === "mine" && item.sharedWithMe) ||
      (filter === "shared" && !item.sharedWithMe) ||
      (filter === "unpaired" && item.connections.length > 0)
    ) {
      return false;
    }
    return matchesRemoteDevice(item, term);
  });
  return (
    <DirectoryScroll>
      {[false, true].map((shared) => {
        const items = devices.filter((device) => {
          return !!device.sharedWithMe === shared;
        });
        return (
          items.length > 0 && (
            <div key={String(shared)} className="[&:not(:has(button))]:hidden">
              <GroupLabel>
                {t(($) => {
                  return shared
                    ? $.remoteDevices.sharedWithMe
                    : $.computers.mine;
                })}
              </GroupLabel>
              {items.map((device) => {
                return <DeviceRow key={device.id} device={device} />;
              })}
            </div>
          )
        );
      })}
    </DirectoryScroll>
  );
}

function ArtifactRow({
  artifact,
  entry,
  time,
  selected,
}: {
  readonly artifact: ArtifactSummary;
  readonly entry: CatalogRow;
  readonly time: string;
  readonly selected: boolean;
}) {
  const open = useSet(openDirectoryResource$);
  const covers = useLastResolved(entry.batch.covers$);
  const cover = covers?.[artifact.id];
  const kind = artifactGalleryKind(artifact);
  const label = useArtifactKindLabel(kind);
  return (
    <DirectoryRow
      artifact
      icon={
        <>
          {cover && (
            <img
              key={cover}
              alt=""
              loading="lazy"
              className="peer size-full object-cover"
              src={cover}
              onError={(event) => {
                event.currentTarget.hidden = true;
              }}
            />
          )}
          <span className="peer-[:not([hidden])]:hidden">
            {artifactKindIcon(kind, 18)}
          </span>
        </>
      }
      title={artifact.title}
      subtitle={
        <>
          {label} · {time}
        </>
      }
      selected={selected}
      actions={
        <ArtifactCatalogRowActions
          artifact={artifact}
          entry={entry}
          workspace
        />
      }
      onClick={() => {
        open({
          type: artifact.kind === "shared-thread" ? "sharedThread" : "artifact",
          artifactId: artifact.id,
          artifactSource: entry.favoritedAt ? "favorite" : undefined,
        });
      }}
    />
  );
}

function artifactPeriod(day: number, today: number) {
  const period =
    day === today
      ? "today"
      : day === today - 86_400_000
        ? "yesterday"
        : "earlier";
  return period;
}

function ArtifactRows() {
  const { t } = useTranslation();
  const list = useLoadable(sidebarCatalog.list$);
  const [paging, more] = useLoadableSet(sidebarCatalog.loadMore$);
  const page = useGet(pageSignal$);
  const filter = useGet(directoryFilter$);
  const selected = useGet(panelSearchParams$).get("pnl_artifactId");
  const collapsed = useGet(panelCollapsed$);
  const calendar = useLastResolved(displayCalendarDayFormat$);
  const formatter = useGet(monthDayTimeFormat$);
  const clock = useGet(timeFormat$);
  if (list.state !== "hasData" || !calendar) {
    return <DirectoryStatus failed={list.state === "hasError"} />;
  }
  const today = calendarDay(new Date(now()), calendar);
  const periodFilter =
    filter === "today" || filter === "yesterday" || filter === "earlier"
      ? filter
      : null;
  const groups = new Map<string, ReactNode[]>();
  for (const entry of list.data.artifacts) {
    const { artifact } = entry;
    if (!artifact) {
      const unavailable = t(($) => {
        return $.artifacts.favorites.unavailable;
      });
      const rows = groups.get("") ?? [];
      rows.push(
        <div
          key={entry.id}
          className="flex items-center justify-between gap-2 px-2 text-sm text-muted-foreground"
        >
          {unavailable}
          <ArtifactFavoriteButton artifactId={entry.id} favorited />
        </div>,
      );
      groups.set("", rows);
      continue;
    }
    const date = new Date(entry.favoritedAt ?? artifact.createdAt);
    const day = calendarDay(date, calendar);
    const period = artifactPeriod(day, today);
    if (periodFilter && period !== periodFilter) {
      continue;
    }
    const label =
      period === "today"
        ? t(($) => {
            return $.artifacts.library.today;
          })
        : period === "yesterday"
          ? t(($) => {
              return $.artifacts.library.yesterday;
            })
          : t(($) => {
              return $.appShell.sidebar.workspace.earlier;
            });
    const rows = groups.get(label) ?? [];
    rows.push(
      <ArtifactRow
        key={artifact.id}
        entry={entry}
        artifact={artifact}
        selected={!collapsed && artifact.id === selected}
        time={(day === today ? clock : formatter).format(date)}
      />,
    );
    groups.set(label, rows);
  }
  return (
    <DirectoryScroll>
      {[...groups].map(([label, rows]) => {
        return (
          <div key={label}>
            {label && <GroupLabel>{label}</GroupLabel>}
            {rows}
          </div>
        );
      })}
      {list.data.nextCursor && (
        <Button
          variant="quiet"
          size="sm"
          disabled={paging.state === "loading"}
          onClick={() => {
            return detach(more(page), Reason.DomCallback);
          }}
        >
          {paging.state === "hasError"
            ? t(($) => {
                return $.artifacts.library.retry;
              })
            : t(($) => {
                return $.artifacts.library.loadMore;
              })}
        </Button>
      )}
    </DirectoryScroll>
  );
}

export function WorkspaceDirectory({
  section,
}: {
  readonly section: Exclude<SidebarSection, "chats">;
}) {
  if (section === "connectors") {
    return <ConnectorRows />;
  }
  if (section === "devices") {
    return <DeviceRows />;
  }
  return (
    <>
      <ArtifactRows />
      <ArtifactDeleteDialog origin="workspace" />
    </>
  );
}
