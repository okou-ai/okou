import type { ReactNode } from "react";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Tabs, TabsContent, TabsList, TabsTrigger } from "@okouai/ui";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { CREATE_TASKS } from "./composer-capabilities.ts";
import { COMPOSER_CREATE_ICONS } from "./slash-workflow.tsx";
import { ComposerPresentationRecommendations } from "./chat-composer.tsx";
import {
  ComposerDocumentTemplateCategories,
  ComposerImageTemplateCategories,
  ComposerTaskTemplates,
} from "./composer-task-chips.tsx";
import { ComposerWebsiteExamples } from "./composer-website-examples.tsx";
import { ComposerVisualizationPage } from "./composer-visualization-options.tsx";
import {
  TemplatePageHeader,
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

/** A direct choice shares its title line with the category filter. Create
 * keeps a separate, persistent row of type tabs above that filter; every type,
 * Chart included, then has the same second line and the same grid under it. */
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
  const lifetime = useGet(pageSignal$);
  const tasks = t(
    ($) => {
      return $.chat.taskChips.tasks;
    },
    { returnObjects: true },
  );
  const page = { title: tasks[selected], tabbed, closeButton };
  const choices =
    selected === "presentation" ? (
      <ComposerPresentationRecommendations signals={signals} page={page} />
    ) : selected === "document" ? (
      <ComposerDocumentTemplateCategories signals={signals} page={page} />
    ) : selected === "image" &&
      switches?.[FeatureSwitchKey.ComposerImageCategories] ? (
      <ComposerImageTemplateCategories signals={signals} page={page} />
    ) : selected === "website" &&
      switches?.[FeatureSwitchKey.ComposerWebsiteCategories] ? (
      <ComposerWebsiteExamples signals={signals} page={page} />
    ) : selected === "visualization" ? (
      <ComposerVisualizationPage signals={signals} page={page} />
    ) : (
      <div className="flex min-w-0 flex-col gap-2">
        <TemplatePageHeader page={page} />
        <ComposerTaskTemplates
          page={page}
          signals={signals}
          selected={selected}
        />
      </div>
    );
  if (!tabbed) {
    return (
      <section aria-label={page.title} className="min-w-0 pb-16">
        {choices}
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
      className="min-w-0 pb-16"
    >
      {/* The type is what the page is about, so it is the page's heading line:
          `line` tabs at the title's size, their labels on the column's edge.
          The category line under it keeps `plain`, one size down, so the two
          levels never share a shape. The row plays the page's entry once. */}
      <div className="sticky top-0 z-30 -mx-3 flex h-14 items-end gap-3 bg-background px-3 motion-safe:animate-template-header-in">
        <TabsList
          variant="line"
          aria-label={t(($) => {
            return $.chat.capabilityHome.create.title;
          })}
          className="h-10 min-w-0 flex-1 justify-start overflow-x-auto [scrollbar-width:none]"
        >
          {CREATE_TASKS.map(({ task }) => {
            const Icon = COMPOSER_CREATE_ICONS[task];
            return (
              <TabsTrigger
                key={task}
                ref={task === selected ? revealTemplateTab : undefined}
                value={task}
                className="focus-visible:ring-inset"
              >
                <Icon aria-hidden />
                {tasks[task]}
              </TabsTrigger>
            );
          })}
        </TabsList>
        <div className="flex h-10 shrink-0 items-center">{closeButton}</div>
      </div>
      <TabsContent value={selected} className="min-w-0">
        {choices}
      </TabsContent>
    </Tabs>
  );
}
