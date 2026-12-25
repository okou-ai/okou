import type { ReactNode } from "react";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { cn, Tabs, TabsContent, TabsList, TabsTrigger } from "@okouai/ui";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { CREATE_TASKS } from "./composer-capabilities.ts";
import { ComposerPresentationRecommendations } from "./chat-composer.tsx";
import {
  ComposerDocumentTemplateCategories,
  ComposerImageTemplateCategories,
  ComposerTaskTemplates,
} from "./composer-task-chips.tsx";
import { ComposerWebsiteExamples } from "./composer-website-examples.tsx";
import { ComposerVisualizationPage } from "./composer-visualization-options.tsx";
import { SearchField } from "./search-field.tsx";
import {
  TEMPLATE_PAGE_FILL,
  TEMPLATE_PAGE_GUTTER,
  type TemplatePage,
  revealTemplateTab,
  resetTemplateScroll,
} from "./template-category-filter.tsx";

type CreateTask = (typeof CREATE_TASKS)[number]["task"];

export function isCreateTask(selected: string | null): selected is CreateTask {
  return CREATE_TASKS.some(({ task }) => {
    return task === selected;
  });
}

export function useTemplatePages() {
  return (
    useLastResolved(featureSwitches$)?.[
      FeatureSwitchKey.PresentationTemplatePage
    ] === true
  );
}

/**
 * Every template page has the same two lines. The first names the page (its
 * title from a home card, or Create's types) and holds its search and close;
 * the second, `TemplatePageHeader`, narrows it (categories, or Chart's output).
 * A narrow page gives the search a line of its own under the first, so the
 * title or types keep the width. Both stand above the catalog's scroller.
 */
const TEMPLATE_PAGE = cn(
  TEMPLATE_PAGE_FILL,
  "motion-safe:animate-template-page-in",
);
/** The line's container, so its width answers to the column it is inset to. */
const FIRST_LINE_COLUMN = cn("@container shrink-0", TEMPLATE_PAGE_GUTTER);
const FIRST_LINE =
  "flex h-14 items-end gap-x-3 @max-lg:h-auto @max-lg:flex-wrap @max-lg:gap-y-2 @max-lg:pt-4";
/** A home card's page title, set exactly as Create's `title` type tabs are. */
const PAGE_TITLE =
  "truncate text-[17px] leading-6 font-semibold tracking-[-0.01em] text-foreground";
const SEARCH_SLOT =
  "ml-auto flex h-10 w-44 items-center @2xl:w-56 @max-lg:order-last @max-lg:ml-0 @max-lg:h-9 @max-lg:w-full";

export function CreateTemplatePage({
  signals,
  selected,
  closeButton,
}: {
  readonly signals: ComposerSignals;
  readonly selected: CreateTask;
  readonly closeButton: ReactNode;
}) {
  const { t } = useTranslation();
  const switches = useLastResolved(featureSwitches$);
  const tabbed = useGet(signals.taskChips.home.kindTabs$);
  const open = useSet(signals.taskChips.home.openCreation$);
  const query = useGet(signals.taskChips.home.templateQuery$);
  const lifetime = useGet(pageSignal$);
  const tasks = t(
    ($) => {
      return $.chat.taskChips.tasks;
    },
    { returnObjects: true },
  );
  const page: TemplatePage = {
    title: tasks[selected],
    tabbed,
    closeButton,
    query,
  };
  const imageCategories =
    switches?.[FeatureSwitchKey.ComposerImageCategories] === true;
  const websiteCategories =
    switches?.[FeatureSwitchKey.ComposerWebsiteCategories] === true;
  const body =
    selected === "presentation" ? (
      <ComposerPresentationRecommendations signals={signals} page={page} />
    ) : selected === "document" ? (
      <ComposerDocumentTemplateCategories signals={signals} page={page} />
    ) : selected === "image" && imageCategories ? (
      <ComposerImageTemplateCategories signals={signals} page={page} />
    ) : selected === "website" && websiteCategories ? (
      <ComposerWebsiteExamples signals={signals} page={page} />
    ) : selected === "visualization" ? (
      <ComposerVisualizationPage signals={signals} page={page} />
    ) : (
      <ComposerTaskTemplates
        page={page}
        signals={signals}
        selected={selected}
      />
    );
  // Only the catalogs that read the query offer a search; the uncategorised
  // image and website shelves do not.
  const searchable =
    (selected !== "image" || imageCategories) &&
    (selected !== "website" || websiteCategories);
  const search = searchable && (
    <TemplatePageSearch signals={signals} selected={selected} />
  );
  const close = (
    <div className="flex h-10 shrink-0 items-center">{closeButton}</div>
  );
  if (!tabbed) {
    return (
      <section key={selected} aria-label={page.title} className={TEMPLATE_PAGE}>
        <div className={FIRST_LINE_COLUMN}>
          <div className={FIRST_LINE}>
            <div className="flex h-10 min-w-0 flex-1 items-center">
              <h2 className={PAGE_TITLE}>{page.title}</h2>
            </div>
            {search}
            {close}
          </div>
        </div>
        {body}
      </section>
    );
  }
  return (
    <Tabs
      value={selected}
      onValueChange={(task: CreateTask, details) => {
        resetTemplateScroll(details.event);
        detach(open(task, lifetime), Reason.DomCallback);
      }}
      className={TEMPLATE_PAGE}
    >
      {/* The type is what the page is about, so the types are its title:
          `title` tabs, set as a home card's page title, their labels on the
          column's edge. The category line under it keeps `plain`, one size
          down, so the two levels never share a shape. */}
      <div className={FIRST_LINE_COLUMN}>
        <div className={FIRST_LINE}>
          <TabsList
            variant="title"
            aria-label={t(($) => {
              return $.chat.capabilityHome.create.title;
            })}
            className="h-10 min-w-0 flex-1 justify-start overflow-x-auto [scrollbar-width:none]"
          >
            {CREATE_TASKS.map(({ task }) => {
              return (
                <TabsTrigger
                  key={task}
                  ref={task === selected ? revealTemplateTab : undefined}
                  value={task}
                  className="focus-visible:ring-inset"
                >
                  {tasks[task]}
                </TabsTrigger>
              );
            })}
          </TabsList>
          {search}
          {close}
        </div>
      </div>
      <TabsContent value={selected} className={TEMPLATE_PAGE_FILL}>
        {body}
      </TabsContent>
    </Tabs>
  );
}

/** The page's search: the product's `SearchField`, named for what it finds. */
function TemplatePageSearch({
  signals,
  selected,
}: {
  readonly signals: ComposerSignals;
  readonly selected: CreateTask;
}) {
  const { t } = useTranslation();
  const query = useGet(signals.taskChips.home.templateQuery$);
  const searchTemplates = useSet(signals.taskChips.home.searchTemplates$);
  const label =
    selected === "website"
      ? t(($) => {
          return $.chat.websiteExamples.search;
        })
      : selected === "visualization"
        ? t(($) => {
            return $.chat.templates.searchCharts;
          })
        : t(($) => {
            return $.chat.templates.search;
          });
  return (
    <div className={SEARCH_SLOT}>
      <SearchField
        label={label}
        value={query}
        onChange={searchTemplates}
        className="w-full"
      />
    </div>
  );
}
