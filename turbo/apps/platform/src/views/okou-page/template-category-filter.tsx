import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import {
  cn,
  ScrollArea,
  ScrollBar,
  Tabs,
  TabsList,
  TabsTrigger,
} from "@okouai/ui";
import { SCROLL_FADE_Y_START_WHEN_OVERFLOWING } from "./scroll-fade.ts";

/**
 * A category is the shared plain tab, with the type, radius and selected
 * layer every plain tab and segment carries, rather than a pill of its own:
 * it narrows the choices below instead of switching what the page offers.
 * Selection changes only colour and fill, so choosing a category never resizes
 * one or shifts the line. The ring is inset, so the line's horizontal scroller
 * cannot clip it.
 */
const CATEGORY_TAB = "focus-visible:ring-inset";

/**
 * A template page is a column: its lines stay at the top and only the catalog
 * under them scrolls. Every box between the page and `TemplateCategoryBody`
 * takes this, so the page's height reaches the scroller.
 */
export const TEMPLATE_PAGE_FILL = "flex min-h-0 min-w-0 flex-1 flex-col";

/**
 * The page runs the pane's full width, so its scroller does too, and each part
 * insets itself to the reading column. The host sets the distance; a host that
 * is already a column leaves it out.
 */
export const TEMPLATE_PAGE_GUTTER = "px-[var(--template-page-gutter,0px)]";

/** A tab can change the entire catalog while its scroller is far down. */
export function resetTemplateScroll(event: Event) {
  if (event.target instanceof Element) {
    const viewport = event.target
      .closest('[data-slot="tabs"]')
      ?.querySelector<HTMLElement>('[data-slot="scroll-area-viewport"]');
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
export function templatePageQuery(page: TemplatePage) {
  return page.query.trim();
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
 * Only a loaded catalog can confirm an empty search. Keep local matches
 * accessible while the built-in catalog loads or needs a retry.
 */
export function TemplateSearchResults({
  page,
  catalogReady,
  count,
  children,
}: {
  readonly page: TemplatePage;
  readonly catalogReady: boolean;
  readonly count: number;
  readonly children: ReactNode;
}) {
  return templatePageQuery(page) !== "" && catalogReady && count === 0 ? (
    <TemplateSearchEmpty />
  ) : (
    children
  );
}

/**
 * A page's second line: what narrows the catalog, under the first line that
 * names it (a title, or Create's types) and holds its search. Both lines stand
 * above the scroller and paint nothing, so the canvas shows through them in
 * every color theme.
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
    <div
      className={cn(
        "flex min-w-0 shrink-0 items-center gap-4 py-2",
        TEMPLATE_PAGE_GUTTER,
      )}
    >
      {children}
    </div>
  );
}

/**
 * A catalog's scroller. On a page it fills what the page's lines leave, and
 * covers leaving its top edge fade through its own mask, as in
 * `PageScrollArea`: the workspace canvas is a gradient under most color themes,
 * so no fill behind the lines could hide the covers without showing itself.
 * It is laid out in flow, unlike `PageScrollArea`, so a page in a composer's
 * tray can still take its catalog's height up to the tray's limit.
 */
export function TemplateCategoryBody({
  children,
}: {
  readonly children: ReactNode;
}) {
  return (
    <ScrollArea.Root className={cn("relative", TEMPLATE_PAGE_FILL)}>
      <ScrollArea.Viewport
        focusable={false}
        data-template-scroller=""
        className={cn(
          "min-h-0 flex-1 scroll-pt-5",
          SCROLL_FADE_Y_START_WHEN_OVERFLOWING,
        )}
      >
        <ScrollArea.Content
          style={{ minWidth: 0 }}
          className={cn("@container pt-2 pb-19", TEMPLATE_PAGE_GUTTER)}
        >
          {children}
        </ScrollArea.Content>
      </ScrollArea.Viewport>
      <ScrollBar />
    </ScrollArea.Root>
  );
}

/**
 * A catalog's own categories, as one line at the top of its page under the
 * title/type header line.
 */
export function TemplateCategoryFilter<Value extends string>({
  label,
  categories,
  value,
  onValueChange,
  children,
}: {
  readonly label: string;
  readonly categories: readonly {
    readonly value: Value;
    readonly label: string;
  }[];
  readonly value: Value;
  readonly onValueChange: (value: Value) => void;
  /** The active category's panel, as a single `TabsContent`. */
  readonly children: ReactNode;
}) {
  const list = (
    <TabsList
      variant="plain"
      indicator
      activateOnFocus
      aria-label={label}
      className="-my-1 h-10 min-w-0 flex-1 justify-start gap-1 overflow-x-auto py-1 [scrollbar-width:none]"
    >
      {categories.map((category) => {
        return (
          <TabsTrigger
            key={category.value}
            ref={category.value === value ? revealTemplateTab : undefined}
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
      onValueChange={(next: Value, details) => {
        resetTemplateScroll(details.event);
        if (details.event.target instanceof Element) {
          revealTemplateTab(
            details.event.target.closest<HTMLElement>('[role="tab"]'),
          );
        }
        onValueChange(next);
      }}
      className="@container flex min-h-0 min-w-0 flex-1 flex-col"
    >
      <TemplatePageHeader>
        {categories.length > 1 ? list : null}
      </TemplatePageHeader>
      {children}
    </Tabs>
  );
}
