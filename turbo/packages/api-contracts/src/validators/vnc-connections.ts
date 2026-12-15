import { int, literal, object, string } from "zod";

import {
  kerberosKdcSchema,
  kerberosServicePrincipalSchema,
} from "../contracts/vnc-kerberos";
import {
  VNC_HOST_MAX_LENGTH,
  vncTrustSchema,
} from "../contracts/vnc-transport";

const hostSchema = string().min(1).max(VNC_HOST_MAX_LENGTH);
export const portSchema = int().min(1).max(65_535);
export const generationSchema = int().positive().max(2_147_483_647);

export const vncX509NoneSecurityVariantSchema = object({
  type: literal("x509_none"),
  trust: vncTrustSchema,
  serverName: hostSchema.optional(),
}).strict();
export const vncX509VncSecurityVariantSchema = object({
  type: literal("x509_vnc"),
  trust: vncTrustSchema,
  serverName: hostSchema.optional(),
}).strict();
export const vncX509PlainSecurityVariantSchema = object({
  type: literal("x509_plain"),
  trust: vncTrustSchema,
  serverName: hostSchema.optional(),
}).strict();
export const vncQemuX509SaslSecurityVariantSchema = object({
  type: literal("qemu_x509_sasl"),
  trust: vncTrustSchema,
  serverName: hostSchema.optional(),
}).strict();
export const vncQemuGssapiSecuritySchema = object({
  type: literal("qemu_x509_gssapi"),
  trust: vncTrustSchema,
  serverName: hostSchema.optional(),
  service: kerberosServicePrincipalSchema,
  kdc: kerberosKdcSchema.optional(),
}).strict();
export const vncAppleVncPasswordSecurityVariantSchema = object({
  type: literal("apple_vnc_password"),
}).strict();
export const vncAppleDhSecurityVariantSchema = object({
  type: literal("apple_dh"),
}).strict();
export const vncAppleSrpSecurityVariantSchema = object({
  type: literal("apple_srp"),
}).strict();
export const vncAppleRsaSrpSecurityVariantSchema = object({
  type: literal("apple_rsa_srp"),
}).strict();
