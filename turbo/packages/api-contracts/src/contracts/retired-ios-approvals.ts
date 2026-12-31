import { object, strictObject, string, url, uuid } from "zod";
import { computerAccessDurationSchema } from "../validators/computer-access";
import {
  connectorAccountSelectionSchema,
  connectorAccountTargetSchema,
} from "../validators/connector-accounts";
import { toolGrantSchema } from "../validators/mcp-elicitation";
import { userPermissionGrantExpiresInSchema } from "../validators/user-permission-grants";
import { apiErrorSchema } from "./api-error";
import { authHeadersSchema } from "./base";
import { mcpElicitationConsumedSchema } from "./mcp-elicitation-schemas";
import type { AppRoute } from "./trpc-contract";

// Installed iOS clients still send these requests. Keep the wire identities and
// inputs together until both production and the submission allow their removal.
// There are no success responses or SDK operations for these endpoints.
const denied = {
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
};
const missing = { ...denied, 404: apiErrorSchema };
const token = object({ requestToken: string().min(1) });
const host = object({ id: uuid() });
const thread = object({ threadId: uuid() });
const form = strictObject({ requestId: uuid(), threadId: uuid() });

function read(id: string, path: string, pathParams: AppRoute["pathParams"]) {
  return {
    id,
    route: {
      method: "GET" as const,
      path,
      pathParams,
      headers: authHeadersSchema,
      responses: {
        401: apiErrorSchema,
        403: apiErrorSchema,
        404: apiErrorSchema,
      },
    },
  };
}

function post(
  id: string,
  path: string,
  body: NonNullable<AppRoute["body"]>,
  pathParams?: AppRoute["pathParams"],
) {
  return {
    id,
    route: {
      method: "POST" as const,
      path,
      headers: authHeadersSchema,
      pathParams,
      body,
      responses: missing,
    },
  };
}

const empty = strictObject({});
export const retiredIosApprovals = [
  read(
    "ios.browserAuthorizationRequestsContract.get",
    "/api/browser/authorization-requests/:requestToken",
    token,
  ),
  post(
    "ios.browserAuthorizationRequestsContract.apply",
    "/api/browser/authorization-requests/:requestToken/apply",
    object({}),
    token,
  ),
  read(
    "ios.computerUseAuthorizationRequestsContract.get",
    "/api/computer-use/authorization-requests/:requestToken",
    token,
  ),
  post(
    "ios.computerUseAuthorizationRequestsContract.apply",
    "/api/computer-use/authorization-requests/:requestToken/apply",
    object({ computerUseHostId: uuid() }),
    token,
  ),
  read(
    "ios.desktopShellAuthorizationContract.get",
    "/api/computer-use/shell/authorizations/:id",
    host,
  ),
  post(
    "ios.desktopShellAuthorizationContract.approve",
    "/api/computer-use/shell/authorizations/:id/approve",
    empty,
    host,
  ),
  post(
    "ios.desktopShellAuthorizationContract.deny",
    "/api/computer-use/shell/authorizations/:id/deny",
    empty,
    host,
  ),
  post(
    "ios.desktopShellAuthorizationContract.revoke",
    "/api/computer-use/shell/authorizations/:id/revoke",
    empty,
    host,
  ),
  read("ios.sshAuthorizationContract.get", "/api/ssh/authorizations/:id", host),
  post(
    "ios.sshAuthorizationContract.approve",
    "/api/ssh/authorizations/:id/approve",
    empty,
    host,
  ),
  post(
    "ios.sshAuthorizationContract.revoke",
    "/api/ssh/authorizations/:id/revoke",
    empty,
    host,
  ),
  read("ios.vncAuthorizationContract.get", "/api/vnc/authorizations/:id", host),
  post(
    "ios.vncAuthorizationContract.approve",
    "/api/vnc/authorizations/:id/approve",
    empty,
    host,
  ),
  post(
    "ios.vncAuthorizationContract.revoke",
    "/api/vnc/authorizations/:id/revoke",
    empty,
    host,
  ),
  post(
    "ios.chatConnectorAccessContract.approveAccount",
    "/api/connector-account-access/:connectionId/approve",
    strictObject({
      target: connectorAccountTargetSchema,
      expiresIn: userPermissionGrantExpiresInSchema.optional(),
    }),
    object({ connectionId: uuid() }),
  ),
  post(
    "ios.runConnectorAccountsContract.approve",
    "/api/chat-threads/:threadId/connector-account-approval",
    connectorAccountSelectionSchema,
    thread,
  ),
  post(
    "ios.runConnectorAccountsContract.approveMember",
    "/api/chat-threads/:threadId/member-connector-account-approval",
    connectorAccountSelectionSchema,
    thread,
  ),
  post(
    "ios.remoteDevicesContract.approveConnection",
    "/api/chat-threads/:threadId/remote-connection-approval",
    object({ deviceId: uuid() }),
    thread,
  ),
  post(
    "ios.remoteDevicesContract.approveBatch",
    "/api/remote-devices/batch-approval",
    strictObject({
      actionId: uuid(),
      threadId: uuid(),
      items: string().min(1).max(8192),
      callbackPrompt: string().trim().min(1).max(400),
      expiresIn: computerAccessDurationSchema,
    }),
  ),
  {
    id: "ios.mcpConnectorsContract.toolForm",
    route: {
      method: "GET" as const,
      path: "/api/mcp-connectors/tools/form",
      headers: authHeadersSchema,
      query: form,
      responses: missing,
    },
  },
  post(
    "ios.mcpConnectorsContract.answerToolForm",
    "/api/mcp-connectors/tools/answer",
    form.extend({
      token: uuid(),
      grant: toolGrantSchema.optional(),
      answer: mcpElicitationConsumedSchema.shape.answer,
    }),
  ),
];

// Build 325 treats 403 as unavailable on these two polls.
export const retiredIosWalletPolls = [
  {
    id: "ios.walletUserContract.connectStatus",
    route: {
      method: "POST" as const,
      path: "/api/wallet/connect/status",
      headers: authHeadersSchema,
      body: object({ state: string().min(43).max(128) }),
      responses: denied,
    },
  },
  {
    id: "ios.walletUserContract.spendStatus",
    route: {
      method: "POST" as const,
      path: "/api/wallet/spend/status",
      headers: authHeadersSchema,
      body: object({ threadId: uuid(), approvalUrl: url().max(8192) }),
      responses: denied,
    },
  },
];
