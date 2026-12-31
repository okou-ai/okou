import {
  array,
  boolean,
  base64,
  email,
  discriminatedUnion,
  iso,
  int,
  json,
  record,
  strictObject,
  enum as zEnum,
  literal,
  object,
  string,
  union,
  url,
  uuid,
  type infer as zInfer,
} from "zod";

import { approvalPresentationSchema } from "../validators/chat-actions";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
import {
  connectorAccountFieldMetadataSchema,
  connectorAccountTargetSchema,
} from "./connector-accounts";
import {
  connectorReconnectReasonSchema,
  connectorResponseConnectionStatusSchema,
} from "./connector-schemas";
import {
  MCP_ELICITATION_MAX_INVOCATION_BYTES,
  elicitationRequestKeySchema,
  elicitationRequestStateSchema,
  mcpElicitationConsumedSchema,
  mcpElicitationConsumeSchema,
  mcpElicitationCreateSchema,
} from "./mcp-elicitation-schemas";

import {
  mcpElicitationPayloadSchema,
  toolGrantSchema,
} from "../validators/mcp-elicitation";
import { connectorSlugSchema } from "./connector-identity";
const c = initContract();

const serverId = string().regex(/^[a-z][a-z0-9_-]{0,63}$/u);
export const mcpConnectorSchema = object({
  server: serverId.optional(),
  // A CLI hint for routing and approvals. The Firewall checks the actual request.
  toolPermissions: object({
    allowed: array(string()),
    presets: array(string()),
  }).optional(),
  ...connectorAccountFieldMetadataSchema.shape,
  target: connectorAccountTargetSchema,
  connectionId: uuid(),
  slug: string().min(1),
  displayName: string().min(1),
  transport: literal("streamable-http"),
  endpoint: string().min(1),
  runtimeAvailable: boolean(),
  connectionStatus: connectorResponseConnectionStatusSchema,
  reconnectReason: connectorReconnectReasonSchema.nullable(),
}).refine(
  ({ target, server }) => {
    return target.kind === "custom" || server !== undefined;
  },
  { path: ["server"], message: "A built-in MCP endpoint requires a server ID" },
);
export type McpConnector = zInfer<typeof mcpConnectorSchema>;

const account = { slug: connectorSlugSchema, connectionId: uuid() };
const toolName = string().min(1).max(128);
const toolArguments = record(string(), json()).refine((args) => {
  return (
    new TextEncoder().encode(JSON.stringify(args)).byteLength <=
    MCP_ELICITATION_MAX_INVOCATION_BYTES / 2
  );
}, "Tool arguments exceed the 128 KiB confirmation input limit");
const providerForm = strictObject({
  key: elicitationRequestKeySchema,
  state: elicitationRequestStateSchema.optional(),
  payload: mcpElicitationPayloadSchema,
});
// https://developers.google.com/workspace/gmail/api/reference/mcp/tools_list/forward
// Only new attachments carry bytes. Gmail keeps the original files by messageId.
export const gmailForwardArgumentsSchema = strictObject({
  messageId: string().regex(/^\S+$/u),
  to: array(email()).optional(),
  cc: array(email()).optional(),
  bcc: array(email()).optional(),
  forwardText: string().optional(),
  htmlBody: string().optional(),
  includeSignature: boolean().optional(),
  attachments: array(
    strictObject({
      filename: string().optional(),
      mimeType: string().optional(),
      content: base64(),
      inline: boolean().optional(),
    }),
  ).optional(),
}).refine(({ to, cc, bcc }) => {
  return Boolean(to?.length || cc?.length || bcc?.length);
}, "Specify at least one recipient");

// Stored in place of provider bytes. The Runner independently computes this
// reference from the actual wire content before consuming a provider answer.
export const MCP_UPLOAD_MAX_BYTES = 4 * 1024 * 1024;
export const mcpUploadReferenceSchema = strictObject({
  sha256: string().regex(/^[a-f0-9]{64}$/u),
  byteLength: int().min(1).max(MCP_UPLOAD_MAX_BYTES),
});

export const toolRequestSchema = discriminatedUnion("action", [
  // A permission probe from an older CLI must never trigger a delivery.
  strictObject({
    ...account,
    presentation: approvalPresentationSchema.optional(),
    action: literal("forward"),
    server: serverId,
    toolName: literal("forward"),
    arguments: toolArguments.pipe(gmailForwardArgumentsSchema),
  }),
  strictObject({
    ...account,
    presentation: approvalPresentationSchema.optional(),
    action: literal("call"),
    server: serverId.optional(),
    toolName,
    arguments: toolArguments,
  }),
  strictObject({
    ...account,
    presentation: approvalPresentationSchema.optional(),
    action: literal("confirm"),
    server: serverId,
    toolName,
    arguments: toolArguments,
    prompt: providerForm,
  }),
  strictObject({
    ...account,
    action: literal("resume"),
    upload: mcpUploadReferenceSchema.optional(),
    toolName,
    requestId: uuid(),
  }),
]);
export type ToolRequest = zInfer<typeof toolRequestSchema>;
const toolForm = { requestId: uuid(), threadId: uuid() };
const toolCallbackSchema = object({ message: string(), refused: boolean() });
export const toolConfirmationPayloadSchema = mcpElicitationPayloadSchema.extend(
  {
    toolContext: string().optional(),
    grant: toolGrantSchema.optional(),
  },
);
const toolConfirmationSchema = union([
  object({
    payload: toolConfirmationPayloadSchema,
    token: uuid(),
    source: zEnum(["okou", "provider"]),
  }),
  object({
    payload: toolConfirmationPayloadSchema,
    callback: toolCallbackSchema,
  }),
]);
export type ToolConfirmation = zInfer<typeof toolConfirmationSchema>;
export const toolAnswerSchema = strictObject({
  ...toolForm,
  token: uuid(),
  grant: toolGrantSchema.optional(),
  answer: mcpElicitationConsumeSchema.shape.answer,
});
export type ToolAnswer = zInfer<typeof toolAnswerSchema>;
export const toolResultSchema = discriminatedUnion("kind", [
  object({
    kind: literal("forwarded"),
    message: object({
      id: string().min(1),
      threadId: string().min(1),
      originalMessageId: string().min(1),
      viewUrl: string().optional(),
    }),
  }),
  object({
    kind: literal("approval"),
    verifyToolOn: serverId.optional(),
    requestId: uuid(),
    actionUrl: url(),
    source: zEnum(["okou", "provider"]),
  }),
  object({
    kind: literal("ready"),
    server: serverId,
    arguments: toolArguments,
    replay: providerForm
      .extend({
        payload: toolConfirmationPayloadSchema,
        answer: mcpElicitationConsumedSchema.shape.answer,
      })
      .optional(),
  }),
  object({ kind: literal("refused") }),
]);
export type ToolResult = zInfer<typeof toolResultSchema>;
const errors = {
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
  404: apiErrorSchema,
  409: apiErrorSchema,
  500: apiErrorSchema,
} as const;
export const mcpConnectorListResponseSchema = object({
  connectors: array(mcpConnectorSchema),
});

export const mcpOAuthScopeTokenSchema = string()
  .min(1)
  .max(256)
  .regex(/^[\x21\x23-\x5b\x5d-\x7e]+$/u);

export const mcpOAuthScopeListSchema = array(mcpOAuthScopeTokenSchema)
  .min(1)
  .max(100)
  .refine((scopes) => {
    return new Set(scopes).size === scopes.length;
  }, "MCP OAuth scopes must be unique");

export const mcpConnectorOAuthReauthorizationRequestSchema = object({
  target: connectorAccountTargetSchema,
  scopes: mcpOAuthScopeListSchema,
});
export type McpConnectorOAuthReauthorizationRequest = zInfer<
  typeof mcpConnectorOAuthReauthorizationRequestSchema
>;

export const mcpConnectorOAuthReauthorizationResponseSchema =
  discriminatedUnion("kind", [
    object({
      kind: literal("oauth"),
      authorizationUrl: url(),
      expiresAt: iso.datetime(),
    }),
    object({
      kind: literal("reconnect"),
      connectionId: uuid(),
      authorizationUrl: url(),
    }),
  ]);
export type McpConnectorOAuthReauthorizationResponse = zInfer<
  typeof mcpConnectorOAuthReauthorizationResponseSchema
>;

export const mcpConnectorsContract = c.router({
  list: {
    method: "GET",
    path: "/api/mcp-connectors",
    headers: authHeadersSchema,
    responses: {
      200: mcpConnectorListResponseSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "List MCP connectors authorized for the current Agent Run",
  },
  tools: {
    method: "POST",
    path: "/api/mcp-connectors/tools",
    headers: authHeadersSchema,
    body: toolRequestSchema,
    responses: { 200: toolResultSchema, ...errors, 503: apiErrorSchema },
    summary:
      "Check MCP grants, manage confirmations and forward Gmail messages",
  },
  toolForm: {
    method: "GET",
    path: "/api/mcp-connectors/tools/form",
    headers: authHeadersSchema,
    query: strictObject(toolForm),
    responses: {
      200: toolConfirmationSchema,
      ...errors,
    },
    summary: "Read a tool confirmation or its saved Chat callback as its owner",
  },
  answerToolForm: {
    method: "POST",
    path: "/api/mcp-connectors/tools/answer",
    headers: authHeadersSchema,
    body: toolAnswerSchema,
    responses: { 200: toolCallbackSchema, ...errors },
    summary: "Answer a pending tool confirmation as its owner",
  },
  reauthorizeOAuth: {
    method: "POST",
    path: "/api/mcp-connectors/oauth2/reauthorize",
    headers: authHeadersSchema,
    body: mcpConnectorOAuthReauthorizationRequestSchema,
    responses: {
      200: mcpConnectorOAuthReauthorizationResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      500: apiErrorSchema,
      502: apiErrorSchema,
    },
    summary: "Reauthorize MCP OAuth scopes for the current Agent Run",
  },
  createElicitation: {
    method: "POST",
    path: "/api/mcp-connectors/elicitations",
    headers: authHeadersSchema,
    body: mcpElicitationCreateSchema,
    responses: {
      201: object({ requestId: uuid() }),
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Save an MCP form continuation for the current Chat",
  },
  consumeElicitation: {
    method: "POST",
    path: "/api/mcp-connectors/elicitations/consume",
    headers: authHeadersSchema,
    body: mcpElicitationConsumeSchema,
    responses: {
      200: mcpElicitationConsumedSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      409: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Consume an MCP form continuation once in the current Chat",
  },
});

export type McpConnectorsContract = typeof mcpConnectorsContract;
