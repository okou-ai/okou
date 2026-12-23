import { object, uuid, string, never as zNever } from "zod";
import { initContract, authHeadersSchema } from "./base";
import { chatNormalSendBodyShape, chatEventsContract } from "./chat-event-send";
import { composerDraftSchema } from "../validators/chat-threads";
import { apiErrorSchema } from "./errors";
const c = initContract();
export const projectChatContract = c.router({
  send: {
    method: "POST",
    path: "/api/project-chat/events",
    headers: authHeadersSchema,
    body: object({
      ...chatNormalSendBodyShape,
      clientEventId: uuid().optional(),
      revokesEventId: string().min(1).optional(),
      interruptsRunId: zNever().optional(),
    })
      .strict()
      .refine((b) => {
        return !(b.cloudBrowserEnabled && b.computerUseHostId);
      }),
    responses: chatEventsContract.send.responses,
  },
  draft: {
    method: "GET",
    path: "/api/project-chat/:id/draft",
    pathParams: object({ id: uuid() }),
    headers: authHeadersSchema,
    responses: {
      200: composerDraftSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
  },
  saveDraft: {
    method: "PATCH",
    path: "/api/project-chat/:id/draft",
    pathParams: object({ id: uuid() }),
    headers: authHeadersSchema,
    body: composerDraftSchema,
    responses: {
      204: c.noBody(),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
  },
});
