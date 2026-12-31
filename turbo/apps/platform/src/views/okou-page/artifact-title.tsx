import {
  emptyArtifactDetail$,
  type MessageArtifactReads,
} from "../../signals/chat-page/chat-artifact-preview.ts";
import { artifactTitles$ } from "../../signals/artifacts-page/owned-artifacts.ts";
import type { CatalogArtifactDetail } from "../../signals/artifacts-page/create-artifact-catalog-signals.ts";
import type { ChatThreadArtifactFile } from "@okouai/api-contracts/contracts/chat-threads";
import type { ArtifactPreviewKind } from "../../signals/chat-page/thread-panel.ts";
import {
  byteFormats$,
  monthDayTimeFormat$,
} from "../../signals/locale-formatters.ts";
import { useGet, useLoadable } from "ccstate-react";
import {
  currentHostedSiteUrl,
  hostedSiteUrlChanges$,
} from "../../signals/hosted-site-url-changes.ts";
import {
  artifactTitleLink,
  artifactDisplayTitle,
  currentCatalogTitle,
  artifactTitleSubtitle,
  artifactFallbackSubtitle,
  hostedSiteLink,
  hostedSiteSubtitle,
  type ArtifactTitleLink,
} from "./artifact-display.ts";

export function useArtifactTitle(
  source: {
    readonly kind: ArtifactPreviewKind;
    readonly url: string;
    readonly artifactReads?: MessageArtifactReads;
  },
  filename: string,
  file?: ChatThreadArtifactFile,
  catalog?: CatalogArtifactDetail,
) {
  const { kind, url, artifactReads: reads } = source;
  const titles = useGet(artifactTitles$);
  const result = useLoadable(reads?.detail$ ?? emptyArtifactDetail$);
  const detail = result.state === "hasData" ? result.data : null;
  const title = catalog
    ? currentCatalogTitle(titles, catalog)
    : artifactDisplayTitle(
        titles,
        { url, filename, kind },
        file ?? {
          ...detail?.owner,
          title: detail?.owner?.title ?? detail?.title,
          filename: detail?.filename,
        },
      );
  const bytes = useGet(byteFormats$);
  const generatedTime = useGet(monthDayTimeFormat$);
  if (catalog?.kind === "hosted-site") {
    return {
      title,
      subtitle: hostedSiteSubtitle(
        { aliasUrl: catalog.aliasUrl, createdAt: catalog.updatedAt },
        generatedTime,
      ),
      titleLink: hostedSiteLink(catalog.aliasUrl),
    };
  }
  return {
    title,
    subtitle: file
      ? artifactTitleSubtitle(kind, file, { bytes, generatedTime })
      : artifactFallbackSubtitle(kind, filename),
    titleLink: file ? artifactTitleLink(kind, file) : null,
  };
}

/**
 * Keep the display title stable while a public site's link follows URL changes.
 */
export function ArtifactTitle({
  title,
  link,
}: {
  readonly title: string;
  readonly link: ArtifactTitleLink | null;
}) {
  const changes = useGet(hostedSiteUrlChanges$);
  const currentLink = link
    ? hostedSiteLink(currentHostedSiteUrl(link.href, changes))
    : null;
  if (!currentLink) {
    return title;
  }
  return (
    <a
      href={currentLink.href}
      target="_blank"
      rel="noopener noreferrer"
      className="hover:underline"
      data-testid="artifact-title-link"
    >
      {title}
    </a>
  );
}
