import { useLoadableSet } from "ccstate-react/experimental";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Button, cn } from "@okouai/ui";
import { Paperclip } from "lucide-react";
import type { GmailAttachmentSignals } from "../../signals/chat-page/gmail-attachment.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import { ChatActionCardIcon } from "./components/chat-action-card.tsx";
import {
  PermissionButtonGroup,
  PermissionResult,
} from "./components/permission-card.tsx";
import { ChatCard } from "./components/chat-card.tsx";
import {
  ConnectorIcon,
  connectorCatalogIcon,
} from "./components/settings/connector-icons.tsx";

function useAttachmentApproval(signals: GmailAttachmentSignals) {
  const status = useGet(signals.status$);
  const viewSignal = useViewSignal();
  const cancel = useSet(signals.cancel$);
  const [operation, approve] = useLoadableSet(signals.approve$);
  const access = useLoadable(signals.access$);
  const account = access.state === "hasData" ? access.data : undefined;
  const busy = operation.state === "loading";
  const submitted =
    status === "submitted" ||
    (status === "ready" && account?.kind === "submitted");
  const cancelled = status === "cancelled";
  const done = submitted || cancelled || status === "closed";
  const unavailable =
    access.state === "hasError" ||
    account?.kind === "unavailable" ||
    (operation.state === "hasData" && operation.data === "unavailable");
  const failed =
    !done && !busy && (unavailable || operation.state === "hasError");
  const retryCheck =
    access.state === "hasError" || account?.kind === "unavailable";
  return {
    busy,
    done,
    cancelled,
    submitted,
    unavailable,
    failed,
    cancel,
    connecting: account?.kind === "connect" ? account.email : null,
    checking: access.state === "loading",
    onApprove: () => {
      detach(approve(retryCheck, viewSignal), Reason.DomCallback);
    },
  };
}

function GmailAttachmentNotice({
  approval,
}: {
  approval: ReturnType<typeof useAttachmentApproval>;
}) {
  const { t } = useTranslation();
  const { done, failed, connecting, unavailable } = approval;
  const showConnection = !done && !failed && connecting;
  return (
    <div className="relative grid min-w-0 wrap-anywhere text-sm leading-5">
      {/* Reserve one extra line for the account before the lookup enables
          approval. Long addresses can scroll without moving the buttons. */}
      <p
        className={cn(
          "pb-5 text-muted-foreground",
          (failed || showConnection) && "invisible",
        )}
      >
        {t(($) => {
          return $.chat.gmailAttachment.review;
        })}
      </p>
      {showConnection && (
        <p className="absolute inset-0 overflow-y-auto text-muted-foreground">
          {t(
            ($) => {
              return $.chat.gmailAttachment.connect;
            },
            { email: connecting },
          )}
        </p>
      )}
      {failed && (
        <p
          className="absolute inset-0 overflow-y-auto text-destructive"
          role="alert"
        >
          {t(($) => {
            return unavailable
              ? $.chat.gmailAttachment.unavailable
              : $.chat.gmailAttachment.failed;
          })}
        </p>
      )}
    </div>
  );
}

export function GmailAttachmentCard({
  signals,
}: {
  signals: GmailAttachmentSignals;
}) {
  const { t } = useTranslation();
  const approval = useAttachmentApproval(signals);
  const { busy, done, submitted } = approval;
  return (
    <ChatCard className="flex w-full min-w-0 flex-col gap-3 p-4 text-left">
      <div className="flex items-center gap-3">
        <ChatActionCardIcon>
          <ConnectorIcon icon={connectorCatalogIcon("gmail")} size={22} />
        </ChatActionCardIcon>
        <div className="min-w-0">
          <div className="text-[0.9375rem] font-medium leading-5 text-foreground">
            {t(($) => {
              return $.chat.gmailAttachment.title;
            })}
          </div>
          <bdi className="block break-all text-sm text-muted-foreground">
            {t(
              ($) => {
                return $.chat.mail.batch.fromSender;
              },
              { sender: signals.sender },
            )}
          </bdi>
        </div>
      </div>
      <ul className="flex flex-col gap-2 rounded-lg bg-muted/50 px-3 py-2.5">
        {signals.filenames.map((filename) => {
          return (
            <li
              key={filename}
              className="flex items-start gap-2 text-sm leading-5"
            >
              <Paperclip
                className="mt-0.5 shrink-0 text-muted-foreground"
                size={16}
                aria-hidden="true"
              />
              <bdi className="break-all">{filename}</bdi>
            </li>
          );
        })}
      </ul>
      <GmailAttachmentNotice approval={approval} />
      <div className="grid min-h-10 min-w-0 grid-cols-1 items-center">
        <div
          aria-hidden={done}
          inert={done}
          className="col-start-1 row-start-1 min-w-0 aria-hidden:invisible"
        >
          <PermissionButtonGroup>
            <Button
              type="button"
              variant="neutral"
              disabled={busy || done}
              onClick={() => {
                approval.cancel();
              }}
            >
              {t(($) => {
                return $.chat.approval.notNow;
              })}
            </Button>
            <Button
              type="button"
              pending={busy}
              disabled={done || approval.checking}
              className="h-auto min-h-9 min-w-0 px-3 py-2 whitespace-normal wrap-anywhere"
              onClick={approval.onApprove}
            >
              {t(($) => {
                return $.chat.gmailAttachment.approve;
              })}
            </Button>
          </PermissionButtonGroup>
        </div>
        {done && (
          <div className="col-start-1 row-start-1 grid min-w-0 max-w-full justify-self-end text-right">
            {approval.cancelled ? (
              <span role="status">
                {t(($) => {
                  return $.chat.approval.deferred;
                })}
              </span>
            ) : (
              <PermissionResult allowed={submitted}>
                {t(($) => {
                  return submitted
                    ? $.chat.gmailAttachment.submitted
                    : $.chat.gmailAttachment.closed;
                })}
              </PermissionResult>
            )}
          </div>
        )}
      </div>
    </ChatCard>
  );
}
