import { privateNetworkSettingsEnabled$ } from "../../signals/private-network-settings.ts";
import { remoteNetworkLocation$ } from "../../signals/remote-network-location.ts";
import { PrivateNetworkDialog } from "./private-network-dialog.tsx";
import { privateNetworkDialogEnabled$ } from "../../signals/private-network-dialog.ts";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import {
  remoteDeviceCreation$,
  remoteDevicesEnabled$,
  selectedRemoteDeviceId$,
} from "../../signals/remote-devices.ts";
import {
  CreateRemoteDeviceDialog,
  SelectedRemoteDevice,
} from "./remote-device-directory.tsx";
import {
  BuiltinConnectorAccountDialogs,
  useBuiltinConnectorConnectHandlers,
} from "./builtin-connector-account-dialogs.tsx";
import {
  remoteResource$,
  remoteNetworkPage$,
} from "../../signals/remote-resource-detail.ts";
import {
  RemoteResourcePage,
  RemoteNetworkPage,
} from "./remote-resource-page.tsx";
import { remoteSetup$ } from "../../signals/remote-control-setup.ts";
import { RemoteConnectionSetup } from "./remote-connection-setup.tsx";
// TODO(#8609): split large components to comply with max-lines-per-function (128)
// oxlint-disable max-lines-per-function
import type { ReactNode } from "react";
import {
  useGet,
  useSet,
  useLoadable,
  useLastLoadable,
  useLastResolved,
  type Loadable,
} from "ccstate-react";
import { useTranslation } from "react-i18next";
import { BookOpen, ChevronDown, Filter } from "lucide-react";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import type { CustomConnectorResponse } from "@okouai/api-contracts/contracts/custom-connectors";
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
import { noConnectorImg } from "./platform-assets.ts";
import {
  DialogFlow,
  surfaceVariants,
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
import { publicSiteUrl } from "../../lib/public-site-url.ts";
import { RemoteAccessDirectory } from "./remote-access-directory.tsx";
import { ConnectorDirectorySearch } from "./connector-directory-controls.tsx";
import { PageScrollArea } from "../components/page-scroll-area.tsx";

const ALL_CONNECTORS_FILTER_VALUE = "__all__";

/** The custom connectors the page needs: all of them, and the connected ones. */
function directoryCustomConnectors(
  loadable: Loadable<readonly CustomConnectorResponse[]>,
  connectedTargets: Loadable<ReadonlySet<string>>,
): {
  readonly all: readonly CustomConnectorResponse[];
  readonly connected: readonly CustomConnectorResponse[];
} {
  const all = loadable.state === "hasData" ? loadable.data : [];
  return {
    all,
    connected: all.filter((connector) => {
      return (
        connectedTargets.state === "hasData" &&
        connectedTargets.data.has(`custom:${connector.id}`)
      );
    }),
  };
}

function ConnectedScopeCount() {
  const count = useLastLoadable(connectorDirectoryPageSignals.connectedCount$);
  return (
    <ConnectorsScopeCount value={count.state === "hasData" ? count.data : 0} />
  );
}

function CustomScopeCount() {
  const count = useLastLoadable(connectorDirectoryPageSignals.customCount$);
  return (
    <ConnectorsScopeCount value={count.state === "hasData" ? count.data : 0} />
  );
}

/**
 * What a segment says about the list behind it. A count that has not arrived
 * shows nothing rather than a zero it would have to take back.
 */
function ConnectorsScopeCount({ value }: { readonly value: number }) {
  const numberFormat = useGet(numberFormat$);
  if (value <= 0) {
    return null;
  }
  // The count pairs its own line height: an arbitrary font size carries none,
  // and the segment must not take its box from an ancestor.
  return (
    <span className="text-[11px]/4 tabular-nums text-muted-foreground/70">
      {numberFormat.format(value)}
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
  const setScope = useSet(setConnectorsScope$);
  return (
    <SegmentControl
      aria-label={t(($) => {
        return $.connectors.catalog.scope.aria;
      })}
      value={isRemoteAccessScope(scope) ? "remote-control" : scope}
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
        <ConnectedScopeCount />
      </SegmentControlItem>
      <SegmentControlItem value="custom" data-testid="connectors-scope-custom">
        {t(($) => {
          return $.connectors.catalog.scope.custom;
        })}
        <CustomScopeCount />
      </SegmentControlItem>
      <SegmentControlItem
        value="remote-control"
        data-testid="connectors-scope-remote-access"
      >
        {t(($) => {
          return $.connectors.catalog.remoteAccess;
        })}
      </SegmentControlItem>
    </SegmentControl>
  );
}

/**
 * The toolbar's one filter slot. The trigger reads the same in either scope, so
 * switching scope changes what the menu offers rather than how the toolbar is
 * built.
 */
function ConnectorsDirectoryToolbar() {
  return (
    // The controls stay reachable by standing above the scroll region rather
    // than being pinned inside it: nothing scrolls beneath them, so they paint
    // nothing over the workspace canvas, and the region below fades whatever
    // leaves its top edge. The 24px above the segment is the top-edge
    // clearance; below `md` the header hides and this padding owns all of it.
    <div className="shrink-0 px-4 pt-6 sm:px-6">
      <div className="mx-auto flex w-full max-w-[900px] flex-col gap-3">
        <div className="min-w-0 overflow-x-auto">
          <ConnectorsScopeSegment />
        </div>
        <DirectoryControlsPresence />
      </div>
    </div>
  );
}

function DirectoryControlsPresence() {
  const scope = useGet(connectorsScope$);
  return isRemoteAccessScope(scope) ? (
    <RemoteGuideSlot />
  ) : (
    <DirectoryControls />
  );
}

function RemoteGuideSlot() {
  const { t, i18n } = useTranslation();
  const session = useGet(authenticatedSessionKey$);
  const enabled = useLastLoadable(remoteDevicesEnabled$);
  if (!session) {
    return null;
  }
  if (enabled.state === "loading") {
    return <div aria-hidden className="h-9" />;
  }
  return enabled.state === "hasData" && enabled.data ? (
    <a
      href={publicSiteUrl(
        i18n.resolvedLanguage ?? i18n.language,
        "docs/connectors/remote-access",
      )}
      target="_blank"
      rel="noopener noreferrer"
      className="group flex h-9 w-full min-w-0 items-center gap-1.5 rounded-lg text-start text-sm font-normal text-muted-foreground transition-colors hover:text-foreground focus-visible:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
    >
      <BookOpen size={16} className="shrink-0" aria-hidden />
      <span className="min-w-0 truncate underline-offset-4 group-hover:underline group-focus-visible:underline">
        {t(($) => {
          return $.remoteAccessGuide.bannerTitle;
        })}
      </span>
    </a>
  ) : null;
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
          <AdminNewCustomConnectorButton />
        ) : (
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
                        : active?.menuLabel) ??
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
                  customScope
                    ? null
                    : (categoryFilter ?? ALL_CONNECTORS_FILTER_VALUE)
                }
                onValueChange={(
                  next:
                    | (typeof categories)[number]["category"]
                    | typeof ALL_CONNECTORS_FILTER_VALUE,
                ) => {
                  setCategoryFilter(
                    next === ALL_CONNECTORS_FILTER_VALUE ? null : next,
                  );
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
        )}
      </div>
    </>
  );
}

function AdminNewCustomConnectorButton() {
  const isAdmin = useLastResolved(isOrgAdmin$) ?? false;
  return isAdmin ? <NewCustomConnectorButton /> : null;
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
  if (group.kind === "group") {
    return (
      <section
        key={group.id}
        className="flex flex-col gap-4"
        data-testid={`connector-category-${group.id}`}
      >
        <h2 className="text-sm font-medium text-muted-foreground">
          {group.label}
        </h2>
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
      </section>
    );
  }

  const section = group.sections[0];
  return (
    <section
      key={section.category}
      className="flex flex-col gap-3"
      data-testid={`connector-category-${section.category}`}
    >
      <h2 className="text-sm font-medium text-muted-foreground">
        {section.label}
      </h2>
      <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 gap-3">
        {section.connectors.map(renderCard)}
      </div>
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

/**
 * The built-in catalog: the shelves, the open category, or, once the reader has
 * searched, the plain result list.
 */
function ConnectorsBuiltinPanel({
  browse,
  renderCard,
  fallback,
}: {
  readonly browse: ConnectorsBrowseModel;
  readonly renderCard: (connector: DirectoryCatalogItem) => ReactNode;
  readonly fallback: ReactNode;
}) {
  if (browse.showShelves) {
    return (
      <ConnectorShelfBrowse layout={browse.layout} renderCard={renderCard} />
    );
  }
  if (browse.categoryConnectors) {
    return (
      <ConnectorCategoryGrid
        connectors={browse.categoryConnectors}
        renderCard={renderCard}
      />
    );
  }
  return fallback;
}

function ConnectorAccessButton(props: {
  readonly connectorSlug: ConnectorSlug;
  readonly connectorLabel: string;
  readonly hasPermissions: boolean;
  readonly allowAccessIncrease: boolean;
  readonly onClick: () => void;
}) {
  const { t } = useTranslation();
  return props.allowAccessIncrease && props.hasPermissions ? (
    <Button
      variant="quiet"
      size="xs"
      className="px-2 text-xs font-normal"
      onClick={props.onClick}
    >
      {t(($) => {
        return $.connectorChatAccess.permissions;
      })}
    </Button>
  ) : null;
}

/**
 * The catalog grouped under its categories. An empty result says nothing here:
 * the directory content owns the empty state for the sources it shows.
 */
function renderBuiltinList({
  loadingState,
  grouped,
  renderCard,
}: {
  loadingState: "loading" | "hasData" | "hasError";
  grouped: ConnectorCategoryGroup<DirectoryCatalogItem>[];
  renderCard: (connector: DirectoryCatalogItem) => ReactNode;
}): ReactNode {
  if (loadingState !== "hasData") {
    return <ConnectorCardSkeletons />;
  }
  return grouped.map((group) => {
    return (
      <ConnectorCategoryGroupSection
        key={group.id}
        group={group}
        renderCard={renderCard}
      />
    );
  });
}

/** The card grid before the catalog answers. */
function ConnectorCardSkeletons() {
  return (
    <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 gap-3">
      {Array.from({ length: 6 }, (_, index) => {
        return (
          <div
            key={index}
            data-testid="connector-skeleton"
            className={surfaceVariants({
              className: "flex flex-col animate-pulse",
            })}
          >
            <div className="flex h-14 items-center gap-2.5 px-5">
              <span className="h-5 w-5 shrink-0 rounded-lg bg-muted/50" />
              <span className="h-4 w-24 rounded bg-muted/50" />
            </div>
            <div className="flex h-11 items-center border-t border-border/30 px-5">
              <span className="h-3 w-16 rounded bg-muted/30" />
            </div>
          </div>
        );
      })}
    </div>
  );
}

/** What a list says when it has nothing to show and knows why. */
function ConnectorEmptyState({ message }: { readonly message: string }) {
  const { t } = useTranslation();
  return (
    <div className="flex flex-col items-center gap-3 py-12">
      <img
        src={noConnectorImg}
        alt={t(($) => {
          return $.connectors.catalog.noConnectorsAlt;
        })}
        className="h-20 w-30 object-contain"
      />
      <p className="text-center text-sm text-muted-foreground">{message}</p>
    </div>
  );
}

/**
 * Connected built-in and custom connector accounts. Remote devices and private
 * network resources have their own scopes.
 */
function ConnectorsConnectedPanel({
  connected,
  ready,
  renderCard,
  extras,
  extraCount,
  accountsUnavailable = false,
}: {
  readonly connected: readonly DirectoryCatalogItem[];
  readonly ready: boolean;
  readonly renderCard: (connector: DirectoryCatalogItem) => ReactNode;
  readonly extras: ReactNode;
  readonly extraCount: number;
  readonly accountsUnavailable?: boolean;
}) {
  const { t } = useTranslation();
  if (accountsUnavailable) {
    return (
      <ConnectorEmptyState
        message={t(($) => {
          return $.connectors.accounts.accountsUnavailable;
        })}
      />
    );
  }
  if (!ready) {
    return <ConnectorCardSkeletons />;
  }
  if (connected.length + extraCount === 0) {
    return (
      <ConnectorEmptyState
        message={t(($) => {
          return $.connectors.catalog.empty.connected;
        })}
      />
    );
  }
  return (
    <div
      data-testid="connectors-connected-grid"
      className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3"
    >
      {connected.map(renderCard)}
      {extras}
    </div>
  );
}

function connectorLabelForSlug(
  connectors: readonly PlatformConnectorCatalogStatusItem[],
  connectorSlug: ConnectorSlug | null,
): string | null {
  if (!connectorSlug) {
    return null;
  }
  return (
    connectors.find((connector) => {
      return connector.slug === connectorSlug;
    })?.label ?? connectorSlug
  );
}

interface SettingsConnectorCardProps {
  readonly signals: DirectoryCardSignals;
}

function ConnectorCatalogHeader() {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);

  const count = useLastLoadable(connectorDirectoryPageSignals.catalogCount$);
  const connectorCatalogCount = count.state === "hasData" ? count.data : null;
  const remote = isRemoteAccessScope(useGet(connectorsScope$));
  const catalogDescription =
    connectorCatalogCount !== null
      ? t(
          ($) => {
            return $.connectors.catalog.myOkouDescriptionWithCount;
          },
          { value: numberFormat.format(connectorCatalogCount) },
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
        </div>
      </div>
    </header>
  );
}

function SettingsConnectorCard({ signals }: SettingsConnectorCardProps) {
  const connector = signals.connector;
  const targets = useLastLoadable(signals.targets$);
  const hasAccounts =
    targets.state === "hasData" &&
    targets.data.has(`builtin:${connector.slug}`);
  const inventoryStatus = connectorInventoryStatus(targets.state);
  const polling = useGet(signals.polling$);
  const { connecting, accountConnectHandlers } =
    useBuiltinConnectorConnectHandlers();
  const busy = polling || connecting;
  const openAccountManager = useSet(signals.openAccountManager$);
  const manageAccess = useSet(signals.manageAccess$);
  const accessButton = (
    <ConnectorAccessButton
      connectorSlug={connector.slug}
      connectorLabel={connector.label}
      hasPermissions={connector.permissionSummary.hasPermissions}
      allowAccessIncrease={inventoryStatus === "ready" && hasAccounts}
      onClick={manageAccess}
    />
  );
  return (
    <ConnectorCard
      variant="accounts"
      connector={connector}
      hasAccounts={hasAccounts}
      inventoryStatus={inventoryStatus}
      busy={busy}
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
  const connectorLabel = connectorLabelForSlug(
    catalogItemsLoadable.data,
    connectorSlug,
  );
  if (!connectorLabel) {
    return null;
  }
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
  const filteredCatalogItemsLoadable = useLoadable(directoryCatalogItems$);
  const catalogStatusLoadable = useLastLoadable(connectorCatalogDiscovery$);
  const search = useGet(connectorsSearch$);
  const categoryFilter = useGet(connectorsCategoryFilter$);
  const filteredConnectors =
    filteredCatalogItemsLoadable.state === "hasData"
      ? filteredCatalogItemsLoadable.data
      : [];
  const categoryMetadata = connectorCategoryLabels([
    ...Object.keys(discoveryCategoryCounts(catalogStatusLoadable) ?? {}),
    ...filteredConnectors.map((connector) => {
      return connector.category;
    }),
  ]);
  const otherCategoryLabel = t(($) => {
    return $.connectors.catalog.otherCategory;
  });
  const browse = buildConnectorsBrowseModel({
    catalogItems: filteredConnectors,
    categoryMetadata,
    categoryCounts: discoveryCategoryCounts(catalogStatusLoadable),
    otherCategoryLabel,
    headLabel: t(($) => {
      return $.connectors.catalog.shelf.top;
    }),
    search,
    categoryFilter,
    ready: filteredCatalogItemsLoadable.state === "hasData",
  });

  return (
    <ConnectorsBuiltinPanel
      browse={browse}
      renderCard={renderDirectoryCard}
      fallback={<BuiltinDirectoryFallback />}
    />
  );
}

function BuiltinDirectoryFallback() {
  const { t } = useTranslation();
  const catalog = useLoadable(directoryCatalogItems$);
  const discovery = useLastLoadable(connectorCatalogDiscovery$);
  if (catalog.state !== "hasData") {
    return <ConnectorCardSkeletons />;
  }
  const metadata = connectorCategoryLabels([
    ...Object.keys(discoveryCategoryCounts(discovery) ?? {}),
    ...catalog.data.map((connector) => {
      return connector.category;
    }),
  ]);
  return renderBuiltinList({
    loadingState: catalog.state,
    grouped: groupConnectorsByCategory(
      catalog.data,
      metadata,
      t(($) => {
        return $.connectors.catalog.otherCategory;
      }),
    ),
    renderCard: renderDirectoryCard,
  });
}

function ConnectedDirectoryPanel() {
  const catalog = useLoadable(directoryCatalogItems$);
  const targets = useLastLoadable(connectedConnectorTargetKeys$);
  const inventoryStatus = connectorInventoryStatus(targets.state);
  const custom = directoryCustomConnectors(
    useLastLoadable(filteredDirectoryCustomConnectors$),
    targets,
  );
  const isAdmin = useLastResolved(isOrgAdmin$) ?? false;
  const connected =
    catalog.state === "hasData"
      ? catalog.data.filter((connector) => {
          return (
            targets.state === "hasData" &&
            targets.data.has(`builtin:${connector.slug}`)
          );
        })
      : [];
  return (
    <ConnectorsConnectedPanel
      connected={connected}
      ready={catalog.state === "hasData" && inventoryStatus !== "loading"}
      accountsUnavailable={inventoryStatus === "unavailable"}
      renderCard={renderDirectoryCard}
      extraCount={custom.connected.length}
      extras={
        custom.connected.length > 0 ? (
          <CustomConnectorGrid
            connectors={custom.connected}
            isAdmin={isAdmin}
            className="contents"
          />
        ) : null
      }
    />
  );
}

function ConnectorsCurrentScopeContent({
  covered,
}: {
  readonly covered: boolean;
}) {
  const scope = useGet(connectorsScope$);
  if (isRemoteAccessScope(scope)) {
    return <RemoteAccessDirectory scope={scope} covered={covered} />;
  }
  if (scope === "connected") {
    return <ConnectedDirectoryPanel />;
  }
  return <ConnectorsDirectoryContent builtin={<BuiltinDirectoryPanel />} />;
}

function RemoteNetworkDialogs({
  compactSettings,
  network,
  session,
}: {
  readonly compactSettings: boolean;
  readonly network: boolean;
  readonly session: string | null;
}) {
  return (
    <DialogFlow
      key={session}
      maxWidth={compactSettings ? "lg" : "2xl"}
      height={compactSettings ? "content" : 600}
    >
      {network ? <RemoteNetworkPage /> : <RemoteResourcePage />}
    </DialogFlow>
  );
}

function RemoteAccessDialogs() {
  const settingsEnabled = useLastResolved(privateNetworkSettingsEnabled$);
  const networkLocation = useGet(remoteNetworkLocation$);
  const scope = useGet(connectorsScope$);
  const session = useGet(authenticatedSessionKey$);
  const setup = useGet(remoteSetup$);
  const resource = useGet(remoteResource$);
  const network = useGet(remoteNetworkPage$);
  const unifiedNetworkDialog = useLastResolved(privateNetworkDialogEnabled$);
  const devices = useLastResolved(remoteDevicesEnabled$);
  const creating = useGet(remoteDeviceCreation$);
  const deviceId = useGet(selectedRemoteDeviceId$);
  const compactSettings = Boolean(
    settingsEnabled && (resource || networkLocation?.id),
  );
  if (network === "provider" && unifiedNetworkDialog) {
    return <PrivateNetworkDialog key={session} />;
  }
  if (network || (scope === "private-network" && resource)) {
    return (
      <RemoteNetworkDialogs
        compactSettings={compactSettings}
        network={Boolean(network)}
        session={session}
      />
    );
  }
  if (devices && scope === "remote-control" && (deviceId || creating)) {
    return (
      <DialogFlow
        key={session}
        maxWidth={creating ? "md" : "xl"}
        height={creating ? "content" : 600}
        finalFocus={() => {
          return (
            document.getElementById(`remote-device-${deviceId}`) ??
            document.getElementById("remote-directory-add")
          );
        }}
      >
        {creating ? (
          <CreateRemoteDeviceDialog />
        ) : setup ? (
          <RemoteConnectionSetup />
        ) : resource ? (
          <RemoteResourcePage />
        ) : (
          <SelectedRemoteDevice />
        )}
      </DialogFlow>
    );
  }
  return setup ? (
    <RemoteConnectionSetup />
  ) : resource ? (
    <RemoteResourcePage />
  ) : null;
}

export function ConnectorsPage() {
  const setup = useGet(remoteSetup$);
  const resource = useGet(remoteResource$);
  const network = useGet(remoteNetworkPage$);
  return (
    <>
      <ConnectorsDirectoryPage
        covered={Boolean(network || setup || resource)}
      />
      <RemoteAccessDialogs />
    </>
  );
}

function ConnectorsDirectoryPage({ covered }: { readonly covered: boolean }) {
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
            <ConnectorsCurrentScopeContent covered={covered} />
          </div>
        </PageScrollArea>
      </main>

      <BuiltinConnectorAccountDialogs />
      <DirectoryCustomDialogs />
      <ConnectorAccountNameDialog />
      <ManagedConnectorAccessDialog />
    </div>
  );
}

function DirectoryCustomDialogs() {
  return <CustomConnectorDirectoryDialogs />;
}
