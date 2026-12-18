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
import {
  TemplateCoverImage,
  TemplatePreviewGroup,
} from "./website-motion-preview.tsx";
import { TemplateSuggestionCard } from "./composer-template-suggestion.tsx";
import { templateCardSkeletons } from "./template-card.tsx";
import {
  TemplateCategoryBody,
  type TemplatePage,
  TemplateCategoryFilter,
} from "./template-category-filter.tsx";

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
  const query = useGet(filters.query$);
  const setQuery = useSet(filters.query$);
  const matches = useWebsiteExampleMatches(catalog?.websites ?? [], filters);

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
                        // eslint-disable-next-line ccstate/no-multi-command-in-handler -- Legacy 20261218: existing multi-command handler; consolidate into a single semantic command and do not add new usages.
                        setQuery("");
                      }}
                    >
                      {copy.reset}
                    </Button>
                  )}
                </div>
              ) : (
                <TemplatePreviewGroup
                  className={EXAMPLE_GRID}
                  websiteRevision={matches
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
                </TemplatePreviewGroup>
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
 * whose titles, descriptions or example copy contain every word of the search.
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
    if (!hasWebsiteExampleCopy(item.slug)) {
      return [];
    }
    const example = copy.items[item.slug];
    const purpose = WEBSITE_EXAMPLE_PURPOSES[item.slug];
    if (category !== "all" && category !== purpose) {
      return [];
    }
    const searchable = [
      item.title,
      item.slug,
      item.description,
      example.title,
      example.prompt,
      copy.categories[purpose],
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
  const lifetime = useGet(pageSignal$);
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
