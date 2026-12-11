import {
  boolean,
  literal,
  number,
  object,
  string,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
import { desktopShellPayloadSchema } from "./desktop-shell-schemas";
import {
  computerUseCommandCreateResponseSchema,
  desktopShellKindSchema,
} from "./computer-use";

export {
  desktopShellSessionSchema,
  desktopShellResultSchema,
} from "./desktop-shell-schemas";

export const desktopShellRequestSchema = object({
  hostId: uuid().optional(),
  kind: desktopShellKindSchema,
  ...desktopShellPayloadSchema.omit({ shellPermissionId: true }).shape,
  waitMs: desktopShellPayloadSchema.shape.waitMs.default(10_000),
  realtime: boolean().optional(),
})
  .superRefine((body, ctx) => {
    const invalid = (message: string) => {
      return ctx.addIssue({ code: "custom", message });
    };
    if (
      [body.command, body.input, body.key].filter((value) => {
        return value !== undefined;
      }).length > 1
    )
      invalid("Command, input and key are mutually exclusive");
    if (body.sessionId && body.newSession)
      invalid("Session and newSession are mutually exclusive");
    if (body.cwd && (body.sessionId || body.command === undefined))
      invalid("cwd is valid only when creating a session with a command");
    if (body.newSession && body.command === undefined)
      invalid("newSession requires a command");
  })
  .superRefine((body, ctx) => {
    const invalid = (message: string) => {
      ctx.addIssue({ code: "custom", message });
    };
    if (body.kind === "shell.status" && !body.sessionId)
      invalid("status requires sessionId");
    if (
      body.kind === "shell.close" &&
      Boolean(body.sessionId) === Boolean(body.all)
    )
      invalid("Choose sessionId or all for close");
    if (
      body.kind !== "shell.cmd" &&
      (body.command !== undefined ||
        body.input !== undefined ||
        body.key !== undefined ||
        body.newSession ||
        body.cwd ||
        body.cursor !== undefined)
    )
      invalid("Input and creation options require shell.cmd");
    if (body.kind !== "shell.close" && body.all)
      invalid("all requires shell.close");
  });

export const desktopShellPipeModeSchema = zEnum(["forward", "remote"]);
export const desktopShellPipeWakeModeSchema = zEnum(["direct", "legacy"]);

export const desktopShellContract = initContract().router({
  create: {
    method: "POST",
    path: "/api/computer-use/shell/commands",
    headers: authHeadersSchema,
    body: desktopShellRequestSchema,
    responses: {
      200: computerUseCommandCreateResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
    },
    summary:
      "Interact with computer-scoped native Shell sessions through the existing command pipeline",
  },
  createPipe: {
    method: "POST",
    path: "/api/computer-use/shell/pipes",
    headers: authHeadersSchema,
    body: object({
      hostId: uuid().optional(),
      port: number().int().min(1).max(65_535),
      mode: desktopShellPipeModeSchema.optional(),
    }),
    responses: {
      200: object({
        pipeId: string().regex(/^[A-Za-z0-9_-]{43}$/),
        sub: string().regex(/^[A-Za-z0-9_-]{1,128}:[A-Za-z0-9_-]{1,128}$/),
        port: number().int().min(1).max(65_535),
        exp: number().int().positive(),
        clientSig: string().regex(/^[A-Za-z0-9_-]{43}$/),
        hostSig: string().regex(/^[A-Za-z0-9_-]{43}$/),
        wakeMode: desktopShellPipeWakeModeSchema.optional(),
        relayUrl: string().min(1).optional(),
        threadId: string().optional(),
        threadTitle: string().optional(),
      }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
    },
    summary:
      "Mint a role- and port-bound signed pipe grant for connecting a Run sandbox and Desktop host to the pipe relay",
  },
  wakePipe: {
    method: "POST",
    path: "/api/computer-use/shell/pipes/wake",
    headers: authHeadersSchema,
    body: object({
      hostId: uuid().optional(),
      pipeId: string().regex(/^[A-Za-z0-9_-]{43}$/),
      port: number().int().min(1).max(65_535),
      exp: number().int().positive(),
      clientSig: string().regex(/^[A-Za-z0-9_-]{43}$/),
      mode: desktopShellPipeModeSchema,
    }),
    responses: {
      200: object({
        ok: literal(true),
      }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
    },
    summary:
      "Idempotently re-publish a direct pipe wake signal to an online host for an existing signed pipe grant",
  },
});

export const desktopShellPipeGrantSchema =
  desktopShellContract.createPipe.responses[200];

export type DesktopShellPipeMode = zInfer<typeof desktopShellPipeModeSchema>;
export type DesktopShellPipeWakeMode = zInfer<
  typeof desktopShellPipeWakeModeSchema
>;
export type DesktopShellRequest = zInfer<typeof desktopShellRequestSchema>;
export type DesktopShellPipeGrant = zInfer<typeof desktopShellPipeGrantSchema>;
