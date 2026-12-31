import { array, object, string, uuid, type infer as zInfer } from "zod";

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
