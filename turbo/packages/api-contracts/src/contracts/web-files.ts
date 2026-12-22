import { iso, literal, strictObject, object, string, url, uuid } from "zod";
import { authHeadersSchema } from "./base";
import { apiErrorSchema } from "./errors";
import { initContract } from "./trpc-contract";

const c = initContract();

export const webFilesContract = c.router({
  continueWithGmailAttachments: {
    method: "POST",
    path: "/api/web/chats/:threadId/gmail-attachments/:sourceEventId",
    pathParams: object({ threadId: uuid(), sourceEventId: uuid() }),
    headers: authHeadersSchema,
    body: strictObject({
      decision: literal("allow_once"),
      sourceUrl: string().min(1).max(8192),
    }),
    responses: {
      201: object({ threadId: uuid(), createdAt: string().optional() }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      402: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      422: apiErrorSchema,
      429: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary:
      "Continue an attachment request with the files approved for one run",
  },
  attachment: {
    method: "GET",
    path: "/api/web/file-download",
    headers: authHeadersSchema,
    query: object({ file_id: uuid() }),
    responses: {
      302: c.noBody(),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Navigate to a file uploaded by the current user",
  },
  fileUrl: {
    method: "GET",
    path: "/api/web/file-url",
    headers: authHeadersSchema,
    query: object({ file_id: string().min(1) }),
    responses: {
      200: object({
        url: string(),
        expiresAt: iso.datetime(),
        /** Attachment response for native downloads, separate from preview caching. */
        downloadUrl: url(),
        /**
         * Stable public artifacts URL for the same object, suitable for a link
         * handed to someone else. Null for private artifacts.
         */
        publicUrl: string().nullable(),
        /** Static poster when one has been materialized for this file. */
        previewImageUrl: string().nullable().optional(),
      }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Resolve a temporary direct URL for a web-uploaded file",
  },
});
