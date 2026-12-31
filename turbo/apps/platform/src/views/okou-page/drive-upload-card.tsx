import type {
  ChatActionDecision,
  ChatActionDialog,
  ChatActionView,
} from "@okouai/api-contracts/contracts/chat-actions";
import {
  BrandGoogleDrive,
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui";
import { useGet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { byteFormats$ } from "../../signals/locale-formatters.ts";
import { formatArtifactBytes } from "./artifact-display.ts";
import { ChatActionCardBody } from "./components/chat-action-card.tsx";
import { ApprovalGroups } from "./approval-groups.tsx";
import { DriveReviewDialog } from "./drive-review-dialog.tsx";

type Batch = NonNullable<ChatActionDialog["driveUpload"]>;

type CardProps = {
  readonly standalone: boolean;
  readonly view: ChatActionView;
  readonly batch: Batch;
  readonly folderId: string;
  readonly pending: boolean;
  readonly open: boolean;
  readonly show: (open: boolean) => void;
  readonly decide: (decision: ChatActionDecision) => void;
  readonly description: string;
  readonly error: string | undefined;
};

function useBatchState({ view, batch, description, error }: CardProps) {
  const { t } = useTranslation();
  const formats = useGet(byteFormats$);
  const total = batch.files.reduce((sum, file) => {
    return sum + file.size;
  }, 0);
  const progress = view.dialog.driveProgress;
  const states = progress?.files ?? {};
  const done = Object.values(states).filter((status) => {
    return status === "uploaded";
  }).length;
  const stopped = Object.values(states).some((status) => {
    return status === "unconfirmed" || status === "refused";
  });
  const failed = batch.files.find((file) => {
    return states[file.id] === "failed";
  });
  const active =
    view.status === "pending" &&
    view.dialog.actions.some((action) => {
      return action.id === (progress ? "drive.review" : "approve");
    });
  const title = t(($) => {
    return $.artifacts.googleDrive.upload;
  });
  const count = batch.files.length;
  let summary = description;
  if (view.status === "completed") {
    summary = t(
      ($) => {
        return $.artifacts.googleDrive.syncedFiles;
      },
      { count },
    );
  } else if (view.status === "pending") {
    summary = progress
      ? t(
          ($) => {
            return $.artifacts.googleDrive.batchProgress;
          },
          { done, total: count },
        )
      : t(
          ($) => {
            return $.artifacts.googleDrive.batchCount;
          },
          { count },
        );
    if (progress?.review) {
      summary =
        t(($) => {
          return $.artifacts.googleDrive.batchReview;
        }) +
        " · " +
        summary;
    }
  }
  const notice = stopped
    ? t(($) => {
        return $.artifacts.googleDrive.batchStopped;
      })
    : failed
      ? t(
          ($) => {
            return $.chat.attachments.uploadFailed;
          },
          { filename: failed.name },
        )
      : error;

  return {
    states,
    active,
    title,
    progress,
    notice,
    failed,
    label: summary + " · " + formatArtifactBytes(total, formats),
  };
}

function FileList({
  batch,
  states,
}: {
  batch: Batch;
  states: NonNullable<ChatActionDialog["driveProgress"]>["files"];
}) {
  const { t } = useTranslation();
  const formats = useGet(byteFormats$);
  const check = t(($) => {
    return $.artifacts.googleDrive.batchCheck;
  });
  const labels = {
    uploaded: t(($) => {
      return $.chat.approval.completed;
    }),
    review: t(($) => {
      return $.chat.approval.review;
    }),
    failed: t(($) => {
      return $.artifacts.actions.retry;
    }),
    uploading: t(($) => {
      return $.artifacts.googleDrive.batchUploading;
    }),
    queued: t(($) => {
      return $.artifacts.googleDrive.batchQueued;
    }),
    unconfirmed: check,
    refused: check,
  };
  return (
    <ul className="max-h-64 divide-y divide-border overflow-y-auto text-sm">
      {batch.files.map((file) => {
        const status = states[file.id];
        return (
          <li
            key={file.id}
            className="flex items-start justify-between gap-3 py-2"
          >
            <div className="min-w-0 wrap-anywhere">
              <bdi>{file.name}</bdi>
              {status && (
                <span className="block text-xs text-muted-foreground">
                  {labels[status]}
                </span>
              )}
            </div>
            <span className="shrink-0 text-muted-foreground">
              {formatArtifactBytes(file.size, formats)}
            </span>
          </li>
        );
      })}
    </ul>
  );
}

export function DriveUploadCard(props: CardProps) {
  const { t } = useTranslation();
  const { standalone, view, batch, folderId, pending, open, show, decide } =
    props;
  const { states, active, title, progress, notice, failed, label } =
    useBatchState(props);
  const folder = new URL(
    folderId === "root"
      ? "https://drive.google.com/drive/my-drive"
      : `https://drive.google.com/drive/folders/${folderId}`,
  );
  folder.searchParams.set("authuser", batch.email);

  return (
    <>
      <ChatActionCardBody
        icon={<BrandGoogleDrive size={22} />}
        title={title}
        description={
          <span role="status">
            {label} · <bdi>{batch.email}</bdi>
          </span>
        }
        error={notice}
      >
        <Button
          variant="neutral"
          disabled={pending}
          pending={pending}
          onClick={() => {
            show(true);
          }}
        >
          {t(($) => {
            return active ? $.chat.approval.review : $.chat.approval.details;
          })}
        </Button>
      </ChatActionCardBody>
      <Dialog open={open} onOpenChange={show}>
        <DialogContent maxWidth="md">
          <DialogHeader className="pr-6">
            <DialogTitle>{title}</DialogTitle>
            <DialogDescription className="wrap-anywhere">
              {label} · <bdi>{view.dialog.description}</bdi>
            </DialogDescription>
          </DialogHeader>
          <a
            href={folder.href}
            target="_blank"
            rel="noopener noreferrer"
            className="text-sm underline underline-offset-4 wrap-anywhere hover:text-muted-foreground"
          >
            {t(($) => {
              return $.artifacts.googleDrive.openDrive;
            })}{" "}
            · <bdi>{folderId}</bdi>
          </a>

          <FileList batch={batch} states={states} />
          {view.dialog.details.length > 0 && (
            <ul className="space-y-2 text-sm wrap-anywhere">
              {view.dialog.details.map((detail) => {
                return <li key={detail}>{detail}</li>;
              })}
            </ul>
          )}
          {view.dialog.groups && <ApprovalGroups groups={view.dialog.groups} />}
          {notice && (
            <p role="alert" className="text-sm text-destructive wrap-anywhere">
              {notice}
            </p>
          )}
          {active && (
            <>
              {!progress && (
                <p className="text-sm text-muted-foreground">
                  {t(($) => {
                    return $.artifacts.googleDrive.batchNotice;
                  })}
                </p>
              )}
              <DialogFooter>
                {!progress && (
                  <Button
                    variant="outline"
                    disabled={pending}
                    onClick={() => {
                      decide({ choice: "deny" });
                    }}
                  >
                    {t(($) => {
                      return $.chat.actions.cancel;
                    })}
                  </Button>
                )}
                <Button
                  disabled={pending}
                  pending={pending}
                  onClick={() => {
                    decide(
                      progress
                        ? {
                            choice: "drive.review",
                            revision: progress.revision,
                          }
                        : { choice: "approve" },
                    );
                  }}
                >
                  {failed
                    ? t(($) => {
                        return $.artifacts.actions.retry;
                      })
                    : progress
                      ? t(($) => {
                          return $.chat.actions.continue;
                        })
                      : title}
                </Button>
              </DialogFooter>
            </>
          )}
        </DialogContent>
      </Dialog>
      {standalone && <DriveReviewDialog />}
    </>
  );
}
