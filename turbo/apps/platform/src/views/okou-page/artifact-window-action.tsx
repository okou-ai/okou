import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import { PanelOpenWindow } from "@okouai/ui";
import { useGet } from "ccstate-react";

import { useTranslation } from "react-i18next";
import { authenticatedWebFile, tryParseUrl } from "../../lib/message-url.ts";
import {
  isHostedSiteUrl,
  isPlatformFileUrl,
} from "../../signals/chat-page/parse-body-blocks.ts";
import {
  currentHostedSiteUrl,
  hostedSiteUrlChanges$,
} from "../../signals/hosted-site-url-changes.ts";

// Only pass identities or resolved public links here, never the URL used
// to load bytes into an image, video, Office viewer or other preview.
function independentAddress(
  url: string,
  publication: boolean,
  shareUrl?: string | null,
) {
  if (parseArtifactReference(url, location.origin)) {
    return url;
  }
  const file = authenticatedWebFile(url);
  const link = file ? shareUrl : url;
  if (!link) {
    return null;
  }
  const parsed = tryParseUrl(link, location.origin);
  if (
    !parsed ||
    parsed.username ||
    parsed.password ||
    (parsed.protocol !== "https:" && parsed.protocol !== "http:")
  ) {
    return null;
  }
  if (
    file ||
    publication ||
    isHostedSiteUrl(link) ||
    (!parsed.search && isPlatformFileUrl(link)) ||
    (parsed.origin === location.origin &&
      parsed.pathname.startsWith("/share/threads/"))
  ) {
    return link;
  }
  return null;
}

export function ArtifactWindowAction({
  url,
  shareUrl,
  publication = false,
}: {
  readonly url: string;
  readonly publication?: boolean;
  readonly shareUrl?: string | null;
}) {
  const { t } = useTranslation();
  const changes = useGet(hostedSiteUrlChanges$);
  const address = independentAddress(url, publication, shareUrl);
  const label = t(($) => {
    return $.artifacts.actions.openNewWindow;
  });
  if (!address) {
    // An authenticated upload needs a separate address, never its preview grant.
    return authenticatedWebFile(url) ? (
      <PanelOpenWindow aria-label={label} disabled />
    ) : null;
  }
  if (new URL(address, location.origin).href === location.href) {
    return null;
  }
  return (
    <PanelOpenWindow
      href={currentHostedSiteUrl(address, changes)}
      aria-label={label}
      data-testid="artifact-sidebar-open-external"
    />
  );
}
