import {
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

export const desktopShellPipeModeSchema = zEnum(["forward", "remote"]);
export const desktopShellPipeWakeModeSchema = zEnum(["direct"]);

export const desktopShellContract = initContract().router({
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
export type DesktopShellPipeGrant = zInfer<typeof desktopShellPipeGrantSchema>;
