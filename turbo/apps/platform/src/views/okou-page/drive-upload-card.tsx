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
import {
  ChatActionCardBody,
  ChatActionCard,
} from "./components/chat-action-card.tsx";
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
  const states = view.driveProgress?.files ?? {};
  const done = Object.values(states).filter((status) => {
    return status === "uploaded";
  }).length;
  const stopped = Object.values(states).some((status) => {
    return (
      status === "unconfirmed" || status === "refused" || status === "uploading"
    );
  });
  const failed = batch.files.find((file) => {
    return states[file.id] === "failed";
  });
  const active = view.status === "pending" || view.status === "approved";
  const title = t(($) => {
    return $.artifacts.googleDrive.upload;
  });
  const summary =
    view.status === "pending"
      ? t(
          ($) => {
            return $.artifacts.googleDrive.batchCount;
          },
          { count: batch.files.length },
        )
      : view.status === "approved"
        ? t(
            ($) => {
              return $.artifacts.googleDrive.batchProgress;
            },
            { done, total: batch.files.length },
          )
        : view.status === "completed"
          ? t(
              ($) => {
                return $.artifacts.googleDrive.syncedFiles;
              },
              { count: batch.files.length },
            )
          : description;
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
    stopped,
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
  states: NonNullable<ChatActionView["driveProgress"]>["files"];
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
    uploading: check,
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
  const { states, active, title, stopped, notice, failed, label } =
    useBatchState(props);
  const folder = new URL(
    folderId === "root"
      ? "https://drive.google.com/drive/my-drive"
      : `https://drive.google.com/drive/folders/${folderId}`,
  );
  folder.searchParams.set("authuser", batch.email);

  return (
    <div className="@container w-full">
      <ChatActionCard data-testid="chat-action-card">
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
      </ChatActionCard>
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
          {active && !stopped && (
            <>
              <p className="text-sm text-muted-foreground">
                {t(($) => {
                  return $.artifacts.googleDrive.batchNotice;
                })}
              </p>
              <DialogFooter>
                {view.status === "pending" && (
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
                    decide({ choice: "approve" });
                  }}
                >
                  {failed
                    ? t(($) => {
                        return $.artifacts.actions.retry;
                      })
                    : title}
                </Button>
              </DialogFooter>
            </>
          )}
        </DialogContent>
      </Dialog>
      {standalone && <DriveReviewDialog />}
    </div>
  );
}
