import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Image } from "lucide-react";
import { Tabs, TabsContent, TabsList, TabsTrigger } from "@okouai/ui";
import { CapabilityTrayBody } from "./capability-tray-body.tsx";
import type { BuiltinDocumentTemplateItem } from "@okouai/api-contracts/contracts/builtin-templates";
import type { UserTemplateCatalogEntry } from "@okouai/api-contracts/contracts/user-templates";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { r2ImageTransformUrl } from "@okouai/core/r2-image-transform";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import type {
  ComposerTask,
  ComposerTemplateTask,
} from "../../signals/okou-page/composer-task-chips.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  ComposerPresentationRecommendations,
  TemplateImportCard,
} from "./chat-composer.tsx";
import { ComposerRail } from "./composer-rail.tsx";
import { TemplateCard, templateCardSkeletons } from "./template-card.tsx";
import { DocumentTemplateCover } from "./document-template-cover.tsx";
import {
  composerTemplatePreviews,
  toDocumentGenerationTemplate,
  type ComposerTemplatePreviewCategory,
} from "./composer-template-catalog.ts";
import { useBuiltinTemplateCatalog } from "./use-builtin-template-catalog.ts";
import { useCustomTemplateRecommendations } from "./use-custom-template-recommendations.ts";
import { ComposerVisualizationOptions } from "./composer-visualization-options.tsx";
import { ComposerTemplateSuggestion } from "./composer-template-suggestion.tsx";

/**
 * Illustration styles run 20 portrait, 9 square and 3 landscape, so their own
 * proportions cannot line up. One 4:5 tile centre-crops them into a single
 * rhythm; a style sample is judged on texture and palette, and the uncropped
 * artwork is used when generating. The other two catalogs are
 * screenshots of 16:9 artifacts and keep that ratio.
 */
const TASK_TEMPLATE_SHELF = {
  image: {
    category: "illustration",
    width: 118,
    ratio: "aspect-[4/5]",
    columns: 7,
  },
  website: {
    category: "website",
    width: 200,
    ratio: "aspect-video",
    columns: 4,
  },
} as const satisfies Record<
  ComposerTemplateTask,
  {
    readonly category: ComposerTemplatePreviewCategory;
    readonly width: number;
    readonly ratio: string;
    readonly columns: number;
  }
>;

/**
 * One cover. Selecting it attaches the template to the composer the same way
 * the slash panel does; the catalog already pairs each preview with the
 * attachment its chip stores.
 */
function ComposerTemplateCover({
  title,
  coverUrl,
  ratio,
  documentPage,
  onSelect,
  onPreview,
}: {
  readonly title: string;
  readonly coverUrl: string | null;
  readonly ratio: string;
  /**
   * A document's first page sits on the tile's ground, cropped at the bottom.
   */
  readonly documentPage?: { readonly hasMorePages: boolean };
  readonly onSelect: () => void;
  readonly onPreview?: () => void;
}) {
  const { t } = useTranslation();
  return (
    <ComposerTemplateSuggestion title={title} onPreview={onPreview}>
      <TemplateCard
        title={title}
        label={t(
          ($) => {
            return $.chat.composer.slashPanel.useTemplate;
          },
          { title },
        )}
        ratio={ratio}
        onSelect={onSelect}
      >
        {coverUrl && documentPage ? (
          <DocumentTemplateCover
            coverUrl={coverUrl}
            hasMorePages={documentPage.hasMorePages}
          />
        ) : coverUrl ? (
          <img
            src={coverUrl}
            alt=""
            loading="lazy"
            className="h-full w-full object-cover object-center"
          />
        ) : (
          <Image size={24} aria-hidden />
        )}
      </TemplateCard>
    </ComposerTemplateSuggestion>
  );
}

function ComposerTemplateShelf({
  signals,
  task,
}: {
  readonly signals: ComposerSignals;
  readonly task: ComposerTemplateTask;
}) {
  const { t } = useTranslation();
  const { category, width, ratio, columns } = TASK_TEMPLATE_SHELF[task];
  const { catalog: builtinCatalog, isLoading: builtinLoading } =
    useBuiltinTemplateCatalog();
  const previews = composerTemplatePreviews(category, builtinCatalog);
  const custom = useCustomTemplateRecommendations(signals, "illustration");
  const leadingCount = task === "image" ? 1 + custom.length : 0;
  const setMode = useSet(signals.create.setMode$);
  const insertTemplate = useSet(signals.template.insertTemplate$);
  const previewRecommendation = useSet(signals.template.previewRecommendation$);
  const saveDraft = useSet(signals.draft.save$);
  const pageSignal = useGet(pageSignal$);
  // Named one key at a time: the extractor only keeps keys it can see.
  const labels = {
    image: t(($) => {
      return $.chat.taskChips.shelf.image;
    }),
    website: t(($) => {
      return $.chat.taskChips.shelf.website;
    }),
  };
  const label = labels[task];
  return (
    <div
      className="flex min-w-0 flex-col gap-3"
      role="group"
      aria-label={label}
      aria-busy={builtinLoading || undefined}
    >
      <ComposerRail
        rail={`templates:${task}`}
        itemWidth={width}
        items={[
          ...(task === "image"
            ? [
                <TemplateImportCard
                  key="import"
                  signals={signals}
                  kind="illustration"
                  onImported={() => {
                    setMode(null);
                  }}
                />,
              ]
            : []),
          ...(task === "image" ? custom : []).map((template) => {
            return (
              <ComposerTemplateCover
                key={template.id}
                title={template.title}
                coverUrl={template.previewAssets[0]?.url ?? null}
                ratio={ratio}
                onSelect={() => {
                  insertTemplate(
                    {
                      type: "custom",
                      selection: { userTemplateId: template.id },
                    },
                    {
                      type: "custom",
                      title: template.title,
                      category: "illustration",
                      ...(template.coverUrl === null
                        ? {}
                        : { previewImageUrl: template.coverUrl }),
                    },
                  );
                  detach(saveDraft(pageSignal), Reason.DomCallback);
                }}
              />
            );
          }),
          ...(builtinLoading
            ? templateCardSkeletons({ columns, leadingCount, ratio })
            : previews.map((preview) => {
                const websiteItem = preview.websiteItem ?? null;
                return (
                  <ComposerTemplateCover
                    key={preview.slug}
                    title={preview.title}
                    coverUrl={preview.coverUrl}
                    ratio={ratio}
                    onPreview={
                      websiteItem === null
                        ? undefined
                        : () => {
                            previewRecommendation({
                              type: "website",
                              item: websiteItem,
                            });
                          }
                    }
                    onSelect={() => {
                      insertTemplate(preview.template, preview.attachment);
                      detach(saveDraft(pageSignal), Reason.DomCallback);
                    }}
                  />
                );
              })),
        ]}
      />
    </div>
  );
}

type DocumentCategory =
  "all" | "custom" | BuiltinDocumentTemplateItem["category"];

interface DocumentTemplateRailProps {
  readonly signals: ComposerSignals;
  readonly templates: readonly UserTemplateCatalogEntry[];
  readonly items: readonly BuiltinDocumentTemplateItem[];
  readonly isLoading?: boolean;
}

function ComposerDocumentTemplateRail({
  signals,
  category = "all",
  templates,
  items,
  isLoading = false,
}: DocumentTemplateRailProps & { readonly category?: DocumentCategory }) {
  const setMode = useSet(signals.create.setMode$);
  const selectTemplate = useSet(signals.taskChips.selectTemplate$);
  const previewRecommendation = useSet(signals.template.previewRecommendation$);
  const saveDraft = useSet(signals.draft.save$);
  const pageSignal = useGet(pageSignal$);
  return (
    <ComposerRail
      rail={`templates:document:${category}`}
      itemWidth={200}
      items={[
        ...(category === "all"
          ? [
              <TemplateImportCard
                key="import"
                signals={signals}
                kind="document"
                onImported={() => {
                  setMode(null);
                }}
              />,
            ]
          : []),
        ...templates.map((template) => {
          return (
            <ComposerTemplateCover
              key={template.id}
              title={template.title}
              coverUrl={template.coverUrl}
              ratio="aspect-[4/3]"
              documentPage={{
                hasMorePages: template.coverHasMorePages,
              }}
              onPreview={() => {
                previewRecommendation({
                  type: "custom",
                  templateId: template.id,
                  kind: "document",
                });
              }}
              onSelect={() => {
                selectTemplate(
                  {
                    type: "custom",
                    selection: { userTemplateId: template.id },
                  },
                  {
                    type: "custom",
                    title: template.title,
                    category: "document",
                  },
                  "document",
                );
                detach(saveDraft(pageSignal), Reason.DomCallback);
              }}
            />
          );
        }),
        ...(isLoading
          ? templateCardSkeletons({
              columns: 4,
              leadingCount: 1 + templates.length,
              ratio: "aspect-[4/3]",
            })
          : items.map((item) => {
              return (
                <ComposerTemplateCover
                  key={item.id}
                  title={item.title}
                  coverUrl={r2ImageTransformUrl(item.previewImageUrl, {
                    width: 284,
                  })}
                  ratio="aspect-[4/3]"
                  documentPage={{ hasMorePages: item.previewPages.length > 1 }}
                  onPreview={() => {
                    previewRecommendation({
                      type: "document",
                      item,
                    });
                  }}
                  onSelect={() => {
                    selectTemplate(toDocumentGenerationTemplate(item), {
                      type: "document",
                      title: item.title,
                      category: "document",
                    });
                    detach(saveDraft(pageSignal), Reason.DomCallback);
                  }}
                />
              );
            })),
      ]}
    />
  );
}

export function ComposerDocumentRecommendations({
  signals,
}: {
  readonly signals: ComposerSignals;
}) {
  const { t } = useTranslation();
  const switches = useLastResolved(featureSwitches$);
  const templates = useCustomTemplateRecommendations(signals, "document");
  const { catalog, isLoading } = useBuiltinTemplateCatalog();
  const rail = {
    signals,
    templates,
    items: catalog?.documents ?? [],
    isLoading,
  };
  return (
    <div
      role="group"
      aria-label={t(($) => {
        return $.chat.taskChips.shelf.document;
      })}
      aria-busy={isLoading || undefined}
      className="flex min-w-0 flex-col"
    >
      {switches?.[FeatureSwitchKey.ComposerDocumentTemplateCategories] ? (
        <DocumentTemplateTabs {...rail} />
      ) : (
        <CapabilityTrayBody>
          <ComposerDocumentTemplateRail {...rail} />
        </CapabilityTrayBody>
      )}
    </div>
  );
}

function DocumentTemplateTabs({
  signals,
  templates,
  items,
  isLoading,
}: DocumentTemplateRailProps) {
  const { t } = useTranslation();
  // The catalog grants management only to the uploader, including their
  // organization-visible templates. Colleagues' shared documents stay in All.
  const owned = templates.filter((template) => {
    return template.canManage;
  });
  const categories = new Set(
    items.map((item) => {
      return item.category;
    }),
  );
  const panels = [
    { category: "all" as const, templates, items, isLoading },
    ...(owned.length > 0
      ? [{ category: "custom" as const, templates: owned, items: [] }]
      : []),
    ...Array.from(categories, (category) => {
      return {
        category,
        templates: [],
        items: items.filter((item) => {
          return item.category === category;
        }),
      };
    }),
  ];
  const categoryLabels = {
    ...t(
      ($) => {
        return $.documentTemplates.categories;
      },
      { returnObjects: true },
    ),
    custom: t(($) => {
      return $.templates.custom;
    }),
  };
  return (
    <Tabs
      defaultValue="all"
      className="@container -mt-1 flex h-61 min-w-0 flex-col gap-2"
    >
      <TabsList
        variant="plain"
        activateOnFocus
        aria-label={t(($) => {
          return $.ideation.categoryFilter;
        })}
        className="flex h-7 w-full shrink-0 justify-start overflow-x-auto [scrollbar-width:none]"
      >
        {panels.map(({ category }) => {
          return (
            <TabsTrigger
              key={category}
              value={category}
              className="relative px-2 text-xs data-active:bg-transparent data-active:after:absolute data-active:after:inset-x-2 data-active:after:bottom-0 data-active:after:h-0.5 data-active:after:rounded-full data-active:after:bg-foreground focus-visible:ring-inset"
            >
              {categoryLabels[category]}
            </TabsTrigger>
          );
        })}
      </TabsList>
      {panels.map((panel) => {
        return (
          <TabsContent
            key={panel.category}
            value={panel.category}
            className="min-h-0 flex-1 @max-sm:[&_[data-rail-track]]:grid-cols-2"
          >
            <CapabilityTrayBody className="mt-0 h-full">
              <ComposerDocumentTemplateRail signals={signals} {...panel} />
            </CapabilityTrayBody>
          </TabsContent>
        );
      })}
    </Tabs>
  );
}

/** The tray owns the title and "View all"; shelves retain accessible labels. */
export function ComposerTaskTemplates({
  signals,
  selected,
}: {
  readonly signals: ComposerSignals;
  readonly selected: Exclude<ComposerTask, "workflow" | "report" | "document">;
}) {
  if (selected === "presentation") {
    return <ComposerPresentationRecommendations signals={signals} />;
  }
  if (selected === "visualization") {
    return <ComposerVisualizationOptions signals={signals} />;
  }
  return <ComposerTemplateShelf signals={signals} task={selected} />;
}
