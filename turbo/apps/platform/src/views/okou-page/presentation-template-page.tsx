import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { Tabs, TabsContent, TabsList, TabsTrigger } from "@okouai/ui";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { useCustomTemplateRecommendations } from "./use-custom-template-recommendations.ts";
import {
  PresentationRail,
  usePresentationTemplatePanels,
} from "./chat-composer.tsx";

/**
 * The page's line: its name, the catalog's categories and the close control.
 * It sticks to the top of the home's scroller on the page's own ground, so
 * the covers pass under it rather than through it, and it carries the 24px
 * top clearance the scroller gives up for it. It bleeds 12px past the column
 * so a cover's hover and focus ring are covered too, and `z-30` keeps it above
 * each cover's `z-20` corner control inside `<main>`'s stacking context
 * without creating an isolated backdrop root per card.
 */
const PAGE_HEADER =
  "sticky top-0 z-30 -mx-3 flex min-w-0 items-center gap-4 bg-background px-3 pt-6 pb-2";

/**
 * Presentation templates as a page of their own above the composer, in place
 * of the greeting and the tray. The whole catalog is a grid down the page
 * rather than a window of two rows, so the page scrolls instead of the tray.
 * A cover opens its template's preview; its hover Use button adds the template
 * to the message without leaving the page.
 */
export function PresentationTemplatePage({
  signals,
  closeButton,
}: {
  readonly signals: ComposerSignals;
  readonly closeButton: ReactNode;
}) {
  const { t } = useTranslation();
  const custom = useCustomTemplateRecommendations(signals, "presentation");
  const { categorized, isLoading, panels } = usePresentationTemplatePanels();
  const title = t(($) => {
    return $.chat.taskChips.tasks.presentation;
  });
  const label = t(($) => {
    return $.chat.taskChips.presentationTemplates;
  });
  return (
    <section aria-label={title} className="flex min-w-0 flex-col pb-16">
      <Tabs defaultValue="all" className="flex min-w-0 flex-col gap-2">
        <div className={PAGE_HEADER}>
          <h2 className="shrink-0 text-base leading-6 font-semibold text-foreground">
            {title}
          </h2>
          {panels.length > 1 && (
            <TabsList
              variant="plain"
              activateOnFocus
              aria-label={t(($) => {
                return $.ideation.categoryFilter;
              })}
              className="-my-1 h-10 min-w-0 flex-1 justify-start gap-1 overflow-x-auto py-1 [scrollbar-width:none]"
            >
              {panels.map((panel) => {
                return (
                  <TabsTrigger
                    key={panel.value}
                    value={panel.value}
                    className="focus-visible:ring-inset"
                  >
                    {panel.label}
                  </TabsTrigger>
                );
              })}
            </TabsList>
          )}
          <div className="ml-auto flex shrink-0 items-center">
            {closeButton}
          </div>
        </div>
        {panels.map((panel) => {
          return (
            <TabsContent
              key={panel.value}
              value={panel.value}
              className="min-w-0"
            >
              <div
                role="group"
                aria-label={label}
                aria-busy={isLoading || undefined}
              >
                <PresentationRail
                  signals={signals}
                  items={panel.items}
                  custom={custom}
                  all={panel.value === "all"}
                  categorized={categorized}
                  isLoading={isLoading}
                  layout="page"
                />
              </div>
            </TabsContent>
          );
        })}
      </Tabs>
    </section>
  );
}
