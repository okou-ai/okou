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

// Beside the purpose column, three covers share a row in the widest tray;
// a narrower tray, or a phone, takes two.
const EXAMPLE_GRID = "grid grid-cols-2 gap-x-3 gap-y-4 @lg:grid-cols-3";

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
  const { catalog, isLoading } = useBuiltinTemplateCatalog();
  const filters = signals.taskChips.websiteExamples;
  const category = useGet(filters.category$);
  const setCategory = useSet(filters.category$);
  const query = useGet(filters.query$);
  const setQuery = useSet(filters.query$);
  const words = query.trim().toLocaleLowerCase().split(/\s+/u).filter(Boolean);
  const matches = (catalog?.websites ?? []).flatMap((item) => {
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
        column={<WebsiteExampleSearch filters={filters} label={copy.search} />}
        className="-mt-1 h-[min(46dvh,25rem)]"
      >
        <TabsContent value={category} className="min-h-0 min-w-0 flex-1">
          <CapabilityTrayBody className="mt-0 h-full">
            <div className="@container">
              {isLoading ? (
                <div className={EXAMPLE_GRID}>
                  {templateCardSkeletons({
                    columns: 3,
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
    <div className="relative min-w-0 shrink-0">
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
