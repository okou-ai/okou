import {
  boolean,
  number,
  object,
  string,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

import {
  isTimestampWithinSeconds,
  signJsonToken,
  verifyJsonToken,
} from "../../lib/signed-token";
import { now } from "../../lib/time";

const START_MAX_AGE_SECONDS = 15 * 60;
const START_DOMAIN_PREFIX = "slack-connector-start-v1:";
export const SLACK_CONNECTOR_OAUTH_STATE_PREFIX = "slack-connector.";

export const slackConnectorOAuthContextSchema = object({
  // Keep switch distinct so pre-switch API instances reject the signed context
  // instead of dropping the replacement intent during a rolling deployment.
  flow: zEnum(["install", "connect", "switch"]),
  orgId: string().min(1),
  userId: string().min(1),
  workspaceId: string().min(1).optional(),
  sourceWorkspaceId: string().min(1).optional(),
  accountConnection: boolean().optional(),
  slackUserId: string().min(1).optional(),
  channelId: string().optional(),
  threadTs: string().optional(),
  prompt: string().max(500).optional(),
  reinstall: boolean().optional(),
});

export type SlackConnectorOAuthContext = zInfer<
  typeof slackConnectorOAuthContextSchema
>;

const startSchema = slackConnectorOAuthContextSchema.extend({
  issuedAt: number().int(),
});

/** Only authenticated integration endpoints may mint a connector start link. */
export function buildSlackConnectorOAuthStartUrl(
  apiOrigin: string,
  context: SlackConnectorOAuthContext,
): string {
  const routeFlow = context.flow === "switch" ? "connect" : context.flow;
  const url = new URL(`/api/slack/oauth/${routeFlow}`, apiOrigin);
  url.searchParams.set(
    "connectorState",
    signJsonToken(
      { ...context, issuedAt: Math.floor(now() / 1000) },
      { domainPrefix: START_DOMAIN_PREFIX },
    ),
  );
  return url.toString();
}

export function verifySlackConnectorOAuthStart(
  state: string,
): SlackConnectorOAuthContext | null {
  const parsed = verifyJsonToken(state, startSchema, {
    domainPrefix: START_DOMAIN_PREFIX,
  });
  return parsed &&
    isTimestampWithinSeconds(parsed.issuedAt, START_MAX_AGE_SECONDS)
    ? parsed
    : null;
}
