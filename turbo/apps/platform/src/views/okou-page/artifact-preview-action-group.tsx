import type { ComponentProps, ReactNode } from "react";
import type { Computed } from "ccstate";
import { useGet, useLastLoadable } from "ccstate-react";
import { PanelActions, PanelControls, PanelSeparator } from "@okouai/ui";

import { unresolvedArtifactPreviewAction$ } from "../../signals/artifact-preview-actions.ts";
import {
  getArtifactShareScope,
  isShareableArtifactReference,
} from "../../signals/artifact-sharing.ts";
import { getHostedSiteShareScope } from "../../signals/hosted-site-sharing.ts";
import { isHostedSiteUrl } from "../../signals/chat-page/parse-body-blocks.ts";

type ArtifactPreviewActionGroupProps = ComponentProps<typeof PanelControls> & {
  readonly children: ReactNode;
  readonly metadataPending?: boolean;
  readonly shareAvailable: boolean;
  readonly sharePending: boolean;
  readonly shareUrl: string | null | undefined;
  readonly surface: "dialog" | "sidebar";
  readonly url: string;
};

function usePreviewActionPending(
  action$: Computed<Promise<unknown>> | undefined,
) {
  const action = useLastLoadable<unknown>(
    action$ ?? unresolvedArtifactPreviewAction$,
  );
  return (
    action.state === "loading" ||
    (action.state === "hasData" && action.data === undefined)
  );
}

export function ArtifactPreviewActionGroup({
  children,
  splitView,
  fullscreen,
  openWindow,
  close,
  metadataPending,
  shareAvailable,
  sharePending,
  shareUrl,
  surface,
  url,
}: ArtifactPreviewActionGroupProps) {
  const sharing = getArtifactShareScope(surface);
  const shareView = useGet(sharing.view$);
  const artifactSharePending = usePreviewActionPending(
    shareView?.source.url === url ? sharing.session.details$ : undefined,
  );
  const hostedSite = getHostedSiteShareScope(surface);
  const siteSession = useGet(hostedSite.session$);
  const sitePending = usePreviewActionPending(
    siteSession?.sourceUrl === url ? siteSession.directCopyUrl$ : undefined,
  );
  const sharingPending =
    shareAvailable &&
    (isShareableArtifactReference(url)
      ? artifactSharePending
      : sharePending ||
        (!!shareUrl && isHostedSiteUrl(shareUrl) && sitePending));
  const pending = metadataPending || sharingPending;

  // Preview commands own requests; visibility only reflects their readiness.
  return (
    <>
      <PanelActions hidden={pending}>
        {children}
        <PanelSeparator />
      </PanelActions>
      <PanelControls
        splitView={!pending && splitView}
        fullscreen={!pending && fullscreen}
        openWindow={!pending && openWindow}
        close={close}
      />
    </>
  );
}
