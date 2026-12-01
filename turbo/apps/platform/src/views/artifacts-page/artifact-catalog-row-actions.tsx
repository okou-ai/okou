import type { ArtifactSummary } from "@okouai/api-contracts/contracts/artifact-catalog";
import { DropdownMenuItem } from "@okouai/ui";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { ArrowUpRight } from "lucide-react";
import { useTranslation } from "react-i18next";
import { emptyArtifactDeletionDetail$ } from "../../signals/artifact-deletion.ts";
import { artifactCatalogRowDeletionScope } from "../../signals/artifacts-page/artifact-catalog-row-actions.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  ArtifactFavoriteButton,
  ArtifactFavoriteMenuItem,
} from "../okou-page/artifact-favorite-menu-item.tsx";
import {
  ArtifactDeleteDialog,
  ArtifactDeleteMoreMenu,
} from "../okou-page/artifact-deletion.tsx";

/** Favorites verify ownership before exposing the owner-scoped catalog actions. */
export function ArtifactCatalogRowActions({
  artifact,
  verifyOwnership = false,
}: {
  readonly artifact: ArtifactSummary & { readonly favorited?: boolean };
  readonly verifyOwnership?: boolean;
}) {
  const { t } = useTranslation();
  const scope = artifactCatalogRowDeletionScope;
  const pageSignal = useGet(pageSignal$);
  const triggerRef = useSet(scope.menuTriggerRef$);
  const menuOpenChanged = useSet(scope.menuOpenChanged$);
  const requestDeletion = useSet(scope.requestFromMenu$);
  const dismiss = useSet(scope.dismiss$);
  const session = useGet(scope.session$);
  const detail = useLoadable(session?.detail$ ?? emptyArtifactDeletionDetail$);
  const ownedDetail =
    detail.state === "hasData" && detail.data?.id === artifact.id
      ? detail.data
      : null;
  const canDelete = !verifyOwnership || ownedDetail !== null;
  const sourceId = verifyOwnership
    ? ownedDetail?.sourceChatThreadId
    : artifact.sourceChatThread?.id;

  return (
    <div className="inline-flex items-center gap-1">
      {artifact.favorited !== undefined && (
        <ArtifactFavoriteButton
          artifactId={artifact.id}
          favorited={artifact.favorited}
        />
      )}
      <ArtifactDeleteMoreMenu
        triggerRef={triggerRef}
        onOpenChange={(open, details) => {
          menuOpenChanged(
            artifact.id,
            {
              open,
              trigger: details.trigger,
              selectingDelete: details.reason === "item-press",
              verifyOwnership,
            },
            pageSignal,
          );
        }}
        onDelete={
          canDelete
            ? () => {
                requestDeletion(artifact, pageSignal);
              }
            : undefined
        }
      >
        {artifact.favorited !== undefined && (
          <ArtifactFavoriteMenuItem
            artifactId={artifact.id}
            favorited={artifact.favorited}
            onSelected={dismiss}
          />
        )}
        {sourceId && (
          <DropdownMenuItem
            nativeButton={false}
            render={<a href={`/chats/${encodeURIComponent(sourceId)}`} />}
            onClick={() => {
              dismiss();
            }}
          >
            <ArrowUpRight aria-hidden="true" />
            {t(($) => {
              return $.artifacts.library.openSourceChat;
            })}
          </DropdownMenuItem>
        )}
      </ArtifactDeleteMoreMenu>
    </div>
  );
}

/** A confirmation stays mounted while the catalog refreshes or changes pages. */
export function ArtifactCatalogRowDeleteDialog() {
  const session = useGet(artifactCatalogRowDeletionScope.session$);
  return session ? (
    <ArtifactDeleteDialog session={session} origin={{ kind: "catalog-row" }} />
  ) : null;
}
