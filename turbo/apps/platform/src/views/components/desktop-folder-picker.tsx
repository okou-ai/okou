import type { WorkspaceDirectoryListing } from "@okouai/api-contracts/contracts/chat-threads";
import { Button, Input, ScrollArea, ScrollBar } from "@okouai/ui";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { useGet, useSet } from "ccstate-react";
import {
  ArrowUp,
  ChevronLeft,
  ChevronRight,
  CornerDownLeft,
  Folder,
  Loader2,
  Pencil,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import type {
  DesktopFolderBrowserSignals,
  WorkspaceDirectoryBrowseErrorCode,
  WorkspaceDirectoryBrowseState,
} from "../../signals/okou-page/thread-workspace.ts";
import { folderBasename } from "../../signals/projects/project-path.ts";
import { detach, Reason } from "../../signals/utils.ts";

function activeBrowseListing(
  browse: WorkspaceDirectoryBrowseState,
  connectionId: string,
): WorkspaceDirectoryListing | null {
  if (browse.status === "idle" || browse.connectionId !== connectionId) {
    return null;
  }
  if (browse.status === "loaded") {
    return browse.listing;
  }
  return browse.previous;
}

function BrowseErrorText({
  code,
}: {
  readonly code: WorkspaceDirectoryBrowseErrorCode;
}) {
  const { t } = useTranslation();
  if (code === "offline") {
    return (
      <>
        {t(($) => {
          return $.chat.workspace.computerOffline;
        })}
      </>
    );
  }
  if (code === "unsupported") {
    return (
      <>
        {t(($) => {
          return $.chat.workspace.updateDesktopToBrowse;
        })}
      </>
    );
  }
  if (code === "permission-denied") {
    return (
      <>
        {t(($) => {
          return $.chat.workspace.permissionDenied;
        })}
      </>
    );
  }
  if (code === "not-found") {
    return (
      <>
        {t(($) => {
          return $.chat.workspace.folderNotFound;
        })}
      </>
    );
  }
  return (
    <>
      {t(($) => {
        return $.chat.workspace.browseFailed;
      })}
    </>
  );
}

interface FolderListingBodyProps {
  readonly listing: WorkspaceDirectoryListing | null;
  readonly loading: boolean;
  readonly error: Extract<
    WorkspaceDirectoryBrowseState,
    { status: "error" }
  > | null;
  readonly pathEditing: boolean;
  readonly pathDraft: string;
  readonly onOpenFolder: (path: string | null) => void;
  readonly onRetry: () => void;
  readonly onCancel: () => void;
  readonly onConfirmFolder: (path: string) => void;
}

function FolderListingBody({
  listing,
  loading,
  error,
  pathEditing,
  pathDraft,
  onOpenFolder,
  onRetry,
  onCancel,
  onConfirmFolder,
}: FolderListingBodyProps) {
  const { t } = useTranslation();
  const trimmedDraft = pathDraft.trim();
  const confirmTarget = pathEditing ? trimmedDraft : (listing?.path ?? "");
  const showConfirmButton = pathEditing || !!listing;
  const confirmDisabled = pathEditing
    ? !trimmedDraft || loading
    : loading || !!error;
  return (
    <>
      {error && (
        <div className="flex items-center justify-between gap-2 px-1 py-1.5 text-sm text-destructive">
          <span>
            <BrowseErrorText code={error.code} />
          </span>
          <Button type="button" variant="outline" size="sm" onClick={onRetry}>
            {t(($) => {
              return $.chat.workspace.retry;
            })}
          </Button>
        </div>
      )}
      {!listing && loading && (
        <div className="flex items-center gap-2 px-2 py-3 text-sm text-muted-foreground">
          <Loader2 size={14} className="animate-spin" />
          <span>
            {t(($) => {
              return $.chat.workspace.loadingFolders;
            })}
          </span>
        </div>
      )}
      {listing && (
        <ScrollArea.Root
          key={listing.path}
          className="-mx-3 border-y border-divider"
        >
          <ScrollArea.Viewport
            focusable={false}
            className="h-58 overscroll-contain py-2"
          >
            {listing.directories.length === 0 ? (
              <p className="px-2 py-2 text-sm text-muted-foreground">
                {t(($) => {
                  return $.chat.workspace.noSubfolders;
                })}
              </p>
            ) : (
              listing.directories.map((entry) => {
                return (
                  <Button
                    key={entry.path}
                    type="button"
                    variant="quiet"
                    className="w-full justify-start gap-3 px-3 text-left font-normal text-foreground"
                    onClick={() => {
                      onOpenFolder(entry.path);
                    }}
                  >
                    <Folder
                      size={14}
                      className="shrink-0 text-muted-foreground"
                    />
                    <span className="min-w-0 flex-1 truncate">
                      {entry.name}
                    </span>
                    <ChevronRight
                      size={14}
                      className="shrink-0 text-muted-foreground"
                    />
                  </Button>
                );
              })
            )}
          </ScrollArea.Viewport>
          <ScrollBar />
        </ScrollArea.Root>
      )}
      <div className="flex flex-wrap justify-end gap-2">
        <Button type="button" variant="quiet" onClick={onCancel}>
          {t(($) => {
            return $.chat.actions.cancel;
          })}
        </Button>
        {showConfirmButton && (
          <Button
            type="button"
            className="min-w-0 max-w-full"
            disabled={confirmDisabled}
            onClick={() => {
              if (confirmTarget) {
                onConfirmFolder(confirmTarget);
              }
            }}
          >
            <span className="truncate">
              {confirmTarget
                ? t(
                    ($) => {
                      return $.projects.selectNamedFolder;
                    },
                    { name: folderBasename(confirmTarget) || "/" },
                  )
                : t(($) => {
                    return $.projects.selectFolder;
                  })}
            </span>
          </Button>
        )}
      </div>
    </>
  );
}

function FolderBreadcrumbs({
  listing,
  loading,
  onOpenFolder,
}: {
  readonly listing: WorkspaceDirectoryListing;
  readonly loading: boolean;
  readonly onOpenFolder: (path: string) => void;
}) {
  const { path, homePath } = listing;
  const inHome =
    homePath !== "/" && (path === homePath || path.startsWith(homePath + "/"));
  const root = inHome ? homePath : "/";
  const parts = path.slice(root.length).split("/").filter(Boolean);
  return (
    <div className="flex min-w-0 flex-1 flex-wrap items-center text-sm">
      {[inHome ? "~" : "/", ...parts].map((name, index) => {
        if (index === parts.length) {
          return (
            <span
              key={path}
              aria-current="location"
              className="truncate px-1.5 font-medium text-foreground"
            >
              {name}
            </span>
          );
        }
        const ancestor =
          index === 0
            ? root
            : [inHome ? root : "", ...parts.slice(0, index)].join("/");
        return (
          <Button
            key={ancestor}
            type="button"
            variant="quiet"
            size="xs"
            className="min-w-0 max-w-full gap-1 px-1.5 font-normal [&_svg]:size-3.5"
            disabled={loading}
            onClick={() => {
              onOpenFolder(ancestor);
            }}
          >
            <span className="truncate">{name}</span>
            <ChevronRight className="text-muted-foreground" />
          </Button>
        );
      })}
    </div>
  );
}

function FolderPathInput({
  loading,
  confirmDirectly,
  onOpenFolder,
  pathDraft,
  onCancelPathEdit,
  onPathDraftChange,
  onConfirmFolder,
}: {
  readonly loading: boolean;
  readonly confirmDirectly: boolean;
  readonly onOpenFolder: (path: string) => void;
  readonly pathDraft: string;
  readonly onCancelPathEdit: () => void;
  readonly onPathDraftChange: (value: string) => void;
  readonly onConfirmFolder: (path: string) => void;
}) {
  const { t } = useTranslation();
  const trimmed = pathDraft.trim();

  function submitDraft() {
    if (!trimmed) {
      return;
    }
    if (confirmDirectly) {
      onConfirmFolder(trimmed);
    } else {
      onOpenFolder(trimmed);
    }
  }

  return (
    <div className="relative flex min-w-0 items-center">
      <Input
        autoFocus
        aria-label={t(($) => {
          return $.chat.workspace.pathLabel;
        })}
        placeholder={t(($) => {
          return $.chat.workspace.pathPlaceholder;
        })}
        className="pr-9 font-mono text-xs"
        value={pathDraft}
        disabled={loading}
        onFocus={(event) => {
          event.currentTarget.select();
        }}
        onChange={(event) => {
          onPathDraftChange(event.target.value);
        }}
        onKeyDown={(event) => {
          if (event.key === "Escape") {
            event.preventDefault();
            event.stopPropagation();
            onCancelPathEdit();
            return;
          }
          if (
            event.key === "Enter" &&
            trimmed &&
            !event.nativeEvent.isComposing &&
            event.nativeEvent.keyCode !== 229
          ) {
            event.preventDefault();
            submitDraft();
          }
        }}
      />
      <Button
        type="button"
        variant="quiet"
        size="icon-xs"
        className="absolute right-1 [&_svg]:size-3.5"
        disabled={!trimmed || loading}
        aria-label={t(($) => {
          return $.chat.workspace.enterPath;
        })}
        onClick={submitDraft}
      >
        <CornerDownLeft />
      </Button>
    </div>
  );
}

function FolderAddressBar({
  listing,
  loading,
  error,
  pathEditing,
  pathDraft,
  onOpenFolder,
  onStartPathEdit,
  onCancelPathEdit,
  onPathDraftChange,
  onConfirmFolder,
}: {
  readonly listing: WorkspaceDirectoryListing | null;
  readonly loading: boolean;
  readonly error: Extract<
    WorkspaceDirectoryBrowseState,
    { status: "error" }
  > | null;
  readonly pathEditing: boolean;
  readonly pathDraft: string;
  readonly onOpenFolder: (path: string) => void;
  readonly onStartPathEdit: (initialPath: string) => void;
  readonly onCancelPathEdit: () => void;
  readonly onPathDraftChange: (value: string) => void;
  readonly onConfirmFolder: (path: string) => void;
}) {
  const { t } = useTranslation();
  const parentPath = listing?.parentPath;

  if (pathEditing) {
    return (
      <FolderPathInput
        loading={loading}
        onOpenFolder={onOpenFolder}
        confirmDirectly={
          error?.code === "offline" || error?.code === "unsupported"
        }
        pathDraft={pathDraft}
        onCancelPathEdit={onCancelPathEdit}
        onPathDraftChange={onPathDraftChange}
        onConfirmFolder={onConfirmFolder}
      />
    );
  }

  return (
    <div
      className="flex min-h-9 min-w-0 cursor-text items-center gap-0.5 rounded-lg border border-border bg-gray-50 p-1"
      title={listing?.path}
      onClick={(event) => {
        if (event.target instanceof Element && event.target.closest("button")) {
          return;
        }
        onStartPathEdit(listing?.path ?? "");
      }}
    >
      {parentPath && (
        <Button
          type="button"
          variant="quiet"
          size="icon-xs"
          className="shrink-0 [&_svg]:size-3.5"
          disabled={loading}
          aria-label={t(($) => {
            return $.chat.workspace.upOneLevel;
          })}
          onClick={() => {
            onOpenFolder(parentPath);
          }}
        >
          <ArrowUp />
        </Button>
      )}
      {listing ? (
        <FolderBreadcrumbs
          listing={listing}
          loading={loading}
          onOpenFolder={onOpenFolder}
        />
      ) : (
        <span className="min-w-0 flex-1 truncate px-2 text-sm text-muted-foreground">
          {t(($) => {
            return $.chat.workspace.pathPlaceholder;
          })}
        </span>
      )}
      {loading && listing && (
        <Loader2
          size={14}
          className="shrink-0 animate-spin text-muted-foreground"
        />
      )}
      <Button
        type="button"
        variant="quiet"
        size="icon-xs"
        showTooltip
        className="shrink-0 [&_svg]:size-3.5"
        aria-label={t(($) => {
          return $.chat.workspace.enterPath;
        })}
        onClick={() => {
          onStartPathEdit(listing?.path ?? "");
        }}
      >
        <Pencil />
      </Button>
    </div>
  );
}

export function DesktopFolderPicker({
  browser,
  connectionId,
  deviceMenu,
  onConfirm,
}: {
  readonly browser: DesktopFolderBrowserSignals;
  readonly connectionId: string;
  readonly deviceMenu?: {
    readonly displayName: string;
    readonly onBack: () => void;
  };
  readonly onConfirm: (path: string, homePath: string | undefined) => void;
}) {
  const { t } = useTranslation();
  const signal = useViewSignal();
  const browse = useGet(browser.browse$);
  const pathEditing = useGet(browser.pathEditing$);
  const pathDraft = useGet(browser.pathDraft$);
  const browseDirectory = useSet(browser.browseDirectory$);
  const startPathEdit = useSet(browser.startPathEdit$);
  const cancelPathEdit = useSet(browser.cancelPathEdit$);
  const setPathDraft = useSet(browser.setPathDraft$);
  const reset = useSet(browser.reset$);
  const listing = activeBrowseListing(browse, connectionId);
  const loading =
    browse.status === "loading" && browse.connectionId === connectionId;
  const error =
    browse.status === "error" && browse.connectionId === connectionId
      ? browse
      : null;

  function openFolder(path: string | null) {
    detach(browseDirectory(connectionId, path, signal), Reason.DomCallback);
  }
  function confirmFolder(path: string) {
    onConfirm(path, listing?.homePath);
  }
  return (
    <div className="flex min-w-0 flex-col gap-3">
      <div className="flex min-w-0 flex-col gap-2">
        {deviceMenu && (
          <div className="flex min-w-0 items-center gap-1">
            <Button
              type="button"
              variant="quiet"
              size="icon-sm"
              className="-ml-2 shrink-0"
              aria-label={t(($) => {
                return $.chat.workspace.back;
              })}
              onClick={deviceMenu.onBack}
            >
              <ChevronLeft size={15} />
            </Button>
            <span
              className="min-w-0 flex-1 truncate text-sm font-medium text-foreground"
              title={deviceMenu.displayName}
            >
              {deviceMenu.displayName}
            </span>
          </div>
        )}
        <FolderAddressBar
          listing={listing}
          loading={loading}
          error={error}
          pathEditing={pathEditing}
          pathDraft={pathDraft}
          onOpenFolder={openFolder}
          onStartPathEdit={startPathEdit}
          onCancelPathEdit={cancelPathEdit}
          onPathDraftChange={setPathDraft}
          onConfirmFolder={confirmFolder}
        />
      </div>
      <FolderListingBody
        listing={listing}
        loading={loading}
        error={error}
        pathEditing={pathEditing}
        pathDraft={pathDraft}
        onOpenFolder={openFolder}
        onRetry={() => {
          openFolder(error?.requestedPath ?? null);
        }}
        onCancel={reset}
        onConfirmFolder={confirmFolder}
      />
    </div>
  );
}
