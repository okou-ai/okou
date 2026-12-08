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

export const MAIL_DRAFT_BATCH_IDS_HASH = "#mailBatchIds=";

/** Keep long memberships out of the HTTP request target, including on reload. */
export function writeMailDraftBatchIds(
  params: URLSearchParams,
  key: "ids" | "mailBatchIds",
  ids: readonly string[],
): string {
  const membership = ids.join(",");
  if (membership.length > 2048) {
    params.delete(key);
    return `${MAIL_DRAFT_BATCH_IDS_HASH}${ids.length},${membership}`;
  }
  params.set(key, membership);
  return "";
}

/** URL members select drafts; they never authorize access or sending. */
export function parseMailDraftBatchParams(
  params: URLSearchParams,
  hash = "",
): MailDraftBatch | null {
  const memberships = params.getAll("ids");
  if (memberships.length > 1 || params.getAll("title").length > 1) {
    return null;
  }
  let ids = memberships[0]?.split(",");
  if (hash) {
    if (ids || !hash.startsWith(MAIL_DRAFT_BATCH_IDS_HASH)) {
      return null;
    }
    const [count, ...members] = hash
      .slice(MAIL_DRAFT_BATCH_IDS_HASH.length)
      .split(",");
    // A link cut off after a valid UUID must never open a partial review.
    if (count !== String(members.length)) {
      return null;
    }
    ids = members;
  }
  const parsed = mailDraftBatchSchema.safeParse({
    mailDraftIds: ids,
    title: params.get("title") ?? undefined,
  });
  return parsed.success ? parsed.data : null;
}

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
