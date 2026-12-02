import { DropdownMenuItem, IconButton } from "@okouai/ui";
import type { Command, Computed } from "ccstate";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { ArrowUpRight, Loader2, RotateCcw } from "lucide-react";
import { useTranslation } from "react-i18next";
import { emptyArtifactDeletionDetail$ } from "../../signals/artifact-deletion.ts";
import { artifactCatalogRowDeletionScope } from "../../signals/artifacts-page/artifact-catalog-row-actions.ts";
import type { CatalogArtifact } from "../../signals/artifacts-page/create-artifact-catalog-signals.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import {
  ArtifactFavoriteButton,
  ArtifactFavoriteMenuItem,
} from "../okou-page/artifact-favorite-menu-item.tsx";
import {
  ArtifactDeleteDialog,
  ArtifactDeleteMoreMenu,
} from "../okou-page/artifact-deletion.tsx";

function RetryArtifactFavoriteStatus({
  retry$,
  menu,
  onSelected,
}: {
  readonly retry$: Command<void, []>;
  readonly menu: boolean;
  readonly onSelected?: () => void;
}) {
  const { t } = useTranslation();
  const retry = useSet(retry$);
  const label = t(($) => {
    return $.artifacts.library.retry;
  });
  const handleRetry = () => {
    onSelected?.();
    retry();
  };
  return menu ? (
    <DropdownMenuItem onClick={handleRetry}>
      <RotateCcw aria-hidden="true" />
      {label}
    </DropdownMenuItem>
  ) : (
    <IconButton
      showTooltip
      type="button"
      aria-label={label}
      className="shrink-0 text-muted-foreground hover:text-foreground"
      onClick={handleRetry}
    >
      <RotateCcw aria-hidden="true" className="size-4" />
    </IconButton>
  );
}

/** Status requests update only the favorite action, never the catalog row. */
function ArtifactCatalogFavoriteStatus({
  artifactId,
  status$,
  retry$,
  menu = false,
  onSelected,
}: {
  readonly artifactId: string;
  readonly status$: Computed<Promise<boolean | undefined>>;
  readonly retry$?: Command<void, []>;
  readonly menu?: boolean;
  readonly onSelected?: () => void;
}) {
  const { t } = useTranslation();
  const status = useLoadable(status$);
  if (status.state === "hasData" && status.data !== undefined) {
    return menu ? (
      <ArtifactFavoriteMenuItem
        artifactId={artifactId}
        favorited={status.data}
        onSelected={onSelected}
      />
    ) : (
      <ArtifactFavoriteButton artifactId={artifactId} favorited={status.data} />
    );
  }
  if (status.state === "hasError" && retry$) {
    return (
      <RetryArtifactFavoriteStatus
        retry$={retry$}
        menu={menu}
        onSelected={onSelected}
      />
    );
  }
  if (status.state !== "loading") {
    return menu ? null : (
      <span aria-hidden="true" className="size-9 shrink-0" />
    );
  }
  const label = t(($) => {
    return $.artifacts.favorites.title;
  });
  return menu ? (
    <DropdownMenuItem disabled aria-busy="true">
      <Loader2 aria-hidden="true" className="animate-spin" />
      {label}
    </DropdownMenuItem>
  ) : (
    <IconButton
      type="button"
      disabled
      aria-label={label}
      aria-busy="true"
      className="shrink-0 text-muted-foreground"
    >
      <Loader2 aria-hidden="true" className="size-4 animate-spin" />
    </IconButton>
  );
}

/** Favorites verify ownership before exposing the owner-scoped catalog actions. */
export function ArtifactCatalogRowActions({
  artifact,
  verifyOwnership = false,
}: {
  readonly artifact: CatalogArtifact;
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
      {artifact.favorited !== undefined ? (
        <ArtifactFavoriteButton
          artifactId={artifact.id}
          favorited={artifact.favorited}
        />
      ) : artifact.favoriteStatus$ ? (
        <ArtifactCatalogFavoriteStatus
          artifactId={artifact.id}
          status$={artifact.favoriteStatus$}
          retry$={artifact.retryFavoriteStatus$}
        />
      ) : null}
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
        {artifact.favorited !== undefined ? (
          <ArtifactFavoriteMenuItem
            artifactId={artifact.id}
            favorited={artifact.favorited}
            onSelected={dismiss}
          />
        ) : artifact.favoriteStatus$ ? (
          <ArtifactCatalogFavoriteStatus
            artifactId={artifact.id}
            status$={artifact.favoriteStatus$}
            retry$={artifact.retryFavoriteStatus$}
            menu
            onSelected={dismiss}
          />
        ) : null}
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
