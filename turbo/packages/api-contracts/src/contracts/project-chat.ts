import {
  discriminatedUnion,
  literal,
  object,
  uuid,
  string,
  never as zNever,
  type output as zOutput,
} from "zod";
import { initContract, authHeadersSchema } from "./base";
import { chatNormalSendBodyShape, chatEventsContract } from "./chat-event-send";
import {
  userMessageDocumentSchema,
  composerDraftSchema,
} from "../validators/chat-threads";
import { apiErrorSchema } from "./errors";
import { projectSchema } from "../validators/projects";
const c = initContract();

const projectFirstInputBodySchema = object(chatNormalSendBodyShape)
  .omit({
    threadId: true,
    chatThreadSortEventId: true,
    sourceRunId: true,
    realAgentInPreview: true,
    captureNetworkBodies: true,
  })
  .extend({
    clientThreadId: uuid().toLowerCase(),
    clientEventId: uuid().toLowerCase(),
    chatThreadEventId: uuid().toLowerCase(),
    destination: discriminatedUnion("kind", [
      object({ kind: literal("outside") }).strict(),
      object({
        kind: literal("project"),
        projectId: uuid().toLowerCase(),
      }).strict(),
      object({
        kind: literal("new_project"),
        projectId: uuid().toLowerCase(),
        name: projectSchema.shape.name,
      }).strict(),
    ]),
  })
  .strict()
  .refine(
    (body) => {
      return !(body.cloudBrowserEnabled && body.computerUseHostId);
    },
    {
      message: "Cloud browser and Computer Use cannot both be enabled",
      path: ["cloudBrowserEnabled"],
    },
  );

export type ProjectFirstInput = zOutput<typeof projectFirstInputBodySchema>;
export type ProjectFirstInputDestination = ProjectFirstInput["destination"];

export const projectChatContract = c.router({
  firstInput: {
    method: "POST",
    path: "/api/project-chat/first-input",
    headers: authHeadersSchema,
    body: projectFirstInputBodySchema,
    responses: chatEventsContract.send.responses,
    summary:
      "Create a chat and accept its first input at the chosen destination",
  },
  send: {
    method: "POST",
    path: "/api/project-chat/events",
    headers: authHeadersSchema,
    body: object({
      ...chatNormalSendBodyShape,
      userMessage: userMessageDocumentSchema,
      clientEventId: uuid().optional(),
      revokesEventId: string().min(1).optional(),
      interruptsRunId: zNever().optional(),
    })
      .strict()
      .refine((b) => {
        return !(b.cloudBrowserEnabled && b.computerUseHostId);
      })
      .refine((b) => {
        return b.userMessage.parts.every((p) => {
          return (
            p.type !== "file" ||
            (p.annotatedFileId === undefined) === (p.annotations === undefined)
          );
        });
      }, "Annotated file and annotations must be supplied together"),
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
