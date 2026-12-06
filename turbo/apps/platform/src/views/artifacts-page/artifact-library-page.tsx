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
  ChevronDown,
  File,
  Folder,
  LayoutGrid,
  List,
  Loader2,
  Search,
  Star,
  X,
} from "lucide-react";
import {
  Button,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuRadioItemIndicator,
  DropdownMenuTrigger,
  Input,
  RailViewport,
  ScrollArea,
  ScrollBar,
  SegmentControl,
  SegmentControlItem,
  Skeleton,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
  Tabs,
  TabsContent,
  TabsList,
  TabsTrigger,
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
  cn,
  isEditableTarget,
  surfaceVariants,
} from "@okouai/ui";
import { useTranslation } from "react-i18next";

import { now } from "../../lib/time.ts";
import { artifactCatalogViewportRef$ } from "../../signals/artifact-deletion.ts";
import { artifactCatalogSidebar } from "../../signals/artifacts-page/artifact-catalog-instance.ts";
import {
  artifactCatalog$,
  artifactCatalogContent$,
  artifactCatalogContentCollection$,
  artifactCatalogContentIdentity$,
  artifactCatalogPagingState$,
  artifactCatalogQueryIdentity$,
  artifactLibraryResults$,
  emptyArtifactLibraryContentRef$,
  artifactCatalogSearch$,
  artifactCatalogDirection$,
  artifactLibraryCollection$,
  artifactLibraryProjectId$,
  clearArtifactLibraryFilters$,
  closeArtifactCatalogPreview$,
  setArtifactLibraryCollection$,
  setArtifactLibraryProject$,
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
  CatalogArtifact,
  CatalogArtifactSignal,
} from "../../signals/artifacts-page/create-artifact-catalog-signals.ts";
import { artifactFavoritesEnabled$ } from "../../signals/artifact-favorites.ts";
import { chatThreadSidebarWidths$ } from "../../signals/chat-page/chat-thread-sidebar-layout.ts";
import { ArtifactDeleteMoreMenu } from "../okou-page/artifact-deletion.tsx";
import { ArtifactFavoriteMenuItem } from "../okou-page/artifact-favorite-menu-item.tsx";
import {
  displayCalendarDayFormat$,
  displayExactDateTimeFormat$,
  displayLongDateFormat$,
  displayMediumDateFormat$,
} from "../../signals/locale-formatters.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { projects$ } from "../../signals/projects/projects.ts";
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
import {
  PAGE_TOOLBAR_LABEL_CLASS,
  PAGE_TOOLBAR_TRIGGER_CLASS,
} from "../components/page-toolbar.ts";
import {
  emptyArtifactImg,
  emptySearchImg,
} from "../okou-page/platform-assets.ts";
import {
  TEMPLATE_TILE_MEDIA,
  TEMPLATE_TILE_NAME,
  TEMPLATE_TILE_SELECTED,
  TEMPLATE_TILE_SELECTION_FRAME,
} from "../okou-page/template-tile.ts";

// The capability tray's tile grid: one gap both ways, and columns from the
// page's own width so an open preview narrows the grid with it.
const LIBRARY_GRID_CLASS_NAME = "grid gap-3 @xl:grid-cols-2 @2xl:grid-cols-3";

/**
 * List rows are the workflow list's rows: inset in the surface, rounded, and
 * parted by an inset hairline. Rows stand 1px apart and each draws its
 * hairline in the gap above it, so a row's hover or selected fill never runs
 * over a divider. Cells paint the fill, since a table row cannot be rounded.
 */
const LIBRARY_ROW_CELL_CLASS_NAME =
  "relative transition-colors first:rounded-l-xl last:rounded-r-xl before:pointer-events-none before:absolute before:inset-x-0 before:-top-px before:h-px before:bg-divider/50 first:before:left-3 last:before:right-3 in-[tr:first-child]:before:hidden";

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
      <TooltipTrigger render={<time dateTime={value} />}>
        {dateFormat.format(date)}
      </TooltipTrigger>
      {/* Below: above it would cover the title the date belongs to. */}
      <TooltipContent side="bottom">{exact}</TooltipContent>
    </Tooltip>
  );
}

function artifactInNextRow(
  controls: readonly HTMLElement[],
  from: HTMLElement,
  down: boolean,
): HTMLElement | undefined {
  const origin = from.getBoundingClientRect();
  const centre = origin.left + origin.width / 2;
  let best: { control: HTMLElement; row: number; column: number } | undefined;
  for (const control of controls) {
    if (control === from) {
      continue;
    }
    const rect = control.getBoundingClientRect();
    const row = down ? rect.top - origin.bottom : origin.top - rect.bottom;
    if (row < 0) {
      continue;
    }
    const column = Math.abs(rect.left + rect.width / 2 - centre);
    if (
      !best ||
      row < best.row - 1 ||
      (Math.abs(row - best.row) <= 1 && column < best.column)
    ) {
      best = { control, row, column };
    }
  }
  return best?.control;
}

function moveArtifactFocus(event: KeyboardEvent<HTMLElement>) {
  if (
    event.key !== "ArrowDown" &&
    event.key !== "ArrowUp" &&
    event.key !== "ArrowLeft" &&
    event.key !== "ArrowRight"
  ) {
    return;
  }
  // Alt/Cmd+Arrow are browser history and text shortcuts; leave them alone.
  if (event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) {
    return;
  }
  const results = event.currentTarget.closest<HTMLElement>(
    "[data-artifact-library-results]",
  );
  const targets = results?.querySelectorAll<HTMLElement>(
    "[data-artifact-open]",
  );
  if (!targets) {
    return;
  }
  const controls = Array.from(targets);
  const index = controls.indexOf(event.currentTarget);
  const grid = results?.dataset.artifactLibraryResults === "grid";
  const forward = event.key === "ArrowDown" || event.key === "ArrowRight";
  let next: HTMLElement | undefined;
  if (event.key === "ArrowLeft" || event.key === "ArrowRight") {
    // Sideways only means something where the items sit side by side.
    next = grid ? controls[index + (forward ? 1 : -1)] : undefined;
  } else {
    // A grid moves by visual row; a list is one column, so order is enough.
    next = grid
      ? artifactInNextRow(controls, event.currentTarget, forward)
      : controls[index + (forward ? 1 : -1)];
  }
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

interface ArtifactLibraryItemProps {
  readonly entry: CatalogArtifactSignal;
  readonly artifact: CatalogArtifact;
  readonly selected: boolean;
  readonly scrollIntoView: boolean;
  readonly renderDetails: boolean;
}

function ArtifactLibraryCard({
  entry,
  artifact,
  selected,
  scrollIntoView,
  renderDetails,
}: ArtifactLibraryItemProps) {
  const preview = useArtifactPreview(artifact);
  const scrollTargetRef = useSet(scrollArtifactCardIntoViewRef$);
  const displayKind = artifactGalleryKind(artifact);
  const kindLabel = useArtifactKindLabel(displayKind);
  // The card draws the focus ring, so it also takes in the meta line.
  const controlClassName =
    "group col-span-2 col-start-1 row-span-2 row-start-1 block w-full min-w-0 rounded-xl text-left no-underline outline-none";
  // A template tile: the picker's frame, selection edge and caption inset.
  const content = (
    <>
      <span
        className={cn(
          TEMPLATE_TILE_SELECTION_FRAME,
          "block",
          selected && TEMPLATE_TILE_SELECTED,
        )}
      >
        {renderDetails ? (
          <ArtifactCatalogCover artifact={artifact} />
        ) : (
          <span
            className={cn("block aspect-[16/10] w-full", TEMPLATE_TILE_MEDIA)}
          />
        )}
      </span>
      <span
        className={cn(
          // Clears the 32px action buttons at the tile's edge.
          "mt-1 flex h-8 min-w-0 items-center pl-2",
          entry.hasFavoriteStatus ? "pr-18" : "pr-9",
        )}
      >
        <span className={TEMPLATE_TILE_NAME}>{artifact.title}</span>
      </span>
    </>
  );
  return (
    <article
      ref={scrollIntoView ? scrollTargetRef : undefined}
      data-artifact-id={artifact.id}
      aria-label={artifact.title}
      data-state={selected ? "selected" : undefined}
      className="group/artifact group/tile grid min-w-0 grid-cols-[minmax(0,1fr)_auto] grid-rows-[auto_2rem_auto] items-center rounded-xl has-[[data-artifact-open]:focus-visible]:ring-2 has-[[data-artifact-open]:focus-visible]:ring-ring"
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
      <div className="col-start-2 row-start-2">
        {renderDetails && (
          <ArtifactCatalogRowActions
            artifact={artifact}
            favorited$={entry.favorited$}
            verifyOwnership={entry.favoritedAt !== undefined}
          />
        )}
      </div>
      <div className="col-span-2 row-start-3 mx-2 mb-2 flex min-w-0 items-center gap-1.5 text-xs text-muted-foreground">
        <span className="truncate">{kindLabel}</span>
        {renderDetails && (
          <>
            <span aria-hidden="true">·</span>
            <span className="shrink-0">
              <ArtifactTimestamp
                value={entry.favoritedAt ?? artifact.createdAt}
              />
            </span>
          </>
        )}
      </div>
    </article>
  );
}

function ArtifactLibraryRow({
  entry,
  artifact,
  selected,
  scrollIntoView,
  renderDetails,
}: ArtifactLibraryItemProps) {
  const preview = useArtifactPreview(artifact);
  const scrollTargetRef = useSet(scrollArtifactCardIntoViewRef$);
  const displayKind = artifactGalleryKind(artifact);
  const kindLabel = useArtifactKindLabel(displayKind);
  const dateFormat = useLastResolved(displayMediumDateFormat$);
  const content = (
    <>
      <span
        aria-hidden="true"
        className="flex size-8 shrink-0 items-center justify-center rounded-lg bg-nested-fill text-muted-foreground"
      >
        {artifactKindIcon(displayKind, 16)}
      </span>
      <span className="flex min-w-0 flex-1 flex-col gap-0.5">
        <span className="truncate text-sm font-medium text-foreground">
          {artifact.title}
        </span>
        {/* Below @3xl the date and type columns leave; the row keeps both. */}
        <span className="truncate text-xs text-muted-foreground @3xl:hidden">
          {kindLabel}
          {dateFormat && renderDetails
            ? ` · ${dateFormat.format(new Date(entry.favoritedAt ?? artifact.createdAt))}`
            : null}
        </span>
      </span>
    </>
  );
  const controlClassName =
    "flex min-w-0 w-full items-center gap-3 rounded-md py-3 text-left no-underline outline-none focus-visible:ring-2 focus-visible:ring-ring";
  return (
    <TableRow
      ref={scrollIntoView ? scrollTargetRef : undefined}
      data-artifact-id={artifact.id}
      data-state={selected ? "selected" : undefined}
      className="group/artifact cursor-default border-0 hover:bg-transparent hover:[&>td]:bg-state-hover data-[state=selected]:[&>td]:bg-state-selected data-[state=selected]:hover:[&>td]:bg-state-selected-hover"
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
      <TableCell className={cn(LIBRARY_ROW_CELL_CLASS_NAME, "px-3 py-0")}>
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
      <TableCell
        className={cn(
          LIBRARY_ROW_CELL_CLASS_NAME,
          "hidden px-3 py-0 text-xs text-muted-foreground @3xl:table-cell",
        )}
      >
        {renderDetails && (
          <ArtifactTimestamp value={entry.favoritedAt ?? artifact.createdAt} />
        )}
      </TableCell>
      <TableCell
        className={cn(
          LIBRARY_ROW_CELL_CLASS_NAME,
          "hidden px-3 py-0 text-xs text-muted-foreground @3xl:table-cell",
        )}
      >
        {/* Truncates inside the cell: clipping the cell would cut its
            hairline. */}
        <span className="block truncate">{kindLabel}</span>
      </TableCell>
      <TableCell
        className={cn(LIBRARY_ROW_CELL_CLASS_NAME, "py-0 pl-2 pr-3 text-right")}
        onClick={(event) => {
          // Menu actions belong to the row menu, not the preview hit area.
          event.stopPropagation();
        }}
      >
        {renderDetails && (
          <ArtifactCatalogRowActions
            artifact={artifact}
            favorited$={entry.favorited$}
            verifyOwnership={entry.favoritedAt !== undefined}
          />
        )}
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
    // The workflow list's search field, with a spinner in the icon's place
    // while the server query runs. Sharing the row with the scope control, it
    // keeps a fixed, narrower width.
    <div
      data-artifact-search
      className="relative min-w-0 flex-1 @[520px]:max-w-sm @3xl:w-64 @3xl:flex-none"
    >
      <SearchIcon
        size={15}
        aria-hidden="true"
        className={cn(
          "pointer-events-none absolute left-3 top-1/2 z-10 -translate-y-1/2 text-muted-foreground",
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
        className="pl-9 pr-9"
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
          onClick={(event) => {
            // The button unmounts once the query is empty, so hand focus
            // back to the field instead of letting it fall to the body.
            event.currentTarget
              .closest("[data-artifact-search]")
              ?.querySelector("input")
              ?.focus();
            updateSearch("");
          }}
        >
          <X size={14} />
        </Button>
      )}
    </div>
  );
}

function ArtifactLibrarySort({
  disabled = false,
}: {
  readonly disabled?: boolean;
}) {
  const { t } = useTranslation();
  const direction = useGet(artifactCatalogDirection$);
  const setDirection = useSet(setArtifactCatalogDirection$);
  const Icon = direction === "asc" ? ArrowUp : ArrowDown;
  // The workflow list's toolbar trigger: icon first, label from 520px.
  const content = (
    <>
      <Icon size={16} aria-hidden="true" />
      <span className={PAGE_TOOLBAR_LABEL_CLASS}>
        {t(($) => {
          return $.artifacts.library.created;
        })}
      </span>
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
    </>
  );
  const toggle = () => {
    setDirection(direction === "asc" ? "desc" : "asc");
  };
  return (
    <Button
      type="button"
      variant="neutral"
      className={PAGE_TOOLBAR_TRIGGER_CLASS}
      disabled={disabled}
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
    <SegmentControl<LibraryView>
      value={view}
      aria-label={t(($) => {
        return $.artifacts.library.view;
      })}
      className="shrink-0"
      onValueChange={(next) => {
        detach(
          setView(next, signal),
          Reason.DomCallback,
          "change artifact library view",
        );
      }}
    >
      <SegmentControlItem
        value="grid"
        className="aspect-square px-0"
        aria-label={t(($) => {
          return $.artifacts.library.gridView;
        })}
      >
        <LayoutGrid aria-hidden="true" />
      </SegmentControlItem>
      <SegmentControlItem
        value="list"
        className="aspect-square px-0"
        aria-label={t(($) => {
          return $.artifacts.library.listView;
        })}
      >
        <List aria-hidden="true" />
      </SegmentControlItem>
    </SegmentControl>
  );
}

function ArtifactLibraryCollectionToggle() {
  const { t } = useTranslation();
  const enabled = useLoadable(artifactFavoritesEnabled$);
  const collection = useGet(artifactLibraryCollection$);
  const setCollection = useSet(setArtifactLibraryCollection$);
  if (enabled.state === "loading") {
    // Hold the row while the switch resolves so the tabs and results below
    // do not drop by a row once it arrives.
    return <div aria-hidden="true" className="h-9" />;
  }
  if (enabled.state !== "hasData" || !enabled.data) {
    return null;
  }
  return (
    <Button
      type="button"
      variant="neutral"
      className={cn(
        PAGE_TOOLBAR_TRIGGER_CLASS,
        "aria-pressed:bg-state-selected",
      )}
      aria-pressed={collection === "favorites"}
      onClick={() => {
        setCollection(collection === "favorites" ? "all" : "favorites");
      }}
    >
      <Star aria-hidden="true" />
      {t(($) => {
        return $.artifacts.favorites.title;
      })}
    </Button>
  );
}

function ArtifactLibraryProjectFilter() {
  const { t } = useTranslation();
  const projects = useGet(projects$);
  const projectId = useGet(artifactLibraryProjectId$);
  const setProject = useSet(setArtifactLibraryProject$);
  if (projects.length === 0 && !projectId) {
    return null;
  }

  const selected = projects.find(({ id }) => {
    return id === projectId;
  });
  const label = t(($) => {
    return $.artifacts.library.projectFilter;
  });
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <Button
            type="button"
            variant="neutral"
            aria-label={selected ? `${label}: ${selected.name}` : label}
            className={cn(
              PAGE_TOOLBAR_TRIGGER_CLASS,
              "min-w-0 max-w-full shrink",
              projectId && "bg-state-selected",
            )}
          />
        }
      >
        <Folder aria-hidden="true" />
        <span className="min-w-0 max-w-32 truncate">
          {selected?.name ?? label}
        </span>
        <ChevronDown aria-hidden="true" className="size-3.5" />
      </DropdownMenuTrigger>
      <DropdownMenuContent align="start" className="max-w-64">
        <DropdownMenuRadioGroup
          value={projectId ?? ""}
          onValueChange={(value) => {
            setProject(value || null);
          }}
        >
          <DropdownMenuRadioItem value="" closeOnClick>
            <LayoutGrid aria-hidden="true" />
            {t(($) => {
              return $.artifacts.library.allArtifacts;
            })}
            <DropdownMenuRadioItemIndicator />
          </DropdownMenuRadioItem>
          {projects.map((project) => {
            return (
              <DropdownMenuRadioItem
                key={project.id}
                value={project.id}
                closeOnClick
              >
                <Folder aria-hidden="true" />
                <span className="min-w-0 truncate">{project.name}</span>
                <DropdownMenuRadioItemIndicator />
              </DropdownMenuRadioItem>
            );
          })}
        </DropdownMenuRadioGroup>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function UnavailableFavorite({
  artifactId,
  view,
  renderDetails,
}: {
  readonly artifactId: string;
  readonly view: LibraryView;
  readonly renderDetails: boolean;
}) {
  const { t } = useTranslation();
  const title = t(($) => {
    return $.artifacts.favorites.unavailable;
  });
  const actions = renderDetails && (
    <ArtifactDeleteMoreMenu>
      <ArtifactFavoriteMenuItem artifactId={artifactId} favorited />
    </ArtifactDeleteMoreMenu>
  );
  if (view === "list") {
    return (
      <TableRow
        data-artifact-id={artifactId}
        aria-label={title}
        className="border-0 hover:bg-transparent"
      >
        <TableCell
          className={cn(
            LIBRARY_ROW_CELL_CLASS_NAME,
            "px-3 py-0 text-sm text-muted-foreground",
          )}
        >
          <span className="flex items-center gap-3 py-3">
            <span
              aria-hidden="true"
              className="flex size-8 shrink-0 items-center justify-center rounded-lg bg-nested-fill"
            >
              <File className="size-4" />
            </span>
            {title}
          </span>
        </TableCell>
        <TableCell
          className={cn(LIBRARY_ROW_CELL_CLASS_NAME, "hidden @3xl:table-cell")}
        />
        <TableCell
          className={cn(LIBRARY_ROW_CELL_CLASS_NAME, "hidden @3xl:table-cell")}
        />
        <TableCell
          className={cn(
            LIBRARY_ROW_CELL_CLASS_NAME,
            "py-0 pl-2 pr-3 text-right",
          )}
        >
          {actions}
        </TableCell>
      </TableRow>
    );
  }
  return (
    <article
      data-artifact-id={artifactId}
      aria-label={title}
      className="min-w-0"
    >
      <div
        className={cn(
          TEMPLATE_TILE_MEDIA,
          "flex aspect-[16/10] items-center justify-center text-muted-foreground",
        )}
      >
        <File aria-hidden="true" className="size-9" />
      </div>
      <div className="mt-1 flex h-8 items-center gap-3 pl-2 text-sm text-muted-foreground">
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
    // The header and toolbar stand above the scroll region instead of being
    // pinned inside it, so they paint no fill over the workspace canvas. Both
    // follow the connectors page's 900px column and title block. The scope
    // control leads the toolbar row with search and the view controls at its
    // end, and drops above them once the column is too narrow to hold all
    // three.
    <>
      <div className="shrink-0 px-4 pt-0 sm:px-6 md:pt-10">
        <div className="mx-auto w-full max-w-[900px]">
          {/* On a phone the top bar carries the page name. */}
          <div className="hidden min-w-0 md:block">
            <h1 className="text-lg font-semibold tracking-tight text-foreground">
              {t(($) => {
                return $.artifacts.title;
              })}
            </h1>
            <p className="mt-0.5 text-sm text-muted-foreground">
              {t(($) => {
                return $.artifacts.catalog.description;
              })}
            </p>
          </div>
        </div>
      </div>
      <div className="shrink-0 px-4 pt-6 sm:px-6">
        <div className="@container mx-auto flex w-full max-w-[900px] flex-col gap-3">
          <div className="flex flex-col items-start gap-3 @3xl:flex-row @3xl:items-center">
            <div className="flex min-w-0 max-w-full items-center gap-2">
              <ArtifactLibraryProjectFilter />
              <ArtifactLibraryCollectionToggle />
            </div>
            {/* The workflow list's toolbar: search first, controls at the
                end. */}
            <div className="flex w-full items-center gap-2 @3xl:ml-auto @3xl:w-auto">
              <ArtifactLibrarySearch />
              <div className="ml-auto flex shrink-0 items-center gap-2">
                <ArtifactLibraryViewToggle view={view} />
                {/* Stays in the row for Favorites, which keep their own
                    order, so switching collections never slides the search. */}
                <ArtifactLibrarySort disabled={collection === "favorites"} />
              </div>
            </div>
          </div>
          {/* An overlaid scrollbar: a native one would add its own height to the
          band whenever the tabs overflow, and draw a permanent gray bar. */}
          <ScrollArea.Root className="overflow-clip">
            <ScrollArea.Viewport
              // Fade whichever edge still has tabs past it: the overlaid bar is
              // hidden at rest, and a cleanly cut last tab reads as the end.
              className="data-has-overflow-x:overscroll-x-contain not-focus-visible:data-overflow-x-start:mask-l-from-[calc(100%-2.5rem)] not-focus-visible:data-overflow-x-end:mask-r-from-[calc(100%-2.5rem)]"
            >
              <ScrollArea.Content>
                <TabsList
                  variant="plain"
                  aria-label={t(($) => {
                    return $.artifacts.library.type;
                  })}
                  className="w-max justify-start"
                >
                  {options.map((option) => {
                    return (
                      <TabsTrigger
                        key={option.value}
                        value={option.value}
                        className="focus-visible:ring-inset"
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
              </ScrollArea.Content>
            </ScrollArea.Viewport>
            <ScrollBar orientation="horizontal" />
          </ScrollArea.Root>
        </div>
      </div>
    </>
  );
}

function ArtifactLibraryItem({
  entry,
  view,
  ...state
}: Omit<ArtifactLibraryItemProps, "artifact" | "renderDetails"> & {
  readonly view: LibraryView;
}) {
  const renderDetails = useGet(entry.renderDetails$);
  const { artifact } = entry;
  if (!artifact) {
    return (
      <UnavailableFavorite
        artifactId={entry.id}
        view={view}
        renderDetails={renderDetails}
      />
    );
  }
  return view === "grid" ? (
    <ArtifactLibraryCard
      entry={entry}
      artifact={artifact}
      {...state}
      renderDetails={renderDetails}
    />
  ) : (
    <ArtifactLibraryRow
      entry={entry}
      artifact={artifact}
      {...state}
      renderDetails={renderDetails}
    />
  );
}

/** The table head and column sizes, around the rows passed as children. */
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
    // The workflow list's surface; the shared Table's own frame is an 8px
    // gray-300 box that no list page uses.
    <div className={surfaceVariants({ className: "overflow-hidden p-2" })}>
      <table className="-my-px w-full table-fixed border-separate border-spacing-x-0 border-spacing-y-px caption-bottom text-sm">
        <colgroup>
          <col />
          <col className="hidden w-36 @3xl:table-column" />
          <col className="hidden w-28 @3xl:table-column" />
          <col className={hasFavoriteStatus ? "w-24" : "w-14"} />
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
            <TableHead className="hidden px-3 text-xs font-normal text-muted-foreground @3xl:table-cell">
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
      </table>
    </div>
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
  const clearFilters = useSet(clearArtifactLibraryFilters$);
  const signal = useGet(pageSignal$);
  const collection = useGet(artifactLibraryCollection$);
  const project = useGet(artifactLibraryProjectId$);
  const filtered = Boolean(
    category || kind || search || (project && collection === "favorites"),
  );
  const emptyProject = Boolean(project && !filtered);
  return (
    // The workflow list's empty state: a page surface with the product's empty
    // illustration over a title and one sentence.
    <div
      role="status"
      className={surfaceVariants({
        className:
          "flex min-h-[20rem] flex-col items-center justify-center px-6 text-center",
      })}
    >
      <img
        src={filtered ? emptySearchImg : emptyArtifactImg}
        alt=""
        className="h-24 w-36 object-contain"
      />
      <h2 className="mt-3 text-sm font-medium text-foreground">
        {emptyProject
          ? t(($) => {
              return $.artifacts.library.emptyProjectTitle;
            })
          : t(($) => {
              return collection === "favorites" && !project
                ? $.artifacts.favorites.emptyTitle
                : $.artifacts.library.emptyTitle;
            })}
      </h2>
      <p className="mt-1 text-sm text-muted-foreground">
        {filtered
          ? t(($) => {
              return $.artifacts.library.emptyDescription;
            })
          : emptyProject
            ? t(($) => {
                return $.artifacts.library.emptyProjectDescription;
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
          size="sm"
          className="mt-4"
          onClick={() => {
            detach(
              clearFilters(signal),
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
  readonly artifacts: CatalogArtifactSignal[];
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

function groupArtifactsByDate(
  artifacts: readonly CatalogArtifactSignal[],
  formatter: Intl.DateTimeFormat,
): ArtifactDateGroup[] {
  const groups = new Map<number, ArtifactDateGroup>();
  for (const entry of artifacts) {
    // Only the favorites collection, which is not grouped by date, lists
    // unavailable artifacts.
    if (!entry.artifact) {
      continue;
    }
    const date = new Date(entry.artifact.createdAt);
    const day = calendarDay(date, formatter);
    const group = groups.get(day);
    if (group) {
      group.artifacts.push(entry);
    } else {
      groups.set(day, { day, date, artifacts: [entry] });
    }
  }
  return Array.from(groups.values());
}

function ArtifactLibraryLoading({ view }: { readonly view: LibraryView }) {
  const { t } = useTranslation();
  const items = Array.from({ length: 6 }, (_, index) => {
    return index;
  });
  return (
    <div
      role="status"
      aria-label={t(($) => {
        return $.artifacts.catalog.loading;
      })}
    >
      <div className="mb-3 flex h-5 items-center">
        <Skeleton className="h-3.5 w-20" />
      </div>
      {view === "grid" ? (
        <div className={LIBRARY_GRID_CLASS_NAME}>
          {items.map((index) => {
            return (
              <div key={index} className="min-w-0">
                <Skeleton className="aspect-[16/10] w-full rounded-xl" />
                <div className="mt-1 flex h-8 items-center px-2">
                  <Skeleton className="h-3.5 w-3/5" />
                </div>
                <div className="mx-2 mb-2 flex h-4 items-center">
                  <Skeleton className="h-3 w-2/5" />
                </div>
              </div>
            );
          })}
        </div>
      ) : (
        <div className={surfaceVariants({ className: "overflow-hidden p-2" })}>
          {items.map((index) => {
            return (
              <div key={index}>
                {index > 0 ? <div className="mx-3 h-px bg-divider/50" /> : null}
                <div className="flex items-center gap-3 px-3 py-3">
                  <Skeleton className="size-8 shrink-0 rounded-lg" />
                  <Skeleton className="h-3.5 w-2/5" />
                </div>
              </div>
            );
          })}
        </div>
      )}
    </div>
  );
}

/**
 * The loaded artifacts, one card or row per artifact signal. Load more renders
 * this list again with the appended artifacts; a favorite change renders only
 * the favorite controls of the artifact it changed.
 */
function ArtifactLibraryArtifacts({
  scrollTargetId,
  view,
}: {
  readonly scrollTargetId?: string | null;
  readonly view: LibraryView;
}) {
  const { t } = useTranslation();
  const results = useLastResolved(artifactLibraryResults$);
  const contentRef = useSet(
    results?.contentRef$ ?? emptyArtifactLibraryContentRef$,
  );
  const onContentCommit = useSet(
    results?.contentCommitted$ ?? emptyArtifactLibraryContentRef$,
  );
  const calendarDayFormat = useLastResolved(displayCalendarDayFormat$);
  const dateLabelFormat = useLastResolved(displayLongDateFormat$);
  const open = useGet(artifactCatalogSidebar.open$);
  const previewWidth = useGet(chatThreadSidebarWidths$).artifacts;
  const detail = useLastLoadable(artifactCatalogSidebar.detail$);
  if (!results || !calendarDayFormat || !dateLabelFormat) {
    return null;
  }
  const { artifacts } = results;
  const contentRevision = JSON.stringify([
    artifacts.at(-1)?.renderDetails$.id,
    view,
    open,
    open ? previewWidth : null,
  ]);
  const selectedId =
    open && detail.state === "hasData" ? detail.data?.id : undefined;
  const renderItem = (entry: CatalogArtifactSignal) => {
    return (
      <ArtifactLibraryItem
        key={entry.id}
        entry={entry}
        view={view}
        selected={selectedId === entry.id}
        scrollIntoView={scrollTargetId === entry.id}
      />
    );
  };
  const hasFavoriteStatus = artifacts.some((entry) => {
    return entry.hasFavoriteStatus;
  });
  // Favorites list in the order they were favorited, not by creation date.
  if (
    artifacts.some((entry) => {
      return entry.favoritedAt !== undefined;
    })
  ) {
    return (
      <TooltipProvider delay={300}>
        <RailViewport
          contentRevision={contentRevision}
          onViewportMount={contentRef}
          onContentCommit={onContentCommit}
          data-artifact-library-results={view}
          data-artifact-scroll-target={scrollTargetId ?? undefined}
        >
          <ArtifactLibraryItems
            view={view}
            favorites
            hasFavoriteStatus={hasFavoriteStatus}
          >
            {artifacts.map(renderItem)}
          </ArtifactLibraryItems>
        </RailViewport>
      </TooltipProvider>
    );
  }
  const today = calendarDay(new Date(now()), calendarDayFormat);
  return (
    <TooltipProvider delay={300}>
      <RailViewport
        contentRevision={contentRevision}
        onViewportMount={contentRef}
        onContentCommit={onContentCommit}
        data-artifact-library-results={view}
        data-artifact-scroll-target={scrollTargetId ?? undefined}
        className="space-y-6"
      >
        {groupArtifactsByDate(artifacts, calendarDayFormat).map((group) => {
          const label =
            group.day === today
              ? t(($) => {
                  return $.artifacts.library.today;
                })
              : group.day === today - 86_400_000
                ? t(($) => {
                    return $.artifacts.library.yesterday;
                  })
                : dateLabelFormat.format(group.date);
          return (
            <section key={group.day} aria-label={label}>
              <h2 className="mb-3 text-sm font-medium text-muted-foreground">
                {label}
              </h2>
              <ArtifactLibraryItems
                view={view}
                hasFavoriteStatus={hasFavoriteStatus}
              >
                {group.artifacts.map(renderItem)}
              </ArtifactLibraryItems>
            </section>
          );
        })}
      </RailViewport>
    </TooltipProvider>
  );
}

/** A collection switch whose results have not arrived yet. */
function useCollectionSwitching(): boolean {
  const loading = useLoadableState(artifactCatalogContent$) === "loading";
  const loaded = useLastResolved(artifactCatalogContentCollection$);
  const collection = useGet(artifactLibraryCollection$);
  const contentQuery = useLastResolved(artifactCatalogContentIdentity$);
  const projectId = useGet(artifactLibraryProjectId$);
  return (
    loading &&
    ((loaded !== undefined && loaded !== collection) ||
      (contentQuery !== undefined && contentQuery.projectId !== projectId))
  );
}

/**
 * The results on screen answer an older query that is still refetching. A
 * favorite change refreshes card statuses under the same query, so starring a
 * card is not a reload.
 */
function useQueryReloading(): boolean {
  const loading = useLoadableState(artifactCatalogContent$) === "loading";
  const shown = useLastResolved(artifactCatalogContentIdentity$);
  const current = useGet(artifactCatalogQueryIdentity$);
  return loading && shown !== undefined && shown !== current;
}

/**
 * Keeping the last content through a refetch only holds within one collection:
 * the other collection's items, or its empty state, would be wrong content.
 * The content arrives as children, so a request state change renders this
 * gate alone.
 */
function ArtifactLibraryCollectionGate({
  view,
  children,
}: {
  readonly view: LibraryView;
  readonly children: ReactNode;
}) {
  return useCollectionSwitching() ? (
    <ArtifactLibraryLoading view={view} />
  ) : (
    children
  );
}

function ArtifactLibraryResults({
  scrollTargetId,
  view,
}: {
  readonly scrollTargetId?: string | null;
  readonly view: LibraryView;
}) {
  return (
    <ArtifactLibraryCollectionGate view={view}>
      <ArtifactLibraryContent scrollTargetId={scrollTargetId} view={view} />
      {/* Inside the gate: the previous collection's "Load more" must not
          linger under the switch skeleton. */}
      <ArtifactLibraryPaging />
    </ArtifactLibraryCollectionGate>
  );
}

function ArtifactLibraryContent({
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
      // The empty state's footprint, so a retry that lands either way does not
      // move the page.
      <div
        role="alert"
        className={surfaceVariants({
          className:
            "flex min-h-[20rem] flex-col items-center justify-center px-6 text-center",
        })}
      >
        <p className="text-sm font-medium text-foreground">
          {t(($) => {
            return $.artifacts.catalog.error;
          })}
        </p>
        <Button
          variant="neutral"
          size="sm"
          className="mt-4"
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
  return (
    <ArtifactLibraryArtifacts scrollTargetId={scrollTargetId} view={view} />
  );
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
  const loaded = useLastLoadable(artifactCatalogContent$).state === "hasData";
  const reloading = useQueryReloading();
  const switching = useCollectionSwitching();
  // A refetch keeps the last results on screen; dim them if it is slow, so a
  // new tab or search reads as pending instead of silently stale.
  const refreshing = reloading && loaded && !switching;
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
      className="px-4 pb-safe-or-8 pt-6 sm:px-6"
    >
      <div
        className={cn(
          "mx-auto w-full max-w-[900px] motion-safe:transition-opacity motion-safe:duration-150",
          refreshing && "opacity-60 motion-safe:delay-150",
        )}
      >
        {children}
      </div>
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
  scrollTargetId,
}: {
  readonly scrollTargetId?: string | null;
}) {
  const open = useGet(artifactCatalogSidebar.open$);
  const view = useLastResolved(artifactLibraryView$) ?? "grid";
  const closePreview = useSet(closeArtifactCatalogPreview$);
  return (
    <ChatThreadSidebarShell
      // The preview takes its width in one step: animating the width would
      // reflow the whole grid on every frame of the transition.
      animateEntry={false}
      open={open}
      widthKey="artifacts"
      sidebar={<ArtifactCatalogSidebar />}
    >
      <main
        className="@container flex min-h-0 flex-1 flex-col"
        onKeyDown={(event) => {
          // Portalled menus and dialogs bubble here through React; they own
          // their own Escape.
          // Text fields keep Escape for themselves: clearing a search or
          // cancelling an input method must not close a routed preview.
          if (
            event.key !== "Escape" ||
            !open ||
            event.defaultPrevented ||
            isEditableTarget(event.target) ||
            !(event.target instanceof Node) ||
            !event.currentTarget.contains(event.target)
          ) {
            return;
          }
          closePreview();
        }}
      >
        <ArtifactLibraryTabs view={view}>
          <ArtifactLibraryResults scrollTargetId={scrollTargetId} view={view} />
        </ArtifactLibraryTabs>
        <ArtifactCatalogRowDeleteDialog />
      </main>
    </ChatThreadSidebarShell>
  );
}
