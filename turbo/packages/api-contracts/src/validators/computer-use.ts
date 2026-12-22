import { enum as zEnum, object, string, uuid, type infer as zInfer } from "zod";

export const computerUseHostKindSchema = zEnum([
  "desktop",
  "standalone",
  "android",
]);
export type ComputerUseHostKind = zInfer<typeof computerUseHostKindSchema>;

export const computerUseSessionHostKindSchema = zEnum(["desktop", "android"]);
export type ComputerUseSessionHostKind = zInfer<
  typeof computerUseSessionHostKindSchema
>;

export const computerUseHostStatusSchema = zEnum(["online", "offline"]);

export const loopbackProofSchema = object({
  hostId: uuid(),
  nonce: uuid(),
  signature: string().regex(/^[A-Za-z0-9_-]{86}$/),
});

export const loopbackChallengeSchema = loopbackProofSchema.extend({
  challenge: uuid(),
});
