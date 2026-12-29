import { ENGLISH_TEMPLATE_SEARCH } from "../../i18n/resources.ts";
import { Button, cn, Input, RailViewport, TabsContent } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { ArrowUpRight, Search } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { BuiltinWebsiteTemplateItem } from "@okouai/api-contracts/contracts/builtin-templates";
import { r2ImageTransformUrl } from "@okouai/core/r2-image-transform";
import { BuiltinTemplateError } from "./builtin-template-error.tsx";
import type { BuiltinTemplateCatalog } from "../../signals/external/builtin-template-catalog.ts";
import { useBuiltinTemplateCatalog } from "./use-builtin-template-catalog.ts";
import {
  WEBSITE_CARD_PREVIEW_SIZE,
  websitePreview,
} from "./composer-template-catalog.ts";
import {
  buildAllHolidayWebsites,
  type HolidayWebsiteEntry,
} from "./holiday-website-catalog.ts";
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
  TEMPLATE_PAGE_FILL,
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
  const selectCategory = useSet(filters.selectCategory$);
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
  const waitingForCatalog = category !== "holiday" && isLoading;
  const catalogFailed = category !== "holiday" && catalog === null;

  return (
    <section
      aria-label={copy.title}
      aria-busy={waitingForCatalog || undefined}
      className={cn("flex min-w-0 flex-col", page && TEMPLATE_PAGE_FILL)}
    >
      <TemplateCategoryFilter
        page={page}
        value={category}
        onValueChange={selectCategory}
        label={copy.categoryLabel}
        categories={WEBSITE_EXAMPLE_CATEGORIES.map((value) => {
          return { value, label: copy.categories[value] };
        })}
        search={<WebsiteExampleSearch filters={filters} label={copy.search} />}
      >
        <TabsContent
          value={category}
          className={cn("min-w-0", page && TEMPLATE_PAGE_FILL)}
        >
          <TemplateCategoryBody page={page}>
            <div className="@container">
              {waitingForCatalog ? (
                <div className={EXAMPLE_GRID}>
                  {templateCardSkeletons({
                    columns: 4,
                    leadingCount: 0,
                    ratio: "aspect-video",
                  })}
                </div>
              ) : catalogFailed ? (
                <BuiltinTemplateError />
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
                    .map(({ revisionKey }) => {
                      return revisionKey;
                    })
                    .join(",")}
                >
                  {matches.map((match) => {
                    return (
                      <WebsiteExampleCard
                        page={!!page}
                        key={match.key}
                        match={match}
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

type WebsiteExampleMatch =
  | {
      readonly kind: "catalog";
      readonly key: string;
      readonly revisionKey: string;
      readonly item: BuiltinWebsiteTemplateItem;
      readonly title: string;
      readonly prompt: string;
    }
  | {
      readonly kind: "holiday";
      readonly key: string;
      readonly revisionKey: string;
      readonly site: HolidayWebsiteEntry;
      readonly referencePrompt: string;
    };

/**
 * The catalog's websites that have example copy, plus the curated holiday
 * websites under the `holiday` category (and `all`), that answer the search
 * (see `matchesTemplateQuery`) by title, slug, description, example prompt or
 * category label.
 */
function useWebsiteExampleMatches(
  websites: BuiltinTemplateCatalog["websites"],
  category: WebsiteExampleCategory,
  query: string,
): readonly WebsiteExampleMatch[] {
  const { t } = useTranslation();
  const copy = t(
    ($) => {
      return $.chat.websiteExamples;
    },
    { returnObjects: true },
  );
  const holidayCopy = t(
    ($) => {
      return $.chat.holidayTemplates;
    },
    { returnObjects: true },
  );
  const catalogMatches: WebsiteExampleMatch[] =
    category === "holiday"
      ? []
      : websites.flatMap((item) => {
          if (!hasWebsiteExampleCopy(item.slug)) {
            return [];
          }
          const example = copy.items[item.slug];
          const purpose = WEBSITE_EXAMPLE_PURPOSES[item.slug];
          if (category !== "all" && category !== purpose) {
            return [];
          }
          return matchesTemplateQuery(
            query,
            [
              example.title,
              ENGLISH_TEMPLATE_SEARCH.websites[item.slug].title,
              item.englishTitle,
            ],
            [
              item.slug,
              item.description,
              example.prompt,
              copy.categories[purpose],
            ],
          )
            ? [
                {
                  kind: "catalog" as const,
                  key: item.id,
                  revisionKey: item.slug,
                  item,
                  title: example.title,
                  prompt: example.prompt,
                },
              ]
            : [];
        });
  const holidayMatches: WebsiteExampleMatch[] =
    category !== "all" && category !== "holiday"
      ? []
      : buildAllHolidayWebsites(holidayCopy).flatMap((site) => {
          const seasonLabels = site.seasons.map((season) => {
            return holidayCopy[season];
          });
          if (
            !matchesTemplateQuery(
              query,
              [site.title, site.englishTitle],
              [
                site.slug,
                site.description,
                site.sample,
                copy.categories.holiday,
                ...seasonLabels,
              ],
            )
          ) {
            return [];
          }
          const reference = t(
            ($) => {
              return $.chat.holidayTemplates.reference;
            },
            {
              title: site.title,
              url: site.previewUrl,
            },
          );
          return [
            {
              kind: "holiday" as const,
              key: `holiday-website:${site.slug}`,
              revisionKey: `holiday-${site.slug}`,
              site,
              referencePrompt: `${reference} ${site.sample}`,
            },
          ];
        });
  return [...catalogMatches, ...holidayMatches];
}

function WebsiteExampleSearch({
  filters,
  label,
}: {
  readonly filters: ComposerSignals["taskChips"]["websiteExamples"];
  readonly label: string;
}) {
  const query = useGet(filters.query$);
  const search = useSet(filters.search$);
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
          search(event.currentTarget.value);
        }}
        className="h-8 pl-8"
      />
    </div>
  );
}

function WebsiteExampleCard({
  match,
  useLabel,
  page,
  signals,
}: {
  readonly match: WebsiteExampleMatch;
  readonly useLabel: string;
  readonly page: boolean;
  readonly signals: ComposerSignals;
}) {
  const preview = useSet(signals.template.previewRecommendation$);
  const choose = useSet(signals.taskChips.websiteExamples.choose$);
  const lifetime = useViewSignal();
  if (match.kind === "holiday") {
    const { site, referencePrompt } = match;
    const coverUrl = r2ImageTransformUrl(
      site.previewImageUrl,
      WEBSITE_CARD_PREVIEW_SIZE,
    );
    return (
      <TemplateSuggestionCard
        page={page}
        previewTitle={site.title}
        onPreview={() => {
          preview({
            type: "website",
            item: {
              title: site.title,
              previewUrl: site.previewUrl,
              previewImageUrl: site.previewImageUrl,
              examplePrompt: site.sample,
              referencePrompt,
              ...(site.iframeAllow === undefined
                ? {}
                : { iframeAllow: site.iframeAllow }),
              fromPage: page,
            },
          });
        }}
        title={site.title}
        label={site.title}
        description={site.sample}
        ratio="aspect-video"
        onSelect={() => {
          detach(
            choose(null, referencePrompt, page, lifetime),
            Reason.DomCallback,
          );
        }}
      >
        <TemplateCoverImage
          coverUrl={coverUrl}
          previewVideoUrl={site.previewVideoUrl}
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
  const { item, title, prompt } = match;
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
