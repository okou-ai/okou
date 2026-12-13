import {
  array,
  discriminatedUnion,
  iso,
  literal,
  object,
  string,
  union,
  uuid,
  enum as zEnum,
} from "zod";

import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
import { kerberosKdcMetadataSchema } from "./vnc-kerberos";
import {
  vncQemuGssapiSecuritySchema,
  vncX509NoneSecurityVariantSchema,
  vncX509VncSecurityVariantSchema,
  vncX509PlainSecurityVariantSchema,
  vncQemuX509SaslSecurityVariantSchema,
  vncAppleVncPasswordSecurityVariantSchema,
  vncAppleDhSecurityVariantSchema,
  vncAppleSrpSecurityVariantSchema,
  vncAppleRsaSrpSecurityVariantSchema,
  portSchema,
  generationSchema,
} from "../validators/vnc-connections";
import {
  vncRsaAesSecuritySchema,
  vncRsaAesAuthenticationMethodSchema,
} from "./vnc-rsa-aes";

import { vncTransportMetadataSchema } from "./vnc-transport";

const vncCredentialSecuritySchema = discriminatedUnion("type", [
  vncQemuGssapiSecuritySchema.extend({
    kdc: kerberosKdcMetadataSchema.optional(),
  }),
  ...vncRsaAesSecuritySchema.options,
  vncX509NoneSecurityVariantSchema,
  vncX509VncSecurityVariantSchema,
  vncX509PlainSecurityVariantSchema,
  vncQemuX509SaslSecurityVariantSchema,
  vncAppleVncPasswordSecurityVariantSchema,
  vncAppleDhSecurityVariantSchema,
  vncAppleSrpSecurityVariantSchema,
  vncAppleRsaSrpSecurityVariantSchema,
]);

export const vncConnectionMetadataSchema = object({
  id: uuid(),
  displayName: string(),
  host: string(),
  port: portSchema,
  credentialId: uuid(),
  credentialName: string(),
  rsaAesAuthentication: vncRsaAesAuthenticationMethodSchema.optional(),
  clientCertificateAuthentication: zEnum([
    "client_certificate",
    "client_certificate_vnc_password",
  ]).optional(),
  kerberosAuthentication: zEnum([
    "qemu_kerberos_ticket",
    "qemu_kerberos_keytab",
    "qemu_kerberos_password",
  ]).optional(),
  security: vncCredentialSecuritySchema,
  generation: generationSchema,
  createdAt: iso.datetime(),
  updatedAt: iso.datetime(),
}).strict();

const vncCredentiallessMetadataSchema = vncConnectionMetadataSchema
  .omit({ credentialId: true, credentialName: true, security: true })
  .extend({
    credential: object({ type: literal("none") }).strict(),
    security: vncX509NoneSecurityVariantSchema,
  });
export const vncConnectionResponseSchema = union([
  vncConnectionMetadataSchema.extend({
    transport: vncTransportMetadataSchema.optional(),
  }),
  vncCredentiallessMetadataSchema.extend({
    transport: vncTransportMetadataSchema.optional(),
  }),
]);

export const vncConnectionsListResponseSchema = object({
  connections: array(vncConnectionResponseSchema),
}).strict();

const c = initContract();
const errors = {
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
  404: apiErrorSchema,
  409: apiErrorSchema,
  500: apiErrorSchema,
};

export const vncConnectionsContract = c.router({
  list: {
    method: "GET",
    path: "/api/vnc/connections",
    headers: authHeadersSchema,
    responses: { 200: vncConnectionsListResponseSchema, ...errors },
    summary: "List owned VNC connections",
  },
});
