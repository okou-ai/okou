import { array, object, string, uuid, type infer as zInfer } from "zod";

export const MAIL_DRAFT_BATCH_PATH = "/mail/drafts/batch";
export const MAIL_DRAFT_BATCH_TITLE_LIMIT = 120;
export const MAIL_DRAFT_BATCH_DEFAULT_TITLE = "Batch email";

export const mailDraftBatchSchema = object({
  mailDraftIds: array(uuid())
    .min(1)
    .transform((ids) => {
      return [
        ...new Set(
          ids.map((id) => {
            return id.toLowerCase();
          }),
        ),
      ];
    }),
  title: string()
    .trim()
    .min(1)
    .max(MAIL_DRAFT_BATCH_TITLE_LIMIT)
    .default(MAIL_DRAFT_BATCH_DEFAULT_TITLE),
});

export type MailDraftBatch = zInfer<typeof mailDraftBatchSchema>;

/** A stored batch keeps the review link short enough to be copied exactly. */
const MAIL_DRAFT_BATCH_ID_PARAM = "batch";

export function mailDraftBatchRefUrl(origin: string, batchId: string): URL {
  const url = new URL(MAIL_DRAFT_BATCH_PATH, origin);
  url.searchParams.set(MAIL_DRAFT_BATCH_ID_PARAM, uuid().parse(batchId));
  return url;
}

/** The stored batch, not the link, owns membership and title. */
export function parseMailDraftBatchRefParams(
  params: URLSearchParams,
  hash = "",
): string | null {
  const values = params.getAll(MAIL_DRAFT_BATCH_ID_PARAM);
  if (hash || values.length !== 1 || [...params.keys()].length !== 1) {
    return null;
  }
  const parsed = uuid().safeParse(values[0]);
  return parsed.success ? parsed.data.toLowerCase() : null;
}
