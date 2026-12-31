/**
 * Slack Connect API Handlers
 *
 * Mock handlers for /api/integrations/slack/connect endpoint.
 * Default behavior: user is not yet connected.
 */

import { slackConnectContract } from "@okouai/api-contracts/contracts/slack-connect";
import { mockApi } from "../msw-contract.ts";

export const apiIntegrationsSlackConnectHandlers = [
  // GET /api/integrations/slack/connect/link-status — inspect a Slack link
  mockApi(slackConnectContract.getLinkStatus, ({ respond }) => {
    return respond(200, {
      isConnected: false,
      isAdmin: false,
      linkStatus: {
        kind: "connect",
      },
    });
  }),

  // POST /api/integrations/slack/connect — start user OAuth
  mockApi(slackConnectContract.connect, ({ respond }) => {
    return respond(202, {
      authorizationUrl:
        "https://api.okou.ai/api/slack/oauth/connect?connectorState=mock-entry",
    });
  }),

  // POST /api/integrations/slack/connect/switch — replace the Slack account
  mockApi(slackConnectContract.switchAccount, ({ respond }) => {
    return respond(202, {
      authorizationUrl:
        "https://api.okou.ai/api/slack/oauth/connect?connectorState=mock-switch",
    });
  }),
];
