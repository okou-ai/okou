import { useTranslation } from "react-i18next";
import type { CatalogArtifact } from "../../signals/artifacts-page/create-artifact-catalog-signals.ts";
import { ArtifactLibraryPage } from "./artifact-library-page.tsx";
import { emptyArtifactImg } from "../okou-page/platform-assets.ts";
import {
  ArtifactCatalogCover,
  artifactGalleryKind,
  artifactKindIcon,
  useArtifactKindLabel,
} from "./artifact-catalog-cover.tsx";

const ARTIFACT_GALLERY_CLASS_NAME =
  "grid grid-cols-[repeat(auto-fill,minmax(min(100%,240px),1fr))] gap-x-6 gap-y-8";

function ArtifactCatalogCard({
  artifact,
  onOpen,
}: {
  readonly artifact: CatalogArtifact;
  readonly onOpen: (artifactId: string) => void;
}) {
  const { t } = useTranslation();
  const displayKind = artifactGalleryKind(artifact);
  const kindLabel = useArtifactKindLabel(displayKind);
  return (
    <button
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
      className="group flex w-full min-w-0 flex-col text-left outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2 rounded-surface"
    >
      <ArtifactCatalogCover artifact={artifact} />
      <span className="flex min-w-0 shrink-0 w-full flex-col gap-1 px-1 pt-3">
        <span className="min-w-0 truncate text-sm leading-5 text-foreground font-medium">
          {artifact.title}
        </span>
        <span className="flex items-center gap-1.5 text-xs text-muted-foreground">
          <span aria-hidden>{artifactKindIcon(displayKind, 14)}</span>
          {kindLabel}
        </span>
      </span>
    </button>
  );
}

export function ArtifactCatalogGrid({
  artifacts,
  onOpen,
}: {
  readonly artifacts: readonly CatalogArtifact[];
  readonly onOpen: (artifactId: string) => void;
}) {
  return (
    <div
      data-testid="artifact-catalog-grid"
      className={ARTIFACT_GALLERY_CLASS_NAME}
    >
      {artifacts.map((artifact) => {
        return (
          <ArtifactCatalogCard
            key={artifact.id}
            artifact={artifact}
            onOpen={onOpen}
          />
        );
      })}
    </div>
  );
}

export function ArtifactCatalogSkeleton() {
  const { t } = useTranslation();
  const loadingLabel = t(($) => {
    return $.artifacts.catalog.loading;
  });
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
