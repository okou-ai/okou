import type { ReactNode } from "react";
import { Button, Input, TabsContent } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { ArrowUpRight, Search } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { BuiltinWebsiteTemplateItem } from "@okouai/api-contracts/contracts/builtin-templates";
import { useBuiltinTemplateCatalog } from "./use-builtin-template-catalog.ts";
import { websitePreview } from "./composer-template-catalog.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import {
  WEBSITE_EXAMPLE_CATEGORIES,
  WEBSITE_EXAMPLE_PURPOSES,
  hasWebsiteExampleCopy,
} from "../../signals/okou-page/composer-website-examples.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { CapabilityTrayBody } from "./capability-tray-body.tsx";
import { ComposerTemplateSuggestion } from "./composer-template-suggestion.tsx";
import { TemplateCard, templateCardSkeletons } from "./template-card.tsx";
import { TemplateCategoryTabs } from "./template-category-tabs.tsx";

const EXAMPLE_GRID =
  "grid grid-cols-2 gap-x-3 gap-y-4 @lg:grid-cols-3 @2xl:grid-cols-4";

/**
 * Website's examples under their purposes. The purposes take the tray's top
 * edge, with the search and the tray's close control at the end of their row;
 * the examples scroll in a taller window below.
 */
export function ComposerWebsiteExamples({
  signals,
  closeButton,
}: {
  readonly signals: ComposerSignals;
  readonly closeButton: ReactNode;
}) {
  const { t } = useTranslation();
  const copy = t(
    ($) => {
      return $.chat.websiteExamples;
    },
    { returnObjects: true },
  );
  const { catalog, isLoading } = useBuiltinTemplateCatalog();
  const filters = signals.taskChips.websiteExamples;
  const category = useGet(filters.category$);
  const setCategory = useSet(filters.category$);
  const query = useGet(filters.query$);
  const setQuery = useSet(filters.query$);
  const matches = useWebsiteExampleMatches(catalog?.websites ?? [], filters);

  return (
    <section
      aria-label={copy.title}
      aria-busy={isLoading || undefined}
      className="flex min-w-0 flex-col"
    >
      <TemplateCategoryTabs
        value={category}
        onValueChange={setCategory}
        label={copy.categoryLabel}
        categories={WEBSITE_EXAMPLE_CATEGORIES.map((value) => {
          return { value, label: copy.categories[value] };
        })}
        actions={
          <>
            <WebsiteExampleSearch filters={filters} label={copy.search} />
            {closeButton}
          </>
        }
        className="@container"
      >
        <TabsContent value={category} className="min-w-0">
          <CapabilityTrayBody className="h-[min(46dvh,25rem)]">
            <div className="@container">
              {isLoading ? (
                <div className={EXAMPLE_GRID}>
                  {templateCardSkeletons({
                    columns: 4,
                    leadingCount: 0,
                    ratio: "aspect-video",
                  })}
                </div>
              ) : catalog === null ? (
                <p
                  role="status"
                  className="py-8 text-center text-sm text-muted-foreground"
                >
                  {t(($) => {
                    return $.templates.loadFailed;
                  })}
                </p>
              ) : matches.length === 0 ? (
                <div className="flex flex-col items-center gap-2 py-8">
                  <p role="status" className="text-sm text-muted-foreground">
                    {copy.empty}
                  </p>
                  {(query !== "" || category !== "all") && (
                    <Button
                      type="button"
                      size="sm"
                      variant="neutral"
                      onClick={() => {
                        setCategory("all");
                        setQuery("");
                      }}
                    >
                      {copy.reset}
                    </Button>
                  )}
                </div>
              ) : (
                <div className={EXAMPLE_GRID}>
                  {matches.map(({ item, title, prompt }) => {
                    return (
                      <WebsiteExampleCard
                        key={item.id}
                        item={item}
                        title={title}
                        prompt={prompt}
                        useLabel={copy.use}
                        signals={signals}
                      />
                    );
                  })}
                </div>
              )}
            </div>
          </CapabilityTrayBody>
        </TabsContent>
      </TemplateCategoryTabs>
    </section>
  );
}

/**
 * The catalog's websites under the chosen purpose whose titles, descriptions
 * or example copy contain every word of the search.
 */
function useWebsiteExampleMatches(
  websites: readonly BuiltinWebsiteTemplateItem[],
  filters: ComposerSignals["taskChips"]["websiteExamples"],
) {
  const { t } = useTranslation();
  const copy = t(
    ($) => {
      return $.chat.websiteExamples;
    },
    { returnObjects: true },
  );
  const category = useGet(filters.category$);
  const query = useGet(filters.query$);
  const words = query.trim().toLocaleLowerCase().split(/\s+/u).filter(Boolean);
  return websites.flatMap((item) => {
    const example = hasWebsiteExampleCopy(item.slug)
      ? {
          ...copy.items[item.slug],
          purpose: WEBSITE_EXAMPLE_PURPOSES[item.slug],
        }
      : { title: item.title, prompt: copy.defaultPrompt, purpose: null };
    if (category !== "all" && category !== example.purpose) {
      return [];
    }
    const categoryLabel = example.purpose
      ? copy.categories[example.purpose]
      : "";
    const searchable = [
      item.title,
      item.slug,
      item.description,
      example.title,
      example.prompt,
      categoryLabel,
    ]
      .join(" ")
      .toLocaleLowerCase();
    return words.every((word) => {
      return searchable.includes(word);
    })
      ? [{ item, title: example.title, prompt: example.prompt }]
      : [];
  });
}

function WebsiteExampleSearch({
  filters,
  label,
}: {
  readonly filters: ComposerSignals["taskChips"]["websiteExamples"];
  readonly label: string;
}) {
  const query = useGet(filters.query$);
  const setQuery = useSet(filters.query$);
  return (
    <div className="relative w-32 shrink-0 @lg:w-40">
      <Search
        size={15}
        aria-hidden
        className="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 text-muted-foreground"
      />
      <Input
        type="search"
        aria-label={label}
        placeholder={label}
        value={query}
        onChange={(event) => {
          setQuery(event.currentTarget.value);
        }}
        className="h-8 pl-8"
      />
    </div>
  );
}

function WebsiteExampleCard({
  item,
  title,
  prompt,
  useLabel,
  signals,
}: {
  readonly item: BuiltinWebsiteTemplateItem;
  readonly title: string;
  readonly prompt: string;
  readonly useLabel: string;
  readonly signals: ComposerSignals;
}) {
  const preview = useSet(signals.template.previewRecommendation$);
  const choose = useSet(signals.taskChips.websiteExamples.choose$);
  const lifetime = useGet(pageSignal$);
  const selection = websitePreview(item);
  return (
    <ComposerTemplateSuggestion
      title={item.title}
      onPreview={() => {
        preview({ type: "website", item: { ...item, examplePrompt: prompt } });
      }}
    >
      <TemplateCard
        title={title}
        label={title}
        description={prompt}
        ratio="aspect-video"
        onSelect={() => {
          detach(choose(selection, prompt, lifetime), Reason.DomCallback);
        }}
      >
        <img
          src={selection.coverUrl}
          alt=""
          loading="lazy"
          className="h-full w-full object-cover"
        />
        <span
          aria-hidden
          className="pointer-events-none absolute bottom-2 left-2 hidden items-center gap-1 rounded-md bg-card px-2 py-1 text-xs font-medium text-foreground group-focus-visible/tile:inline-flex motion-safe:transition-opacity [@media(hover:hover)]:group-hover/tile:inline-flex"
        >
          {useLabel} <ArrowUpRight size={13} />
        </span>
      </TemplateCard>
    </ComposerTemplateSuggestion>
  );
}
