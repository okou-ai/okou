import type { MailDraft } from "@okouai/api-contracts/contracts/mail";
import type { MailRecipientDomainIssue } from "@okouai/api-contracts/validators/mail";
import { useTranslation } from "react-i18next";

export function useRecipientDomainIssues(
  draft: MailDraft | null,
  issues?: readonly MailRecipientDomainIssue[],
) {
  const { t } = useTranslation();
  if (draft?.status !== "draft" || !issues?.length) {
    return [];
  }
  const recipients = [...draft.to, ...draft.cc, ...draft.bcc];
  return issues.flatMap(({ domain, reason }) => {
    const addresses = recipients.filter((address) => {
      return address.toLowerCase().endsWith(`@${domain}`);
    });
    if (!addresses.length) {
      return [];
    }
    return [
      {
        domain,
        addresses,
        reason,
        label: t(($) => {
          return $.chat.mail.domainCheck[reason];
        }),
      },
    ];
  });
}
