import { useSet } from "ccstate-react";
import { surfaceVariants, cn } from "@okouai/ui";
import { useTranslation } from "react-i18next";

import { scrollArtifactCardIntoViewRef$ } from "../../signals/artifacts-page/artifact-catalog-signals.ts";
import type { CatalogArtifact } from "../../signals/artifacts-page/create-artifact-catalog-signals.ts";
import { ArtifactLibraryPage } from "./artifact-library-page.tsx";
import { emptyArtifactImg } from "../okou-page/platform-assets.ts";
import {
  ArtifactCatalogCover,
  artifactGalleryKind,
  artifactKindIcon,
  useArtifactKindLabel,
  type ArtifactCatalogAppearance,
} from "./artifact-catalog-cover.tsx";

const ARTIFACT_GRID_CLASS_NAME =
  "grid grid-cols-[repeat(auto-fit,minmax(min(100%,292px),1fr))] gap-3";
const ARTIFACT_GALLERY_CLASS_NAME =
  "grid grid-cols-[repeat(auto-fill,minmax(min(100%,240px),1fr))] gap-x-6 gap-y-8";

function ArtifactCatalogCard({
  artifact,
  onOpen,
  scrollIntoView,
  appearance,
}: {
  readonly artifact: CatalogArtifact;
  readonly onOpen: (artifactId: string) => void;
  readonly scrollIntoView: boolean;
  readonly appearance: ArtifactCatalogAppearance;
}) {
  const { t } = useTranslation();
  const gallery = appearance === "gallery";
  const displayKind = gallery ? artifactGalleryKind(artifact) : artifact.kind;
  const kindLabel = useArtifactKindLabel(displayKind);
  const scrollArtifactCardIntoViewRef = useSet(scrollArtifactCardIntoViewRef$);
  return (
    <button
      ref={scrollIntoView ? scrollArtifactCardIntoViewRef : undefined}
      type="button"
      data-artifact-id={artifact.id}
      aria-label={t(
        ($) => {
          return $.artifacts.catalog.cardPreview;
        },
        {
          title: artifact.title,
        },
      )}
      onClick={() => {
        onOpen(artifact.id);
      }}
      className={cn(
        "group flex w-full min-w-0 flex-col text-left outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2",
        gallery
          ? "rounded-surface"
          : "overflow-hidden rounded-lg border border-border bg-card transition-colors hover:border-foreground/20",
      )}
    >
      <ArtifactCatalogCover artifact={artifact} appearance={appearance} />
      <span
        className={cn(
          "flex min-w-0 shrink-0",
          gallery
            ? "w-full flex-col gap-1 px-1 pt-3"
            : "items-center border-t border-border p-3",
        )}
      >
        <span
          className={cn(
            "min-w-0 truncate text-sm leading-5 text-foreground",
            gallery ? "font-medium" : "font-semibold",
          )}
        >
          {artifact.title}
        </span>
        {gallery && (
          <span className="flex items-center gap-1.5 text-xs text-muted-foreground">
            <span aria-hidden>{artifactKindIcon(displayKind, 14)}</span>
            {kindLabel}
          </span>
        )}
      </span>
    </button>
  );
}

export function ArtifactCatalogGrid({
  artifacts,
  onOpen,
  scrollToArtifactId = null,
  appearance = "card",
}: {
  readonly artifacts: readonly CatalogArtifact[];
  readonly onOpen: (artifactId: string) => void;
  readonly scrollToArtifactId?: string | null;
  readonly appearance?: ArtifactCatalogAppearance;
}) {
  return (
    <div
      data-testid="artifact-catalog-grid"
      className={
        appearance === "gallery"
          ? ARTIFACT_GALLERY_CLASS_NAME
          : ARTIFACT_GRID_CLASS_NAME
      }
    >
      {artifacts.map((artifact) => {
        return (
          <ArtifactCatalogCard
            key={artifact.id}
            artifact={artifact}
            onOpen={onOpen}
            scrollIntoView={artifact.id === scrollToArtifactId}
            appearance={appearance}
          />
        );
      })}
    </div>
  );
}

export function ArtifactCatalogSkeleton({
  layout = "grid",
  appearance = "card",
}: {
  readonly layout?: "grid" | "list";
  readonly appearance?: ArtifactCatalogAppearance;
} = {}) {
  const { t } = useTranslation();
  const loadingLabel = t(($) => {
    return $.artifacts.catalog.loading;
  });
  if (layout === "list") {
    return (
      <div
        className={surfaceVariants({
          className: "divide-y divide-border overflow-hidden",
        })}
        aria-label={loadingLabel}
      >
        {Array.from({ length: 8 }, (_, index) => {
          return (
            <div key={index} className="flex items-center gap-3 px-4 py-3">
              <div className="size-8 shrink-0 rounded-lg bg-gray-50" />
              <div className="h-4 w-2/3 rounded bg-muted/60" />
            </div>
          );
        })}
      </div>
    );
  }
  if (appearance === "gallery") {
    return (
      <div className={ARTIFACT_GALLERY_CLASS_NAME} aria-label={loadingLabel}>
        {Array.from({ length: 8 }, (_, index) => {
          return (
            <div key={index} className="flex flex-col gap-3">
              <div className="aspect-[16/10] rounded-surface bg-gray-50" />
              <div className="h-5 w-3/4 rounded bg-muted/60" />
              <div className="h-3 w-1/3 rounded bg-muted/30" />
            </div>
          );
        })}
      </div>
    );
  }
  return (
    <div className={ARTIFACT_GRID_CLASS_NAME} aria-label={loadingLabel}>
      {Array.from({ length: 8 }, (_, index) => {
        return (
          <div
            key={index}
            className="flex flex-col overflow-hidden rounded-lg border border-border bg-card"
          >
            <div className="aspect-[16/10] w-full shrink-0 bg-muted/30" />
            <div className="flex shrink-0 items-center border-t border-border p-3">
              <div className="h-5 w-3/4 rounded bg-muted/60" />
            </div>
          </div>
        );
      })}
    </div>
  );
}

export function ArtifactCatalogError() {
  const { t } = useTranslation();
  return (
    <div
      role="status"
      className="rounded-xl border border-dashed border-border bg-card px-6 py-12 text-center"
    >
      <p className="text-sm font-medium text-foreground">
        {t(($) => {
          return $.artifacts.catalog.error;
        })}
      </p>
    </div>
  );
}

export function ArtifactCatalogEmpty() {
  const { t } = useTranslation();
  return (
    <div className="rounded-xl border border-dashed border-border bg-card px-6 py-12 text-center">
      <img
        src={emptyArtifactImg}
        alt=""
        role="presentation"
        loading="lazy"
        className="mx-auto h-24 w-36 object-contain"
      />
      <h2 className="mt-4 text-sm font-medium text-foreground">
        {t(($) => {
          return $.artifacts.catalog.emptyTitle;
        })}
      </h2>
      <p className="mx-auto mt-1 max-w-md text-sm text-muted-foreground">
        {t(($) => {
          return $.artifacts.catalog.emptyDescription;
        })}
      </p>
    </div>
  );
}

export function ArtifactCatalogPage({
  scrollToArtifactId,
}: {
  readonly scrollToArtifactId: string | null;
}) {
  return <ArtifactLibraryPage scrollTargetId={scrollToArtifactId} />;
}
