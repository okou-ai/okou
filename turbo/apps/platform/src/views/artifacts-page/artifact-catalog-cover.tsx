import type { ReactNode } from "react";
import type {
  ArtifactCatalogKind,
  ArtifactSummary,
} from "@okouai/api-contracts/contracts/artifact-catalog";
import { useLoadable } from "ccstate-react";
import {
  File,
  FileText,
  Globe,
  Image,
  MessagesSquare,
  Music,
  Presentation,
  Table2,
  User,
  Video,
} from "lucide-react";
import { cn } from "@okouai/ui";
import { useTranslation } from "react-i18next";
import type { CatalogArtifact } from "../../signals/artifacts-page/create-artifact-catalog-signals.ts";
import {
  classifyChatAttachment,
  previewAttachmentFromUrl,
} from "../../signals/chat-page/parse-body-blocks.ts";
import { artifactKindTitle } from "../okou-page/artifact-display.ts";
import { FilePreviewIcon } from "../okou-page/file-preview-icon.tsx";
import { officeFilePreviewKind } from "../okou-page/office-file-preview.ts";
import {
  TEMPLATE_TILE_COVER,
  TEMPLATE_TILE_MEDIA,
} from "../okou-page/template-tile.ts";

type ArtifactDisplayKind =
  | ArtifactCatalogKind
  | "markdown"
  | "text"
  | "audio"
  | "video"
  | "document"
  | "data"
  | "spreadsheet";

export function catalogFileName(artifact: ArtifactSummary) {
  return artifact.sourceUrl
    ? previewAttachmentFromUrl(artifact.sourceUrl).filename
    : "";
}

export function artifactGalleryKind(
  artifact: ArtifactSummary,
): ArtifactDisplayKind {
  if (artifact.kind !== "file") {
    return artifact.kind;
  }
  const filename = catalogFileName(artifact);
  const kind =
    officeFilePreviewKind(filename) ?? classifyChatAttachment({ filename });
  if (kind === "file" && artifact.category && artifact.category !== "other") {
    return artifact.category === "website" ? "hosted-site" : artifact.category;
  }
  switch (kind) {
    case "html": {
      return "hosted-site";
    }
    case "csv": {
      return "spreadsheet";
    }
    case "pdf": {
      return "document";
    }
    case "json": {
      return "data";
    }
    default: {
      return kind;
    }
  }
}

export function artifactKindIcon(
  kind: ArtifactDisplayKind,
  size: number,
): ReactNode {
  return kind === "presentation" ? (
    <Presentation size={size} />
  ) : kind === "hosted-site" ? (
    <Globe size={size} />
  ) : kind === "image" ? (
    <Image size={size} />
  ) : kind === "video" ? (
    <Video size={size} />
  ) : kind === "avatar" ? (
    <User size={size} />
  ) : kind === "shared-thread" ? (
    <MessagesSquare size={size} />
  ) : kind === "audio" ? (
    <Music size={size} />
  ) : kind === "data" || kind === "spreadsheet" ? (
    <Table2 size={size} />
  ) : kind === "document" || kind === "markdown" || kind === "text" ? (
    <FileText size={size} />
  ) : (
    <File size={size} />
  );
}

export function useArtifactKindLabel(kind: ArtifactDisplayKind): string {
  const { t } = useTranslation();
  return artifactKindTitle(kind, t);
}

function useArtifactKindIconLabel(kind: ArtifactCatalogKind): string {
  const { t } = useTranslation();
  const kindLabel = useArtifactKindLabel(kind);
  return t(
    ($) => {
      return $.artifacts.catalog.kindIcon;
    },
    { kind: kindLabel },
  );
}

function ArtifactCatalogFallbackPreview({
  artifact,
}: {
  readonly artifact: ArtifactSummary;
}) {
  const kindIconLabel = useArtifactKindIconLabel(artifact.kind);
  const filename = catalogFileName(artifact);
  const showsFileFormat = artifact.kind === "file" && filename.includes(".");
  return (
    <span className="relative flex h-full w-full items-center justify-center overflow-hidden p-6">
      <span
        role={showsFileFormat ? undefined : "img"}
        aria-label={showsFileFormat ? undefined : kindIconLabel}
        data-testid={
          showsFileFormat
            ? undefined
            : `artifact-catalog-kind-cover-${artifact.kind}`
        }
        // Flat like the tile around it: no shadow and no hover of its own; the
        // tile's cover layer carries the hover.
        className="relative flex size-16 items-center justify-center rounded-2xl border border-border bg-card text-muted-foreground"
      >
        {showsFileFormat ? (
          <FilePreviewIcon
            filename={filename}
            testId="artifact-catalog-file-preview-icon"
          />
        ) : (
          artifactKindIcon(artifactGalleryKind(artifact), 30)
        )}
      </span>
    </span>
  );
}

export function ArtifactCatalogCover({
  artifact,
  covers$,
}: {
  readonly artifact: ArtifactSummary;
  readonly covers$: CatalogArtifact["covers$"];
}) {
  const covers = useLoadable(covers$);
  const thumbnailUrl =
    covers.state === "hasData" ? covers.data[artifact.id] : undefined;
  return (
    <span
      data-testid="artifact-catalog-card-preview"
      className={cn(
        "relative block aspect-[16/10] w-full shrink-0 overflow-hidden",
        // A gallery cover is a template tile: the same frame, hairline and
        // ground as the template picker and the home shelves, and the same
        // hover, the cover easing closer inside a frame that stays put.
        TEMPLATE_TILE_MEDIA,
      )}
    >
      <span className={TEMPLATE_TILE_COVER}>
        {thumbnailUrl && (
          <img
            key={thumbnailUrl}
            src={thumbnailUrl}
            alt=""
            aria-hidden="true"
            data-testid="artifact-catalog-thumbnail"
            loading="lazy"
            className="peer size-full object-contain"
            onError={(event) => {
              event.currentTarget.hidden = true;
            }}
          />
        )}
        <span className="block size-full peer-[:not([hidden])]:hidden">
          <ArtifactCatalogFallbackPreview artifact={artifact} />
        </span>
      </span>
    </span>
  );
}
