import { array, object, string, uuid, type infer as zInfer } from "zod";

export const MAIL_DRAFT_BATCH_PATH = "/mail/drafts/batch";
export const MAIL_DRAFT_BATCH_LIMIT = 20;
export const MAIL_DRAFT_BATCH_TITLE_LIMIT = 120;
export const MAIL_DRAFT_BATCH_DEFAULT_TITLE = "Batch email";

export const mailDraftBatchSchema = object({
  mailDraftIds: array(uuid())
    .min(1)
    .max(MAIL_DRAFT_BATCH_LIMIT)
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

/** Query parameters select drafts; they never authorize access or sending. */
export function parseMailDraftBatchParams(
  params: URLSearchParams,
): MailDraftBatch | null {
  if (params.getAll("ids").length !== 1 || params.getAll("title").length > 1) {
    return null;
  }
  const parsed = mailDraftBatchSchema.safeParse({
    mailDraftIds: params.get("ids")?.split(","),
    title: params.get("title") ?? undefined,
  });
  return parsed.success ? parsed.data : null;
}

export function mailDraftBatchUrl(origin: string, batch: MailDraftBatch): URL {
  const validated = mailDraftBatchSchema.parse(batch);
  const url = new URL(MAIL_DRAFT_BATCH_PATH, origin);
  url.searchParams.set("ids", validated.mailDraftIds.join(","));
  url.searchParams.set("title", validated.title);
  return url;
}
