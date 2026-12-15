import {
  discriminatedUnion,
  literal,
  object,
  string,
  enum as zEnum,
} from "zod";

export const vncRsaServerKeyPinSchema = string().regex(/^[a-fA-F0-9]{64}$/u);
export const vncRsaAesAuthenticationMethodSchema = zEnum([
  "rsa_aes_password",
  "rsa_aes_username_password",
]);
export const vncRsaAesSecuritySchema = discriminatedUnion("type", [
  object({
    type: literal("rsa_aes_ra2"),
    serverKeySha256: vncRsaServerKeyPinSchema,
  }).strict(),
  object({
    type: literal("rsa_aes_ra2_256"),
    serverKeySha256: vncRsaServerKeyPinSchema,
  }).strict(),
  object({
    type: literal("rsa_aes_ra2ne"),
    serverKeySha256: vncRsaServerKeyPinSchema,
  }).strict(),
  object({
    type: literal("rsa_aes_ra2ne_256"),
    serverKeySha256: vncRsaServerKeyPinSchema,
  }).strict(),
]);
