import { driveReply } from "../../signals/chat-page/drive-upload.ts";
import type {
  ChatActionDecision,
  ChatActionDialog,
  ChatActionView,
} from "@okouai/api-contracts/contracts/chat-actions";
import {
  BrandGoogleDrive,
  Button,
  Dialog,
  DialogBody,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
} from "@okouai/ui";
import { useGet } from "ccstate-react";
import { ArrowUpRight } from "lucide-react";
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
      return action.id === "respond";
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
    <ul className="divide-y divide-border text-sm max-sm:border-y max-sm:border-border">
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

function DriveFolderLink({ batch }: { readonly batch: Batch }) {
  const { t } = useTranslation();
  const { folderId } = batch;
  const folderName =
    folderId === "root"
      ? t(($) => {
          return $.artifacts.googleDrive.myDrive;
        })
      : batch.folderName;
  const folder = new URL(
    folderId === "root"
      ? "https://drive.google.com/drive/my-drive"
      : `https://drive.google.com/drive/folders/${folderId}`,
  );
  folder.searchParams.set("authuser", batch.email);

  return (
    <div className="flex min-w-0 items-center gap-2 text-sm">
      {folderName && (
        <span className="shrink-0 text-muted-foreground">
          {t(($) => {
            return $.artifacts.googleDrive.uploadTo;
          })}
        </span>
      )}
      <a
        href={folder.href}
        target="_blank"
        rel="noopener noreferrer"
        className="inline-flex min-w-0 items-center gap-1.5 text-link hover:text-link-hover hover:underline"
      >
        <BrandGoogleDrive size={16} className="shrink-0" />
        <bdi className="line-clamp-2 min-w-0 wrap-anywhere">
          {folderName ??
            t(($) => {
              return $.artifacts.googleDrive.openDrive;
            })}
        </bdi>
        <ArrowUpRight aria-hidden size={14} className="shrink-0" />
      </a>
    </div>
  );
}

export function DriveUploadCard(props: CardProps) {
  const { t } = useTranslation();
  const { standalone, view, batch, pending, open, show, decide } = props;
  const { states, active, title, progress, notice, failed, label } =
    useBatchState(props);
  return (
    <>
      <Dialog open={open} onOpenChange={show}>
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
          <DialogTrigger
            disabled={pending}
            render={<Button variant="neutral" pending={pending} />}
          >
            {t(($) => {
              return active ? $.chat.approval.review : $.chat.approval.details;
            })}
          </DialogTrigger>
        </ChatActionCardBody>
        <DialogContent
          maxWidth="md"
          scrollable={false}
          contentClassName="flex flex-col gap-2 max-sm:px-4 max-sm:pb-4"
        >
          <DialogHeader className="pr-8 text-left">
            <DialogTitle className="wrap-anywhere">{title}</DialogTitle>
          </DialogHeader>
          <DialogBody className="-mx-1 max-h-108 flex-auto px-1">
            <div className="space-y-4 max-sm:space-y-3">
              <DialogDescription className="pr-8 wrap-anywhere">
                {label}
                <span className="hidden sm:inline"> · </span>
                <bdi className="block sm:inline">{view.dialog.description}</bdi>
              </DialogDescription>
              <DriveFolderLink batch={batch} />
              <FileList batch={batch} states={states} />
              {view.dialog.details.length > 0 && (
                <ul className="space-y-2 text-sm wrap-anywhere">
                  {view.dialog.details.map((detail) => {
                    return <li key={detail}>{detail}</li>;
                  })}
                </ul>
              )}
              {view.dialog.groups && (
                <ApprovalGroups groups={view.dialog.groups} />
              )}
              {notice && (
                <p
                  role="alert"
                  className="text-sm text-destructive wrap-anywhere"
                >
                  {notice}
                </p>
              )}
            </div>
            {active && !progress && (
              <p className="bottom-0 bg-card pt-4 text-sm text-muted-foreground max-sm:pt-3 [@media(min-height:32rem)]:sticky">
                {t(($) => {
                  return $.artifacts.googleDrive.batchNotice;
                })}
              </p>
            )}
          </DialogBody>
          {active && (
            <DialogFooter className="mt-2 max-sm:mt-1">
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
                  decide(driveReply({ revision: progress?.revision ?? 0 }));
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
          )}
        </DialogContent>
      </Dialog>
      {standalone && <DriveReviewDialog />}
    </>
  );
}
