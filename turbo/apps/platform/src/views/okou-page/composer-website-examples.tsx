import { Button, Input, RailViewport, TabsContent } from "@okouai/ui";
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
  type WebsiteExampleCategory,
  hasWebsiteExampleCopy,
} from "../../signals/okou-page/composer-website-examples.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import {
  bindWebsitePreviews$,
  commitWebsitePreviews$,
} from "../../signals/okou-page/website-motion-preview.ts";
import { TemplateCoverImage } from "./website-motion-preview.tsx";
import { TemplateSuggestionCard } from "./composer-template-suggestion.tsx";
import { templateCardSkeletons } from "./template-card.tsx";
import {
  TemplateCategoryBody,
  type TemplatePage,
  TemplateCategoryFilter,
  TemplateSearchEmpty,
} from "./template-category-filter.tsx";
import { matchesTemplateQuery } from "./template-search.ts";

const EXAMPLE_GRID =
  "grid grid-cols-2 gap-x-3 gap-y-4 @lg:grid-cols-3 @2xl:grid-cols-4";

/**
 * Website's examples under their purposes. The purposes and the search share
 * one line above the examples' window.
 */
export function ComposerWebsiteExamples({
  signals,
  page,
}: {
  readonly page?: TemplatePage;
  readonly signals: ComposerSignals;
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
  const trayQuery = useGet(filters.query$);
  const resetFilters = useSet(filters.resetFilters$);
  const bindPreviews = useSet(bindWebsitePreviews$);
  const commitPreviews = useSet(commitWebsitePreviews$);
  // A page searches from its first line, like every other type; the legacy
  // tray keeps its own field on the purposes' line.
  const query = page ? page.query : trayQuery;
  const matches = useWebsiteExampleMatches(
    catalog?.websites ?? [],
    category,
    query,
  );

  return (
    <section
      aria-label={copy.title}
      aria-busy={isLoading || undefined}
      className="flex min-w-0 flex-col"
    >
      <TemplateCategoryFilter
        page={page}
        value={category}
        onValueChange={setCategory}
        label={copy.categoryLabel}
        categories={WEBSITE_EXAMPLE_CATEGORIES.map((value) => {
          return { value, label: copy.categories[value] };
        })}
        search={<WebsiteExampleSearch filters={filters} label={copy.search} />}
      >
        <TabsContent value={category} className="min-w-0">
          <TemplateCategoryBody page={page}>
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
              ) : matches.length === 0 && page ? (
                <TemplateSearchEmpty message={copy.empty} />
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
                        resetFilters();
                      }}
                    >
                      {copy.reset}
                    </Button>
                  )}
                </div>
              ) : (
                <RailViewport
                  className={EXAMPLE_GRID}
                  onViewportMount={bindPreviews}
                  onContentCommit={commitPreviews}
                  contentRevision={matches
                    .map(({ item }) => {
                      return item.slug;
                    })
                    .join(",")}
                >
                  {matches.map(({ item, title, prompt }) => {
                    return (
                      <WebsiteExampleCard
                        page={!!page}
                        key={item.id}
                        item={item}
                        title={title}
                        prompt={prompt}
                        useLabel={copy.use}
                        signals={signals}
                      />
                    );
                  })}
                </RailViewport>
              )}
            </div>
          </TemplateCategoryBody>
        </TabsContent>
      </TemplateCategoryFilter>
    </section>
  );
}

/**
 * The catalog's websites that have example copy, under the chosen purpose,
 * that answer the search (see `matchesTemplateQuery`) by their example title
 * or their template's title, slug, description, example prompt or purpose.
 */
function useWebsiteExampleMatches(
  websites: readonly BuiltinWebsiteTemplateItem[],
  category: WebsiteExampleCategory,
  query: string,
) {
  const { t } = useTranslation();
  const copy = t(
    ($) => {
      return $.chat.websiteExamples;
    },
    { returnObjects: true },
  );
  return websites.flatMap((item) => {
    if (!hasWebsiteExampleCopy(item.slug)) {
      return [];
    }
    const example = copy.items[item.slug];
    const purpose = WEBSITE_EXAMPLE_PURPOSES[item.slug];
    if (category !== "all" && category !== purpose) {
      return [];
    }
    return matchesTemplateQuery(query, example.title, [
      item.title,
      item.slug,
      item.description,
      example.prompt,
      copy.categories[purpose],
    ])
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
    <div className="relative min-w-0">
      <Search
        aria-hidden
        className="pointer-events-none absolute left-2.5 top-1/2 size-4 -translate-y-1/2 text-muted-foreground"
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
  page,
  signals,
}: {
  readonly item: BuiltinWebsiteTemplateItem;
  readonly title: string;
  readonly prompt: string;
  readonly useLabel: string;
  readonly page: boolean;
  readonly signals: ComposerSignals;
}) {
  const preview = useSet(signals.template.previewRecommendation$);
  const choose = useSet(signals.taskChips.websiteExamples.choose$);
  const lifetime = useViewSignal();
  const selection = websitePreview(item);
  return (
    <TemplateSuggestionCard
      page={page}
      previewTitle={page ? title : item.title}
      onPreview={() => {
        preview({
          type: "website",
          item: { ...item, examplePrompt: prompt, fromPage: page },
        });
      }}
      title={title}
      label={title}
      description={prompt}
      ratio="aspect-video"
      onSelect={() => {
        detach(choose(selection, prompt, page, lifetime), Reason.DomCallback);
      }}
    >
      <TemplateCoverImage
        coverUrl={selection.coverUrl}
        previewVideoUrl={item.previewVideoUrl}
      />
      {!page && (
        <span
          aria-hidden
          className="pointer-events-none absolute bottom-2 left-2 hidden items-center gap-1 rounded-md bg-card px-2 py-1 text-xs font-medium text-foreground group-focus-visible/tile:inline-flex [@media(hover:hover)]:group-hover/tile:inline-flex"
        >
          {useLabel} <ArrowUpRight size={13} />
        </span>
      )}
    </TemplateSuggestionCard>
  );
}
