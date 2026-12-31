import {
  openCatalogSession$,
  sidebarAgents$,
  pendingAgentHosts$,
  pairCatalog$,
  retryCatalog$,
} from "../../signals/agent-catalog.ts";
import { AgentIcon, Status } from "./remote-agent.tsx";
import { SidebarList } from "./sidebar-list.tsx";
import { SIDEBAR_INSET_CLASS } from "./sidebar-surface.ts";
import { PageScrollArea } from "../components/page-scroll-area.tsx";
import { AgentPairingDialog } from "./agent-session-pairing.tsx";
import { RemoteGuideButton } from "./remote-guide-button.tsx";
import type { ReactNode } from "react";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useLoadable,
  useSet,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Button, cn, TooltipHint } from "@okouai/ui";
import {
  Laptop,
  Link2,
  LockKeyholeOpen,
  RotateCw,
  Smartphone,
} from "lucide-react";
import { ComputerPresenceBadge } from "./computer-identity.tsx";
import { controlPolicy } from "../../signals/remote-devices.ts";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import { computerUpdates$ } from "../../signals/computer-updates.ts";
import { ComputerUpdatesDialog } from "./computer-updates-dialog.tsx";
import { WorkspaceConnectorPicker } from "./workspace-connector-picker.tsx";
import {
  BuiltinConnectorRow,
  CustomConnectorRow,
} from "./workspace-connector-actions.tsx";
import {
  DirectoryGroupHeader,
  DirectoryRow,
  DirectorySkeleton,
} from "./workspace-directory-row.tsx";
import { ArtifactCatalogRowActions } from "../artifacts-page/artifact-catalog-row-actions.tsx";
import type { CatalogRow } from "../../signals/artifacts-page/create-artifact-catalog-signals.ts";
import type { ArtifactSummary } from "@okouai/api-contracts/contracts/artifact-catalog";
import { ArtifactFavoriteButton } from "./artifact-favorite-menu-item.tsx";
import { ArtifactDeleteDialog } from "./artifact-deletion.tsx";
import { useTranslation } from "react-i18next";
import type { RemoteDirectoryDevice } from "@okouai/api-contracts/contracts/remote-devices";
import { now } from "../../lib/time.ts";
import { directoryDeviceTabs$ } from "../../signals/chat-page/panel-tabs.ts";
import { panelCollapsed$ } from "../../signals/chat-page/panel-location.ts";
import { panelSearchParams$ } from "../../signals/route.ts";
import { artifactPreviewKind } from "../../signals/artifacts-page/artifact-location.ts";
import { computerCatalog$ } from "../../signals/remote-device-directory.ts";
import {
  displayCalendarDayFormat$,
  monthDayTimeFormat$,
  timeFormat$,
} from "../../signals/locale-formatters.ts";
import { connectedConnectorTargetKeys$ } from "../../signals/okou-page/connector-accounts.ts";
import { matchesConnectorSearch } from "../../signals/okou-page/settings/connectors.ts";
import {
  deviceAccessExpiry$,
  mountDeviceExpiry$,
  directoryCategory$,
  directoryFilter$,
  directorySearch$,
  type DirectoryResource,
  openDirectoryResource$,
  sidebarCatalog,
  sidebarConnectorList$,
  sidebarCustomConnectors$,
} from "../../signals/okou-page/workspace-directory.ts";
import type { SidebarSection } from "../../signals/okou-page/workspace-sidebar-mode.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import { calendarDay } from "../artifacts-page/calendar-day.ts";
import {
  artifactGalleryKind,
  artifactKindIcon,
  useArtifactKindLabel,
} from "../artifacts-page/artifact-catalog-cover.tsx";
import {
  RemoteAccessDialogs,
  remoteDeviceAccessUntilText,
  DeviceOptions,
  useDeviceRow,
  matchesRemoteDevice,
  useDeviceHost,
  SavedComputers,
} from "./remote-device-directory.tsx";

function DirectoryScroll({ children }: { readonly children: ReactNode }) {
  const { t } = useTranslation();
  return (
    <PageScrollArea
      className={cn(SIDEBAR_INSET_CLASS, "overscroll-contain pt-1 pb-2")}
    >
      <SidebarList className="@container min-w-0 [&>button]:shrink-0 [&:not(:has(button))>p:only-of-type]:block">
        {children}
        <p
          role="status"
          className="hidden px-3 py-6 text-center text-sm text-muted-foreground only:block"
        >
          {t(($) => {
            return $.sidebar.noResults;
          })}
        </p>
      </SidebarList>
    </PageScrollArea>
  );
}

function DirectoryUnavailable() {
  const { t } = useTranslation();
  return (
    <p
      role="status"
      className="px-3 py-6 text-center text-sm text-muted-foreground"
    >
      {t(($) => {
        return $.appShell.sidebar.workspace.unavailable;
      })}
    </p>
  );
}

function ConnectorRows() {
  const { t } = useTranslation();
  const custom = useLoadable(sidebarCustomConnectors$);
  const catalog = useLoadable(sidebarConnectorList$);
  const accounts = useLoadable(connectedConnectorTargetKeys$);
  const category = useGet(directoryCategory$);
  const search = useGet(directorySearch$).trim().toLowerCase();
  const filter = useGet(directoryFilter$);
  if (
    catalog.state === "loading" ||
    accounts.state === "loading" ||
    custom.state === "loading"
  ) {
    return <DirectorySkeleton variant="connectors" />;
  }
  const targets = accounts.state === "hasData" ? accounts.data : null;
  const saved =
    catalog.state === "hasData" && filter !== "custom"
      ? catalog.data.filter((item) => {
          return (
            targets?.has("builtin:" + item.slug) &&
            (!category || item.category === category) &&
            matchesConnectorSearch(search, item)
          );
        })
      : [];
  const personal =
    custom.state === "hasData" && filter !== "attention" && !category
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
        custom.state === "hasError") && <DirectoryUnavailable />}
      {saved.length > 0 && (
        <DirectoryGroupHeader>
          {t(($) => {
            return filter === "attention"
              ? $.appShell.sidebar.workspace.attention
              : $.connectors.accounts.connected;
          })}{" "}
          {saved.length}
        </DirectoryGroupHeader>
      )}
      {saved.map((item) => {
        return <BuiltinConnectorRow key={item.slug} connector={item} />;
      })}
      {personal.length > 0 && (
        <DirectoryGroupHeader>
          {t(($) => {
            return $.connectors.catalog.directory.custom;
          })}{" "}
          {personal.length}
        </DirectoryGroupHeader>
      )}
      {personal.map((item) => {
        return (
          <CustomConnectorRow
            key={item.id}
            connector={item}
            saved={targets?.has("custom:" + item.id)}
          />
        );
      })}
      {(search || (!personal.length && !saved.length)) && (
        <WorkspaceConnectorPicker search />
      )}
    </DirectoryScroll>
  );
}

function useDeviceGrant(
  device: RemoteDirectoryDevice,
  row: ReturnType<typeof useDeviceRow>,
) {
  const { t } = useTranslation();
  const mountExpiry = useSet(mountDeviceExpiry$);
  if (!row.allowed) {
    return;
  }
  const until = device.services
    ? controlPolicy(device.services, row.time)?.expiresAt
    : device.accessExpiresAt;
  const label = until
    ? remoteDeviceAccessUntilText(until)
    : t(($) => {
        return $.remoteDevices.alwaysAllowed;
      });
  const permission = t(($) => {
    return $.remoteDevices.agentAccess;
  });
  return {
    description: permission + " · " + label,
    icon: (
      <TooltipHint
        key={until}
        role="tooltip"
        side="right"
        delay={200}
        render={
          <span
            ref={until ? mountExpiry : undefined}
            data-expires-at={until}
            className="inline-flex shrink-0 text-nav-copy-muted"
            role="img"
            aria-label={permission}
          >
            <LockKeyholeOpen aria-hidden />
          </span>
        }
      >
        {label}
      </TooltipHint>
    ),
  };
}

function useOpenDevice() {
  const tabs = useLastResolved(directoryDeviceTabs$);
  const open = useSet(openDirectoryResource$);
  return (resource: DirectoryResource) => {
    open(
      resource,
      resource.type === "node" && resource.connectionId
        ? tabs?.get(resource.connectionId)
        : undefined,
    );
  };
}

function DeviceRow({
  device,
  open,
}: {
  readonly device: RemoteDirectoryDevice;
  readonly open: (resource: DirectoryResource) => void;
}) {
  const { t } = useTranslation();
  const filter = useGet(directoryFilter$);
  const paired = device.connections[0];
  const host = useDeviceHost(paired);
  const params = useGet(panelSearchParams$);
  const collapsed = useGet(panelCollapsed$);
  const row = useDeviceRow(device, now());
  const grant = useDeviceGrant(device, row);
  const online = host?.status === "online";
  const offline = !paired || host?.status === "offline";
  if ((filter === "online" && !online) || (filter === "offline" && !offline)) {
    return null;
  }
  const Icon = paired?.kind === "android" ? Smartphone : Laptop;
  const presence =
    online || offline
      ? t(($) => {
          return !paired
            ? $.appShell.sidebar.workspace.unpaired
            : online
              ? $.remoteDevices.online
              : $.remoteDevices.offline;
        })
      : undefined;
  return (
    <DirectoryRow
      id={`remote-device-${device.id}`}
      icon={
        <span className="grid size-5 shrink-0 text-nav-copy" title={presence}>
          <Icon className="col-start-1 row-start-1 self-center" aria-hidden />
          {host && <ComputerPresenceBadge online={online} />}
        </span>
      }
      title={device.displayName}
      description={
        [presence, grant?.description].filter(Boolean).join(" · ") || undefined
      }
      titlePrefix={grant?.icon}
      actions={<DeviceOptions device={device} row={row} surface="sidebar" />}
      selected={
        !collapsed &&
        params.get("pnl_type") === "node" &&
        (params.has("pnl_deviceId")
          ? params.get("pnl_deviceId") === device.id
          : device.connections.some((connection) => {
              return connection.id === params.get("pnl_connectionId");
            }))
      }
      onClick={() => {
        open({
          type: "node",
          deviceId: device.id,
          connectionId:
            device.connections.length === 1 ? paired?.id : undefined,
        });
      }}
    />
  );
}

function DeviceRows() {
  const open = useOpenDevice();
  useGet(deviceAccessExpiry$);
  const filter = useGet(directoryFilter$);
  const { t } = useTranslation();
  const list = useLastLoadable(computerCatalog$);
  const updateList = useLastLoadable(computerUpdates$);
  const term = useGet(directorySearch$).trim().toLocaleLowerCase();
  if (list.state !== "hasData") {
    const fallback =
      list.state === "hasError" ? (
        <DirectoryUnavailable />
      ) : (
        <DirectorySkeleton variant="devices" />
      );
    if (filter !== "all" && filter !== "mine") {
      return fallback;
    }
    return (
      <DirectoryScroll>
        <SavedComputers
          term={term}
          error={list.state === "hasError" ? list.error : undefined}
        >
          {fallback}
        </SavedComputers>
      </DirectoryScroll>
    );
  }
  if (filter === "updates" && updateList.state !== "hasData") {
    return updateList.state === "hasError" ? (
      <DirectoryUnavailable />
    ) : (
      <DirectorySkeleton variant="devices" />
    );
  }
  const updates = updateList.state === "hasData" ? updateList.data : undefined;
  const devices = list.data.filter((item) => {
    if (
      (filter === "mine" && item.sharedWithMe) ||
      (filter === "shared" && !item.sharedWithMe) ||
      (filter === "unpaired" && item.connections.length > 0) ||
      (filter === "updates" && !updates?.has(item.id))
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
        const available = items.flatMap(({ id }) => {
          const update = updates?.get(id);
          if (
            !update ||
            (filter === "online" && !update.online) ||
            (filter === "offline" && update.online !== false)
          ) {
            return [];
          }
          return [update];
        });
        return (
          items.length > 0 && (
            <SidebarList
              key={String(shared)}
              className="[&:not(:has([data-directory-item]))]:hidden"
            >
              <DirectoryGroupHeader
                action={
                  !shared &&
                  available.length > 0 && (
                    <ComputerUpdatesDialog updates={available} />
                  )
                }
              >
                {t(($) => {
                  return shared
                    ? $.remoteDevices.sharedWithMe
                    : $.computers.mine;
                })}
              </DirectoryGroupHeader>
              {items.map((device) => {
                return (
                  <DeviceRow key={device.id} device={device} open={open} />
                );
              })}
            </SidebarList>
          )
        );
      })}
    </DirectoryScroll>
  );
}

function ArtifactRow({
  open,
  artifact,
  entry,
  time,
  selected,
}: {
  readonly artifact: ArtifactSummary;
  readonly entry: CatalogRow;
  readonly time: string;
  readonly selected: boolean;
  readonly open: (resource: DirectoryResource) => void;
}) {
  const covers = useLoadable(entry.batch.covers$);
  const cover =
    covers.state === "hasData" ? covers.data[artifact.id] : undefined;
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
          previewKind: artifactPreviewKind(artifact),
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
  const open = useSet(openDirectoryResource$);
  const { t } = useTranslation();
  const list = useLoadable(sidebarCatalog.list$);
  const [paging, more] = useLoadableSet(sidebarCatalog.loadMore$);
  const page = useViewSignal();
  const filter = useGet(directoryFilter$);
  const selected = useGet(panelSearchParams$).get("pnl_artifactId");
  const collapsed = useGet(panelCollapsed$);
  const calendar = useLastResolved(displayCalendarDayFormat$);
  const formatter = useGet(monthDayTimeFormat$);
  const clock = useGet(timeFormat$);
  if (list.state === "hasError") {
    return <DirectoryUnavailable />;
  }
  if (list.state === "loading" || !calendar) {
    return <DirectorySkeleton variant="artifacts" />;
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
        open={open}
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
          <SidebarList key={label}>
            {label && <DirectoryGroupHeader>{label}</DirectoryGroupHeader>}
            {rows}
          </SidebarList>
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

function AgentRows() {
  const { t } = useTranslation();
  const rows = useGet(sidebarAgents$);
  const pending = useGet(pendingAgentHosts$);
  const open = useSet(openCatalogSession$);
  const pair = useSet(pairCatalog$);
  const retry = useSet(retryCatalog$);
  const signal = useViewSignal();
  const params = useGet(panelSearchParams$);
  const collapsed = useGet(panelCollapsed$);
  const term = useGet(directorySearch$);
  if (!rows.length && !pending.length && !term) {
    return (
      <p
        role="status"
        className="px-3 py-6 text-center text-sm text-muted-foreground"
      >
        {t(($) => {
          return $.localAgent.empty;
        })}
      </p>
    );
  }
  return (
    <div className="ph-no-capture flex min-h-0 flex-1 flex-col">
      <DirectoryScroll>
        {rows.map((row) => {
          const details = [row.computer, row.folderLabel]
            .filter(Boolean)
            .join(" · ");
          return (
            <DirectoryRow
              key={row.key}
              icon={<AgentIcon agent={row.agent} />}
              title={row.name}
              description={details}
              subtitle={
                <span className="flex items-center gap-1.5">
                  {row.renewing ? (
                    t(($) => {
                      return $.localAgent.home.syncing;
                    })
                  ) : (
                    <Status session={row} />
                  )}
                  <span className="truncate">{details}</span>
                </span>
              }
              selected={
                !collapsed &&
                params.get("pnl_type") === "node" &&
                params.get("pnl_tool") === "agent" &&
                params.get("pnl_connectionId") === row.host &&
                params.get("pnl_agentRef") === row.instanceId
              }
              disabled={row.renewing}
              onClick={() => {
                open(row);
              }}
            />
          );
        })}
        {pending.map(({ id, name, reading }) => {
          const unpaired = reading === "unpaired";
          const verify = reading === "verify";
          return (
            <Button
              key={id}
              variant="quiet"
              size="sm"
              className="w-full justify-start font-normal"
              disabled={reading === "subscribing"}
              onClick={() => {
                if (unpaired) {
                  detach(pair(id, signal), Reason.DomCallback);
                } else {
                  detach(retry(id, verify, signal), Reason.DomCallback);
                }
              }}
            >
              {unpaired ? <Link2 /> : <RotateCw />}
              <span className="truncate">{name}</span>{" "}
              <span className="ml-auto text-xs text-muted-foreground">
                {t(($) => {
                  if (unpaired) {
                    return $.localAgent.home.pair;
                  }
                  if (verify) {
                    return $.localAgent.home.verify;
                  }
                  return reading === "subscribing"
                    ? $.localAgent.home.syncing
                    : $.localAgent.home.retry;
                })}
              </span>
            </Button>
          );
        })}
      </DirectoryScroll>
      <AgentPairingDialog />
    </div>
  );
}

export function WorkspaceDirectory({
  section,
}: {
  readonly section: Exclude<SidebarSection, "chats">;
}) {
  const session = useGet(authenticatedSessionKey$);
  if (section === "agents") {
    return <AgentRows key={session} />;
  }
  if (section === "connectors") {
    return <ConnectorRows />;
  }
  if (section === "devices") {
    return (
      <>
        <DeviceRows key={session} />
        <div className={cn(SIDEBAR_INSET_CLASS, "flex justify-end py-2")}>
          <RemoteGuideButton variant="neutral" />
        </div>
        <RemoteAccessDialogs directoryFocusId="workspace-directory-search" />
        <AgentPairingDialog />
      </>
    );
  }
  return (
    <>
      <ArtifactRows key={session} />
      <ArtifactDeleteDialog origin="workspace" />
    </>
  );
}
