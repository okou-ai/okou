import type { CatalogArtifactDetail } from "../../signals/artifacts-page/create-artifact-catalog-signals.ts";
import type { ChatThreadArtifactFile } from "@okouai/api-contracts/contracts/chat-threads";
import type { ArtifactPreviewKind } from "../../signals/chat-page/thread-panel.ts";
import {
  byteFormats$,
  monthDayTimeFormat$,
} from "../../signals/locale-formatters.ts";
import { useGet } from "ccstate-react";
import {
  currentHostedSiteUrl,
  hostedSiteUrlChanges$,
} from "../../signals/hosted-site-url-changes.ts";
import {
  artifactTitleLink,
  artifactTitleSubtitle,
  artifactFallbackSubtitle,
  hostedSiteLink,
  hostedSiteSubtitle,
  type ArtifactTitleLink,
} from "./artifact-display.ts";

export function useArtifactTitle(
  kind: ArtifactPreviewKind,
  filename: string,
  file?: ChatThreadArtifactFile,
  site?: CatalogArtifactDetail,
) {
  const bytes = useGet(byteFormats$);
  const generatedTime = useGet(monthDayTimeFormat$);
  if (site?.kind === "hosted-site") {
    return {
      title: site.title,
      subtitle: hostedSiteSubtitle(
        { aliasUrl: site.aliasUrl, createdAt: site.updatedAt },
        generatedTime,
      ),
      titleLink: hostedSiteLink(site.aliasUrl),
    };
  }
  return {
    title: file?.title ?? filename,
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
