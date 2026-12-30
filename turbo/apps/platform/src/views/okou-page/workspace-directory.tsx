import type { ReactNode } from "react";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Button, cn, Skeleton } from "@okouai/ui";
import { PageScrollArea } from "../components/page-scroll-area.tsx";
import { ArtifactCatalogRowActions } from "../artifacts-page/artifact-catalog-row-actions.tsx";
import { ArtifactDeleteDialog } from "./artifact-deletion.tsx";
import { ArtifactFavoriteButton } from "./artifact-favorite-menu-item.tsx";
import { RemoteSharingDialog } from "./remote-sharing.tsx";
import { AgentPairingDialog } from "./agent-session-pairing.tsx";
import { Monitor, Plus } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { RemoteDirectoryDevice } from "@okouai/api-contracts/contracts/remote-devices";
import { now } from "../../lib/time.ts";
import { panelCollapsed$ } from "../../signals/chat-page/panel-location.ts";
import { panelSearchParams$ } from "../../signals/route.ts";
import { computerCatalog$ } from "../../signals/remote-device-directory.ts";
import {
  displayCalendarDayFormat$,
  displayMediumDateFormat$,
} from "../../signals/locale-formatters.ts";
import { connectedConnectorTargetKeys$ } from "../../signals/okou-page/connector-accounts.ts";
import { matchesConnectorSearch } from "../../signals/okou-page/settings/connectors.ts";
import {
  directoryFilter$,
  directoryCategory$,
  directorySearch$,
  showMoreConnectors$,
  openDirectoryResource$,
  sidebarCatalog,
  sidebarConnectorList$,
  sidebarCustomConnectors$,
  connectorLimit$,
  createSidebarConnector$,
} from "../../signals/okou-page/workspace-directory.ts";
import type { SidebarSection } from "../../signals/okou-page/workspace-sidebar-mode.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { calendarDay } from "../artifacts-page/calendar-day.ts";
import {
  artifactGalleryKind,
  artifactKindIcon,
} from "../artifacts-page/artifact-catalog-cover.tsx";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import { CustomConnectorIcon } from "./components/settings/custom-connector-icon.tsx";
import {
  DeviceActions,
  RemoteAccessDialogs,
  DeviceMenu,
  matchesRemoteDevice,
  useDeviceHost,
} from "./remote-device-directory.tsx";

function DirectoryRow({
  id,
  icon,
  title,
  subtitle,
  selected,
  onClick,
  connected,
}: {
  readonly id?: string;
  readonly icon: ReactNode;
  readonly title: string;
  readonly subtitle: string;
  readonly selected: boolean;
  readonly onClick: () => void;
  readonly connected?: boolean;
}) {
  return (
    <Button
      type="button"
      id={id}
      data-directory-item=""
      variant="quiet"
      aria-label={title}
      aria-current={selected ? "true" : undefined}
      className={cn(
        "h-auto w-full min-w-0 justify-start gap-2.5 rounded-lg px-2 py-2 text-left font-normal",
        selected && "bg-state-selected",
      )}
      onClick={onClick}
    >
      <span className="relative flex size-8 shrink-0 items-center justify-center rounded-lg bg-background text-muted-foreground">
        {icon}
        {connected !== undefined && (
          <span
            aria-hidden
            className={cn(
              "absolute -right-0.5 -bottom-0.5 size-2.5 rounded-full border-2 border-background",
              connected ? "bg-emerald-500" : "bg-muted-foreground/60",
            )}
          />
        )}
      </span>
      <span className="min-w-0 flex-1">
        <span className="block truncate text-sm text-foreground">{title}</span>
        <span className="block truncate text-xs text-muted-foreground">
          {subtitle}
        </span>
      </span>
    </Button>
  );
}

function DirectoryScroll({ children }: { readonly children: ReactNode }) {
  const { t } = useTranslation();
  return (
    <PageScrollArea className="overscroll-contain px-2 pb-2">
      <div className="flex min-w-0 flex-col [&>button]:shrink-0">
        {children}
        <p
          role="status"
          className="hidden px-3 py-6 text-center text-sm text-muted-foreground only:block"
        >
          {t(($) => {
            return $.sidebar.noResults;
          })}
        </p>
      </div>
    </PageScrollArea>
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

function MoreConnectors() {
  const { t } = useTranslation();
  const more = useSet(showMoreConnectors$);
  return (
    <Button
      size="sm"
      variant="quiet"
      onClick={() => {
        more();
      }}
    >
      {t(($) => {
        return $.connectors.accounts.loadMore;
      })}
    </Button>
  );
}

function SavedConnectorHeading() {
  const { t } = useTranslation();
  const filter = useGet(directoryFilter$);
  return (
    <GroupLabel>
      {filter === "attention"
        ? t(($) => {
            return $.appShell.sidebar.workspace.attention;
          })
        : t(($) => {
            return $.connectors.accounts.connected;
          })}
    </GroupLabel>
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
  const limit = useGet(connectorLimit$);
  const category = useGet(directoryCategory$);
  if (
    catalog.state === "loading" ||
    accounts.state === "loading" ||
    custom.state === "loading"
  ) {
    return <DirectoryStatus failed={false} />;
  }
  const targets = accounts.state === "hasData" ? accounts.data : null;
  const all = [
    ...(catalog.state === "hasData" && filter !== "custom" ? catalog.data : [])
      .filter((item) => {
        return (
          (!category || item.category === category) &&
          matchesConnectorSearch(search, item)
        );
      })
      .map((item) => {
        return {
          key: "builtin:" + item.slug,
          title: item.label,
          info: item.description,
          icon: <ConnectorIcon icon={item.icon} size={22} />,
          selected: selection.get("pnl_connectorSlug") === item.slug,
          open: () => {
            return open({ type: "connector", connectorSlug: item.slug });
          },
        };
      }),
    ...(custom.state === "hasData" && !category && filter !== "attention"
      ? custom.data
      : []
    )
      .filter((item) => {
        return item.displayName.toLowerCase().includes(search);
      })
      .map((item) => {
        return {
          key: "custom:" + item.id,
          title: item.displayName,
          info: t(($) => {
            return $.connectors.catalog.directory.custom;
          }),
          icon: (
            <CustomConnectorIcon
              id={item.id}
              iconDataUrl={item.iconDataUrl}
              displayName={item.displayName}
              size={22}
            />
          ),
          selected: selection.get("pnl_customConnectorId") === item.id,
          open: () => {
            return open({ type: "connector", customConnectorId: item.id });
          },
        };
      }),
  ];
  const rows = (items: typeof all, connected: boolean) => {
    return items.map((row) => {
      return (
        <DirectoryRow
          key={row.key}
          icon={row.icon}
          title={row.title}
          subtitle={
            filter === "attention"
              ? t(($) => {
                  return $.appShell.sidebar.workspace.attention;
                })
              : row.info
          }
          connected={targets ? connected : undefined}
          selected={visible && row.selected}
          onClick={row.open}
        />
      );
    });
  };
  const saved = all.filter((row) => {
    return targets?.has(row.key) && filter !== "available";
  });
  const available = all.filter((row) => {
    return (
      (filter === "all" ||
        filter === "custom" ||
        (filter === "available" && targets)) &&
      !targets?.has(row.key)
    );
  });
  return (
    <DirectoryScroll>
      {(!targets ||
        catalog.state === "hasError" ||
        custom.state === "hasError") && <DirectoryStatus failed />}
      {saved.length > 0 && <SavedConnectorHeading />}
      {rows(saved, true)}
      {available.length > 0 && (
        <GroupLabel>
          {t(($) => {
            return $.chat.capabilityHome.explore;
          })}
        </GroupLabel>
      )}
      {rows(available.slice(0, limit), false)}
      {available.length > limit && <MoreConnectors />}
    </DirectoryScroll>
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
  if (
    (filter === "online" && host?.status !== "online") ||
    (filter === "offline" && host?.status !== "offline" && paired)
  ) {
    return null;
  }
  const online = host?.status === "online";
  const offline = !paired || host?.status === "offline";
  const label = online
    ? t(($) => {
        return $.remoteDevices.online;
      })
    : offline
      ? t(($) => {
          return $.remoteDevices.offline;
        })
      : device.sharedWithMe
        ? t(($) => {
            return $.remoteDevices.sharedWithMe;
          })
        : paired.displayName;
  return (
    <div className="flex min-w-0 items-center">
      <DirectoryRow
        id={"remote-device-" + device.id}
        icon={<Monitor size={19} />}
        title={device.displayName}
        connected={online || offline ? online : undefined}
        subtitle={label}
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
      <DeviceMenu device={device} />
    </div>
  );
}

function DeviceRows() {
  const list = useLoadable(computerCatalog$);
  const term = useGet(directorySearch$).trim().toLocaleLowerCase();
  if (list.state !== "hasData") {
    return <DirectoryStatus failed={list.state === "hasError"} />;
  }
  return (
    <DirectoryScroll>
      {list.data
        .filter((item) => {
          return matchesRemoteDevice(item, term);
        })
        .map((device) => {
          return <DeviceRow key={device.id} device={device} />;
        })}
    </DirectoryScroll>
  );
}

function artifactPeriod(day: number, today: number) {
  if (day === today) {
    return "today";
  }
  return day === today - 86_400_000 ? "yesterday" : "earlier";
}

function ArtifactRows() {
  const { t } = useTranslation();
  const list = useLoadable(sidebarCatalog.list$);
  const [paging, more] = useLoadableSet(sidebarCatalog.loadMore$);
  const page = useGet(pageSignal$);
  const filter = useGet(directoryFilter$);
  const selected = useGet(panelSearchParams$).get("pnl_artifactId");
  const collapsed = useGet(panelCollapsed$);
  const open = useSet(openDirectoryResource$);
  const calendar = useLastResolved(displayCalendarDayFormat$);
  const formatter = useLastResolved(displayMediumDateFormat$);
  if (list.state !== "hasData" || !calendar || !formatter) {
    return <DirectoryStatus failed={list.state === "hasError"} />;
  }
  const favorites = filter === "favorites";
  const today = calendarDay(new Date(now()), calendar);
  const groups = new Map<string, ReactNode[]>();
  for (const entry of list.data.artifacts) {
    const { artifact, favoritedAt, id } = entry;
    const timestamp = favoritedAt ?? artifact?.createdAt;
    if (!timestamp) {
      continue;
    }
    const date = new Date(timestamp);
    const day = calendarDay(date, calendar);
    const period = artifactPeriod(day, today);
    if (!favorites && filter !== "all" && period !== filter) {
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
      artifact ? (
        <div className="group/artifact flex min-w-0 items-center" key={id}>
          <DirectoryRow
            icon={artifactKindIcon(artifactGalleryKind(artifact), 18)}
            title={artifact.title}
            subtitle={
              artifact.sourceChatThread?.title ?? formatter.format(date)
            }
            selected={!collapsed && artifact.id === selected}
            onClick={() => {
              return open({
                type:
                  artifact.kind === "shared-thread"
                    ? "sharedThread"
                    : "artifact",
                artifactId: artifact.id,
                ...(favorites ? { artifactSource: "favorite" as const } : {}),
              });
            }}
          />
          <ArtifactCatalogRowActions artifact={artifact} entry={entry} />
        </div>
      ) : (
        <div
          key={id}
          className="flex items-center justify-between gap-2 px-2 text-sm text-muted-foreground"
        >
          {t(($) => {
            return $.artifacts.favorites.unavailable;
          })}
          <ArtifactFavoriteButton artifactId={id} favorited />
        </div>
      ),
    );
    groups.set(label, rows);
  }
  return (
    <DirectoryScroll>
      {[...groups].map(([label, rows]) => {
        return (
          <div key={label}>
            <GroupLabel>{label}</GroupLabel>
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
  const { t } = useTranslation();
  const create = useSet(createSidebarConnector$);
  return (
    <div className="flex min-h-0 flex-1 flex-col">
      {section === "connectors" ? (
        <ConnectorRows />
      ) : section === "devices" ? (
        <>
          <DeviceRows />
          <div className="flex flex-wrap justify-end px-2 py-2">
            <DeviceActions />
          </div>
          <RemoteSharingDialog />
          <RemoteAccessDialogs />
          <AgentPairingDialog />
        </>
      ) : (
        <>
          <ArtifactRows />
          <ArtifactDeleteDialog origin="row" />
        </>
      )}
      {section === "connectors" && (
        <Button
          type="button"
          variant="quiet"
          size="sm"
          className="mx-2 mb-2 justify-start gap-2 text-muted-foreground"
          onClick={() => {
            create();
          }}
        >
          <Plus />
          <span className="truncate">
            {t(($) => {
              return $.connectors.custom.create.title;
            })}
          </span>
        </Button>
      )}
    </div>
  );
}
