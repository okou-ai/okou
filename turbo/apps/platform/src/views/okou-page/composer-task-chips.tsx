import { DEFAULT_LOCALE } from "../../i18n/resources.ts";
import { BRAND_GUIDES } from "@okouai/core/brand-guide-templates";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Image } from "lucide-react";
import { cn, TabsContent } from "@okouai/ui";
import {
  TEMPLATE_PAGE_FILL,
  TemplateCategoryBody,
  type TemplatePage,
  TemplateCategoryFilter,
  TemplateSearchResults,
  templatePageQuery,
} from "./template-category-filter.tsx";
import { matchesTemplateQuery } from "./template-search.ts";
import {
  SOCIAL_DESIGNS,
  socialImageSelection,
} from "@okouai/core/social-image-templates";
import type { BuiltinDocumentTemplateItem } from "@okouai/api-contracts/contracts/builtin-templates";
import type { UserTemplateCatalogEntry } from "@okouai/api-contracts/contracts/user-templates";
import { r2ImageTransformUrl } from "@okouai/core/r2-image-transform";
import type { ComposerImagePreview } from "../../signals/okou-page/chat-composer.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import type {
  ComposerTask,
  ComposerTemplateTask,
} from "../../signals/okou-page/composer-task-chips.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import { TemplateImportCard } from "./chat-composer.tsx";
import { ComposerRail } from "./composer-rail.tsx";
import { TemplateCard, templateCardSkeletons } from "./template-card.tsx";
import { DocumentTemplateCover } from "./document-template-cover.tsx";
import {
  composerTemplatePreviews,
  DOCUMENT_CARD_PREVIEW_SIZE,
  illustrationPreview,
  POSTER_CARD_PREVIEW_SIZE,
  TECHNICAL_CARD_PREVIEW_SIZE,
  type ComposerTemplatePreview,
  toDocumentGenerationTemplate,
  type ComposerTemplatePreviewCategory,
} from "./composer-template-catalog.ts";
import { BuiltinTemplateError } from "./builtin-template-error.tsx";
import { useBuiltinTemplateCatalog } from "./use-builtin-template-catalog.ts";
import { useCustomTemplateRecommendations } from "./use-custom-template-recommendations.ts";
import { ComposerVisualizationOptions } from "./composer-visualization-options.tsx";
import { TemplateCoverImage } from "./website-motion-preview.tsx";
import {
  ComposerTemplateSuggestion,
  TemplateSuggestionCard,
} from "./composer-template-suggestion.tsx";

/**
 * The mixed shelf uses 4:5 tiles. Technical images keep their full 4:3
 * frame in both All and the dedicated category.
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

function BrandGuideCaption({ title }: { readonly title: string }) {
  const separator = title.indexOf(" · ");
  if (separator === -1) {
    return <span className="text-wrap text-xs">{title}</span>;
  }
  return (
    <span className="min-w-0 text-wrap text-xs font-medium leading-5 text-foreground">
      <span className="font-normal text-muted-foreground">
        {title.slice(0, separator)} ·{" "}
      </span>
      {title.slice(separator + 3)}
    </span>
  );
}

function ComposerTemplateCover({
  page,
  title,
  coverUrl,
  ratio,
  documentPage,
  brandGuide,
  previewFirst,
  onSelect,
  onPreview,
}: {
  readonly title: string;
  readonly page: boolean;
  readonly coverUrl: string | null;
  readonly ratio: string;
  readonly brandGuide?: boolean;
  readonly previewFirst?: boolean;
  /**
   * A document's first page sits on the tile's ground, cropped at the bottom.
   */
  readonly documentPage?: { readonly hasMorePages: boolean };
  readonly onSelect: () => void;
  readonly onPreview?: () => void;
}) {
  const { t } = useTranslation();
  if (previewFirst && onPreview) {
    return (
      <ComposerTemplateSuggestion title={title} onUse={onSelect}>
        <TemplateCard
          title={title}
          caption={brandGuide ? <BrandGuideCaption title={title} /> : undefined}
          label={t(
            ($) => {
              return $.chat.templates.previewTemplate;
            },
            { title },
          )}
          ratio={ratio}
          opensDialog
          onSelect={onPreview}
        >
          {coverUrl ? (
            <TemplateCoverImage coverUrl={coverUrl} />
          ) : (
            <Image size={24} aria-hidden />
          )}
        </TemplateCard>
      </ComposerTemplateSuggestion>
    );
  }
  return (
    <TemplateSuggestionCard
      page={page}
      onPreview={onPreview}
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
        <TemplateCoverImage coverUrl={coverUrl} />
      ) : (
        <Image size={24} aria-hidden />
      )}
    </TemplateSuggestionCard>
  );
}

interface TemplateShelfProps {
  readonly page?: TemplatePage;
  readonly signals: ComposerSignals;
}

function ComposerImageShelf(props: TemplateShelfProps) {
  const templates = useCustomTemplateRecommendations(
    props.signals,
    "illustration",
  );
  return (
    <ComposerTemplateShelf {...props} task="image" templates={templates} />
  );
}

function ComposerTemplateShelf({
  page,
  signals,
  task,
  templates = [],
}: TemplateShelfProps & {
  readonly templates?: readonly UserTemplateCatalogEntry[];
  readonly task: ComposerTemplateTask;
}) {
  const { t } = useTranslation();
  const { category } = TASK_TEMPLATE_SHELF[task];
  const { catalog: builtinCatalog, isLoading: builtinLoading } =
    useBuiltinTemplateCatalog();
  const previews = composerTemplatePreviews(category, builtinCatalog);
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
  const rail = (
    <ComposerTemplateRail
      page={!!page}
      signals={signals}
      task={task}
      templates={templates}
      previews={previews}
      isLoading={builtinLoading}
    />
  );
  return (
    <div
      className={cn(
        "flex min-w-0 flex-col",
        page ? TEMPLATE_PAGE_FILL : "gap-3",
      )}
      role="group"
      aria-label={label}
      aria-busy={builtinLoading || undefined}
    >
      <BuiltinTemplateError />
      {page ? (
        <TemplateCategoryBody page={page}>{rail}</TemplateCategoryBody>
      ) : (
        rail
      )}
    </div>
  );
}

type ImageCategory =
  | "all"
  | "custom"
  | "social"
  | "poster"
  | "illustration"
  | "technical"
  | "productMaterial"
  | "brandGuides";

const TECHNICAL_IMAGE_SHELF = {
  width: 200,
  ratio: "aspect-[4/3]",
  columns: 4,
} as const;

function customImagePreview(
  template: UserTemplateCatalogEntry,
): ComposerImagePreview {
  return {
    url: template.previewAssets[0]?.url ?? null,
    template: {
      type: "custom",
      selection: { userTemplateId: template.id },
    },
    attachment: {
      type: "custom",
      title: template.title,
      category: "illustration",
      ...(template.coverUrl === null
        ? {}
        : { previewImageUrl: template.coverUrl }),
    },
  };
}

export function ComposerTemplateRail({
  page,
  signals,
  task,
  category,
  templates,
  previews,
  isLoading = false,
  searching = false,
}: {
  readonly signals: ComposerSignals;
  readonly task: ComposerTemplateTask;
  readonly page: boolean;
  readonly category?: ImageCategory;
  readonly templates: readonly UserTemplateCatalogEntry[];
  readonly previews: readonly ComposerTemplatePreview[];
  readonly isLoading?: boolean;
  readonly searching?: boolean;
}) {
  const shelf =
    category === "technical"
      ? TECHNICAL_IMAGE_SHELF
      : TASK_TEMPLATE_SHELF[task];
  const { width, columns } = shelf;
  const ratio = category === "poster" ? "aspect-[3/4]" : shelf.ratio;
  // Importing answers no search, so a search sets it aside.
  const showImport =
    task === "image" && (!category || category === "all") && !searching;
  const previewFirst = category !== undefined && !page;
  const leadingCount =
    templates.length + previews.length + (showImport ? 1 : 0);
  const insertTemplate = useSet(signals.taskChips.insertTemplateAndSave$);
  const previewRecommendation = useSet(signals.template.previewRecommendation$);
  const viewSignal = useViewSignal();
  return (
    <ComposerRail
      page={page}
      rail={`templates:${task}`}
      itemWidth={width}
      items={[
        ...(showImport
          ? [
              <TemplateImportCard
                key="import"
                signals={signals}
                kind="illustration"
              />,
            ]
          : []),
        ...templates.map((template) => {
          const item = customImagePreview(template);
          return (
            <ComposerTemplateCover
              page={page}
              key={template.id}
              previewFirst={previewFirst}
              title={template.title}
              coverUrl={item.url}
              ratio={ratio}
              onPreview={
                page || previewFirst
                  ? () => {
                      previewRecommendation({ type: "image", item });
                    }
                  : undefined
              }
              onSelect={() => {
                detach(insertTemplate(item, viewSignal), Reason.DomCallback);
              }}
            />
          );
        }),
        ...previews.map((preview) => {
          const { websiteItem } = preview;
          return (
            <ComposerTemplateCover
              page={page}
              key={preview.slug}
              brandGuide={!!preview.pages}
              previewFirst={previewFirst || !!preview.pages}
              title={preview.title}
              coverUrl={preview.coverUrl}
              ratio={ratio}
              onPreview={
                websiteItem || page || previewFirst
                  ? () => {
                      if (websiteItem) {
                        previewRecommendation({
                          type: "website",
                          item: { ...websiteItem, fromPage: page },
                        });
                      } else {
                        previewRecommendation({
                          type: "image",
                          item: {
                            url: preview.imageUrl,
                            pages: preview.pages,
                            template: preview.template,
                            attachment: preview.attachment,
                          },
                        });
                      }
                    }
                  : undefined
              }
              onSelect={() => {
                detach(insertTemplate(preview, viewSignal), Reason.DomCallback);
              }}
            />
          );
        }),
        ...(isLoading
          ? templateCardSkeletons({ columns, leadingCount, ratio })
          : []),
      ]}
    />
  );
}

function useSocialImagePreviews() {
  const { t } = useTranslation();
  return SOCIAL_DESIGNS.map((design) => {
    const selection = socialImageSelection(design);
    return illustrationPreview({
      ...design,
      title: t(($) => {
        return $.chat.templates.socialTitles[design.slug];
      }),
      englishTitle: design.title,
      illustrationStyleId: selection.id,
      previewImage: selection.url,
    });
  });
}

function useBrandGuidePreviews() {
  const { t } = useTranslation();
  return BRAND_GUIDES.map((guide) => {
    const title = t(($) => {
      return $.chat.templates.brandGuides[guide.slug];
    });
    return {
      ...illustrationPreview({
        slug: guide.id,
        title,
        englishTitle: t(
          ($) => {
            return $.chat.templates.brandGuides[guide.slug];
          },
          { lng: DEFAULT_LOCALE },
        ),
        illustrationStyleId: guide.id,
        previewImage: guide.cover,
      }),
      pages: guide.pages,
    };
  });
}

function useImageCategoryLabels() {
  const { t } = useTranslation();
  return {
    brandGuides: t(($) => {
      return $.chat.templates.categories.brandGuides;
    }),
    all: t(($) => {
      return $.ideation.all;
    }),
    custom: t(($) => {
      return $.templates.custom;
    }),
    social: t(($) => {
      return $.chat.templates.categories.social;
    }),
    poster: t(($) => {
      return $.chat.templates.categories.poster;
    }),
    illustration: t(($) => {
      return $.chat.templates.categories.illustration;
    }),
    technical: t(($) => {
      return $.chat.templates.categories.technical;
    }),
    productMaterial: t(($) => {
      return $.chat.templates.categories.productMaterial;
    }),
  };
}

function useImageTemplatePanels(signals: ComposerSignals) {
  const templates = useCustomTemplateRecommendations(signals, "illustration");
  const { catalog, isLoading } = useBuiltinTemplateCatalog();
  const owned = templates.filter((template) => {
    return template.canManage;
  });
  const social = useSocialImagePreviews();
  const posters =
    catalog?.posters.map((item) => {
      return illustrationPreview(item, POSTER_CARD_PREVIEW_SIZE);
    }) ?? [];
  const illustrations = composerTemplatePreviews("illustration", catalog);
  const technical =
    catalog?.technicalImages.map((item) => {
      return illustrationPreview(item, TECHNICAL_CARD_PREVIEW_SIZE);
    }) ?? [];
  const productMaterial =
    catalog?.productMaterialImages.map((item) => {
      return illustrationPreview(item);
    }) ?? [];
  const guides = useBrandGuidePreviews();
  const panels = [
    {
      category: "all" as const,
      templates,
      previews: [...social, ...posters, ...illustrations],
      isLoading,
    },
    ...(owned.length > 0
      ? [{ category: "custom" as const, templates: owned, previews: [] }]
      : []),
    { category: "social" as const, templates: [], previews: social },
    ...(posters.length > 0
      ? [{ category: "poster" as const, templates: [], previews: posters }]
      : []),
    ...(illustrations.length > 0
      ? [
          {
            category: "illustration" as const,
            templates: [],
            previews: illustrations,
          },
        ]
      : []),
    ...(technical.length > 0
      ? [{ category: "technical" as const, templates: [], previews: technical }]
      : []),
    ...(productMaterial.length > 0
      ? [
          {
            category: "productMaterial" as const,
            templates: [],
            previews: productMaterial,
          },
        ]
      : []),
    { category: "brandGuides" as const, templates: [], previews: guides },
  ];
  return { panels, isLoading, catalogReady: catalog !== null };
}

function filterImagePanel<
  Panel extends {
    readonly templates: readonly UserTemplateCatalogEntry[];
    readonly previews: readonly ComposerTemplatePreview[];
  },
>(panel: Panel, query: string): Panel {
  return {
    ...panel,
    templates: panel.templates.filter((template) => {
      return matchesTemplateQuery(query, template.title);
    }),
    previews: panel.previews.filter((preview) => {
      return matchesTemplateQuery(
        query,
        [preview.title, preview.englishTitle],
        [preview.slug],
      );
    }),
  };
}

export function ComposerImageTemplateCategories({
  page,
  signals,
}: {
  readonly page?: TemplatePage;
  readonly signals: ComposerSignals;
}) {
  const { t } = useTranslation();
  const { panels, isLoading, catalogReady } = useImageTemplatePanels(signals);
  const labels = useImageCategoryLabels();
  const category = useGet(signals.taskChips.imageCategory$);
  const selectCategory = useSet(signals.taskChips.selectImageCategory$);
  const activePanel =
    panels.find((panel) => {
      return panel.category === category;
    }) ?? panels[0]!;
  const query = templatePageQuery(page);
  const shownActive = filterImagePanel(activePanel, query);
  // Reuse the filtered category grids after the mixed tiles in All so the
  // technical covers stay uncropped. Guides still wait for the remote styles.
  const trailingShelves =
    shownActive.category === "all"
      ? panels
          .filter(({ category: panelCategory }) => {
            return (
              panelCategory === "technical" ||
              panelCategory === "productMaterial" ||
              (panelCategory === "brandGuides" && !isLoading)
            );
          })
          .map((panel) => {
            return filterImagePanel(panel, query);
          })
          .filter(({ previews }) => {
            return previews.length > 0;
          })
      : [];
  const shelves = [shownActive, ...trailingShelves];
  const count = shelves.reduce((total, shelf) => {
    return total + shelf.templates.length + shelf.previews.length;
  }, 0);
  return (
    <div
      role="group"
      aria-label={t(($) => {
        return $.chat.taskChips.shelf.image;
      })}
      aria-busy={isLoading || undefined}
      className={cn("flex min-w-0 flex-col", page && TEMPLATE_PAGE_FILL)}
    >
      <BuiltinTemplateError />
      <TemplateCategoryFilter
        page={page}
        value={shownActive.category}
        onValueChange={selectCategory}
        label={t(($) => {
          return $.ideation.categoryFilter;
        })}
        categories={panels.map(({ category: panelCategory }) => {
          return { value: panelCategory, label: labels[panelCategory] };
        })}
      >
        <TabsContent
          value={shownActive.category}
          className={cn("min-w-0", page && TEMPLATE_PAGE_FILL)}
        >
          <TemplateCategoryBody page={page}>
            <TemplateSearchResults
              page={page}
              catalogReady={catalogReady}
              count={count}
            >
              <div className="flex min-w-0 flex-col gap-4">
                {shelves.map((shelf) => {
                  if (
                    query &&
                    !shelf.templates.length &&
                    !shelf.previews.length
                  ) {
                    return null;
                  }
                  return (
                    <ComposerTemplateRail
                      key={shelf.category}
                      page={!!page}
                      signals={signals}
                      task="image"
                      searching={query !== ""}
                      {...shelf}
                    />
                  );
                })}
              </div>
            </TemplateSearchResults>
          </TemplateCategoryBody>
        </TabsContent>
      </TemplateCategoryFilter>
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
  page,
  signals,
  category = "all",
  templates,
  items,
  isLoading = false,
  searching = false,
}: DocumentTemplateRailProps & {
  readonly page: boolean;
  readonly category?: DocumentCategory;
  readonly searching?: boolean;
}) {
  const selectTemplate = useSet(signals.taskChips.selectTemplateAndSave$);
  const previewRecommendation = useSet(signals.template.previewRecommendation$);
  const viewSignal = useViewSignal();
  return (
    <ComposerRail
      page={page}
      rail={`templates:document:${category}`}
      itemWidth={200}
      items={[
        // Importing answers no search, so a search sets it aside.
        ...(category === "all" && !searching
          ? [
              <TemplateImportCard
                key="import"
                signals={signals}
                kind="document"
              />,
            ]
          : []),
        ...templates.map((template) => {
          return (
            <ComposerTemplateCover
              page={page}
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
                detach(
                  selectTemplate(
                    {
                      template: {
                        type: "custom",
                        selection: { userTemplateId: template.id },
                      },
                      attachment: {
                        type: "custom",
                        title: template.title,
                        category: "document",
                      },
                      type: "document",
                    },
                    viewSignal,
                  ),
                  Reason.DomCallback,
                );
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
                  page={page}
                  key={item.id}
                  title={item.title}
                  coverUrl={r2ImageTransformUrl(
                    item.previewImageUrl,
                    DOCUMENT_CARD_PREVIEW_SIZE,
                  )}
                  ratio="aspect-[4/3]"
                  documentPage={{ hasMorePages: item.previewPages.length > 1 }}
                  onPreview={() => {
                    previewRecommendation({
                      type: "document",
                      item,
                    });
                  }}
                  onSelect={() => {
                    detach(
                      selectTemplate(
                        {
                          template: toDocumentGenerationTemplate(item),
                          attachment: {
                            type: "document",
                            title: item.title,
                            category: "document",
                          },
                        },
                        viewSignal,
                      ),
                      Reason.DomCallback,
                    );
                  }}
                />
              );
            })),
      ]}
    />
  );
}

/**
 * Document's covers sorted into the catalog's categories, with Custom for the
 * member's own uploads when there are any. The categories narrow the covers
 * from one line above their window.
 */
export function ComposerDocumentTemplateCategories({
  page,
  signals,
}: {
  readonly page?: TemplatePage;
  readonly signals: ComposerSignals;
}) {
  const { t } = useTranslation();
  const templates = useCustomTemplateRecommendations(signals, "document");
  const { catalog, isLoading } = useBuiltinTemplateCatalog();
  const items = catalog?.documents ?? [];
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
  const category = useGet(signals.taskChips.documentCategory$);
  const selectCategory = useSet(signals.taskChips.selectDocumentCategory$);
  const activePanel =
    panels.find((panel) => {
      return panel.category === category;
    }) ?? panels[0]!;
  const query = templatePageQuery(page);
  const shownPanel = {
    ...activePanel,
    templates: activePanel.templates.filter((template) => {
      return matchesTemplateQuery(query, template.title);
    }),
    items: activePanel.items.filter((item) => {
      return matchesTemplateQuery(
        query,
        [item.title, item.englishTitle],
        [categoryLabels[item.category]],
      );
    }),
  };
  return (
    <div
      role="group"
      aria-label={t(($) => {
        return $.chat.taskChips.shelf.document;
      })}
      aria-busy={isLoading || undefined}
      className={cn("flex min-w-0 flex-col", page && TEMPLATE_PAGE_FILL)}
    >
      <BuiltinTemplateError />
      <TemplateCategoryFilter
        page={page}
        value={shownPanel.category}
        onValueChange={selectCategory}
        label={t(($) => {
          return $.ideation.categoryFilter;
        })}
        categories={panels.map(({ category }) => {
          return { value: category, label: categoryLabels[category] };
        })}
      >
        <TabsContent
          value={shownPanel.category}
          className={cn(
            "min-w-0 @max-sm:[&_[data-rail-track]]:grid-cols-2",
            page && TEMPLATE_PAGE_FILL,
          )}
        >
          <TemplateCategoryBody page={page}>
            <TemplateSearchResults
              page={page}
              catalogReady={catalog !== null}
              count={shownPanel.templates.length + shownPanel.items.length}
            >
              <ComposerDocumentTemplateRail
                page={!!page}
                signals={signals}
                searching={query !== ""}
                {...shownPanel}
              />
            </TemplateSearchResults>
          </TemplateCategoryBody>
        </TabsContent>
      </TemplateCategoryFilter>
    </div>
  );
}

/** The tray owns the title and "View all"; shelves retain accessible labels. */
export function ComposerTaskTemplates({
  page,
  signals,
  selected,
}: {
  readonly page?: TemplatePage;
  readonly signals: ComposerSignals;
  readonly selected: Exclude<
    ComposerTask,
    "workflow" | "presentation" | "document"
  >;
}) {
  if (selected === "visualization") {
    return <ComposerVisualizationOptions page={!!page} signals={signals} />;
  }
  if (selected === "image") {
    return <ComposerImageShelf page={page} signals={signals} />;
  }
  return (
    <ComposerTemplateShelf page={page} signals={signals} task={selected} />
  );
}
