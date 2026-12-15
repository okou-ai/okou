import { array, int, object, string, type infer as zInfer } from "zod";

import {
  vncKdcTransportMetadataSchema,
  vncKdcTransportSchema,
} from "./vnc-transport";

const encoder = new TextEncoder();
function validPart(value: string) {
  const length = encoder.encode(value).length;
  return (
    length >= 1 &&
    length <= 255 &&
    Array.from(value).every((character) => {
      const code = character.codePointAt(0);
      return (
        code !== undefined &&
        code > 31 &&
        !(code >= 127 && code <= 159) &&
        !(code >= 0xd800 && code <= 0xdfff)
      );
    })
  );
}

export const kerberosPrincipalSchema = object({
  realm: string().max(255).refine(validPart),
  components: array(string().max(255).refine(validPart)).min(1).max(8),
})
  .strict()
  .refine((value) => {
    return (
      [value.realm, ...value.components].reduce((total, part) => {
        return total + encoder.encode(part).length;
      }, 0) <= 1024
    );
  });
export type KerberosPrincipal = zInfer<typeof kerberosPrincipalSchema>;

export const kerberosServicePrincipalSchema = kerberosPrincipalSchema.refine(
  (value) => {
    return value.components.length === 2 && value.components[0] === "vnc";
  },
);

export const kerberosKdcTransportSchema = vncKdcTransportSchema;
export const kerberosKdcSchema = object({
  host: string().min(1).max(253),
  port: int().min(1).max(65_535),
  transport: kerberosKdcTransportSchema,
  ticketLifetimeSeconds: int().min(1).max(7200).default(1200),
  renewableLifetimeSeconds: int().min(0).max(7200).default(7200),
}).strict();
export type KerberosKdc = zInfer<typeof kerberosKdcSchema>;

export const kerberosKdcMetadataSchema = kerberosKdcSchema.extend({
  transport: vncKdcTransportMetadataSchema,
});
