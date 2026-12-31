import type { ReactElement } from "react";
import { useTranslation } from "react-i18next";
import {
  Button,
  Dialog,
  DialogTrigger,
  DialogContent,
  DialogHeader,
  DialogTitle,
  DialogDescription,
  DialogFooter,
  DialogClose,
} from "@okouai/ui";
import type { MailReviewDraft } from "@okouai/api-contracts/validators/mail";
import type { MailDraft } from "@okouai/api-contracts/contracts/mail";

export function MailRecipientLines({
  draft,
}: {
  readonly draft: MailReviewDraft;
}) {
  const { t } = useTranslation();
  return (
    <>
      {draft.to.length > 0 ? (
        <span className="block">
          {t(
            ($) => {
              return $.chat.mail.toRecipients;
            },
            { recipients: draft.to.join(", ") },
          )}
        </span>
      ) : null}
      {draft.cc.length > 0 ? (
        <span className="block">
          {t(($) => {
            return $.chat.mail.cc;
          })}{" "}
          {draft.cc.join(", ")}
        </span>
      ) : null}
      {draft.bcc.length > 0 ? (
        <span className="block">
          {t(($) => {
            return $.chat.mail.bcc;
          })}{" "}
          {draft.bcc.join(", ")}
        </span>
      ) : null}
    </>
  );
}

export function MailConfirmationHeading({
  sending,
  quantity,
  singleDraft,
  trash,
}: {
  readonly trash: boolean;
  readonly sending: boolean;
  readonly quantity: number;
  readonly singleDraft: MailReviewDraft | null | undefined;
}) {
  const { t } = useTranslation();
  return (
    <DialogHeader>
      <DialogTitle>
        {sending
          ? t(
              ($) => {
                return $.chat.mail.batch.sendTitle;
              },
              { count: quantity },
            )
          : t(
              ($) => {
                return $.chat.mail.batch.discardTitle;
              },
              { count: quantity },
            )}
      </DialogTitle>
      <DialogDescription className="break-words">
        {sending ? (
          singleDraft ? (
            <MailRecipientLines draft={singleDraft} />
          ) : (
            t(($) => {
              return $.chat.mail.batch.separateEmails;
            })
          )
        ) : trash ? (
          t(($) => {
            return $.chat.mail.gmailTrashDescription;
          })
        ) : (
          t(
            ($) => {
              return $.chat.mail.manager.deleteDescription;
            },
            { quantity },
          )
        )}
      </DialogDescription>
    </DialogHeader>
  );
}

export function MailConfirmation({
  children,
  draft,
  sending,
  disabled,
  confirm,
}: {
  readonly children: ReactElement;
  readonly draft: MailDraft;
  readonly sending: boolean;
  readonly disabled: boolean;
  readonly confirm: () => void;
}) {
  const { t } = useTranslation();
  return (
    <Dialog key={draft.updatedAt}>
      <DialogTrigger disabled={disabled} render={children} />
      <DialogContent maxWidth="sm">
        <MailConfirmationHeading
          sending={sending}
          quantity={1}
          singleDraft={draft}
          trash={Boolean(draft.gmailReview)}
        />
        <div className="break-words text-sm">
          <p>
            {t(
              ($) => {
                return $.chat.mail.batch.fromSender;
              },
              { sender: draft.from },
            )}
          </p>
          <p>{draft.subject}</p>
        </div>
        <DialogFooter>
          <DialogClose render={<Button variant="outline" />}>
            {t(($) => {
              return $.chat.mail.manager.cancel;
            })}
          </DialogClose>
          <DialogClose
            disabled={disabled}
            onClick={confirm}
            render={<Button variant={sending ? "default" : "destructive"} />}
          >
            {t(($) => {
              return sending ? $.chat.actions.send : $.chat.mail.batch.discard;
            })}
          </DialogClose>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
