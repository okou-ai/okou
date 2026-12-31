import { SIDEBAR_MENU_REVEAL_CLASS } from "./sidebar-surface.ts";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import type { ComponentProps, ReactNode } from "react";
import type { ArtifactSummary } from "@okouai/api-contracts/contracts/artifact-catalog";
import { useLoadableSet } from "ccstate-react/experimental";
import {
  Button,
  Dialog,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from "@okouai/ui";
import { Ellipsis, Loader2, Trash2 } from "lucide-react";
import { useTranslation } from "react-i18next";

import {
  deleteArtifact$,
  requestArtifactDeletion$,
  closeArtifactDeletion$,
  deletionTarget$,
  type DeletionTarget,
  ownedSharedArtifact$,
  ownedDialogImage$,
  type ArtifactDeletionOrigin,
} from "../../signals/artifact-deletion.ts";
import { artifactLibraryViewport } from "../../signals/artifacts-page/artifact-library-viewport.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import {
  ArtifactActionTooltip,
  ArtifactMenuLoading,
  useArtifactPanelMenu,
} from "./artifact-actions.tsx";
import {
  artifactFavoriteScope,
  emptyArtifactFavoriteTarget$,
} from "../../signals/artifact-favorites.ts";
import { ArtifactFavoriteMenuItem } from "./artifact-favorite-menu-item.tsx";

function actionId(origin: ArtifactDeletionOrigin, id: string) {
  return `artifact-${origin}-actions-${id}`;
}

export function ArtifactMoreMenu({
  target,
  open,
  origin = "row",
  onOpenChange,
  children,
}: {
  readonly target?: ArtifactSummary;
  readonly open?: boolean;
  readonly origin?: ArtifactDeletionOrigin;
  readonly onOpenChange?: ComponentProps<typeof DropdownMenu>["onOpenChange"];
  readonly children?: ReactNode;
}) {
  const { t } = useTranslation();
  const request = useSet(requestArtifactDeletion$);
  const signal = useViewSignal();
  const label = t(($) => {
    return $.artifacts.actions.more;
  });
  return (
    <DropdownMenu modal={false} open={open} onOpenChange={onOpenChange}>
      <ArtifactActionTooltip label={label}>
        <DropdownMenuTrigger
          id={target && actionId(origin, target.id)}
          aria-label={label}
          render={
            <Button
              type="button"
              variant="quiet"
              size="icon-sm"
              iconSize={
                origin === "page" || origin === "workspace" ? "md" : "sm"
              }
              className={
                origin === "workspace" ? SIDEBAR_MENU_REVEAL_CLASS : undefined
              }
              highlightWhenOpen
            />
          }
        >
          <Ellipsis />
        </DropdownMenuTrigger>
      </ArtifactActionTooltip>
      <DropdownMenuContent align="end" sideOffset={6}>
        {children}
        {target && (
          <DropdownMenuItem
            className="text-destructive"
            onClick={() => {
              request(target, origin, signal);
            }}
          >
            <Trash2 size={14} />
            {t(($) => {
              return $.artifacts.deletion.delete;
            })}
          </DropdownMenuItem>
        )}
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function usePreviewFavorite(
  surface: "dialog" | "sidebar" | "page",
  artifactId: string | undefined,
  favoriteUrl: string | undefined,
) {
  const scope = artifactFavoriteScope(surface);
  const source = useGet(scope.source$);
  const matches =
    source &&
    ("artifactId" in source
      ? source.artifactId === artifactId
      : source.url === favoriteUrl);
  const target = useLoadable(
    matches ? scope.target$ : emptyArtifactFavoriteTarget$,
  );
  return {
    pending: matches && target.state === "loading",
    favorite:
      target.state === "hasData" && target.data
        ? { ...target.data, toggle$: scope.toggle$ }
        : null,
  };
}

export function ArtifactLightboxMenu({
  url,
  artifactId,
}: {
  readonly url: string;
  readonly artifactId?: string;
}) {
  const detail = useLoadable(ownedDialogImage$);
  const target = detail.state === "hasData" ? detail.data : null;
  return (
    <ArtifactDeleteButton
      origin="dialog"
      favoriteUrl={url}
      target={target && target.id === artifactId ? target : undefined}
      pending={!!artifactId && detail.state === "loading"}
    />
  );
}

export function ArtifactPageDeleteButton({
  favoriteUrl,
}: {
  readonly favoriteUrl: string;
}) {
  const detail = useLastResolved(ownedSharedArtifact$);
  return (
    <ArtifactDeleteButton
      origin="page"
      favoriteUrl={favoriteUrl}
      target={detail ?? undefined}
    />
  );
}

export function ArtifactDeleteButton({
  artifactId,
  favoriteUrl,
  origin = "sidebar",
  pending,
  target,
}: {
  readonly artifactId?: string;
  readonly favoriteUrl: string;
  readonly origin?: "sidebar" | "dialog" | "page";
  readonly pending?: boolean;
  readonly target?: ArtifactSummary;
}) {
  const { t } = useTranslation();
  const { favorite, pending: favoritePending } = usePreviewFavorite(
    origin,
    artifactId,
    favoriteUrl,
  );
  const request = useSet(requestArtifactDeletion$);
  const signal = useViewSignal();
  const menu = useArtifactPanelMenu("more");
  const loading = origin !== "page" && (pending || favoritePending);
  if (!target && !favorite && !loading) {
    return null;
  }
  return (
    <span className="inline-flex">
      {origin === "page" && target && !favorite ? (
        <Button
          id={actionId(origin, target.id)}
          showTooltip
          type="button"
          variant="quiet"
          size="icon-sm"
          iconSize="md"
          className="shrink-0 hover:text-destructive"
          aria-label={t(($) => {
            return $.artifacts.deletion.delete;
          })}
          onClick={() => {
            request(target, origin, signal);
          }}
        >
          <Trash2 />
        </Button>
      ) : (
        <ArtifactMoreMenu
          target={target}
          origin={origin}
          {...(origin === "sidebar" ? menu : {})}
        >
          {!target && !favorite && <ArtifactMenuLoading />}
          {favorite && <ArtifactFavoriteMenuItem {...favorite} />}
        </ArtifactMoreMenu>
      )}
      {target && (
        <ArtifactDeleteDialog origin={origin} artifactId={target.id} />
      )}
    </span>
  );
}

export function ArtifactDeleteDialog({
  origin,
  artifactId,
}: {
  readonly origin: ArtifactDeletionOrigin;
  readonly artifactId?: string;
}) {
  const target = useGet(deletionTarget$);
  if (
    target?.origin !== origin ||
    (origin !== "row" && origin !== "workspace" && target.id !== artifactId)
  ) {
    return null;
  }
  return <ArtifactDeleteConfirmation target={target} key={target.id} />;
}

function ArtifactDeleteConfirmation({
  target,
}: {
  readonly target: DeletionTarget;
}) {
  const { t } = useTranslation();
  const viewSignal = useViewSignal();
  const pageSignal = useGet(pageSignal$);
  const close = useSet(closeArtifactDeletion$);
  const [deletion, confirm] = useLoadableSet(deleteArtifact$);
  const busy = deletion.state === "loading";
  return (
    <Dialog
      defaultOpen
      onOpenChange={(open, details) => {
        if (busy) {
          details.cancel();
        } else if (!open) {
          close();
        }
      }}
    >
      <DialogContent
        showCloseButton={!busy}
        closeLabel={t(($) => {
          return $.artifacts.actions.close;
        })}
        finalFocus={() => {
          return (
            document.getElementById(actionId(target.origin, target.id)) ??
            artifactLibraryViewport() ??
            false
          );
        }}
      >
        <DialogHeader>
          <DialogTitle>
            {t(
              ($) => {
                return $.artifacts.deletion.title;
              },
              {
                title: target.title,
              },
            )}
          </DialogTitle>
          <DialogDescription>
            {target.kind === "shared-thread"
              ? t(($) => {
                  return $.artifacts.deletion.sharedDescription;
                })
              : target.kind === "hosted-site" || target.kind === "presentation"
                ? t(($) => {
                    return $.artifacts.deletion.hostedDescription;
                  })
                : t(($) => {
                    return $.artifacts.deletion.description;
                  })}
          </DialogDescription>
        </DialogHeader>
        <DialogFooter>
          <DialogClose render={<Button variant="outline" disabled={busy} />}>
            {t(($) => {
              return $.artifacts.deletion.cancel;
            })}
          </DialogClose>
          <Button
            variant="destructive"
            disabled={busy}
            onClick={() => {
              detach(
                confirm(target, viewSignal, pageSignal),
                Reason.DomCallback,
                "delete artifact",
              );
            }}
          >
            {busy && <Loader2 size={14} className="animate-spin" />}
            {busy
              ? t(($) => {
                  return $.artifacts.deletion.deleting;
                })
              : t(($) => {
                  return $.artifacts.deletion.delete;
                })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
