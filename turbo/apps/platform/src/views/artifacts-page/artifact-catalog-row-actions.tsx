import type { ArtifactSummary } from "@okouai/api-contracts/contracts/artifact-catalog";
import { DropdownMenuItem } from "@okouai/ui";
import type { Computed } from "ccstate";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { ArrowUpRight, MessageSquarePlus } from "lucide-react";
import { useTranslation } from "react-i18next";
import { emptyArtifactDeletionDetail$ } from "../../signals/artifact-deletion.ts";
import {
  addCatalogArtifactToChat$,
  artifactCatalogRowDeletionScope,
} from "../../signals/artifacts-page/artifact-catalog-row-actions.ts";
import { rememberArtifactCatalogScrollTarget$ } from "../../signals/artifacts-page/artifact-catalog-signals.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  ArtifactFavoriteButton,
  ArtifactFavoriteMenuItem,
} from "../okou-page/artifact-favorite-menu-item.tsx";
import {
  ArtifactDeleteDialog,
  ArtifactDeleteMoreMenu,
} from "../okou-page/artifact-deletion.tsx";
import { shouldHandleLinkClick } from "../router/link-click.ts";
import { Link } from "../router/link.tsx";

type FavoriteStatus = Computed<Promise<boolean | undefined>>;

/** The only subscriber to the artifact's status, so a change renders it alone. */
function CatalogFavoriteButton({
  artifactId,
  favorited$,
}: {
  readonly artifactId: string;
  readonly favorited$: FavoriteStatus;
}) {
  const favorited = useLastResolved(favorited$);
  return favorited === undefined ? null : (
    <ArtifactFavoriteButton artifactId={artifactId} favorited={favorited} />
  );
}

function CatalogFavoriteMenuItem({
  artifactId,
  favorited$,
  onSelected,
}: {
  readonly artifactId: string;
  readonly favorited$: FavoriteStatus;
  readonly onSelected: () => void;
}) {
  const favorited = useLastResolved(favorited$);
  return favorited === undefined ? null : (
    <ArtifactFavoriteMenuItem
      artifactId={artifactId}
      favorited={favorited}
      onSelected={onSelected}
    />
  );
}

/** Favorites verify ownership before exposing the owner-scoped catalog actions. */
export function ArtifactCatalogRowActions({
  artifact,
  favorited$,
  verifyOwnership = false,
}: {
  readonly artifact: ArtifactSummary;
  readonly favorited$: FavoriteStatus;
  readonly verifyOwnership?: boolean;
}) {
  const { t } = useTranslation();
  const scope = artifactCatalogRowDeletionScope;
  const pageSignal = useGet(pageSignal$);
  const triggerRef = useSet(scope.menuTriggerRef$);
  const menuOpenChanged = useSet(scope.menuOpenChanged$);
  const requestDeletion = useSet(scope.requestFromMenu$);
  const addToChat = useSet(addCatalogArtifactToChat$);
  const rememberScrollTarget = useSet(rememberArtifactCatalogScrollTarget$);
  const dismiss = useSet(scope.dismiss$);
  const session = useGet(scope.session$);
  const detail = useLoadable(session?.detail$ ?? emptyArtifactDeletionDetail$);
  const ownedDetail =
    detail.state === "hasData" && detail.data?.id === artifact.id
      ? detail.data
      : null;
  const canDelete =
    artifact.accessRole !== "editor" &&
    (!verifyOwnership || ownedDetail !== null);
  const sourceId = verifyOwnership
    ? ownedDetail?.sourceChatThreadId
    : artifact.sourceChatThread?.id;

  return (
    <div className="inline-flex items-center gap-1">
      <CatalogFavoriteButton artifactId={artifact.id} favorited$={favorited$} />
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
        <CatalogFavoriteMenuItem
          artifactId={artifact.id}
          favorited$={favorited$}
          onSelected={dismiss}
        />
        {artifact.chatReference && (
          <DropdownMenuItem
            onClick={() => {
              dismiss();
              // eslint-disable-next-line ccstate/no-multi-command-in-handler -- Legacy 20261218: existing multi-command handler; consolidate into a single semantic command and do not add new usages.
              detach(addToChat(artifact.id, pageSignal), Reason.DomCallback);
            }}
          >
            <MessageSquarePlus aria-hidden="true" />
            {t(($) => {
              return $.artifacts.library.addToChat;
            })}
          </DropdownMenuItem>
        )}
        {sourceId && (
          <DropdownMenuItem
            nativeButton={false}
            render={
              <Link
                pathname={ROUTES.chat}
                options={{ pathParams: { threadId: sourceId } }}
                onClick={(event) => {
                  if (shouldHandleLinkClick(event)) {
                    rememberScrollTarget(artifact.id);
                  }
                }}
              />
            }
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
