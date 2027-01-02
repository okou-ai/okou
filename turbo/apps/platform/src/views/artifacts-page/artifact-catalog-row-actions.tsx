import type { ArtifactSummary } from "@okouai/api-contracts/contracts/artifact-catalog";
import { cn, DropdownMenuItem } from "@okouai/ui";
import type { CatalogRow } from "../../signals/artifacts-page/create-artifact-catalog-signals.ts";
import { localFavorites$ } from "../../signals/artifacts-page/owned-artifacts.ts";
import { readOwnedFavorite$ } from "../../signals/artifact-deletion.ts";
import { useLoadableSet } from "ccstate-react/experimental";
import { useLastResolved, useSet } from "ccstate-react";
import { ArrowUpRight, MessageSquarePlus } from "lucide-react";
import { useTranslation } from "react-i18next";
import { addCatalogArtifactToChat$ } from "../../signals/artifacts-page/artifact-catalog-row-actions.ts";
import { rememberArtifactCatalogScrollTarget$ } from "../../signals/artifacts-page/artifact-catalog-signals.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { ROUTES } from "../../signals/route-paths.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  ArtifactFavoriteButton,
  ArtifactFavoriteMenuItem,
} from "../okou-page/artifact-favorite-menu-item.tsx";
import { ArtifactMoreMenu } from "../okou-page/artifact-deletion.tsx";
import { Link } from "../router/link.tsx";

export function useArtifactFavorited(entry: CatalogRow) {
  const favorites = useLastResolved(localFavorites$);
  return (
    entry.favoritedAt !== undefined ||
    (entry.hasFavoriteStatus ? favorites?.has(entry.artifact.id) : undefined)
  );
}

/** Favorites verify ownership before exposing the owner-scoped catalog actions. */
export function ArtifactCatalogRowActions({
  artifact,
  entry,
  workspace = false,
}: {
  readonly workspace?: boolean;
  readonly artifact: ArtifactSummary;
  readonly entry: CatalogRow;
}) {
  const { t } = useTranslation();
  const fromFavorites = entry.favoritedAt !== undefined;
  const favorited = useArtifactFavorited(entry);
  const viewSignal = useViewSignal();
  const [detail, readOwner] = useLoadableSet(readOwnedFavorite$);
  const addToChat = useSet(addCatalogArtifactToChat$);
  const rememberScrollTarget = useSet(rememberArtifactCatalogScrollTarget$);
  const ownedDetail =
    detail.state === "hasData" && detail.data?.id === artifact.id
      ? detail.data
      : null;
  const canDelete =
    artifact.accessRole !== "editor" && (!fromFavorites || ownedDetail);
  const sourceId = fromFavorites
    ? ownedDetail?.sourceChatThreadId
    : artifact.sourceChatThread?.id;

  return (
    <div
      className={cn("inline-flex items-center", workspace ? "gap-0" : "gap-1")}
    >
      {favorited !== undefined && (
        // A touch row has room for one 44px target; its menu has the same item.
        <span className={cn("contents", workspace && "pointer-coarse:hidden")}>
          <ArtifactFavoriteButton
            artifactId={artifact.id}
            favorited={favorited}
          />
        </span>
      )}
      <ArtifactMoreMenu
        origin={workspace ? "workspace" : "row"}
        target={canDelete ? artifact : undefined}
        onOpenChange={(open) => {
          if (open && fromFavorites) {
            detach(readOwner(artifact.id, viewSignal), Reason.DomCallback);
          }
        }}
      >
        {favorited !== undefined && (
          <ArtifactFavoriteMenuItem
            artifactId={artifact.id}
            favorited={favorited}
          />
        )}
        {artifact.chatReference && (
          <DropdownMenuItem
            onClick={() => {
              detach(addToChat(artifact.id, viewSignal), Reason.DomCallback);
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
                beforeNavigate={() => {
                  if (!workspace) {
                    rememberScrollTarget(artifact.id);
                  }
                }}
              />
            }
          >
            <ArrowUpRight aria-hidden="true" />
            {t(($) => {
              return $.artifacts.library.openSourceChat;
            })}
          </DropdownMenuItem>
        )}
      </ArtifactMoreMenu>
    </div>
  );
}
