import { enum as zEnum, object, string, uuid } from "zod";

export const computerUseHostStatusSchema = zEnum(["online", "offline"]);

export const loopbackProofSchema = object({
  hostId: uuid(),
  nonce: uuid(),
  signature: string().regex(/^[A-Za-z0-9_-]{86}$/),
});

export const loopbackChallengeSchema = loopbackProofSchema.extend({
  challenge: uuid(),
});
