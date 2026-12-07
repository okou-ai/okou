import {
  array,
  boolean,
  discriminatedUnion,
  enum as zEnum,
  json,
  literal,
  number,
  record,
  strictObject,
  string,
  union,
  uuid,
} from "zod";
import {
  MCP_ELICITATION_MAX_MESSAGE_LENGTH,
  MCP_ELICITATION_MAX_TITLE_LENGTH,
  mcpElicitationRequestedSchema,
} from "../validators/mcp-elicitation";
import { connectorAccountTargetSchema } from "./connector-accounts";

export const MCP_ELICITATION_MAX_INVOCATION_BYTES = 256 * 1024;
const reservedRequestKeys = new Set(["__proto__", "constructor", "prototype"]);

export const elicitationRequestKeySchema = string()
  .max(128)
  .refine((key) => {
    return key.trim().length > 0 && !reservedRequestKeys.has(key);
  });
export const elicitationRequestStateSchema = string().max(64 * 1024);
const protocolEra = zEnum(["modern", "legacy"]);

const mcpElicitationBindingSchema = strictObject({
  connectionId: uuid(),
  endpoint: string().min(1),
  connectorTarget: connectorAccountTargetSchema,
  toolName: string().min(1).max(256),
  protocolEra,
});

export const mcpElicitationInvocationSchema =
  mcpElicitationBindingSchema.extend({
    arguments: record(string(), json()),
    requestKey: elicitationRequestKeySchema,
    requestState: elicitationRequestStateSchema.optional(),
    title: string().min(1).max(MCP_ELICITATION_MAX_TITLE_LENGTH).optional(),
    message: string().trim().min(1).max(MCP_ELICITATION_MAX_MESSAGE_LENGTH),
    requestedSchema: mcpElicitationRequestedSchema,
  });

export const mcpElicitationCreateSchema = strictObject({
  requestId: uuid(),
  invocation: mcpElicitationInvocationSchema,
});

export const mcpElicitationConsumeSchema = strictObject({
  requestId: uuid(),
  binding: mcpElicitationBindingSchema,
  answer: discriminatedUnion("action", [
    strictObject({
      action: literal("accept"),
      content: record(string(), json()),
    }),
    strictObject({ action: zEnum(["decline", "cancel"]) }),
  ]),
});

export const mcpElicitationConsumedSchema = strictObject({
  invocation: mcpElicitationInvocationSchema,
  answer: discriminatedUnion("action", [
    strictObject({
      action: literal("accept"),
      content: record(
        string(),
        union([string(), number(), boolean(), array(string())]),
      ),
    }),
    strictObject({ action: zEnum(["decline", "cancel"]) }),
  ]),
});
