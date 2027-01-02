import { Separator } from "@base-ui/react/separator";
import { AgentNoResults, AgentShortcuts } from "./agent-launcher.tsx";
import {
  agentSearch$,
  pendingAgentHosts$,
  searchAgents$,
  sidebarAgentSessions$,
  sidebarAgentsEmpty$,
  verifyCatalog$,
} from "../../signals/agent-catalog.ts";
import type { AgentSessionSignals } from "../../signals/agent-device.ts";
import { AgentIcon } from "./remote-agent.tsx";
import { useAgentStatusLabel } from "./agent-status.tsx";
import { AgentRowMenu } from "./agent-session-menu.tsx";
import { SearchField, SidebarSearchShortcut } from "./search-field.tsx";
import { SidebarList } from "./sidebar-list.tsx";
import {
  SIDEBAR_INSET_CLASS,
  SIDEBAR_ICON_SLOT_CLASS,
  SIDEBAR_LINE_CLASS,
  SIDEBAR_SEARCH_CLASS,
} from "./sidebar-surface.ts";
import { shouldHandleShortcutPress } from "../../signals/okou-page/nav.ts";
import { shortcuts$ } from "../../signals/okou-page/settings/user-preferences.ts";
import {
  SIDEBAR_AGENT_LIST_PADDING,
  SIDEBAR_AGENT_ROW_HEIGHT,
  keySidebarAgentsRows$,
  resetSidebarAgentsRows$,
  resizeSidebarAgents$,
  setSidebarAgentSearchFocused$,
  sidebarAgentSearchFocused$,
  sidebarAgentsMaxRows$,
  sidebarAgentsRows$,
  sidebarAgentsSplitRef$,
} from "../../signals/okou-page/sidebar-agents-split.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { PageScrollArea } from "../components/page-scroll-area.tsx";
import { RemoteGuideButton } from "./remote-guide-button.tsx";
import type { ReactNode } from "react";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useLoadable,
  useLoadableState,
  useSet,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Button, cn, Skeleton } from "@okouai/ui";
import { ApiError } from "../../lib/api-error.ts";
import type { RemoteDeviceRow } from "@okouai/api-contracts/contracts/remote-device-sync";
import {
  CircleAlert,
  Laptop,
  Loader2,
  LockKeyholeOpen,
  ShieldCheck,
  Smartphone,
  Star,
} from "lucide-react";
import { ComputerPresenceBadge } from "./computer-identity.tsx";
import { controlPolicy } from "../../signals/remote-devices.ts";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import {
  computerUpdates$,
  type ComputerUpdate,
} from "../../signals/computer-updates.ts";
import { ComputerUpdatesDialog } from "./computer-updates-dialog.tsx";
import { WorkspaceConnectorPicker } from "./workspace-connector-picker.tsx";
import {
  BuiltinConnectorRow,
  CustomConnectorRow,
} from "./workspace-connector-actions.tsx";
import {
  DirectoryGroupHeader,
  DirectoryLineRow,
  DirectoryRow,
  DirectoryRowSkeleton,
  DirectorySkeleton,
  RowDetail,
} from "./workspace-directory-row.tsx";
import {
  ArtifactCatalogRowActions,
  useArtifactFavorited,
} from "../artifacts-page/artifact-catalog-row-actions.tsx";
import type { CatalogRow } from "../../signals/artifacts-page/create-artifact-catalog-signals.ts";
import type { ArtifactSummary } from "@okouai/api-contracts/contracts/artifact-catalog";
import { ArtifactDeleteDialog } from "./artifact-deletion.tsx";
import { useTranslation } from "react-i18next";
import type { RemoteDirectoryDevice } from "@okouai/api-contracts/contracts/remote-devices";
import { now } from "../../lib/time.ts";
import { panelCollapsed$ } from "../../signals/chat-page/panel-location.ts";
import { panelSearchParams$ } from "../../signals/route.ts";
import {
  ownedComputerRows$,
  ownedLiveById$,
  sharedDevices$,
} from "../../signals/remote-device-directory.ts";
import {
  displayCalendarDayFormat$,
  monthDayFormat$,
  monthDayTimeFormat$,
  timeFormat$,
} from "../../signals/locale-formatters.ts";
import {
  savedBuiltinSlugs$,
  savedCustomIds$,
} from "../../signals/okou-page/connector-overview.ts";
import { matchesConnectorSearch } from "../../signals/okou-page/settings/connectors.ts";
import {
  deviceSidebarPresence,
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
  useDeviceOnline,
  pendingOwnedDevice,
  sharingIconForScope,
  sharingScopeLabel,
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

type LoadableValue<T> =
  | { readonly state: "loading" }
  | { readonly state: "hasError"; readonly error: unknown }
  | { readonly state: "hasData"; readonly data: T };

function resolveBuiltinSection<
  T extends {
    readonly slug: string;
    readonly label: string;
    readonly description: string;
    readonly category: string;
    readonly tags: readonly string[];
  },
>(args: {
  readonly enabled: boolean;
  readonly catalog: LoadableValue<readonly T[]>;
  readonly builtinSlugs: LoadableValue<ReadonlySet<string>>;
  readonly category: string | null;
  readonly search: string;
}) {
  if (!args.enabled) {
    return { loading: false, hasError: false, items: [] as readonly T[] };
  }
  const loading =
    args.catalog.state === "loading" || args.builtinSlugs.state === "loading";
  const hasError =
    args.catalog.state === "hasError" || args.builtinSlugs.state === "hasError";
  if (
    args.catalog.state !== "hasData" ||
    args.builtinSlugs.state !== "hasData"
  ) {
    return { loading, hasError, items: [] as readonly T[] };
  }
  const slugs = args.builtinSlugs.data;
  const items = args.catalog.data.filter((item) => {
    return (
      slugs.has(item.slug) &&
      (!args.category || item.category === args.category) &&
      matchesConnectorSearch(args.search, item)
    );
  });
  return { loading, hasError, items };
}

function resolveCustomSection<
  T extends { readonly id: string; readonly displayName: string },
>(args: {
  readonly enabled: boolean;
  readonly filter: string;
  readonly custom: LoadableValue<readonly T[]>;
  readonly customIds: LoadableValue<readonly string[]>;
  readonly search: string;
}) {
  if (!args.enabled) {
    return {
      loading: false,
      hasError: false,
      items: [] as readonly T[],
      savedIds: null as ReadonlySet<string> | null,
    };
  }
  const savedIds =
    args.customIds.state === "hasData" ? new Set(args.customIds.data) : null;
  const loading =
    args.custom.state === "loading" ||
    (args.filter === "connected" && args.customIds.state === "loading");
  const hasError =
    args.custom.state === "hasError" || args.customIds.state === "hasError";
  if (args.custom.state !== "hasData") {
    return { loading, hasError, items: [] as readonly T[], savedIds };
  }
  const items = args.custom.data.filter((item) => {
    return (
      (args.filter !== "connected" || savedIds?.has(item.id)) &&
      item.displayName.toLowerCase().includes(args.search)
    );
  });
  return { loading, hasError, items, savedIds };
}

function ConnectorRows() {
  const { t } = useTranslation();
  const custom = useLastLoadable(sidebarCustomConnectors$);
  const catalog = useLastLoadable(sidebarConnectorList$);
  const builtinSlugs = useLastLoadable(savedBuiltinSlugs$);
  const customIds = useLastLoadable(savedCustomIds$);
  const category = useGet(directoryCategory$);
  const search = useGet(directorySearch$).trim().toLowerCase();
  const filter = useGet(directoryFilter$);
  const showBuiltins = filter !== "custom";
  const showCustoms = filter !== "attention" && !category;
  const builtins = resolveBuiltinSection({
    enabled: showBuiltins,
    catalog,
    builtinSlugs,
    category,
    search,
  });
  const customs = resolveCustomSection({
    enabled: showCustoms,
    filter,
    custom,
    customIds,
    search,
  });
  const stillLoading = builtins.loading || customs.loading;
  if (
    stillLoading &&
    (!showBuiltins || builtins.loading) &&
    (!showCustoms || customs.loading)
  ) {
    return <DirectorySkeleton variant="connectors" />;
  }
  const hasError = builtins.hasError || customs.hasError;
  return (
    <DirectoryScroll>
      {hasError && <DirectoryUnavailable />}
      {builtins.loading && <DirectorySkeleton variant="connectors" />}
      {builtins.items.length > 0 && (
        <DirectoryGroupHeader>
          {t(($) => {
            return filter === "attention"
              ? $.appShell.sidebar.workspace.attention
              : $.connectors.accounts.connected;
          })}{" "}
          {builtins.items.length}
        </DirectoryGroupHeader>
      )}
      {builtins.items.map((item) => {
        return <BuiltinConnectorRow key={item.slug} connector={item} />;
      })}
      {customs.loading && <DirectorySkeleton variant="connectors" />}
      {customs.items.length > 0 && (
        <DirectoryGroupHeader>
          {t(($) => {
            return $.connectors.catalog.directory.custom;
          })}{" "}
          {customs.items.length}
        </DirectoryGroupHeader>
      )}
      {customs.items.map((item) => {
        return (
          <CustomConnectorRow
            key={item.id}
            connector={item}
            saved={customs.savedIds?.has(item.id)}
          />
        );
      })}
      {!stillLoading &&
        (search || (!customs.items.length && !builtins.items.length)) && (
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
  const clock = useGet(timeFormat$);
  const dayAndClock = useGet(monthDayTimeFormat$);
  if (!row.allowed) {
    return;
  }
  const until = device.services
    ? controlPolicy(device.services, row.time)?.expiresAt
    : device.accessExpiresAt;
  const permission = t(($) => {
    return $.remoteDevices.agentAccess;
  });
  if (!until) {
    const label = t(($) => {
      return $.remoteDevices.alwaysAllowed;
    });
    return { label, full: permission + " · " + label };
  }
  const end = new Date(until);
  const endsToday = end.toDateString() === new Date(row.time).toDateString();
  return {
    label: t(
      ($) => {
        return $.remoteDevices.accessUntil;
      },
      { time: (endsToday ? clock : dayAndClock).format(end) },
    ),
    full: permission + " · " + remoteDeviceAccessUntilText(until),
  };
}

/** What a device row says under the name, and in full on its card. */
function useDeviceDetail(
  device: RemoteDirectoryDevice,
  row: ReturnType<typeof useDeviceRow>,
  presence: string | undefined,
) {
  const grant = useDeviceGrant(device, row);
  const scope = device.sharedWithMe ? undefined : device.sharing?.scope;
  const ScopeIcon =
    scope && scope !== "private" ? sharingIconForScope(scope) : undefined;
  return {
    description:
      [presence, grant?.full].filter(Boolean).join(" · ") || undefined,
    detail: (presence || grant) && (
      <span className="flex items-center gap-1">
        {presence && <span className="shrink-0">{presence}</span>}
        {presence && grant && <span aria-hidden>·</span>}
        {grant && (
          <>
            <LockKeyholeOpen className="size-3! shrink-0" aria-hidden />
            <span className="min-w-0 truncate">{grant.label}</span>
          </>
        )}
      </span>
    ),
    // Only me is the default and goes without saying.
    detailEnd: ScopeIcon && <ScopeIcon className="size-3.5!" aria-hidden />,
    details: (
      <>
        {presence && <RowDetail>{presence}</RowDetail>}
        {grant && (
          <RowDetail>
            <LockKeyholeOpen aria-hidden />
            {grant.full}
          </RowDetail>
        )}
        {ScopeIcon && scope && (
          <RowDetail>
            <ScopeIcon aria-hidden />
            {sharingScopeLabel(scope)}
          </RowDetail>
        )}
      </>
    ),
    // The icon has no words of its own.
    hasMore: Boolean(ScopeIcon),
  };
}

export function useOpenDevice() {
  const signal = useViewSignal();
  const open = useSet(openDirectoryResource$);
  return (resource: DirectoryResource) => {
    detach(open(resource, signal), Reason.DomCallback);
  };
}

function useOwnedPresenceText(
  paired: RemoteDirectoryDevice["connections"][number] | undefined,
  online: boolean,
  offline: boolean,
) {
  const { t } = useTranslation();
  if (!online && !offline) {
    return undefined;
  }
  return t(($) => {
    if (!paired) {
      return $.appShell.sidebar.workspace.unpaired;
    }
    return online ? $.remoteDevices.online : $.remoteDevices.offline;
  });
}

function matchesOwnedFilter(
  filter: string,
  live: RemoteDirectoryDevice | undefined,
  online: boolean,
  offline: boolean,
) {
  if (filter === "online") {
    return online;
  }
  if (filter === "offline") {
    return offline;
  }
  if (filter === "unpaired") {
    return Boolean(live && live.connections.length === 0);
  }
  return true;
}

function OwnedDeviceRow({
  entry,
  live,
  onlineMap,
  open,
}: {
  readonly entry: RemoteDeviceRow;
  readonly live: RemoteDirectoryDevice | undefined;
  readonly onlineMap: ReadonlyMap<string, boolean | null>;
  readonly open: (resource: DirectoryResource) => void;
}) {
  const filter = useGet(directoryFilter$);
  const device = live ?? pendingOwnedDevice(entry);
  const paired = live?.connections[0];
  const status = useDeviceOnline(paired, onlineMap);
  const params = useGet(panelSearchParams$);
  const collapsed = useGet(panelCollapsed$);
  const row = useDeviceRow(device, now());
  const online = status === true;
  const offline = Boolean(live) && (!paired || status === false);
  const presence = useOwnedPresenceText(paired, online, offline);
  const { detail, ...summary } = useDeviceDetail(device, row, presence);
  if (!matchesOwnedFilter(filter, live, online, offline)) {
    return null;
  }
  const Icon =
    (paired?.kind ?? entry.hostKind) === "android" ? Smartphone : Laptop;
  return (
    <DirectoryRow
      {...summary}
      id={`remote-device-${entry.id}`}
      icon={<Icon className="text-nav-copy" aria-hidden />}
      badge={
        live && status !== null && <ComputerPresenceBadge online={online} />
      }
      title={entry.displayName}
      // Presence arrives after the name. Hold its line, so the name stays put.
      detail={detail ?? ""}
      actions={
        live && <DeviceOptions device={live} row={row} surface="sidebar" />
      }
      selected={
        !collapsed &&
        params.get("pnl_type") === "node" &&
        params.get("pnl_deviceId") === entry.id
      }
      onClick={() => {
        open({
          type: "node",
          deviceId: entry.id,
        });
      }}
    />
  );
}

function SharedDeviceRow({
  device,
  open,
}: {
  readonly device: RemoteDirectoryDevice;
  readonly open: (resource: DirectoryResource) => void;
}) {
  const { t } = useTranslation();
  const filter = useGet(directoryFilter$);
  const paired = device.connections[0];
  const params = useGet(panelSearchParams$);
  const collapsed = useGet(panelCollapsed$);
  const row = useDeviceRow(device, now());
  const summary = useDeviceDetail(
    device,
    row,
    paired
      ? undefined
      : t(($) => {
          return $.appShell.sidebar.workspace.unpaired;
        }),
  );
  if (filter === "unpaired" && device.connections.length > 0) {
    return null;
  }
  const Icon = paired?.kind === "android" ? Smartphone : Laptop;
  return (
    <DirectoryRow
      {...summary}
      id={`remote-device-${device.id}`}
      icon={<Icon className="text-nav-copy" aria-hidden />}
      title={device.displayName}
      actions={<DeviceOptions device={device} row={row} surface="sidebar" />}
      selected={
        !collapsed &&
        params.get("pnl_type") === "node" &&
        params.get("pnl_deviceId") === device.id &&
        !(
          params.get("pnl_tool") === "agent" &&
          Boolean(params.get("pnl_agentSession"))
        )
      }
      onClick={() => {
        open({
          type: "node",
          deviceId: device.id,
        });
      }}
    />
  );
}

function SharedDevicesSection({
  term,
  open,
}: {
  readonly term: string;
  readonly open: (resource: DirectoryResource) => void;
}) {
  const filter = useGet(directoryFilter$);
  const { t } = useTranslation();
  const status = useLoadableState(sharedDevices$);
  const devices = useLastResolved(sharedDevices$);
  if (filter !== "all" && filter !== "shared" && filter !== "unpaired") {
    return null;
  }
  if (status === "loading" && !devices) {
    return (
      <div
        role="status"
        aria-label={t(($) => {
          return $.settings.shared.loading;
        })}
        aria-busy="true"
      >
        <SidebarList aria-hidden="true">
          <div className="flex h-8 items-center px-2">
            <Skeleton className="h-2.5 w-20" />
          </div>
          {["w-1/2", "w-2/3"].map((width) => {
            return <DirectoryRowSkeleton key={width} width={width} />;
          })}
        </SidebarList>
      </div>
    );
  }
  if (status === "hasError" && !devices) {
    return filter === "shared" ? <DirectoryUnavailable /> : null;
  }
  const items = (devices ?? []).filter((item) => {
    if (filter === "unpaired" && item.connections.length > 0) {
      return false;
    }
    return matchesRemoteDevice(item, term);
  });
  if (!items.length) {
    return null;
  }
  return (
    <SidebarList className="[&:not(:has([data-directory-item]))]:hidden">
      <DirectoryGroupHeader>
        {t(($) => {
          return $.remoteDevices.sharedWithMe;
        })}
      </DirectoryGroupHeader>
      {items.map((device) => {
        return <SharedDeviceRow key={device.id} device={device} open={open} />;
      })}
    </SidebarList>
  );
}

function filterOwnedRows(
  rows: readonly RemoteDeviceRow[],
  options: {
    readonly filter: string;
    readonly term: string;
    readonly ownedLive: ReadonlyMap<string, RemoteDirectoryDevice> | undefined;
    readonly updates:
      ReadonlyMap<string, { readonly online: boolean | null }> | undefined;
  },
) {
  const { filter, term, ownedLive, updates } = options;
  return rows.filter((row) => {
    if (ownedLive && !ownedLive.has(row.id)) {
      return false;
    }
    if (filter === "updates" && !updates?.has(row.id)) {
      return false;
    }
    const live = ownedLive?.get(row.id);
    if (!live) {
      return row.displayName.toLocaleLowerCase().includes(term);
    }
    if (filter === "unpaired" && live.connections.length > 0) {
      return false;
    }
    return matchesRemoteDevice(live, term);
  });
}

function OwnedDevicesSection({
  term,
  open,
  updates,
}: {
  readonly term: string;
  readonly open: (resource: DirectoryResource) => void;
  readonly updates: ReadonlyMap<string, ComputerUpdate> | undefined;
}) {
  const filter = useGet(directoryFilter$);
  const { t } = useTranslation();
  const savedRows = useGet(ownedComputerRows$);
  const ownedLoad = useLastLoadable(ownedLiveById$);
  const ownedLive = useLastResolved(ownedLiveById$);
  const onlineMap = useGet(deviceSidebarPresence.onlineMap$);
  if (filter === "shared") {
    return null;
  }
  const ownedAuthError =
    ownedLoad.state === "hasError" &&
    ownedLoad.error instanceof ApiError &&
    ownedLoad.error.status >= 400 &&
    ownedLoad.error.status < 500;
  if (ownedLoad.state === "loading" && !ownedLive && !savedRows.length) {
    return <DirectorySkeleton variant="devices" />;
  }
  if (ownedLoad.state === "hasError" && (ownedAuthError || !savedRows.length)) {
    return <DirectoryUnavailable />;
  }
  const ownedItems = filterOwnedRows(savedRows, {
    filter,
    term,
    ownedLive,
    updates,
  });
  if (!ownedItems.length) {
    return null;
  }
  const availableUpdates = ownedItems.flatMap(({ id }) => {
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
    <SidebarList className="[&:not(:has([data-directory-item]))]:hidden">
      <DirectoryGroupHeader
        action={
          availableUpdates.length > 0 && (
            <ComputerUpdatesDialog updates={availableUpdates} />
          )
        }
      >
        {t(($) => {
          return $.computers.mine;
        })}
      </DirectoryGroupHeader>
      {ownedItems.map((entry) => {
        return (
          <OwnedDeviceRow
            key={entry.id}
            entry={entry}
            live={ownedLive?.get(entry.id)}
            onlineMap={onlineMap}
            open={open}
          />
        );
      })}
      {ownedLoad.state === "hasError" && !ownedAuthError && (
        <DirectoryUnavailable />
      )}
    </SidebarList>
  );
}

function DeviceRows() {
  const open = useOpenDevice();
  const filter = useGet(directoryFilter$);
  const updateList = useLastLoadable(computerUpdates$);
  const term = useGet(directorySearch$).trim().toLocaleLowerCase();

  if (filter === "updates" && updateList.state !== "hasData") {
    return updateList.state === "hasError" ? (
      <DirectoryUnavailable />
    ) : (
      <DirectorySkeleton variant="devices" />
    );
  }
  const updates = updateList.state === "hasData" ? updateList.data : undefined;
  return (
    <DirectoryScroll>
      <OwnedDevicesSection term={term} open={open} updates={updates} />
      <SharedDevicesSection term={term} open={open} />
    </DirectoryScroll>
  );
}

function ArtifactRow({
  open,
  artifact,
  entry,
  time,
  fullTime,
  selected,
}: {
  readonly artifact: ArtifactSummary;
  readonly entry: CatalogRow;
  /** Leaves out what the row's group already says. */
  readonly time: string;
  readonly fullTime: string;
  readonly selected: boolean;
  readonly open: (resource: DirectoryResource) => void;
}) {
  const covers = useLoadable(entry.covers$);
  const cover =
    covers.state === "hasData" ? covers.data[artifact.id] : undefined;
  const kind = artifactGalleryKind(artifact);
  const label = useArtifactKindLabel(kind);
  const star = useArtifactFavorited(entry) && (
    <Star className="size-3! shrink-0 fill-current" aria-hidden />
  );
  return (
    <DirectoryRow
      artifact
      file={artifact.kind === "file"}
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
      description={label + " · " + fullTime}
      detail={
        <span className="flex items-center gap-1">
          {star}
          <span className="min-w-0 truncate">
            {label} · {time}
          </span>
        </span>
      }
      details={
        <RowDetail>
          {star}
          {label} · {fullTime}
        </RowDetail>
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
  const dayOnly = useGet(monthDayFormat$);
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
        open={(resource) => {
          detach(open(resource, page), Reason.DomCallback);
        }}
        key={artifact.id}
        entry={entry}
        artifact={artifact}
        selected={!collapsed && artifact.id === selected}
        time={(period === "earlier" ? dayOnly : clock).format(date)}
        fullTime={formatter.format(date)}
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

function AgentRow({ session }: { readonly session: AgentSessionSignals }) {
  const row = useGet(session.row$);
  const selected = useGet(session.selected$);
  const open = useSet(session.open$);
  const statusLabel = useAgentStatusLabel();
  const details = [statusLabel(row.state), row.computer, row.folderLabel]
    .filter(Boolean)
    .join(" · ");
  return (
    <DirectoryLineRow
      icon={<AgentIcon agent={row.agent} />}
      title={row.name}
      description={details}
      actions={<AgentRowMenu session={session} />}
      selected={selected}
      onClick={open}
    />
  );
}

/** One line, so an unused list does not push the devices down. */
function AgentsEmptyLine({ searching }: { readonly searching: boolean }) {
  const { t } = useTranslation();
  return (
    <div
      className={cn(SIDEBAR_INSET_CLASS, "flex min-h-0 flex-1 items-center")}
    >
      <p role="status" className="truncate px-2 text-xs text-nav-copy-muted">
        {t(($) => {
          return searching
            ? $.localAgent.home.noResults
            : $.localAgent.home.empty;
        })}
      </p>
    </div>
  );
}

function AgentRows({ empty }: { readonly empty: boolean }) {
  const { t } = useTranslation();
  const sessions = useGet(sidebarAgentSessions$);
  const pending = useGet(pendingAgentHosts$);
  const searching = useGet(agentSearch$).trim() !== "";
  const verify = useSet(verifyCatalog$);
  const signal = useViewSignal();
  if (!sessions.length && !pending.length) {
    if (empty) {
      return <AgentsEmptyLine searching={searching} />;
    }
    return searching ? <AgentNoResults /> : null;
  }
  return (
    <div className="flex min-h-0 flex-1 flex-col">
      <DirectoryScroll>
        {sessions.map((session) => {
          return <AgentRow key={session.key} session={session} />;
        })}
        {pending.map(({ id, name, reading }) => {
          if (reading === "verify") {
            return (
              <Button
                key={id}
                variant="quiet"
                size="sm"
                className="w-full justify-start gap-0 pl-0 pr-2 font-normal"
                onClick={() => {
                  detach(verify(id, signal), Reason.DomCallback);
                }}
              >
                <span className={SIDEBAR_ICON_SLOT_CLASS}>
                  <ShieldCheck aria-hidden />
                </span>
                <span className="truncate">{name}</span>
                <span className="ml-auto pl-2 text-xs">
                  {t(($) => {
                    return $.localAgent.home.verify;
                  })}
                </span>
              </Button>
            );
          }
          const syncing = reading === "subscribing";
          return (
            <p
              key={id}
              role="status"
              aria-busy={syncing}
              className={cn(
                SIDEBAR_LINE_CLASS,
                "flex shrink-0 pr-2 text-sm text-nav-copy-muted pointer-coarse:h-11",
              )}
            >
              <span className={SIDEBAR_ICON_SLOT_CLASS}>
                {syncing ? (
                  <Loader2
                    size={16}
                    className="motion-safe:animate-spin"
                    aria-hidden
                  />
                ) : (
                  <CircleAlert size={16} aria-hidden />
                )}
              </span>
              <span className="truncate">{name}</span>
              <span className={syncing ? "sr-only" : "ml-auto pl-2 text-xs"}>
                {t(($) => {
                  return syncing
                    ? $.localAgent.home.syncing
                    : reading === "offline"
                      ? $.localAgent.home.offline
                      : $.localAgent.home.failed;
                })}
              </span>
            </p>
          );
        })}
      </DirectoryScroll>
    </div>
  );
}

function AgentsSearchBar() {
  const { t } = useTranslation();
  const shortcuts = useGet(shortcuts$);
  const search = useGet(agentSearch$);
  const update = useSet(searchAgents$);
  const focused = useGet(sidebarAgentSearchFocused$);
  const setFocused = useSet(setSidebarAgentSearchFocused$);
  const shortcut = shortcuts.searchSidebar;
  const shortcutActive = !focused;
  return (
    <div
      className={cn(
        SIDEBAR_INSET_CLASS,
        "shrink-0 pb-2 md:border-b md:border-divider md:pt-2",
      )}
    >
      <div className="@container flex items-center gap-1">
        <div className="@container/search min-w-0 flex-1">
          <div className="relative">
            <SearchField
              id="workspace-agent-search"
              iconSlotClassName={SIDEBAR_ICON_SLOT_CLASS}
              type="search"
              label={t(($) => {
                return $.appShell.sidebar.workspace.searchAgents;
              })}
              value={search}
              onChange={update}
              inputProps={{
                autoComplete: "off",
                "aria-keyshortcuts": shortcutActive
                  ? shortcut.ariaKeyShortcuts
                  : undefined,
                className: cn(
                  SIDEBAR_SEARCH_CLASS,
                  "focus:bg-input focus:inset-ring focus:inset-ring-primary",
                ),
                onFocus: () => {
                  setFocused(true);
                },
                onBlur: () => {
                  setFocused(false);
                },
                onKeyDown: (event) => {
                  if (
                    event.key === "Enter" &&
                    shouldHandleShortcutPress(event.nativeEvent)
                  ) {
                    event.currentTarget
                      .closest("[data-sidebar-agents]")
                      ?.querySelector<HTMLButtonElement>(
                        "[data-directory-item]",
                      )
                      ?.click();
                  }
                },
              }}
            />
            {shortcutActive && !search && (
              <SidebarSearchShortcut binding={shortcut.binding} />
            )}
          </div>
        </div>
        <div className="flex shrink-0 items-center">
          <AgentShortcuts />
        </div>
      </div>
    </div>
  );
}

function AgentsDivider({
  rows,
  maxRows,
}: {
  readonly rows: number;
  readonly maxRows: number;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const resize = useSet(resizeSidebarAgents$);
  const reset = useSet(resetSidebarAgentsRows$);
  const onKey = useSet(keySidebarAgentsRows$);
  return (
    <Separator
      data-slot="resizable-handle"
      orientation="horizontal"
      tabIndex={0}
      aria-label={t(($) => {
        return $.appShell.sidebar.resizeAgents;
      })}
      aria-valuemin={0}
      aria-valuemax={maxRows}
      aria-valuenow={rows}
      className="relative z-10 h-px w-full shrink-0 cursor-row-resize touch-none bg-divider after:absolute after:inset-x-0 after:top-1/2 after:h-3 after:-translate-y-1/2 focus-visible:ring-1 focus-visible:ring-ring focus-visible:outline-hidden mac-window:after:[app-region:no-drag]"
      onDoubleClick={() => {
        reset();
      }}
      onKeyDown={(event) => {
        if (onKey(event.key)) {
          event.preventDefault();
        }
      }}
      onPointerDown={(event) => {
        if (event.button === 0) {
          event.preventDefault();
          resize(
            event.currentTarget,
            {
              pointerId: event.pointerId,
              startY: event.clientY,
            },
            pageSignal,
          );
        }
      }}
    />
  );
}

function DevicesAndAgentsDirectory({
  session,
  devicesHeader,
  devicesFilter,
}: {
  readonly session: string | null;
  readonly devicesHeader?: ReactNode;
  readonly devicesFilter?: ReactNode;
}) {
  const { t } = useTranslation();
  const splitRef = useSet(sidebarAgentsSplitRef$);
  const rows = useGet(sidebarAgentsRows$);
  const maxRows = useGet(sidebarAgentsMaxRows$);
  const empty = useGet(sidebarAgentsEmpty$);
  const pending = useGet(pendingAgentHosts$).length;
  // Without sessions the list only fits what it says: a line for each computer
  // that is still syncing, or a single line.
  const lines = empty ? Math.min(Math.max(pending, 1), rows) : rows;
  return (
    <div ref={splitRef} className="flex min-h-0 flex-1 flex-col">
      <section
        data-sidebar-agents=""
        aria-label={t(($) => {
          return $.localAgent.home.title;
        })}
        className="ph-no-capture flex shrink-0 flex-col"
      >
        <AgentsSearchBar />
        {lines > 0 && (
          <div
            data-sidebar-agents-list=""
            className="flex shrink-0 flex-col overflow-hidden"
            style={{
              height: `${lines * SIDEBAR_AGENT_ROW_HEIGHT + SIDEBAR_AGENT_LIST_PADDING}px`,
            }}
          >
            <AgentRows empty={empty} />
          </div>
        )}
      </section>
      {empty ? (
        <div className="h-px shrink-0 bg-divider" />
      ) : (
        <AgentsDivider rows={rows} maxRows={maxRows} />
      )}
      <section
        data-sidebar-devices=""
        aria-label={t(($) => {
          return $.agentContext.activity.computers;
        })}
        className="flex min-h-0 flex-1 flex-col"
      >
        {devicesHeader}
        {devicesFilter}
        <DeviceRows key={session} />
        <div className={cn(SIDEBAR_INSET_CLASS, "flex justify-end py-2")}>
          <RemoteGuideButton />
        </div>
        <RemoteAccessDialogs directoryFocusId="workspace-directory-search" />
      </section>
    </div>
  );
}

export function WorkspaceDirectory({
  section,
  devicesHeader,
  devicesFilter,
}: {
  readonly section: Exclude<SidebarSection, "chats">;
  readonly devicesHeader?: ReactNode;
  readonly devicesFilter?: ReactNode;
}) {
  const session = useGet(authenticatedSessionKey$);
  if (section === "connectors") {
    return <ConnectorRows />;
  }
  if (section === "devices") {
    return (
      <DevicesAndAgentsDirectory
        session={session}
        devicesHeader={devicesHeader}
        devicesFilter={devicesFilter}
      />
    );
  }
  return (
    <>
      <ArtifactRows key={session} />
      <ArtifactDeleteDialog origin="workspace" />
    </>
  );
}
