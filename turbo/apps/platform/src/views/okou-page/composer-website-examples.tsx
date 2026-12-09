import { Button, Input, SegmentControl, SegmentControlItem } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { ArrowUpRight, Search } from "lucide-react";
import { useTranslation } from "react-i18next";
import { platformStaticAssetUrl } from "../../lib/static-assets.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import {
  WEBSITE_EXAMPLE_CATEGORIES,
  WEBSITE_EXAMPLES,
} from "../../signals/okou-page/composer-website-examples.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { ComposerTemplateSuggestion } from "./composer-template-suggestion.tsx";
import { TemplateCard } from "./template-card.tsx";

const EXAMPLE_ASSETS = "website-examples/v1";

export function ComposerWebsiteExamples({
  signals,
}: {
  readonly signals: ComposerSignals;
}) {
  const { t } = useTranslation();
  const copy = t(
    ($) => {
      return $.chat.websiteExamples;
    },
    { returnObjects: true },
  );
  const filters = signals.taskChips.websiteExamples;
  const category = useGet(filters.category$);
  const setCategory = useSet(filters.category$);
  const query = useGet(filters.query$);
  const setQuery = useSet(filters.query$);
  const words = query.trim().toLocaleLowerCase().split(/\s+/u).filter(Boolean);
  const matches = WEBSITE_EXAMPLES.filter((item) => {
    const { title, description, prompt } = copy.items[item.id];
    const searchable =
      `${title} ${copy.categories[item.category]} ${description} ${prompt}`.toLocaleLowerCase();
    return (
      (category === "all" || category === item.category) &&
      words.every((word) => {
        return searchable.includes(word);
      })
    );
  });

  return (
    <section
      aria-label={copy.title}
      className="@container flex min-w-0 flex-col gap-3"
    >
      <div className="flex min-w-0 flex-col-reverse gap-2 @2xl:flex-row @2xl:items-center @2xl:justify-between">
        <div className="min-w-0 overflow-x-auto [scrollbar-width:thin]">
          <SegmentControl
            size="sm"
            variant="plain"
            aria-label={copy.categoryLabel}
            value={category}
            onValueChange={setCategory}
            className="w-max max-w-none"
          >
            {WEBSITE_EXAMPLE_CATEGORIES.map((c) => {
              return (
                <SegmentControlItem
                  key={c}
                  value={c}
                  className="shrink-0 whitespace-nowrap"
                >
                  {copy.categories[c]}
                </SegmentControlItem>
              );
            })}
          </SegmentControl>
        </div>
        <div className="relative min-w-0 shrink-0 @2xl:w-40">
          <Search
            size={15}
            aria-hidden
            className="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 text-muted-foreground"
          />
          <Input
            type="search"
            aria-label={copy.search}
            placeholder={copy.search}
            value={query}
            onChange={(event) => {
              setQuery(event.currentTarget.value);
            }}
            className="h-8 pl-8"
          />
        </div>
      </div>
      {matches.length === 0 ? (
        <div className="flex flex-col items-center gap-2 py-8">
          <p role="status" className="text-sm text-muted-foreground">
            {copy.empty}
          </p>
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
        </div>
      ) : (
        <div className="grid grid-cols-2 gap-x-3 gap-y-4 @lg:grid-cols-3 @2xl:grid-cols-4">
          {matches.map(({ id }) => {
            return (
              <WebsiteExampleCard
                key={id}
                id={id}
                item={copy.items[id]}
                useLabel={copy.use}
                signals={signals}
              />
            );
          })}
        </div>
      )}
    </section>
  );
}

function WebsiteExampleCard({
  id,
  item,
  useLabel,
  signals,
}: {
  readonly id: (typeof WEBSITE_EXAMPLES)[number]["id"];
  readonly item: { title: string; description: string; prompt: string };
  readonly useLabel: string;
  readonly signals: ComposerSignals;
}) {
  const preview = useSet(signals.template.previewRecommendation$);
  const prepare = useSet(signals.taskChips.home.useWebsiteExample$);
  const lifetime = useGet(pageSignal$);
  const { title, description, prompt } = item;
  const cover = platformStaticAssetUrl(
    `${EXAMPLE_ASSETS}/assets/thumb-${id}.webp`,
  );
  return (
    <ComposerTemplateSuggestion
      title={title}
      onPreview={() => {
        preview({
          type: "website",
          item: {
            title,
            previewImageUrl: cover,
            previewUrl: platformStaticAssetUrl(
              `${EXAMPLE_ASSETS}/index.html?id=${id}`,
            ),
            example: { description, prompt },
          },
        });
      }}
    >
      <TemplateCard
        title={title}
        label={title}
        description={description}
        ratio="aspect-video"
        onSelect={() => {
          detach(prepare(prompt, lifetime), Reason.DomCallback);
        }}
      >
        <img
          src={cover}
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
