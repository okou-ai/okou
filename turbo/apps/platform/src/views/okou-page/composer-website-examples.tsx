import { ENGLISH_TEMPLATE_SEARCH } from "../../i18n/resources.ts";
import { RailViewport, TabsContent } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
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
 * Website's examples under their purposes on the template page.
 */
export function ComposerWebsiteExamples({
  signals,
  page,
}: {
  readonly page: TemplatePage;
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
  const bindPreviews = useSet(bindWebsitePreviews$);
  const commitPreviews = useSet(commitWebsitePreviews$);
  const matches = useWebsiteExampleMatches(
    catalog?.websites ?? [],
    category,
    page.query,
  );
  const waitingForCatalog = category !== "holiday" && isLoading;
  const catalogFailed = category !== "holiday" && catalog === null;

  return (
    <section
      aria-label={copy.title}
      aria-busy={waitingForCatalog || undefined}
      className={TEMPLATE_PAGE_FILL}
    >
      <TemplateCategoryFilter
        value={category}
        onValueChange={selectCategory}
        label={copy.categoryLabel}
        categories={WEBSITE_EXAMPLE_CATEGORIES.map((value) => {
          return { value, label: copy.categories[value] };
        })}
      >
        <TabsContent value={category} className={TEMPLATE_PAGE_FILL}>
          <TemplateCategoryBody>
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
              ) : matches.length === 0 ? (
                <TemplateSearchEmpty message={copy.empty} />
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
                        key={match.key}
                        match={match}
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

function WebsiteExampleCard({
  match,
  signals,
}: {
  readonly match: WebsiteExampleMatch;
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
            },
          });
        }}
        title={site.title}
        description={site.sample}
        ratio="aspect-video"
        onSelect={() => {
          detach(choose(null, referencePrompt, lifetime), Reason.DomCallback);
        }}
      >
        <TemplateCoverImage
          coverUrl={coverUrl}
          previewVideoUrl={site.previewVideoUrl}
        />
      </TemplateSuggestionCard>
    );
  }
  const { item, title, prompt } = match;
  const selection = websitePreview(item);
  return (
    <TemplateSuggestionCard
      previewTitle={title}
      onPreview={() => {
        preview({
          type: "website",
          item: { ...item, examplePrompt: prompt },
        });
      }}
      title={title}
      description={prompt}
      ratio="aspect-video"
      onSelect={() => {
        detach(choose(selection, prompt, lifetime), Reason.DomCallback);
      }}
    >
      <TemplateCoverImage
        coverUrl={selection.coverUrl}
        previewVideoUrl={item.previewVideoUrl}
      />
    </TemplateSuggestionCard>
  );
}
