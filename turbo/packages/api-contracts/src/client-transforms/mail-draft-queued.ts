import { mailContract, type MailDraftStatus } from "../contracts/mail";
import type { ClientResponseTransform } from "./types";

function iosCompatibleStatus(
  status: MailDraftStatus | null,
): Exclude<MailDraftStatus, "queued"> | null {
  if (status === "queued") {
    return "sending";
  }
  return status;
}

// Surface: old iOS app -> new API (docs/fallback.md Section 7).
// Installed iOS builds through 0.107.1 decode mail draft statuses with a closed
// enum (`draft | sending | sent | deleted`). Map `queued` to `sending` for iOS
// builds up to 0.107.1 until the enforced floor in
// `ios-client-compatibility.json` excludes pre-`queued` builds; remove these
// transforms, their `ios.ts` registrations, and their iOS compat tests together.
export const mailDraftGetIosTransforms: readonly ClientResponseTransform[] = [
  {
    client: "ios",
    method: mailContract.getDraft.method,
    path: mailContract.getDraft.path,
    status: 200,
    maxVersion: "0.107.1",
    since: "gmail-send-queue",
    transform: (body) => {
      const parsed = mailContract.getDraft.responses[200].parse(body);
      if (parsed.mailDraft.status !== "queued") {
        return parsed;
      }
      return {
        ...parsed,
        mailDraft: {
          ...parsed.mailDraft,
          status: "sending" as const,
        },
      };
    },
  },
];

export const mailDraftSendIosTransforms: readonly ClientResponseTransform[] = [
  {
    client: "ios",
    method: mailContract.sendDraft.method,
    path: mailContract.sendDraft.path,
    status: 200,
    maxVersion: "0.107.1",
    since: "gmail-send-queue",
    transform: (body) => {
      const parsed = mailContract.sendDraft.responses[200].parse(body);
      if (parsed.mailDraft.status !== "queued") {
        return parsed;
      }
      return {
        ...parsed,
        mailDraft: {
          ...parsed.mailDraft,
          status: "sending" as const,
        },
      };
    },
  },
];

export const mailDraftBatchGetIosTransforms: readonly ClientResponseTransform[] =
  [
    {
      client: "ios",
      method: mailContract.getBatch.method,
      path: mailContract.getBatch.path,
      status: 200,
      maxVersion: "0.107.1",
      since: "gmail-send-queue",
      transform: (body) => {
        const parsed = mailContract.getBatch.responses[200].parse(body);
        return {
          ...parsed,
          drafts: parsed.drafts.map((member) => {
            return {
              ...member,
              status: iosCompatibleStatus(member.status),
            };
          }),
        };
      },
    },
  ];
