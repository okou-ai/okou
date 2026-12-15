import { computersEnabled$ } from "../../signals/computers.ts";
import { ComputersDirectory } from "./computers-directory.tsx";
import { NotFoundPage } from "../not-found-page.tsx";
import { activeRoute$ } from "../../signals/active-route.ts";
import { AddNodeDialog } from "./computer-use-download-dialog.tsx";
import { RemoteNodeSidebar } from "./remote-node-sidebar.tsx";
import { SplitPane } from "./page-frame.tsx";
import {
  computerSidebarEnabled$,
  directoryNode,
  dashboardConnection$,
} from "../../signals/remote-node.ts";
import {
  remoteSidebar$,
  closeRemotePanel$,
  standaloneDesktopId$,
} from "../../signals/remote-desktop.ts";
import {
  terminalConnection$,
  terminalEnabled$,
} from "../../signals/remote-terminal.ts";
import { StandaloneTerminal } from "./remote-terminal.tsx";
import { StandaloneDesktop } from "./remote-desktop.tsx";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import { selectedRemoteDeviceId$ } from "../../signals/remote-devices.ts";
import { SelectedRemoteDevice } from "./remote-device-directory.tsx";
import {
  BuiltinConnectorAccountDialogs,
  useBuiltinConnectorConnectHandlers,
} from "./builtin-connector-account-dialogs.tsx";
import { remoteResource$ } from "../../signals/remote-resource-detail.ts";
import type { ReactNode } from "react";
import type { Computed } from "ccstate";
import {
  useGet,
  useSet,
  useLoadable,
  useLastLoadable,
  useLastResolved,
  type Loadable,
} from "ccstate-react";
import { useTranslation } from "react-i18next";
import { ChevronDown, Filter } from "lucide-react";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import type { PublicConnectorCatalogDiscoveryResponse } from "@okouai/api-contracts/contracts/connector-catalog";
import type { PlatformConnectorCatalogStatusItem } from "../../signals/connector-domain.ts";
import {
  connectorDirectoryPageSignals,
  directoryCatalogItems$,
  type DirectoryCardSignals,
  type DirectoryCatalogItem,
} from "../../signals/okou-page/settings/connector-directory-page.ts";
import { numberFormat$ } from "../../signals/locale-formatters.ts";
import { isOrgAdmin$ } from "../../signals/org.ts";
import {
  CustomConnectorDirectoryDialogs,
  CustomConnectorGrid,
} from "./components/settings/custom-connectors-panel.tsx";
import { filteredDirectoryCustomConnectors$ } from "../../signals/okou-page/settings/connector-directory-custom.ts";
import {
  ConnectorsDirectoryContent,
  NewCustomConnectorButton,
} from "./connectors-directory-content.tsx";
import {
  connectorDirectoryCustomScope$,
  revealRemoteScope$,
  connectorsScope$,
  isRemoteAccessScope,
  setConnectorsScope$,
} from "../../signals/okou-page/settings/connector-directory-route.ts";
import {
  connectorCatalogDiscovery$,
  connectorsSearch$,
  connectorsCategoryFilter$,
  setConnectorsCategoryFilter$,
  setConnectorsSearch$,
  relatedCatalogItems$,
} from "../../signals/okou-page/settings/connectors.ts";
import {
  buildConnectorShelves,
  emptyConnectorShelfLayout,
  type ConnectorShelfLayout,
} from "../../signals/okou-page/settings/connector-shelves.ts";
import {
  groupConnectorsByCategory,
  type ConnectorCategoryGroup,
  type ConnectorCategoryLabels,
  type ConnectorCategorySection,
} from "../../signals/okou-page/settings/connector-categories.ts";
import {
  bindConnectorCategoryGrid$,
  connectorCategoryGridMetrics$,
  connectorCategoryGridWindow,
  CONNECTOR_CATEGORY_GRID_ROW_HEIGHT,
} from "../../signals/okou-page/settings/connector-category-grid.ts";
import { connectorCategoryLabels } from "./components/settings/connector-category-labels.ts";
import {
  ConnectorCard,
  connectorInventoryStatus,
} from "./components/settings/connector-card.tsx";
import {
  ConnectorShelfChips,
  ConnectorShelfSection,
} from "./components/settings/connector-shelf.tsx";
import { ConnectorAccessManagementDialog } from "./components/settings/connector-access-management-dialog.tsx";

import { managedConnectorAccessSlug$ } from "../../signals/okou-page/settings/connector-access-management.ts";
import {
  ConnectorCardSkeletons,
  ConnectorsConnectedPanel,
} from "./connected-connectors-panel.tsx";
import {
  DialogFlow,
  Button,
  DropdownMenu,
  DropdownMenuTrigger,
  DropdownMenuContent,
  DropdownMenuGroup,
  DropdownMenuLabel,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuRadioItemIndicator,
  DropdownMenuSeparator,
  SegmentControl,
  SegmentControlItem,
} from "@okouai/ui";
import { connectedConnectorTargetKeys$ } from "../../signals/okou-page/connector-accounts.ts";
import { ConnectorAccountNameDialog } from "./components/settings/connector-account-name-dialog.tsx";
import { RemoteAccessDirectory } from "./remote-access-directory.tsx";
import { ConnectorDirectorySearch } from "./connector-directory-controls.tsx";
import { PageScrollArea } from "../components/page-scroll-area.tsx";

const ALL_CONNECTORS_FILTER_VALUE = "__all__";

/**
 * What a segment says about the list behind it. A count that has not arrived
 * shows nothing rather than a zero it would have to take back.
 */
function ConnectorsScopeCount({
  count$,
}: {
  readonly count$: Computed<Promise<number>>;
}) {
  const count = useLastLoadable(count$);
  const numberFormat = useGet(numberFormat$);
  if (count.state !== "hasData" || count.data <= 0) {
    return null;
  }
  // The count pairs its own line height: an arbitrary font size carries none,
  // and the segment must not take its box from an ancestor.
  return (
    <span className="text-[11px]/4 tabular-nums text-muted-foreground/70">
      {numberFormat.format(count.data)}
    </span>
  );
}

/**
 * Which list the page is showing. Discovery leads because that is what a visit
 * is usually for; the scope you already own carries its own count, so the page
 * does not have to show that list to say it is there, and a warning dot when
 * one of those connections stopped working -- the one thing a count cannot say.
 */
function ConnectorsScopeSegment() {
  const { t } = useTranslation();
  const scope = useGet(connectorsScope$);
  const computers = useLastResolved(computersEnabled$);
  const setScope = useSet(setConnectorsScope$);
  const reveal = useSet(revealRemoteScope$);
  return (
    <SegmentControl
      className="@max-md:min-w-full @max-md:[&_[role=radio]]:grow @max-md:[&_[role=radio]]:px-1.5 @max-md:[&_[role=radio]]:text-xs @max-xs:[&_[role=radio]]:px-1"
      aria-label={t(($) => {
        return $.connectors.catalog.scope.aria;
      })}
      value={scope}
      onValueChange={setScope}
    >
      <SegmentControlItem
        value="discover"
        data-testid="connectors-scope-discover"
      >
        {t(($) => {
          return $.connectors.catalog.scope.discover;
        })}
      </SegmentControlItem>
      <SegmentControlItem
        value="connected"
        data-testid="connectors-scope-connected"
      >
        {t(($) => {
          return $.connectors.catalog.scope.connected;
        })}
        <ConnectorsScopeCount
          count$={connectorDirectoryPageSignals.connectedCount$}
        />
      </SegmentControlItem>
      <SegmentControlItem value="custom" data-testid="connectors-scope-custom">
        {t(($) => {
          return $.connectors.catalog.scope.custom;
        })}
        <ConnectorsScopeCount
          count$={connectorDirectoryPageSignals.customCount$}
        />
      </SegmentControlItem>
      {!computers && (
        <SegmentControlItem
          value="remote-control"
          ref={isRemoteAccessScope(scope) ? reveal : undefined}
          data-testid="connectors-scope-remote-access"
        >
          {t(($) => {
            return $.connectors.catalog.remoteAccess;
          })}
        </SegmentControlItem>
      )}
    </SegmentControl>
  );
}

/**
 * The toolbar's one filter slot. The trigger reads the same in either scope, so
 * switching scope changes what the menu offers rather than how the toolbar is
 * built.
 */
function ConnectorsDirectoryToolbar() {
  const sidebar = useLastResolved(computerSidebarEnabled$);
  const remote = isRemoteAccessScope(useGet(connectorsScope$));
  return (
    // The controls stay reachable by standing above the scroll region rather
    // than being pinned inside it: nothing scrolls beneath them, so they paint
    // nothing over the workspace canvas, and the region below fades whatever
    // leaves its top edge. The 24px above the segment is the top-edge
    // clearance; below `md` the header hides and this padding owns all of it.
    <div className="shrink-0 px-4 pt-6 sm:px-6">
      <div className="@container mx-auto flex w-full max-w-[900px] flex-col gap-3">
        <div className="flex min-w-0 flex-wrap items-center justify-between gap-3">
          <div className="min-w-0 overflow-x-auto @max-md:w-full">
            <ConnectorsScopeSegment />
          </div>
          {remote && sidebar && <AddNodeDialog />}
        </div>
        {!remote && <DirectoryControls />}
      </div>
    </div>
  );
}

function DirectoryCategoryFilterMenu({
  categories,
  categoryCounts,
  categoryFilter,
  activeMenuLabel,
  customScope,
  onSelect,
}: {
  readonly categories: readonly ConnectorCategorySection<PlatformConnectorCatalogStatusItem>[];
  readonly categoryCounts: Readonly<Record<string, number>> | undefined;
  readonly categoryFilter: string | null;
  readonly activeMenuLabel: string | undefined;
  readonly customScope: boolean;
  readonly onSelect: (category: string | null) => void;
}) {
  const { t } = useTranslation();
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <Button
            variant="outline"
            size="sm"
            className="h-9 shrink-0 self-end gap-1.5"
            aria-label={t(($) => {
              return $.connectors.catalog.filters.aria;
            })}
          />
        }
      >
        <Filter size={14} aria-hidden="true" />
        <span className="max-w-[160px] truncate">
          {t(
            ($) => {
              return $.connectors.catalog.filterWith;
            },
            {
              category:
                (customScope
                  ? t(($) => {
                      return $.connectors.catalog.directory.custom;
                    })
                  : activeMenuLabel) ??
                t(($) => {
                  return $.connectors.catalog.filters.all;
                }),
            },
          )}
        </span>
        <ChevronDown size={14} aria-hidden="true" />
      </DropdownMenuTrigger>
      <DropdownMenuContent
        align="end"
        className="max-h-[min(420px,var(--available-height))] w-64 overflow-y-auto"
      >
        <DropdownMenuRadioGroup
          value={
            customScope ? null : (categoryFilter ?? ALL_CONNECTORS_FILTER_VALUE)
          }
          onValueChange={(next: string) => {
            onSelect(next === ALL_CONNECTORS_FILTER_VALUE ? null : next);
          }}
        >
          <DropdownMenuGroup>
            <DropdownMenuLabel>
              {t(($) => {
                return $.connectors.catalog.directory.browse;
              })}
            </DropdownMenuLabel>
            <DropdownMenuRadioItem
              value={ALL_CONNECTORS_FILTER_VALUE}
              closeOnClick
            >
              {t(($) => {
                return $.connectors.catalog.filters.all;
              })}
              <DropdownMenuRadioItemIndicator />
            </DropdownMenuRadioItem>
          </DropdownMenuGroup>
          <DropdownMenuSeparator />
          <DropdownMenuGroup>
            <DropdownMenuLabel>
              {t(($) => {
                return $.connectors.catalog.filterCategory;
              })}
            </DropdownMenuLabel>
            {categories.map((section) => {
              const total = categoryCounts?.[section.category];
              return (
                <DropdownMenuRadioItem
                  key={section.category}
                  value={section.category}
                  closeOnClick
                >
                  <span className="flex min-w-0 items-center gap-2">
                    <span className="min-w-0 truncate">
                      {section.menuLabel}
                    </span>
                    {total !== undefined && (
                      <span className="shrink-0 text-xs tabular-nums text-muted-foreground/70">
                        {total}
                      </span>
                    )}
                  </span>
                  <DropdownMenuRadioItemIndicator />
                </DropdownMenuRadioItem>
              );
            })}
          </DropdownMenuGroup>
        </DropdownMenuRadioGroup>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function DirectoryControls() {
  const { t } = useTranslation();
  const scope = useGet(connectorsScope$);
  const customScope = useGet(connectorDirectoryCustomScope$);
  const search = useGet(connectorsSearch$);
  const setSearch = useSet(setConnectorsSearch$);
  const categoryFilter = useGet(connectorsCategoryFilter$);
  const setCategoryFilter = useSet(setConnectorsCategoryFilter$);
  const catalog = useLastLoadable(connectorCatalogDiscovery$);
  const isAdmin = useLastResolved(isOrgAdmin$) ?? false;
  const categoryCounts = discoveryCategoryCounts(catalog);
  const categories = categoryFilterSections(
    connectorCategoryLabels(Object.keys(categoryCounts ?? {})),
    categoryCounts,
  );
  const active = categories.find((section) => {
    return section.category === categoryFilter;
  });
  const breadcrumb = customScope ? undefined : active?.label;
  return (
    <>
      {breadcrumb && (
        <ConnectorsBreadcrumb
          label={breadcrumb}
          onBack={() => {
            setCategoryFilter(null);
          }}
        />
      )}
      <div className="flex min-w-0 items-center gap-2 [&>button]:max-w-1/2">
        <ConnectorDirectorySearch
          id="connector-directory-search"
          label={t(($) => {
            return scope === "connected"
              ? $.connectors.catalog.scope.searchConnected
              : scope === "custom"
                ? $.connectors.catalog.scope.searchCustom
                : $.connectors.catalog.search;
          })}
          value={search}
          onChange={setSearch}
        />
        {scope === "connected" ? null : scope === "custom" ? (
          isAdmin ? (
            <NewCustomConnectorButton />
          ) : null
        ) : (
          <DirectoryCategoryFilterMenu
            categories={categories}
            categoryCounts={categoryCounts}
            categoryFilter={categoryFilter}
            activeMenuLabel={active?.menuLabel}
            customScope={customScope}
            onSelect={setCategoryFilter}
          />
        )}
      </div>
    </>
  );
}

/**
 * A category is a place, not a filter chip: entering one has to leave a way
 * back to the directory it was entered from.
 */
function ConnectorsBreadcrumb({
  label,
  onBack,
}: {
  readonly label: string;
  readonly onBack: () => void;
}) {
  const { t } = useTranslation();
  return (
    <nav className="flex items-center gap-1.5 text-sm">
      <button
        type="button"
        className="rounded-md px-1 py-0.5 text-muted-foreground transition-colors hover:text-foreground"
        onClick={onBack}
      >
        {t(($) => {
          return $.connectors.catalog.scope.discover;
        })}
      </button>
      <span className="text-muted-foreground/50" aria-hidden="true">
        /
      </span>
      <span aria-current="page" className="font-medium text-foreground">
        {label}
      </span>
    </nav>
  );
}

function ConnectorCategoryGroupSection({
  group,
  renderCard,
}: {
  group: ConnectorCategoryGroup<DirectoryCatalogItem>;
  renderCard: (connector: DirectoryCatalogItem) => ReactNode;
}) {
  const isGroup = group.kind === "group";
  const single = group.sections[0];
  return (
    <section
      className={isGroup ? "flex flex-col gap-4" : "flex flex-col gap-3"}
      data-testid={`connector-category-${isGroup ? group.id : single.category}`}
    >
      <h2 className="text-sm font-medium text-muted-foreground">
        {isGroup ? group.label : single.label}
      </h2>
      {isGroup ? (
        <div className="flex flex-col gap-5">
          {group.sections.map((section) => {
            return (
              <div
                key={section.category}
                className="flex flex-col gap-3"
                data-testid={`connector-category-${section.category}`}
              >
                <h3 className="text-xs font-medium text-muted-foreground/80">
                  {section.label}
                </h3>
                <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 gap-3">
                  {section.connectors.map(renderCard)}
                </div>
              </div>
            );
          })}
        </div>
      ) : (
        <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 gap-3">
          {single.connectors.map(renderCard)}
        </div>
      )}
    </section>
  );
}

/**
 * The browse view: a shelf per category, six deep. Listing every discovered
 * connector under twelve headings puts the same wall of cards in front of
 * someone who came to add one thing. What this workspace already connected is
 * not repeated here -- it is the other scope, and a connected connector still
 * shows its account on its own card wherever it appears.
 */
/**
 * The open category, rendered a viewport at a time. The reserved rows are grid
 * items spanning the tracks their cards would occupy, so the scrollbar, the
 * column count and the row rhythm stay the browser's own -- the grid keeps its
 * responsive template and only the cards near the viewport are mounted.
 */
function ConnectorCategoryGrid({
  connectors,
  renderCard,
}: {
  readonly connectors: readonly DirectoryCatalogItem[];
  readonly renderCard: (connector: DirectoryCatalogItem) => ReactNode;
}) {
  const bindGrid = useSet(bindConnectorCategoryGrid$);
  const metrics = useGet(connectorCategoryGridMetrics$);
  const visible = connectorCategoryGridWindow(connectors.length, metrics);
  return (
    <div
      ref={bindGrid}
      data-testid="connector-category-grid"
      className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3"
      style={{
        gridAutoRows: `${CONNECTOR_CATEGORY_GRID_ROW_HEIGHT}px`,
      }}
    >
      {visible.leadingRows > 0 && (
        <div
          aria-hidden="true"
          data-testid="connector-category-reserved-rows"
          style={{
            gridColumn: "1 / -1",
            gridRow: `span ${visible.leadingRows}`,
          }}
        />
      )}
      {connectors.slice(visible.startIndex, visible.endIndex).map(renderCard)}
      {visible.trailingRows > 0 && (
        <div
          aria-hidden="true"
          data-testid="connector-category-reserved-rows"
          style={{
            gridColumn: "1 / -1",
            gridRow: `span ${visible.trailingRows}`,
          }}
        />
      )}
    </div>
  );
}

function ConnectorShelfBrowse({
  layout,
  renderCard,
}: {
  readonly layout: ConnectorShelfLayout<DirectoryCatalogItem>;
  readonly renderCard: (connector: DirectoryCatalogItem) => ReactNode;
}) {
  const onOpenCategory = useSet(setConnectorsCategoryFilter$);
  return (
    <>
      <section className="flex flex-col">
        {layout.shelves.map((shelf) => {
          return (
            <ConnectorShelfSection
              key={shelf.category ?? "head"}
              shelf={shelf}
              columns={3}
              onOpenCategory={onOpenCategory}
            >
              {shelf.connectors.map(renderCard)}
            </ConnectorShelfSection>
          );
        })}
        <ConnectorShelfChips chips={layout.chips} onSelect={onOpenCategory} />
      </section>
    </>
  );
}

/** Category totals ride on the discovery response; absent while it loads. */
function discoveryCategoryCounts(
  catalogStatusLoadable: Loadable<PublicConnectorCatalogDiscoveryResponse>,
): Readonly<Record<string, number>> | undefined {
  return catalogStatusLoadable.state === "hasData"
    ? catalogStatusLoadable.data.categoryConnectorCounts
    : undefined;
}

/**
 * The categories the filter offers. They come from the whole catalog's
 * category counts rather than from the connectors that came back, because
 * inside a category the response holds only that category and a filter
 * offering nothing else is a dead end.
 */
function categoryFilterSections(
  categoryLabels: ConnectorCategoryLabels,
  categoryCounts: Readonly<Record<string, number>> | undefined,
): ConnectorCategorySection<PlatformConnectorCatalogStatusItem>[] {
  return categoryLabels.categories
    .filter((category) => {
      return (categoryCounts?.[category.id] ?? 0) > 0;
    })
    .map((category) => {
      return {
        category: category.id,
        label: category.label,
        menuLabel: category.menuLabel,
        groupId: category.groupId,
        connectors: [],
      };
    });
}

interface ConnectorsBrowseModel {
  /** Whether the catalog response has arrived; an empty list is not an answer. */
  readonly ready: boolean;
  readonly showShelves: boolean;
  /**
   * The chosen category's connectors, or null when no category is open. The
   * breadcrumb and the filter already name the category, so this view renders
   * the cards alone rather than repeating the name in a group and a section
   * heading above them.
   */
  readonly categoryConnectors: readonly DirectoryCatalogItem[] | null;
  readonly layout: ConnectorShelfLayout<DirectoryCatalogItem>;
}

/**
 * Splits what the page shows into "what you have" and "what you could add".
 * Shelves stand down entirely once a keyword or a category is chosen: that is
 * already a filter, and a shelf on top of it would hide most of what was just
 * asked for.
 */
function buildConnectorsBrowseModel({
  catalogItems,
  categoryMetadata,
  categoryCounts,
  otherCategoryLabel,
  headLabel,
  search,
  categoryFilter,
  ready,
}: {
  readonly catalogItems: readonly DirectoryCatalogItem[];
  readonly categoryMetadata: ConnectorCategoryLabels;
  readonly categoryCounts: Readonly<Record<string, number>> | undefined;
  readonly otherCategoryLabel: string;
  readonly headLabel: string;
  readonly search: string;
  readonly categoryFilter: string | null;
  readonly ready: boolean;
}): ConnectorsBrowseModel {
  const filtered = search.trim().length > 0 || categoryFilter !== null;
  const sectionsOf = (
    items: readonly DirectoryCatalogItem[],
  ): ConnectorCategorySection<DirectoryCatalogItem>[] => {
    return groupConnectorsByCategory(
      items,
      categoryMetadata,
      otherCategoryLabel,
    ).flatMap((group) => {
      return group.sections;
    });
  };
  // Shelving is the unfiltered view's own work, and a filtered one throws the
  // result away. Inside a category that discarded pass groups and shelves the
  // whole category -- the largest holds over a thousand connectors -- on every
  // render of the page.
  const layout =
    !ready || filtered
      ? emptyConnectorShelfLayout<DirectoryCatalogItem>()
      : buildConnectorShelves({
          // Shelves cover the whole catalog, connected included: a connector this
          // workspace already has is still the answer to "what talks to Slack",
          // and its card says so by showing the account instead of an add button.
          sections: sectionsOf(catalogItems),
          categoryCounts,
          headLabel,
          // The page's card grid is three wide, so six is two whole rows.
          previewSize: 6,
        });
  return {
    ready,
    // Shelves need something to shelve: a catalog too small for any category to
    // fill one falls through to the plain list.
    showShelves: ready && !filtered && layout.shelves.length > 0,
    categoryConnectors:
      ready && categoryFilter !== null && catalogItems.length > 0
        ? catalogItems
        : null,
    layout,
  };
}

function ConnectorCatalogHeader() {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);

  const count = useLastLoadable(connectorDirectoryPageSignals.catalogCount$);
  const connectorCatalogCount = count.state === "hasData" ? count.data : null;
  const remote = isRemoteAccessScope(useGet(connectorsScope$));
  const sidebar = useLastResolved(computerSidebarEnabled$);
  const catalogDescription =
    connectorCatalogCount !== null
      ? t(
          ($) => {
            return $.connectors.catalog.myOkouDescriptionWithCount;
          },
          {
            value: numberFormat.format(connectorCatalogCount),
          },
        )
      : t(($) => {
          return $.connectors.catalog.myOkouDescription;
        });
  return (
    <header className="shrink-0 bg-transparent px-4 sm:px-6 pt-0 md:pt-10 pb-0">
      <div className="mx-auto w-full max-w-[900px]">
        <div className="min-w-0 hidden md:block">
          <h1 className="text-lg font-semibold tracking-tight text-foreground">
            {t(($) => {
              return $.connectors.catalog.title;
            })}
          </h1>
          {/* Both descriptions size the row so translated text can wrap without shifting the toolbar. */}
          {!(sidebar && remote) && (
            <p className="mt-0.5 grid text-sm text-muted-foreground">
              <span
                aria-hidden={remote}
                className="col-start-1 row-start-1 aria-hidden:invisible"
              >
                {catalogDescription}
              </span>
              <span
                aria-hidden={!remote}
                className="col-start-1 row-start-1 aria-hidden:invisible"
              >
                {t(($) => {
                  return $.remoteControlSetup.catalogDescription;
                })}
              </span>
            </p>
          )}
        </div>
      </div>
    </header>
  );
}

function SettingsConnectorCard({
  signals,
}: {
  readonly signals: DirectoryCardSignals;
}) {
  const { t } = useTranslation();
  const connector = signals.connector;
  const targets = useLastLoadable(signals.targets$);
  const hasAccounts =
    targets.state === "hasData" &&
    targets.data.has(`builtin:${connector.slug}`);
  const inventoryStatus = connectorInventoryStatus(targets.state);
  const polling = useGet(signals.polling$);
  const { connecting, accountConnectHandlers } =
    useBuiltinConnectorConnectHandlers();
  const openAccountManager = useSet(signals.openAccountManager$);
  const manageAccess = useSet(signals.manageAccess$);
  const accessButton =
    inventoryStatus === "ready" &&
    hasAccounts &&
    connector.permissionSummary.hasPermissions ? (
      <Button
        variant="quiet"
        size="xs"
        className="px-2 text-xs font-normal"
        onClick={manageAccess}
      >
        {t(($) => {
          return $.connectorChatAccess.permissions;
        })}
      </Button>
    ) : null;
  return (
    <ConnectorCard
      variant="accounts"
      connector={connector}
      hasAccounts={hasAccounts}
      inventoryStatus={inventoryStatus}
      busy={polling || connecting}
      connect={accountConnectHandlers(connector)}
      onManage={openAccountManager}
      manageAccess={accessButton}
    />
  );
}

function ManagedConnectorAccessDialog() {
  const connectorSlug = useGet(managedConnectorAccessSlug$);
  return connectorSlug ? (
    <ManagedConnectorAccessDialogBody connectorSlug={connectorSlug} />
  ) : null;
}

function ManagedConnectorAccessDialogBody({
  connectorSlug,
}: {
  readonly connectorSlug: ConnectorSlug;
}) {
  const catalogItemsLoadable = useLastLoadable(relatedCatalogItems$);
  if (catalogItemsLoadable.state !== "hasData") {
    return null;
  }
  const connectorLabel =
    catalogItemsLoadable.data.find((connector) => {
      return connector.slug === connectorSlug;
    })?.label ?? connectorSlug;
  return (
    <ConnectorAccessManagementDialog
      connectorSlug={connectorSlug}
      connectorLabel={connectorLabel}
    />
  );
}

function renderDirectoryCard(connector: DirectoryCatalogItem) {
  return (
    <SettingsConnectorCard
      key={connector.slug}
      signals={connector.directorySignals}
    />
  );
}

/** Only the discovery content builds shelves and category groups. */
function BuiltinDirectoryPanel() {
  const { t } = useTranslation();
  const catalog = useLoadable(directoryCatalogItems$);
  const discovery = useLastLoadable(connectorCatalogDiscovery$);
  const search = useGet(connectorsSearch$);
  const categoryFilter = useGet(connectorsCategoryFilter$);
  if (catalog.state !== "hasData") {
    return <ConnectorCardSkeletons />;
  }
  const categoryCounts = discoveryCategoryCounts(discovery);
  const categoryMetadata = connectorCategoryLabels([
    ...Object.keys(categoryCounts ?? {}),
    ...catalog.data.map((connector) => {
      return connector.category;
    }),
  ]);
  const otherCategoryLabel = t(($) => {
    return $.connectors.catalog.otherCategory;
  });
  const browse = buildConnectorsBrowseModel({
    catalogItems: catalog.data,
    categoryMetadata,
    categoryCounts,
    otherCategoryLabel,
    headLabel: t(($) => {
      return $.connectors.catalog.shelf.top;
    }),
    search,
    categoryFilter,
    ready: true,
  });

  if (browse.showShelves) {
    return (
      <ConnectorShelfBrowse
        layout={browse.layout}
        renderCard={renderDirectoryCard}
      />
    );
  }
  if (browse.categoryConnectors) {
    return (
      <ConnectorCategoryGrid
        connectors={browse.categoryConnectors}
        renderCard={renderDirectoryCard}
      />
    );
  }
  return groupConnectorsByCategory(
    catalog.data,
    categoryMetadata,
    otherCategoryLabel,
  ).map((group) => {
    return (
      <ConnectorCategoryGroupSection
        key={group.id}
        group={group}
        renderCard={renderDirectoryCard}
      />
    );
  });
}

function ConnectedDirectoryPanel() {
  const catalog = useLoadable(directoryCatalogItems$);
  const targets = useLastLoadable(connectedConnectorTargetKeys$);
  const customLoadable = useLastLoadable(filteredDirectoryCustomConnectors$);
  const inventoryStatus = connectorInventoryStatus(targets.state);
  const isAdmin = useLastResolved(isOrgAdmin$) ?? false;
  const targetKeys = targets.state === "hasData" ? targets.data : null;
  const connected =
    catalog.state === "hasData" && targetKeys
      ? catalog.data.filter((connector) => {
          return targetKeys.has(`builtin:${connector.slug}`);
        })
      : [];
  const connectedCustom =
    customLoadable.state === "hasData" && targetKeys
      ? customLoadable.data.filter((connector) => {
          return targetKeys.has(`custom:${connector.id}`);
        })
      : [];
  return (
    <ConnectorsConnectedPanel
      ready={catalog.state === "hasData" && inventoryStatus !== "loading"}
      accountsUnavailable={inventoryStatus === "unavailable"}
      empty={connected.length + connectedCustom.length === 0}
    >
      {connected.map(renderDirectoryCard)}
      {connectedCustom.length > 0 && (
        <CustomConnectorGrid
          connectors={connectedCustom}
          isAdmin={isAdmin}
          className="contents"
        />
      )}
    </ConnectorsConnectedPanel>
  );
}

function ConnectorsCurrentScopeContent() {
  const scope = useGet(connectorsScope$);
  if (isRemoteAccessScope(scope)) {
    return <RemoteAccessDirectory />;
  }
  if (scope === "connected") {
    return <ConnectedDirectoryPanel />;
  }
  return <ConnectorsDirectoryContent builtin={<BuiltinDirectoryPanel />} />;
}

function RemoteAccessDialogs() {
  const scope = useGet(connectorsScope$);
  const session = useGet(authenticatedSessionKey$);

  const resource = useGet(remoteResource$);
  const deviceId = useGet(selectedRemoteDeviceId$);
  if (scope === "remote-control" && deviceId) {
    return (
      <DialogFlow
        key={session}
        maxWidth="xl"
        height={600}
        finalFocus={() => {
          return (
            document.getElementById(`remote-device-${deviceId}`) ??
            document.getElementById("remote-directory-add")
          );
        }}
      >
        <SelectedRemoteDevice connection={resource} />
      </DialogFlow>
    );
  }
  return null;
}

export function ConnectorsPage() {
  const scope = useGet(connectorsScope$);
  const computers = useLoadable(computersEnabled$);
  const onComputers = useGet(activeRoute$) === "computers";
  if (onComputers && (computers.state !== "hasData" || !computers.data)) {
    return computers.state === "loading" ? null : <NotFoundPage />;
  }
  const directory =
    computers.state === "hasData" &&
    computers.data &&
    isRemoteAccessScope(scope) ? (
      <ComputersDirectory />
    ) : (
      <ConnectorsDirectoryPage />
    );
  return <DevicePanels directory={directory} />;
}

function DevicePanels({ directory }: { readonly directory: ReactNode }) {
  const desktopId = useGet(standaloneDesktopId$);
  const terminalId = useGet(terminalConnection$);
  const terminalEnabled = useLastResolved(terminalEnabled$);
  const sidebar = useGet(remoteSidebar$);
  const enabled = useLastResolved(computerSidebarEnabled$);
  const dashboard = useGet(dashboardConnection$);
  const close = useSet(closeRemotePanel$);
  const scope = useGet(connectorsScope$);
  // Do not start standalone sessions while resolving a sidebar link.
  if (sidebar && enabled === undefined) {
    return null;
  }
  if (
    enabled &&
    isRemoteAccessScope(scope) &&
    (sidebar || (!desktopId && !terminalId))
  ) {
    const terminal = terminalEnabled ? terminalId : undefined;
    const id = terminal ?? desktopId ?? dashboard;
    const initial = terminal ? "terminal" : desktopId ? "desktop" : "dashboard";
    return (
      <>
        <SplitPane
          pwaNavigation={false}
          header={null}
          footer={null}
          rightSidebar={{
            widthKey: "remote-node",
            open: !!id,
            content: id ? (
              <RemoteNodeSidebar
                key={initial + id}
                initial={initial}
                connectionId={id}
                panel={directoryNode}
                onClose={close}
              />
            ) : null,
          }}
        >
          {directory}
        </SplitPane>
        <RemoteAccessDialogs />
      </>
    );
  }
  const panel =
    terminalEnabled && terminalId ? (
      <StandaloneTerminal
        key={terminalId}
        connectionId={terminalId}
        popout={sidebar}
      />
    ) : desktopId ? (
      <StandaloneDesktop
        key={desktopId}
        connectionId={desktopId}
        popout={sidebar}
      />
    ) : null;
  if (panel) {
    if (!sidebar) {
      return panel;
    }
    return (
      <div className="flex min-h-0 min-w-0 flex-1">
        <div className="hidden min-w-0 flex-1 lg:flex">{directory}</div>
        <aside className="flex min-h-0 min-w-0 flex-1 border-l border-border/60 lg:basis-1/3">
          {panel}
        </aside>
        <RemoteAccessDialogs />
      </div>
    );
  }
  return (
    <>
      {directory}
      <RemoteAccessDialogs />
    </>
  );
}

function ConnectorsDirectoryPage() {
  return (
    <div className="flex min-h-0 flex-1 flex-col">
      <ConnectorCatalogHeader />

      <main className="flex min-h-0 flex-1 flex-col">
        <ConnectorsDirectoryToolbar />
        <PageScrollArea
          testId="connectors-scroll-viewport"
          className="px-4 pt-6 pb-safe-or-16 sm:px-6"
        >
          <div className="mx-auto flex w-full min-w-0 max-w-[900px] flex-col gap-6">
            <ConnectorsCurrentScopeContent />
          </div>
        </PageScrollArea>
      </main>

      <BuiltinConnectorAccountDialogs />
      <CustomConnectorDirectoryDialogs />
      <ConnectorAccountNameDialog />
      <ManagedConnectorAccessDialog />
    </div>
  );
}
