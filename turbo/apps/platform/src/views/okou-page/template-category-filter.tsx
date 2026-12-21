import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { CapabilityTrayBody } from "./capability-tray-body.tsx";
import { cn, Tabs, TabsList, TabsTrigger } from "@okouai/ui";

/**
 * A category is the shared plain tab, with the type, radius and selected
 * layer every plain tab and segment carries, rather than a pill of its own:
 * it narrows the choices below instead of switching what the tray offers, and
 * having no tab shape of its own already keeps it a step lighter than the
 * tray's tabs. Selection changes only colour and fill, so choosing a category
 * never resizes one or shifts the line. The ring is inset, so the line's
 * horizontal scroller cannot clip it.
 */
const CATEGORY_TAB = "focus-visible:ring-inset";

/**
 * The window under a category line: the tray's window less the line and the
 * gap under it, so a catalog with categories keeps the tray's height. The
 * window takes that gap back inside (see `CapabilityTrayBody`), so covers
 * scroll out from the foot of the line.
 */
const CATEGORY_FILTER_BODY = "h-[calc(var(--capability-tray-body)_-_2.25rem)]";

/** A sticky tab can change the entire catalog while its scroller is far down. */
export function resetTemplateScroll(event: Event) {
  if (event.target instanceof Element) {
    const viewport = event.target.closest<HTMLElement>(
      "[data-template-scroller]",
    );
    if (viewport) {
      viewport.scrollTop = 0;
    }
  }
}

export function revealTemplateTab(tab: HTMLElement | null) {
  tab?.scrollIntoView({ block: "nearest", inline: "nearest" });
}

export interface TemplatePage {
  readonly title: string;
  readonly closeButton: ReactNode;
  readonly tabbed: boolean;
  /** The page's search, from its first line; empty shows every template. */
  readonly query: string;
}

/** The words a page search is looking for, or "" when it shows everything. */
export function templatePageQuery(page: TemplatePage | undefined) {
  return page?.query.trim() ?? "";
}

/**
 * Where a search leaves a catalog with nothing. The field's own clear button
 * is the way back, so this only says so.
 */
export function TemplateSearchEmpty({
  message,
}: {
  readonly message?: string;
}) {
  const { t } = useTranslation();
  return (
    <p
      role="status"
      className="py-16 text-center text-sm text-muted-foreground"
    >
      {message ??
        t(($) => {
          return $.chat.templates.noMatches;
        })}
    </p>
  );
}

/**
 * A page catalog's cards, or `TemplateSearchEmpty` once a search has left it
 * none. Outside a search, or while loading, the cards always show.
 */
export function TemplateSearchResults({
  page,
  isLoading,
  count,
  children,
}: {
  readonly page: TemplatePage | undefined;
  readonly isLoading: boolean;
  readonly count: number;
  readonly children: ReactNode;
}) {
  return page && templatePageQuery(page) !== "" && !isLoading && count === 0 ? (
    <TemplateSearchEmpty />
  ) : (
    children
  );
}

/**
 * A page's second line: what narrows the catalog, under the first line that
 * names it (a title, or Create's types) and holds its search. It sticks under
 * that line, which stands 56px tall, or 100px once a narrow page drops the
 * search to a line of its own. It remounts with its type, so it eases in on
 * open and on every type switch, while a category switch leaves it in place.
 */
export function TemplatePageHeader({
  children,
}: {
  readonly children?: ReactNode;
}) {
  if (!children) {
    return null;
  }
  return (
    <div className="sticky top-14 z-30 -mx-3 flex min-w-0 items-center gap-4 bg-background px-3 pt-2 pb-2 motion-safe:animate-template-header-in @max-lg:top-25">
      {children}
    </div>
  );
}

/** The page owns scrolling. Only the legacy tray needs a second viewport. */
export function TemplateCategoryBody({
  page,
  children,
}: {
  readonly page?: TemplatePage;
  readonly children: ReactNode;
}) {
  return page ? (
    children
  ) : (
    <CapabilityTrayBody className={CATEGORY_FILTER_BODY}>
      {children}
    </CapabilityTrayBody>
  );
}

/**
 * A catalog's own categories, as one line at the top of its panel. In the
 * legacy tray a `search` field ends the line, narrower in a narrow tray so the
 * categories keep most of it; a page keeps its search on its first line.
 *
 * The line keeps 4px above and below for a category's focus ring, taken back
 * with a negative margin, so it stands 32px tall; the panel under it takes
 * `CATEGORY_FILTER_BODY` for its window.
 */
export function TemplateCategoryFilter<Value extends string>({
  page,
  label,
  categories,
  value,
  defaultValue,
  onValueChange,
  search,
  children,
}: {
  readonly page?: TemplatePage;
  readonly label: string;
  readonly categories: readonly {
    readonly value: Value;
    readonly label: string;
  }[];
  readonly value?: Value;
  readonly defaultValue?: Value;
  readonly onValueChange?: (value: Value) => void;
  readonly search?: ReactNode;
  /** The categories' panels, as `TabsContent`. */
  readonly children: ReactNode;
}) {
  const list = (
    <TabsList
      variant="plain"
      // On the page one selection slides between categories; the legacy tray
      // keeps filling the active tab.
      indicator={!!page}
      activateOnFocus
      aria-label={label}
      className="-my-1 h-10 min-w-0 flex-1 justify-start gap-1 overflow-x-auto py-1 [scrollbar-width:none]"
    >
      {categories.map((category) => {
        return (
          <TabsTrigger
            key={category.value}
            ref={
              page && category.value === value ? revealTemplateTab : undefined
            }
            value={category.value}
            className={CATEGORY_TAB}
          >
            {category.label}
          </TabsTrigger>
        );
      })}
    </TabsList>
  );
  return (
    <Tabs
      value={value}
      defaultValue={defaultValue}
      onValueChange={(next: Value, details) => {
        if (page) {
          resetTemplateScroll(details.event);
          if (details.event.target instanceof Element) {
            revealTemplateTab(
              details.event.target.closest<HTMLElement>('[role="tab"]'),
            );
          }
        }
        onValueChange?.(next);
      }}
      className={cn(
        "@container flex min-w-0 flex-col",
        page ? "gap-2" : "gap-4",
      )}
    >
      {page ? (
        <TemplatePageHeader>
          {categories.length > 1 ? list : null}
        </TemplatePageHeader>
      ) : (
        <div className="flex min-w-0 items-center gap-3">
          {list}
          {search !== undefined && (
            <div className="w-28 shrink-0 @lg:w-40">{search}</div>
          )}
        </div>
      )}
      {children}
    </Tabs>
  );
}
