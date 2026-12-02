import type { KeyboardEvent, ReactNode } from "react";
import type { ArtifactCatalogCategory } from "@okouai/api-contracts/contracts/artifact-catalog";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useLoadable,
  useLoadableState,
  useSet,
} from "ccstate-react";
import {
  ArrowDown,
  ArrowUp,
  File,
  LayoutGrid,
  List,
  Loader2,
  Search,
  Star,
  X,
} from "lucide-react";
import {
  Button,
  Input,
  Skeleton,
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
  Tabs,
  TabsContent,
  TabsList,
  TabsTrigger,
  Toggle,
  ToggleGroup,
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
  cn,
} from "@okouai/ui";
import { useTranslation } from "react-i18next";

import { now } from "../../lib/time.ts";
import { artifactCatalogViewportRef$ } from "../../signals/artifact-deletion.ts";
import { artifactCatalogSidebar } from "../../signals/artifacts-page/artifact-catalog-instance.ts";
import {
  artifactCatalog$,
  artifactCatalogContent$,
  artifactCatalogFirstPage$,
  artifactCatalogPagingState$,
  artifactCatalogSearch$,
  artifactCatalogDirection$,
  artifactLibraryCollection$,
  setArtifactLibraryCollection$,
  loadMoreArtifactCatalog$,
  loadMoreArtifactCatalogNearEnd$,
  openArtifact$,
  reloadArtifactCatalog$,
  rememberArtifactCatalogTrigger$,
  scrollArtifactCardIntoViewRef$,
  selectedArtifactCatalogCategory$,
  selectedArtifactCatalogKind$,
  setArtifactCatalogCategory$,
  setArtifactCatalogSearch$,
  setArtifactCatalogDirection$,
} from "../../signals/artifacts-page/artifact-catalog-signals.ts";
import {
  artifactLibraryView$,
  setArtifactLibraryView$,
  type ArtifactLibraryView as LibraryView,
} from "../../signals/artifacts-page/artifact-library-view.ts";
import type {
  ArtifactCatalogPageNode,
  CatalogArtifact,
  CatalogFavorite,
} from "../../signals/artifacts-page/create-artifact-catalog-signals.ts";
import { artifactFavoritesEnabled$ } from "../../signals/artifact-favorites.ts";
import { ArtifactDeleteMoreMenu } from "../okou-page/artifact-deletion.tsx";
import { ArtifactFavoriteMenuItem } from "../okou-page/artifact-favorite-menu-item.tsx";
import {
  displayCalendarDayFormat$,
  displayExactDateTimeFormat$,
  displayLongDateFormat$,
  displayMediumDateFormat$,
} from "../../signals/locale-formatters.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { ChatThreadSidebarShell } from "../okou-page/chat-thread-sidebar-shell.tsx";
import {
  ArtifactCatalogCover,
  artifactGalleryKind,
  artifactKindIcon,
  useArtifactKindLabel,
} from "./artifact-catalog-cover.tsx";
import {
  ArtifactCatalogRowActions,
  ArtifactCatalogRowDeleteDialog,
} from "./artifact-catalog-row-actions.tsx";
import { ArtifactCatalogSidebar } from "./artifact-catalog-sidebar.tsx";
import { PageScrollArea } from "../components/page-scroll-area.tsx";

const LIBRARY_GRID_CLASS_NAME =
  "grid grid-cols-[repeat(auto-fill,minmax(min(100%,240px),1fr))] gap-x-5 gap-y-6";

function useCategoryOptions() {
  const { t } = useTranslation();
  return [
    {
      value: "all",
      label: t(($) => {
        return $.artifacts.library.categories.all;
      }),
    },
    {
      value: "document",
      label: t(($) => {
        return $.artifacts.library.categories.document;
      }),
    },
    {
      value: "presentation",
      label: t(($) => {
        return $.artifacts.library.categories.presentation;
      }),
    },
    {
      value: "website",
      label: t(($) => {
        return $.artifacts.library.categories.website;
      }),
    },
    {
      value: "spreadsheet",
      label: t(($) => {
        return $.artifacts.library.categories.spreadsheet;
      }),
    },
    {
      value: "image",
      label: t(($) => {
        return $.artifacts.library.categories.image;
      }),
    },
    {
      value: "video",
      label: t(($) => {
        return $.artifacts.library.categories.video;
      }),
    },
    {
      value: "audio",
      label: t(($) => {
        return $.artifacts.library.categories.audio;
      }),
    },
    {
      value: "other",
      label: t(($) => {
        return $.artifacts.library.categories.other;
      }),
    },
  ] satisfies { value: ArtifactCatalogCategory | "all"; label: string }[];
}

function ArtifactTimestamp({ value }: { readonly value: string }) {
  const exactFormat = useLastResolved(displayExactDateTimeFormat$);
  const dateFormat = useLastResolved(displayMediumDateFormat$);
  if (!exactFormat || !dateFormat) {
    return null;
  }
  const date = new Date(value);
  const exact = exactFormat.format(date);
  return (
    <Tooltip>
      <TooltipTrigger render={<time dateTime={value} title={exact} />}>
        {dateFormat.format(date)}
      </TooltipTrigger>
      <TooltipContent>{exact}</TooltipContent>
    </Tooltip>
  );
}

function moveArtifactFocus(event: KeyboardEvent<HTMLElement>) {
  if (event.key !== "ArrowDown" && event.key !== "ArrowUp") {
    return;
  }
  const targets = event.currentTarget
    .closest("[data-artifact-library-results]")
    ?.querySelectorAll<HTMLElement>("[data-artifact-open]");
  if (!targets) {
    return;
  }
  const controls = Array.from(targets);
  const next =
    controls[
      controls.indexOf(event.currentTarget) +
        (event.key === "ArrowDown" ? 1 : -1)
    ];
  if (next) {
    // Preserve catalog preview navigation across date groups and both views.
    event.preventDefault();
    next.focus();
  }
}

function useArtifactPreview(artifact: CatalogArtifact) {
  const { t } = useTranslation();
  const openArtifact = useSet(openArtifact$);
  const signal = useGet(pageSignal$);
  const rememberTrigger = useSet(rememberArtifactCatalogTrigger$);
  return {
    label: t(
      ($) => {
        return $.artifacts.catalog.cardPreview;
      },
      { title: artifact.title },
    ),
    open: (trigger: HTMLElement) => {
      rememberTrigger(trigger);
      detach(
        openArtifact(artifact.id, signal),
        Reason.DomCallback,
        "open library artifact",
      );
    },
  };
}

function ArtifactLibraryCard({
  artifact,
  selected,
  scrollIntoView,
}: {
  readonly artifact: CatalogArtifact;
  readonly selected: boolean;
  readonly scrollIntoView: boolean;
}) {
  const preview = useArtifactPreview(artifact);
  const scrollTargetRef = useSet(scrollArtifactCardIntoViewRef$);
  const displayKind = artifactGalleryKind(artifact);
  const kindLabel = useArtifactKindLabel(displayKind);
  const controlClassName =
    "group col-span-2 col-start-1 row-span-2 row-start-1 block w-full min-w-0 rounded-surface text-left no-underline outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2";
  const content = (
    <>
      <ArtifactCatalogCover artifact={artifact} />
      <span
        className={cn(
          "mt-3 flex h-8 min-w-0 items-center pl-4 text-sm font-medium text-foreground",
          artifact.favorited !== undefined ? "pr-24" : "pr-16",
        )}
      >
        <span className="truncate">{artifact.title}</span>
      </span>
    </>
  );
  return (
    <article
      ref={scrollIntoView ? scrollTargetRef : undefined}
      data-artifact-id={artifact.id}
      aria-label={artifact.title}
      data-state={selected ? "selected" : undefined}
      className="group/artifact grid min-w-0 grid-cols-[minmax(0,1fr)_auto] grid-rows-[auto_2rem_auto] items-center rounded-surface p-1 data-[state=selected]:bg-state-selected"
    >
      {artifact.kind === "shared-thread" ? (
        <a
          href={`/share/threads/${encodeURIComponent(artifact.sharedThreadId)}`}
          target="_blank"
          rel="noopener noreferrer"
          aria-label={preview.label}
          data-artifact-open
          className={controlClassName}
          onKeyDown={moveArtifactFocus}
        >
          {content}
        </a>
      ) : (
        <button
          type="button"
          aria-label={preview.label}
          aria-current={selected ? "true" : undefined}
          data-artifact-open
          className={controlClassName}
          onKeyDown={moveArtifactFocus}
          onClick={(event) => {
            preview.open(event.currentTarget);
          }}
        >
          {content}
        </button>
      )}
      <div className="col-start-2 row-start-2 mr-4">
        <ArtifactCatalogRowActions
          artifact={artifact}
          verifyOwnership={artifact.favoritedAt !== undefined}
        />
      </div>
      <div className="col-span-2 row-start-3 mx-4 mb-3 mt-1 flex min-w-0 items-center gap-1.5 text-xs text-muted-foreground">
        <span className="truncate">{kindLabel}</span>
        <span aria-hidden="true">·</span>
        <span className="shrink-0">
          <ArtifactTimestamp
            value={artifact.favoritedAt ?? artifact.createdAt}
          />
        </span>
      </div>
    </article>
  );
}

function ArtifactLibraryRow({
  artifact,
  selected,
  scrollIntoView,
}: {
  readonly artifact: CatalogArtifact;
  readonly selected: boolean;
  readonly scrollIntoView: boolean;
}) {
  const preview = useArtifactPreview(artifact);
  const scrollTargetRef = useSet(scrollArtifactCardIntoViewRef$);
  const displayKind = artifactGalleryKind(artifact);
  const kindLabel = useArtifactKindLabel(displayKind);
  const content = (
    <>
      <span
        aria-hidden="true"
        className="flex size-9 shrink-0 items-center justify-center rounded-lg bg-nested-fill text-muted-foreground"
      >
        {artifactKindIcon(displayKind, 18)}
      </span>
      <span className="min-w-0 flex-1 truncate text-sm font-medium text-foreground">
        {artifact.title}
      </span>
    </>
  );
  const controlClassName =
    "flex min-w-0 w-full items-center gap-3 rounded-sm py-2 text-left no-underline outline-none focus-visible:ring-2 focus-visible:ring-ring";
  return (
    <TableRow
      ref={scrollIntoView ? scrollTargetRef : undefined}
      data-artifact-id={artifact.id}
      data-state={selected ? "selected" : undefined}
      className="group/artifact cursor-default hover:bg-state-hover/60 data-[state=selected]:bg-state-selected"
      onClick={(event) => {
        if (
          event.target instanceof Element &&
          event.target.closest("button,a")
        ) {
          return;
        }
        const trigger = event.currentTarget.querySelector<HTMLElement>(
          "[data-artifact-open]",
        );
        trigger?.click();
      }}
    >
      <TableCell className="px-3 py-1">
        {artifact.kind === "shared-thread" ? (
          <a
            href={`/share/threads/${encodeURIComponent(artifact.sharedThreadId)}`}
            target="_blank"
            rel="noopener noreferrer"
            aria-label={preview.label}
            data-artifact-open
            className={controlClassName}
            onKeyDown={moveArtifactFocus}
          >
            {content}
          </a>
        ) : (
          <button
            type="button"
            aria-label={preview.label}
            aria-current={selected ? "true" : undefined}
            data-artifact-open
            className={controlClassName}
            onKeyDown={moveArtifactFocus}
            onClick={(event) => {
              preview.open(event.currentTarget);
            }}
          >
            {content}
          </button>
        )}
      </TableCell>
      <TableCell className="hidden px-3 py-3 text-xs text-muted-foreground @3xl:table-cell">
        <ArtifactTimestamp value={artifact.favoritedAt ?? artifact.createdAt} />
      </TableCell>
      <TableCell className="hidden truncate px-3 py-3 text-xs text-muted-foreground @4xl:table-cell">
        {kindLabel}
      </TableCell>
      <TableCell
        className="px-2 py-2 text-right"
        onClick={(event) => {
          // Menu actions belong to the row menu, not the preview hit area.
          event.stopPropagation();
        }}
      >
        <ArtifactCatalogRowActions
          artifact={artifact}
          verifyOwnership={artifact.favoritedAt !== undefined}
        />
      </TableCell>
    </TableRow>
  );
}

function ArtifactLibrarySearch() {
  const { t } = useTranslation();
  const loading = useLoadableState(artifactCatalog$) === "loading";
  const search = useGet(artifactCatalogSearch$);
  const setSearch = useSet(setArtifactCatalogSearch$);
  const signal = useGet(pageSignal$);
  const SearchIcon = loading ? Loader2 : Search;
  const updateSearch = (value: string) => {
    detach(
      setSearch(value, signal),
      Reason.DomCallback,
      "search artifact library",
    );
  };
  return (
    <div className="relative min-w-40 flex-1 @3xl:max-w-72">
      <SearchIcon
        aria-hidden="true"
        className={cn(
          "pointer-events-none absolute left-3 top-1/2 size-4 -translate-y-1/2 text-muted-foreground",
          loading && "animate-spin",
        )}
      />
      <Input
        type="search"
        value={search}
        aria-label={t(($) => {
          return $.artifacts.library.search;
        })}
        placeholder={t(($) => {
          return $.artifacts.library.search;
        })}
        className="h-9 pl-9 pr-9"
        onChange={(event) => {
          updateSearch(event.currentTarget.value);
        }}
      />
      {search && (
        <Button
          type="button"
          variant="quiet"
          size="icon-sm"
          className="absolute right-1 top-1/2 size-7 -translate-y-1/2"
          aria-label={t(($) => {
            return $.artifacts.library.clearSearch;
          })}
          onClick={() => {
            updateSearch("");
          }}
        >
          <X size={14} />
        </Button>
      )}
    </div>
  );
}

function ArtifactLibrarySort() {
  const { t } = useTranslation();
  const direction = useGet(artifactCatalogDirection$);
  const setDirection = useSet(setArtifactCatalogDirection$);
  const Icon = direction === "asc" ? ArrowUp : ArrowDown;
  const content = (
    <>
      {t(($) => {
        return $.artifacts.library.created;
      })}
      <span className="sr-only">
        {" "}
        {direction === "asc"
          ? t(($) => {
              return $.artifacts.library.sortDescending;
            })
          : t(($) => {
              return $.artifacts.library.sortAscending;
            })}
      </span>
      <Icon className="size-3.5" aria-hidden="true" />
    </>
  );
  const toggle = () => {
    setDirection(direction === "asc" ? "desc" : "asc");
  };
  return (
    <Button
      type="button"
      variant="neutral"
      className="shrink-0"
      onClick={toggle}
    >
      {content}
    </Button>
  );
}

function ArtifactLibraryViewToggle({ view }: { readonly view: LibraryView }) {
  const { t } = useTranslation();
  const setView = useSet(setArtifactLibraryView$);
  const signal = useGet(pageSignal$);
  return (
    <ToggleGroup<LibraryView>
      value={[view]}
      aria-label={t(($) => {
        return $.artifacts.library.view;
      })}
      className="h-9 shrink-0 gap-1"
      onValueChange={(values) => {
        const next = values[0];
        if (next) {
          detach(
            setView(next, signal),
            Reason.DomCallback,
            "change artifact library view",
          );
        }
      }}
    >
      <Toggle
        value="grid"
        variant="filter"
        className="size-9 p-0"
        aria-label={t(($) => {
          return $.artifacts.library.gridView;
        })}
      >
        <LayoutGrid className="size-4" aria-hidden="true" />
      </Toggle>
      <Toggle
        value="list"
        variant="filter"
        className="size-9 p-0"
        aria-label={t(($) => {
          return $.artifacts.library.listView;
        })}
      >
        <List className="size-4" aria-hidden="true" />
      </Toggle>
    </ToggleGroup>
  );
}

function ArtifactLibraryCollectionToggle() {
  const { t } = useTranslation();
  const enabled = useLoadable(artifactFavoritesEnabled$);
  const collection = useGet(artifactLibraryCollection$);
  const setCollection = useSet(setArtifactLibraryCollection$);
  if (enabled.state !== "hasData" || !enabled.data) {
    return null;
  }
  return (
    <ToggleGroup<"all" | "favorites">
      value={[collection]}
      aria-label={t(($) => {
        return $.artifacts.favorites.collections;
      })}
      className="w-fit gap-1"
      onValueChange={(values) => {
        const next = values[0];
        if (next) {
          setCollection(next);
        }
      }}
    >
      <Toggle value="all" variant="filter">
        {t(($) => {
          return $.artifacts.favorites.yourArtifacts;
        })}
      </Toggle>
      <Toggle value="favorites" variant="filter">
        <Star aria-hidden="true" className="size-4" />
        {t(($) => {
          return $.artifacts.favorites.title;
        })}
      </Toggle>
    </ToggleGroup>
  );
}

function UnavailableFavorite({
  favorite,
  view,
}: {
  readonly favorite: CatalogFavorite;
  readonly view: LibraryView;
}) {
  const { t } = useTranslation();
  const title = t(($) => {
    return $.artifacts.favorites.unavailable;
  });
  const actions = (
    <ArtifactDeleteMoreMenu>
      <ArtifactFavoriteMenuItem artifactId={favorite.artifactId} favorited />
    </ArtifactDeleteMoreMenu>
  );
  if (view === "list") {
    return (
      <TableRow aria-label={title} className="hover:bg-state-hover/60">
        <TableCell className="px-3 py-3 text-sm text-muted-foreground">
          <span className="flex items-center gap-3">
            <File aria-hidden="true" className="size-5" />
            {title}
          </span>
        </TableCell>
        <TableCell className="hidden @3xl:table-cell" />
        <TableCell className="hidden @4xl:table-cell" />
        <TableCell className="px-2 py-2 text-right">{actions}</TableCell>
      </TableRow>
    );
  }
  return (
    <article aria-label={title} className="min-w-0 rounded-surface p-1">
      <div className="flex aspect-[16/10] items-center justify-center rounded-surface bg-gray-50 text-muted-foreground">
        <File aria-hidden="true" className="size-9" />
      </div>
      <div className="mt-3 flex h-8 items-center gap-3 px-4 text-sm text-muted-foreground">
        <span className="min-w-0 flex-1 truncate">{title}</span>
        {actions}
      </div>
    </article>
  );
}

function ArtifactLibraryToolbar({ view }: { readonly view: LibraryView }) {
  const { t } = useTranslation();
  const options = useCategoryOptions();
  const legacyKind = useGet(selectedArtifactCatalogKind$);
  const collection = useGet(artifactLibraryCollection$);
  const setCategory = useSet(setArtifactCatalogCategory$);
  return (
    // The toolbar stands above the scroll region instead of being pinned inside
    // it, so it paints no fill of its own over the workspace canvas.
    <div className="shrink-0 space-y-5 px-4 pt-6 md:px-8 md:pt-8">
      <div className="flex flex-wrap items-center gap-2">
        <h1 className="basis-full pb-1 text-xl font-semibold tracking-tight @3xl:basis-auto @3xl:flex-1 @3xl:pb-0">
          {t(($) => {
            return $.artifacts.title;
          })}
        </h1>
        <ArtifactLibrarySearch />
        <ArtifactLibraryViewToggle view={view} />
        {collection !== "favorites" && <ArtifactLibrarySort />}
      </div>
      <ArtifactLibraryCollectionToggle />
      <div className="min-w-0 overflow-x-auto pb-1">
        <TabsList
          aria-label={t(($) => {
            return $.artifacts.library.type;
          })}
          className="h-10 w-max min-w-full justify-start gap-5 rounded-none border-b border-divider bg-transparent p-0"
        >
          {options.map((option) => {
            return (
              <TabsTrigger
                key={option.value}
                value={option.value}
                className="rounded-none border-b border-transparent px-0 data-active:border-foreground data-active:bg-transparent data-active:shadow-none not-data-active:hover:bg-transparent focus-visible:ring-inset"
                onClick={() => {
                  // All also clears a kind filter retained by an older link.
                  if (option.value === "all" && legacyKind) {
                    setCategory(null);
                  }
                }}
              >
                {option.label}
              </TabsTrigger>
            );
          })}
        </TabsList>
      </div>
    </div>
  );
}

interface ArtifactLibraryLayout {
  readonly view: LibraryView;
  readonly selectedId: string | null;
  readonly scrollTargetId?: string | null;
}

function ArtifactLibraryItem({
  artifact,
  layout,
}: {
  readonly artifact: CatalogArtifact;
  readonly layout: ArtifactLibraryLayout;
}) {
  const selected = layout.selectedId === artifact.id;
  const scrollIntoView = layout.scrollTargetId === artifact.id;
  return layout.view === "grid" ? (
    <ArtifactLibraryCard
      artifact={artifact}
      selected={selected}
      scrollIntoView={scrollIntoView}
    />
  ) : (
    <ArtifactLibraryRow
      artifact={artifact}
      selected={selected}
      scrollIntoView={scrollIntoView}
    />
  );
}

/** The table head and column sizes; pages render their rows as children. */
function ArtifactLibraryTable({
  favorites,
  hasFavoriteStatus,
  children,
}: {
  readonly favorites: boolean;
  readonly hasFavoriteStatus: boolean;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  const direction = useGet(artifactCatalogDirection$);
  return (
    <Table className="min-w-0">
      <colgroup>
        <col />
        <col className="hidden w-36 @3xl:table-column" />
        <col className="hidden w-28 @4xl:table-column" />
        <col className={hasFavoriteStatus ? "w-24" : "w-12"} />
      </colgroup>
      <TableHeader className="sr-only">
        <TableRow className="hover:bg-transparent">
          <TableHead className="px-3 text-xs font-normal text-muted-foreground">
            {t(($) => {
              return $.artifacts.library.name;
            })}
          </TableHead>
          <TableHead
            aria-sort={
              favorites
                ? "descending"
                : direction === "asc"
                  ? "ascending"
                  : "descending"
            }
            className="hidden px-3 text-xs font-normal text-muted-foreground @3xl:table-cell"
          >
            {t(($) => {
              return favorites
                ? $.artifacts.favorites.favorited
                : $.artifacts.library.created;
            })}
          </TableHead>
          <TableHead className="hidden px-3 text-xs font-normal text-muted-foreground @4xl:table-cell">
            {t(($) => {
              return $.artifacts.library.type;
            })}
          </TableHead>
          <TableHead>
            <span className="sr-only">
              {t(($) => {
                return $.artifacts.actions.more;
              })}
            </span>
          </TableHead>
        </TableRow>
      </TableHeader>
      <TableBody>{children}</TableBody>
    </Table>
  );
}

/** Grid cells or table rows, depending on the view. */
function ArtifactLibraryItems({
  view,
  favorites = false,
  hasFavoriteStatus,
  children,
}: {
  readonly view: LibraryView;
  readonly favorites?: boolean;
  readonly hasFavoriteStatus: boolean;
  readonly children: ReactNode;
}) {
  return view === "grid" ? (
    <div className={LIBRARY_GRID_CLASS_NAME}>{children}</div>
  ) : (
    <ArtifactLibraryTable
      favorites={favorites}
      hasFavoriteStatus={hasFavoriteStatus}
    >
      {children}
    </ArtifactLibraryTable>
  );
}

function ArtifactLibraryEmpty() {
  const { t } = useTranslation();
  const category = useGet(selectedArtifactCatalogCategory$);
  const kind = useGet(selectedArtifactCatalogKind$);
  const search = useGet(artifactCatalogSearch$);
  const setCategory = useSet(setArtifactCatalogCategory$);
  const setSearch = useSet(setArtifactCatalogSearch$);
  const signal = useGet(pageSignal$);
  const collection = useGet(artifactLibraryCollection$);
  const filtered = Boolean(category || kind || search);
  return (
    <div
      role="status"
      className="flex min-h-64 flex-col items-center justify-center gap-2 text-center"
    >
      <File
        size={28}
        className="mb-2 text-muted-foreground"
        aria-hidden="true"
      />
      <h2 className="text-sm font-medium">
        {t(($) => {
          return collection === "favorites"
            ? $.artifacts.favorites.emptyTitle
            : $.artifacts.library.emptyTitle;
        })}
      </h2>
      <p className="text-sm text-muted-foreground">
        {filtered
          ? t(($) => {
              return $.artifacts.library.emptyDescription;
            })
          : t(($) => {
              return collection === "favorites"
                ? $.artifacts.favorites.emptyDescription
                : $.artifacts.catalog.emptyDescription;
            })}
      </p>
      {filtered && (
        <Button
          variant="neutral"
          className="mt-2"
          onClick={() => {
            setCategory(null);
            detach(
              setSearch("", signal),
              Reason.DomCallback,
              "clear artifact library filters",
            );
          }}
        >
          {t(($) => {
            return $.artifacts.library.clearFilters;
          })}
        </Button>
      )}
    </div>
  );
}

interface ArtifactDateGroup {
  readonly day: number;
  readonly date: Date;
}

function calendarDay(date: Date, formatter: Intl.DateTimeFormat): number {
  const parts = formatter.formatToParts(date);
  const component = (type: "year" | "month" | "day") => {
    return Number(
      parts.find((part) => {
        return part.type === type;
      })!.value,
    );
  };
  // Compare calendar components, not elapsed 24-hour periods across DST.
  return Date.UTC(component("year"), component("month") - 1, component("day"));
}

/** The distinct calendar days of a page, in server order. */
function pageDateGroups(
  node: ArtifactCatalogPageNode,
  formatter: Intl.DateTimeFormat,
): ArtifactDateGroup[] {
  const groups: ArtifactDateGroup[] = [];
  for (const createdAt of node.createdAt) {
    const date = new Date(createdAt);
    const day = calendarDay(date, formatter);
    // The server orders by creation time, so a day's artifacts are adjacent.
    if (groups.at(-1)?.day !== day) {
      groups.push({ day, date });
    }
  }
  return groups;
}

function ArtifactLibraryLoading({ view }: { readonly view: LibraryView }) {
  const { t } = useTranslation();
  return (
    <div
      role="status"
      aria-label={t(($) => {
        return $.artifacts.catalog.loading;
      })}
      className={view === "grid" ? LIBRARY_GRID_CLASS_NAME : "space-y-2"}
    >
      {Array.from({ length: 6 }, (_, index) => {
        return view === "grid" ? (
          <div key={index} className="space-y-3">
            <Skeleton className="aspect-[16/10] w-full rounded-surface" />
            <Skeleton className="h-4 w-3/4" />
            <Skeleton className="h-3 w-1/2" />
          </div>
        ) : (
          <Skeleton key={index} className="h-16 w-full" />
        );
      })}
    </div>
  );
}

interface ArtifactLibraryDateLayout extends ArtifactLibraryLayout {
  readonly calendarDayFormat: Intl.DateTimeFormat;
  readonly dateLabelFormat: Intl.DateTimeFormat;
  readonly today: number;
}

/**
 * The cards or rows of one page that fall on `day`. This leaf alone subscribes
 * to the page's artifacts, so a favorite-status refresh renders one page.
 */
function ArtifactLibraryDateGroupItems({
  node,
  day,
  layout,
}: {
  readonly node: ArtifactCatalogPageNode;
  readonly day: number;
  readonly layout: ArtifactLibraryDateLayout;
}) {
  const artifacts = useLastResolved(node.artifacts$);
  if (!artifacts) {
    return null;
  }
  return artifacts
    .filter((artifact) => {
      return (
        calendarDay(new Date(artifact.createdAt), layout.calendarDayFormat) ===
        day
      );
    })
    .map((artifact) => {
      return (
        <ArtifactLibraryItem
          key={artifact.id}
          artifact={artifact}
          layout={layout}
        />
      );
    });
}

/**
 * Continues the open date group with the next pages' artifacts on the same
 * day, inside that group's grid or table.
 */
function ArtifactLibraryDateGroupContinuation({
  node,
  day,
  layout,
}: {
  readonly node: ArtifactCatalogPageNode;
  readonly day: number;
  readonly layout: ArtifactLibraryDateLayout;
}) {
  const next = useGet(node.next$);
  if (!next) {
    return null;
  }
  const groups = pageDateGroups(next, layout.calendarDayFormat);
  if (groups.length > 0 && groups[0]!.day !== day) {
    return null;
  }
  return (
    <>
      <ArtifactLibraryDateGroupItems node={next} day={day} layout={layout} />
      {groups.length <= 1 && (
        <ArtifactLibraryDateGroupContinuation
          node={next}
          day={day}
          layout={layout}
        />
      )}
    </>
  );
}

/** Renders the date groups that start in the pages after `node`. */
function ArtifactLibraryNextDateSections({
  node,
  day,
  layout,
}: {
  readonly node: ArtifactCatalogPageNode;
  readonly day: number | null;
  readonly layout: ArtifactLibraryDateLayout;
}) {
  const next = useGet(node.next$);
  if (!next) {
    return null;
  }
  const groups = pageDateGroups(next, layout.calendarDayFormat);
  const start = groups[0]?.day === day ? 1 : 0;
  return start < groups.length ? (
    <ArtifactLibraryDateSections node={next} start={start} layout={layout} />
  ) : (
    <ArtifactLibraryNextDateSections node={next} day={day} layout={layout} />
  );
}

/**
 * The date groups that start in this page, from its `start`th day. Its last
 * group stays open for the next pages, and the sections after it follow.
 * Nothing here subscribes to the store: appending a page renders only the
 * continuation and next-section slots of the last page.
 */
function ArtifactLibraryDateSections({
  node,
  start,
  layout,
}: {
  readonly node: ArtifactCatalogPageNode;
  readonly start: number;
  readonly layout: ArtifactLibraryDateLayout;
}) {
  const { t } = useTranslation();
  const groups = pageDateGroups(node, layout.calendarDayFormat);
  const open = groups.at(-1);
  return (
    <>
      {groups.slice(start).map((group) => {
        const label =
          group.day === layout.today
            ? t(($) => {
                return $.artifacts.library.today;
              })
            : group.day === layout.today - 86_400_000
              ? t(($) => {
                  return $.artifacts.library.yesterday;
                })
              : layout.dateLabelFormat.format(group.date);
        return (
          <section key={group.day} aria-label={label}>
            <h2 className="mb-3 px-1 text-sm font-medium text-muted-foreground">
              {label}
            </h2>
            <ArtifactLibraryItems
              view={layout.view}
              hasFavoriteStatus={node.hasFavoriteStatus}
            >
              <ArtifactLibraryDateGroupItems
                node={node}
                day={group.day}
                layout={layout}
              />
              {group === open && (
                <ArtifactLibraryDateGroupContinuation
                  node={node}
                  day={group.day}
                  layout={layout}
                />
              )}
            </ArtifactLibraryItems>
          </section>
        );
      })}
      <ArtifactLibraryNextDateSections
        node={node}
        day={open?.day ?? null}
        layout={layout}
      />
    </>
  );
}

function ArtifactLibraryDateGroups({
  node,
  layout,
}: {
  readonly node: ArtifactCatalogPageNode;
  readonly layout: ArtifactLibraryLayout;
}) {
  const calendarDayFormat = useLastResolved(displayCalendarDayFormat$);
  const dateLabelFormat = useLastResolved(displayLongDateFormat$);
  if (!calendarDayFormat || !dateLabelFormat) {
    return null;
  }
  return (
    <TooltipProvider delay={300}>
      <div data-artifact-library-results className="space-y-7">
        <ArtifactLibraryDateSections
          node={node}
          start={0}
          layout={{
            ...layout,
            calendarDayFormat,
            dateLabelFormat,
            today: calendarDay(new Date(now()), calendarDayFormat),
          }}
        />
      </div>
    </TooltipProvider>
  );
}

/** One page of favorites followed by the pages after it. */
function ArtifactLibraryFavoritePage({
  node,
  layout,
}: {
  readonly node: ArtifactCatalogPageNode;
  readonly layout: ArtifactLibraryLayout;
}) {
  return (
    <>
      {node.favorites?.map((favorite) => {
        return favorite.artifact ? (
          <ArtifactLibraryItem
            key={favorite.artifactId}
            artifact={favorite.artifact}
            layout={layout}
          />
        ) : (
          <UnavailableFavorite
            key={favorite.artifactId}
            favorite={favorite}
            view={layout.view}
          />
        );
      })}
      <ArtifactLibraryNextFavoritePage node={node} layout={layout} />
    </>
  );
}

function ArtifactLibraryNextFavoritePage({
  node,
  layout,
}: {
  readonly node: ArtifactCatalogPageNode;
  readonly layout: ArtifactLibraryLayout;
}) {
  const next = useGet(node.next$);
  return next ? (
    <ArtifactLibraryFavoritePage node={next} layout={layout} />
  ) : null;
}

/**
 * Loaded results, rendered page by page from the first page. Appending a page
 * leaves this component and the pages already rendered untouched.
 */
function ArtifactLibraryPages({
  scrollTargetId,
  view,
}: {
  readonly scrollTargetId?: string | null;
  readonly view: LibraryView;
}) {
  const node = useLastResolved(artifactCatalogFirstPage$);
  const open = useGet(artifactCatalogSidebar.open$);
  const detail = useLastLoadable(artifactCatalogSidebar.detail$);
  if (!node) {
    return null;
  }
  const layout: ArtifactLibraryLayout = {
    view,
    selectedId:
      open && detail.state === "hasData" ? (detail.data?.id ?? null) : null,
    scrollTargetId,
  };
  if (node.favorites) {
    return (
      <TooltipProvider delay={300}>
        <div data-artifact-library-results>
          <ArtifactLibraryItems
            view={view}
            favorites
            hasFavoriteStatus={node.hasFavoriteStatus}
          >
            <ArtifactLibraryFavoritePage node={node} layout={layout} />
          </ArtifactLibraryItems>
        </div>
      </TooltipProvider>
    );
  }
  return <ArtifactLibraryDateGroups node={node} layout={layout} />;
}

function ArtifactLibraryResults({
  scrollTargetId,
  view,
}: {
  readonly scrollTargetId?: string | null;
  readonly view: LibraryView;
}) {
  const { t } = useTranslation();
  const content = useLastLoadable(artifactCatalogContent$);
  const reload = useSet(reloadArtifactCatalog$);
  if (content.state === "loading") {
    return <ArtifactLibraryLoading view={view} />;
  }
  if (content.state === "hasError") {
    return (
      <div
        role="alert"
        className="flex min-h-48 flex-col items-center justify-center gap-3 text-sm text-muted-foreground"
      >
        <p>
          {t(($) => {
            return $.artifacts.catalog.error;
          })}
        </p>
        <Button
          variant="neutral"
          onClick={() => {
            reload();
          }}
        >
          {t(($) => {
            return $.artifacts.library.retry;
          })}
        </Button>
      </div>
    );
  }
  if (content.data === "emptyWithMore") {
    return (
      <p
        role="status"
        className="flex min-h-48 items-center justify-center text-sm text-muted-foreground"
      >
        {t(($) => {
          return $.artifacts.favorites.continueBrowsing;
        })}
      </p>
    );
  }
  if (content.data === "empty") {
    return <ArtifactLibraryEmpty />;
  }
  return <ArtifactLibraryPages scrollTargetId={scrollTargetId} view={view} />;
}

function ArtifactLibraryPaging() {
  const { t } = useTranslation();
  const catalog = useLastLoadable(artifactCatalog$);
  const pagingState = useGet(artifactCatalogPagingState$);
  const loadMore = useSet(loadMoreArtifactCatalog$);
  const signal = useGet(pageSignal$);
  if (catalog.state !== "hasData" || catalog.data.nextCursor === null) {
    return null;
  }
  return (
    <div className="flex justify-center pt-6">
      <Button
        variant="neutral"
        disabled={pagingState === "loading"}
        onClick={() => {
          detach(
            loadMore(signal),
            Reason.DomCallback,
            "load more library artifacts",
          );
        }}
      >
        {pagingState === "loading" && (
          <Loader2 className="size-4 animate-spin" />
        )}
        {t(($) => {
          return pagingState === "error"
            ? $.artifacts.library.retry
            : $.artifacts.library.loadMore;
        })}
      </Button>
    </div>
  );
}

/**
 * The results viewport owns the request state behind `aria-busy` and forwards
 * scrolls to the paging command. Its content arrives as children, so a request
 * state change does not re-render the results.
 */
function ArtifactLibraryScrollArea({
  children,
}: {
  readonly children: ReactNode;
}) {
  const viewportRef = useSet(artifactCatalogViewportRef$);
  const busy = useLoadableState(artifactCatalog$) === "loading";
  const loadMoreNearEnd = useSet(loadMoreArtifactCatalogNearEnd$);
  const signal = useGet(pageSignal$);
  return (
    <PageScrollArea
      viewportRef={viewportRef}
      tabIndex={-1}
      onScroll={(event) => {
        detach(
          loadMoreNearEnd(event.currentTarget, signal),
          Reason.DomCallback,
          "load more library artifacts",
        );
      }}
      busy={busy}
      className="px-4 pb-8 pt-4 md:px-8"
    >
      {children}
    </PageScrollArea>
  );
}

/**
 * The category tabs own the selected category. The results arrive as elements
 * created by the page, so a tab change updates the tabs and their panel
 * without re-rendering every loaded card before the new results arrive.
 */
function ArtifactLibraryTabs({
  view,
  children,
}: {
  readonly view: LibraryView;
  readonly children: ReactNode;
}) {
  const category = useGet(selectedArtifactCatalogCategory$) ?? "all";
  const setCategory = useSet(setArtifactCatalogCategory$);
  const options = useCategoryOptions();
  return (
    <Tabs
      value={category}
      onValueChange={(value) => {
        const option = options.find((item) => {
          return item.value === value;
        });
        if (option) {
          setCategory(option.value === "all" ? null : option.value);
        }
      }}
      className="flex min-h-0 flex-1 flex-col"
    >
      <ArtifactLibraryToolbar view={view} />
      <ArtifactLibraryScrollArea>
        <TabsContent value={category}>{children}</TabsContent>
      </ArtifactLibraryScrollArea>
    </Tabs>
  );
}

export function ArtifactLibraryPage({
  animateEntry = true,
  scrollTargetId,
}: {
  readonly animateEntry?: boolean;
  readonly scrollTargetId?: string | null;
}) {
  const open = useGet(artifactCatalogSidebar.open$);
  const view = useLastResolved(artifactLibraryView$) ?? "grid";
  return (
    <ChatThreadSidebarShell
      animateEntry={animateEntry}
      open={open}
      widthKey="artifacts"
      sidebar={<ArtifactCatalogSidebar />}
    >
      <main className="@container flex min-h-0 flex-1 flex-col">
        <ArtifactLibraryTabs view={view}>
          <ArtifactLibraryResults scrollTargetId={scrollTargetId} view={view} />
          <ArtifactLibraryPaging />
        </ArtifactLibraryTabs>
        <ArtifactCatalogRowDeleteDialog />
      </main>
    </ChatThreadSidebarShell>
  );
}
