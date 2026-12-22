import { rootSignal$ } from "../context/root";
import { INTEGRATION_SETTINGS_PATHS } from "@okouai/core/integration-routes";
import { BRAND_PRESENTATION } from "@okouai/core/brand-presentation";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { slackOrgConnections } from "@okouai/db/schema/slack-org-connection";
import { slackOrgInstallations } from "@okouai/db/schema/slack-org-installation";
import { userCache } from "@okouai/db/schema/user-cache";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { env, optionalEnv } from "../../lib/env";
import { logger } from "../../lib/log";
import {
  OFFICIAL_SLACK_APP_NAME,
  officialSlackBotMention,
} from "../../lib/slack-official-app";
import {
  getSlackSignatureHeaders,
  verifySlackSignature,
} from "../../lib/slack-request-verification";
import {
  buildAppHomeView,
  buildNotConnectedErrorMessage,
  buildHelpMessage,
  buildLoginMessage,
  buildLoginPromptMessage,
  buildSuccessMessage,
  buildWelcomeMessage,
} from "../../lib/slack-webhook-blocks";
import type { SlackFile } from "../../lib/slack-webhook-context";
import { nowDate } from "../../lib/time";
import { request$ } from "../context/hono";
import { waitUntil } from "../context/wait-until";
import { db$, writeDb$, type Db } from "../external/db";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import { getMemberRoleAndUpdateCache$ } from "./auth.service";
import { removeSlackWorkspaceInstallation$ } from "./slack-workspace-identity.service";
import type { SlackAnyBlock } from "../external/slack-block-kit";
import {
  createSlackClient,
  replaceSlackEphemeral,
  type SlackClient,
} from "../external/slack-message-client";
import { onRejection, safeJsonParse, settle, tapError } from "../utils";
import { deliverChannelSharingInvitations$ } from "./artifact-channel-grants.service";
import {
  promptSlackArtifactChannelSharing$,
  slackArtifactShareInteraction,
  applySlackArtifactChannelSharing$,
  refreshSlackArtifactChannelPreview$,
  type SlackArtifactShareInteraction,
} from "./slack-artifact-channel-sharing.service";
import { processCanonicalSlackIngress$ } from "./canonical-slack-ingress-processor.service";
import { decryptPersistentSecretValue } from "./crypto.utils";
import { resolveDefaultModelFirstPin$ } from "./model-selection.service";
import { handleSlackModelRecovery$ } from "./slack-model-recovery.service";
import {
  admitCanonicalSlackChatEvent$,
  ensureCanonicalSlackChatThreadRoute$,
  findSlackChatThreadRoute$,
  slackSessionThreadTs,
} from "./slack-chat-ingress.service";
import { publishOrgAdminSignal$ } from "./integration-oauth-callback";
import {
  slackLinkSharedEventSchema,
  unfurlSlackArtifactLinks$,
  type SlackLinkSharedEvent,
} from "./slack-link-unfurl.service";
import {
  slackSessionStoppedEventSchema,
  stopSlackSession$,
  type SlackSessionStoppedEvent,
} from "./slack-session-stop.service";
const L = logger("SlackWebhooks");

type SlackInstallation = typeof slackOrgInstallations.$inferSelect;
type SlackConnection = typeof slackOrgConnections.$inferSelect;

interface SlackCommandPayload {
  readonly team_id: string;
  readonly channel_id: string;
  readonly user_id: string;
  readonly text: string;
  readonly trigger_id: string;
}

interface SlackEventCallback {
  readonly type: "event_callback";
  readonly team_id: string;
  readonly event_id?: string;
  readonly event:
    | SlackAppMentionEvent
    | SlackDirectMessageEvent
    | SlackChannelMessageEvent
    | SlackAppHomeOpenedEvent
    | SlackSessionStoppedEvent
    | SlackLinkSharedEvent
    | SlackAppUninstalledEvent
    | SlackTokensRevokedEvent;
}

interface SlackUrlVerificationEvent {
  readonly type: "url_verification";
  readonly challenge: string;
}

interface SlackAppMentionEvent {
  readonly type: "app_mention";
  readonly user: string;
  readonly text: string;
  readonly ts: string;
  readonly channel: string;
  readonly channel_type?: string;
  readonly thread_ts?: string;
  readonly files?: readonly SlackFile[];
}

interface SlackMessageEventBase {
  readonly type: "message";
  readonly user: string;
  readonly text: string;
  readonly ts: string;
  readonly channel: string;
  readonly thread_ts?: string;
  readonly subtype?: string;
  readonly bot_id?: string;
  readonly files?: readonly SlackFile[];
}

interface SlackDirectMessageEvent extends SlackMessageEventBase {
  readonly channel_type: "im";
}

interface SlackChannelMessageEvent extends SlackMessageEventBase {
  readonly channel_type?: "channel" | "group" | "mpim";
}

interface SlackAppHomeOpenedEvent {
  readonly type: "app_home_opened";
  readonly user: string;
  readonly tab: "home" | "messages";
  readonly channel: string;
}

interface SlackAppUninstalledEvent {
  readonly type: "app_uninstalled";
}

interface SlackTokensRevokedEvent {
  readonly type: "tokens_revoked";
  readonly tokens: {
    readonly bot?: readonly string[];
  };
}

type SlackEvent = SlackUrlVerificationEvent | SlackEventCallback;

interface SlackInteractivePayload {
  readonly type: "view_submission" | "block_actions" | "shortcut";
  readonly user: {
    readonly id: string;
    readonly username: string;
    readonly team_id: string;
  };
  readonly team: {
    readonly id: string;
    readonly domain: string;
  };
  readonly trigger_id?: string;
  readonly actions?: readonly {
    readonly action_id: string;
    readonly block_id: string;
  }[];
}

type SlackChannelType = "channel" | "dm" | "group_dm";

type SlackAgentRouteAdmission =
  | {
      readonly kind: "canonical";
      readonly routeId: string;
    }
  | {
      readonly kind: "ignored";
    };

interface SlackAgentRouteArgs {
  readonly workspaceId: string;
  readonly channelId: string;
  readonly channelType: SlackChannelType;
  readonly slackUserId: string;
  readonly messageTs: string;
  readonly threadTs?: string;
  readonly isRetry: boolean;
}

interface SlackConnectionNotice {
  readonly installation: SlackInstallation;
  readonly workspaceId: string;
  readonly channelId: string;
  readonly channelType: SlackChannelType;
  readonly slackUserId: string;
  readonly messageTs: string;
  readonly threadTs?: string;
}

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

function emptyResponse(): Response {
  return new Response("", { status: 200 });
}

function okResponse(): Response {
  return new Response("OK", { status: 200 });
}

function ephemeral(blocks: unknown[]): Response {
  return jsonResponse({ response_type: "ephemeral", blocks });
}

function parseCommandPayload(body: string): SlackCommandPayload | null {
  const params = new URLSearchParams(body);
  const teamId = params.get("team_id");
  const channelId = params.get("channel_id");
  const userId = params.get("user_id");
  const triggerId = params.get("trigger_id");
  if (!teamId || !channelId || !userId || !triggerId) {
    return null;
  }
  return {
    team_id: teamId,
    channel_id: channelId,
    user_id: userId,
    text: params.get("text") ?? "",
    trigger_id: triggerId,
  };
}

async function verifiedSlackBody(
  request: Request,
): Promise<
  | { readonly ok: true; readonly body: string }
  | { readonly ok: false; readonly response: Response }
> {
  const signingSecret = optionalEnv("SLACK_SIGNING_SECRET");
  if (!signingSecret) {
    return {
      ok: false,
      response: jsonResponse(
        { error: "Slack integration is not configured" },
        503,
      ),
    };
  }

  const body = await request.text();
  const headers = getSlackSignatureHeaders(request.headers);
  if (!headers) {
    return {
      ok: false,
      response: jsonResponse({ error: "Missing Slack signature headers" }, 401),
    };
  }

  const valid = verifySlackSignature({
    signingSecret,
    signature: headers.signature,
    timestamp: headers.timestamp,
    body,
  });
  if (!valid) {
    return {
      ok: false,
      response: jsonResponse({ error: "Invalid signature" }, 401),
    };
  }

  return { ok: true, body };
}

function buildOrgConnectUrl(
  workspaceId: string,
  slackUserId: string,
  channelId: string,
  threadTs: string | undefined,
): string {
  const params = new URLSearchParams({ w: workspaceId, u: slackUserId });
  if (channelId) {
    params.set("c", channelId);
  }
  if (threadTs) {
    params.set("t", threadTs);
  }
  return `${env("APP_URL")}${INTEGRATION_SETTINGS_PATHS.slack}?${params.toString()}`;
}

function buildNotInstalledMessage(detail?: string): unknown[] {
  const { assistantName } = BRAND_PRESENTATION;
  return [
    {
      type: "section",
      text: {
        type: "mrkdwn",
        text:
          detail ??
          `The ${assistantName} Slack app hasn't been set up for this workspace yet.`,
      },
    },
    {
      type: "actions",
      elements: [
        {
          type: "button",
          text: { type: "plain_text", text: "Set up on Platform" },
          url: `${env("APP_URL")}/works`,
          action_id: "open_platform_setup",
        },
      ],
    },
  ];
}

async function findSlackInstallation(
  db: ReturnType<typeof db$.read>,
  workspaceId: string,
): Promise<SlackInstallation | undefined> {
  const [installation] = await db
    .select()
    .from(slackOrgInstallations)
    .where(eq(slackOrgInstallations.slackWorkspaceId, workspaceId))
    .limit(1);
  return installation;
}

async function findSlackConnection(
  db: ReturnType<typeof db$.read>,
  slackUserId: string,
  workspaceId: string,
): Promise<SlackConnection | undefined> {
  const [connection] = await db
    .select()
    .from(slackOrgConnections)
    .where(
      and(
        eq(slackOrgConnections.slackUserId, slackUserId),
        eq(slackOrgConnections.slackWorkspaceId, workspaceId),
      ),
    )
    .limit(1);
  return connection;
}

async function deleteSlackConnection(
  db: Db,
  connectionId: string,
): Promise<void> {
  await db
    .delete(slackOrgConnections)
    .where(eq(slackOrgConnections.id, connectionId));
}

const decryptSlackBotToken$ = command(
  async (
    { set },
    args: {
      readonly installation: SlackInstallation;
      readonly userId?: string;
    },
  ): Promise<string> => {
    const context: FeatureSwitchContext = !args.installation.orgId
      ? {}
      : args.userId
        ? await set(
            loadUserFeatureSwitchContext$,
            args.installation.orgId,
            args.userId,
          )
        : { orgId: args.installation.orgId };
    return await decryptPersistentSecretValue(
      args.installation.encryptedBotToken,
      context,
    );
  },
);

const postSlackConnectionNotice$ = command(
  async ({ set }, args: SlackConnectionNotice): Promise<void> => {
    const botToken = await set(decryptSlackBotToken$, {
      installation: args.installation,
    });
    const client = createSlackClient(botToken);
    const threadTs = args.threadTs ?? args.messageTs;
    const connectUrl = buildOrgConnectUrl(
      args.workspaceId,
      args.slackUserId,
      args.channelId,
      args.channelType === "dm" ? threadTs : undefined,
    );
    await postSlackUserNotice({
      client,
      channelId: args.channelId,
      channelType: args.channelType,
      slackUserId: args.slackUserId,
      threadTs,
      blocks: buildLoginPromptMessage(connectUrl),
    });
  },
);

const resolveConnectedSlackAgentRouteAdmission$ = command(
  async (
    { get, set },
    args: SlackAgentRouteArgs & {
      readonly installation: SlackInstallation;
      readonly connection: SlackConnection;
      readonly orgId: string;
    },
    signal: AbortSignal,
  ): Promise<SlackAgentRouteAdmission> => {
    const sessionThreadTs = slackSessionThreadTs({
      channelType: args.channelType,
      messageTs: args.messageTs,
      ...(args.threadTs ? { threadTs: args.threadTs } : {}),
    });
    const routeKey = {
      connectionId: args.connection.id,
      channelId: args.channelId,
      threadTs: sessionThreadTs,
      userId: args.connection.userId,
    };
    const existingRoute = await set(
      findSlackChatThreadRoute$,
      routeKey,
      signal,
    );
    signal.throwIfAborted();
    if (existingRoute) {
      // A pinned thread can retain its organization after the account changes.
      if (args.connection.orgId) {
        const [thread] = await get(db$)
          .select({ orgId: chatThreads.orgId })
          .from(chatThreads)
          .where(
            and(
              eq(chatThreads.id, existingRoute.chatThreadId),
              eq(chatThreads.userId, args.connection.userId),
            ),
          )
          .limit(1);
        signal.throwIfAborted();
        if (!thread) {
          return { kind: "ignored" };
        }
        const membership = await set(
          getMemberRoleAndUpdateCache$,
          thread.orgId,
          args.connection.userId,
          signal,
        );
        if (membership.kind !== "member") {
          return { kind: "ignored" };
        }
      }
      return { kind: "canonical", routeId: existingRoute.id };
    }

    const membership = await set(
      getMemberRoleAndUpdateCache$,
      args.orgId,
      args.connection.userId,
      signal,
    );
    if (membership.kind !== "member") {
      return { kind: "ignored" };
    }

    const route = await set(
      ensureCanonicalSlackChatThreadRoute$,
      {
        initialModel: await set(
          resolveDefaultModelFirstPin$,
          {
            orgId: args.orgId,
            userId: args.connection.userId,
            orgPlanCapabilities: undefined,
          },
          signal,
        ),
        ...routeKey,
        orgId: args.orgId,
        currentTime: nowDate(),
      },
      signal,
    );
    signal.throwIfAborted();
    return { kind: "canonical", routeId: route.id };
  },
);

const resolveSlackAccountRoute$ = command(
  async (
    { get, set },
    args: {
      readonly installation: SlackInstallation;
      readonly slackUserId: string;
    },
    signal: AbortSignal,
  ) => {
    const candidates = await get(db$)
      .select({
        connection: slackOrgConnections,
        installationOrgId: slackOrgInstallations.orgId,
      })
      .from(slackOrgConnections)
      .leftJoin(
        slackOrgInstallations,
        eq(
          slackOrgInstallations.slackWorkspaceId,
          slackOrgConnections.slackWorkspaceId,
        ),
      )
      .where(eq(slackOrgConnections.slackUserId, args.slackUserId));
    signal.throwIfAborted();
    const eligible = candidates.filter((candidate) => {
      return Boolean(candidate.connection.orgId ?? candidate.installationOrgId);
    });
    if (eligible.length === 0) {
      return { kind: "legacy" } as const;
    }
    const token = await decryptPersistentSecretValue(
      args.installation.encryptedBotToken,
      args.installation.orgId ? { orgId: args.installation.orgId } : {},
    );
    signal.throwIfAborted();
    const identity = await createSlackClient(token).fetchUserIdentity(
      args.slackUserId,
    );
    signal.throwIfAborted();
    if (!identity || identity.deleted || identity.isBot) {
      return { kind: "ignored" } as const;
    }
    for (const candidate of eligible) {
      const candidateOrgId =
        candidate.connection.orgId ?? candidate.installationOrgId!;
      if (identity.teamId !== candidate.connection.slackWorkspaceId) {
        // Slack user IDs must match the sender's verified workspace.
        continue;
      }
      const membership = await set(
        getMemberRoleAndUpdateCache$,
        candidateOrgId,
        candidate.connection.userId,
        signal,
      );
      if (membership.kind !== "member") {
        return { kind: "ignored" } as const;
      }
      return {
        kind: "account",
        connection: candidate.connection,
        orgId: candidateOrgId,
      } as const;
    }
    return { kind: "legacy" } as const;
  },
);

const resolveSlackAgentRouteAdmission$ = command(
  async (
    { get, set },
    args: SlackAgentRouteArgs,
    signal: AbortSignal,
  ): Promise<SlackAgentRouteAdmission> => {
    const db = get(db$);
    const installation = await findSlackInstallation(db, args.workspaceId);
    signal.throwIfAborted();
    let orgId = installation?.orgId;
    if (!installation) {
      return { kind: "ignored" };
    }
    let connection = await findSlackConnection(
      db,
      args.slackUserId,
      args.workspaceId,
    );
    signal.throwIfAborted();
    const accountRoute = await set(
      resolveSlackAccountRoute$,
      { installation, slackUserId: args.slackUserId },
      signal,
    );
    if (accountRoute.kind === "ignored") {
      return { kind: "ignored" };
    }
    if (accountRoute.kind === "account") {
      connection = accountRoute.connection;
      orgId = accountRoute.orgId;
    }
    if (!orgId || (connection?.orgId && connection.orgId !== orgId)) {
      return { kind: "ignored" };
    }
    if (!connection) {
      if (!args.isRetry) {
        waitUntil(
          "post_slack_connection_notice",
          tapError(
            set(postSlackConnectionNotice$, {
              installation,
              workspaceId: args.workspaceId,
              channelId: args.channelId,
              channelType: args.channelType,
              slackUserId: args.slackUserId,
              messageTs: args.messageTs,
              ...(args.threadTs ? { threadTs: args.threadTs } : {}),
            }),
            (error) => {
              L.error("Failed to post Slack admission notice", { error });
            },
          ),
        );
      }
      return { kind: "ignored" };
    }
    return await set(
      resolveConnectedSlackAgentRouteAdmission$,
      { ...args, installation, connection, orgId },
      signal,
    );
  },
);

const cleanupWorkspaceInstallation$ = command(
  async ({ set }, workspaceId: string, signal: AbortSignal): Promise<void> => {
    const db = set(writeDb$);
    const installation = await findSlackInstallation(db, workspaceId);
    signal.throwIfAborted();
    if (!installation) {
      return;
    }
    await set(removeSlackWorkspaceInstallation$, workspaceId, signal);
    if (installation.orgId) {
      await set(
        publishOrgAdminSignal$,
        { orgId: installation.orgId, topic: "slack:changed" },
        signal,
      );
    }
  },
);

const refreshOrgAppHome$ = command(
  async (
    { get, set },
    installation: SlackInstallation,
    slackUserId: string,
  ): Promise<void> => {
    const db = get(db$);
    const workspaceId = installation.slackWorkspaceId;
    const connection = await findSlackConnection(db, slackUserId, workspaceId);
    const botToken = await set(decryptSlackBotToken$, {
      installation,
      userId: connection?.userId,
    });
    const client = createSlackClient(botToken);
    if (!connection) {
      await client.publishAppHome(
        slackUserId,
        buildAppHomeView({
          botUserId: installation.botUserId,
          isLinked: false,
          loginUrl: buildOrgConnectUrl(workspaceId, slackUserId, "", undefined),
        }),
      );
      return;
    }

    const [metadata] = await db
      .select({ email: userCache.email })
      .from(userCache)
      .where(eq(userCache.userId, connection.userId))
      .limit(1);

    await client.publishAppHome(
      slackUserId,
      buildAppHomeView({
        botUserId: installation.botUserId,
        isLinked: true,
        userId: connection.userId,
        userEmail: metadata?.email ?? undefined,
      }),
    );
  },
);

function slackCommandLoginResponse(payload: SlackCommandPayload): Response {
  return ephemeral(
    buildLoginMessage(
      buildOrgConnectUrl(
        payload.team_id,
        payload.user_id,
        payload.channel_id,
        undefined,
      ),
    ),
  );
}

export const handleSlackCommands$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<Response> => {
    const request = get(request$);
    const verified = await verifiedSlackBody(request.raw);
    signal.throwIfAborted();
    if (!verified.ok) {
      return verified.response;
    }

    const payload = parseCommandPayload(verified.body);
    if (!payload) {
      return jsonResponse(
        { error: "Missing required Slack command fields" },
        400,
      );
    }
    const db = set(writeDb$);
    const args = payload.text.trim().split(/\s+/);
    const subCommand = args[0]?.toLowerCase() ?? "";
    const installation = await findSlackInstallation(db, payload.team_id);
    signal.throwIfAborted();
    const connection = installation
      ? await findSlackConnection(db, payload.user_id, payload.team_id)
      : undefined;
    signal.throwIfAborted();
    if (subCommand === "help" || subCommand === "") {
      return ephemeral(
        buildHelpMessage({ botUserId: installation?.botUserId }),
      );
    }

    if (subCommand === "connect") {
      if (!installation) {
        return ephemeral(
          buildNotInstalledMessage(
            `The ${OFFICIAL_SLACK_APP_NAME} Slack app hasn't been set up for this workspace yet. An org admin can complete the setup from the platform.`,
          ),
        );
      }
      if (connection) {
        const { assistantName } = BRAND_PRESENTATION;
        return ephemeral(
          buildSuccessMessage(
            `You are already connected to ${assistantName}.\nMention ${officialSlackBotMention(installation.botUserId)} in any channel or send a DM to chat with ${assistantName}.`,
          ),
        );
      }
      return slackCommandLoginResponse(payload);
    }

    if (!installation) {
      return ephemeral(buildNotInstalledMessage());
    }

    if (subCommand === "disconnect") {
      if (!connection) {
        return ephemeral(buildNotConnectedErrorMessage());
      }
      await deleteSlackConnection(db, connection.id);
      signal.throwIfAborted();
      waitUntil(
        "refresh_slack_home",
        tapError(
          set(refreshOrgAppHome$, installation, payload.user_id),
          (error) => {
            L.warn("Failed to refresh App Home after disconnect", { error });
          },
        ),
      );
      return ephemeral(
        buildSuccessMessage(
          "You have been disconnected and your agent access has been revoked.",
        ),
      );
    }

    if (!connection) {
      return slackCommandLoginResponse(payload);
    }

    return ephemeral(buildHelpMessage({ botUserId: installation.botUserId }));
  },
);

async function postSlackUserNotice(args: {
  readonly client: SlackClient;
  readonly channelId: string;
  readonly channelType: SlackChannelType;
  readonly slackUserId: string;
  readonly threadTs: string;
  readonly blocks?: SlackAnyBlock[];
}): Promise<void> {
  const text = "Please connect your account first";
  if (args.channelType === "dm") {
    await args.client.postMessage(args.channelId, text, {
      threadTs: args.threadTs,
      blocks: args.blocks,
    });
    return;
  }

  const result = await args.client.postEphemeral({
    channel: args.channelId,
    user: args.slackUserId,
    text,
    blocks: args.blocks,
  });
  if (result.kind === "slack_error") {
    L.error("Failed to post Slack admission notice", { error: result.error });
  }
}

const handleMessagesTabOpened$ = command(
  async (
    { get, set },
    args: {
      readonly workspaceId: string;
      readonly slackUserId: string;
      readonly channelId: string;
    },
  ): Promise<void> => {
    const db = get(db$);
    const installation = await findSlackInstallation(db, args.workspaceId);
    if (!installation) {
      return;
    }
    const connection = await findSlackConnection(
      db,
      args.slackUserId,
      args.workspaceId,
    );
    if (!connection || connection.dmWelcomeSent) {
      return;
    }
    const client = createSlackClient(
      await set(decryptSlackBotToken$, {
        installation,
        userId: connection.userId,
      }),
    );
    const claimed = await set(writeDb$)
      .update(slackOrgConnections)
      .set({ dmWelcomeSent: true })
      .where(
        and(
          eq(slackOrgConnections.id, connection.id),
          eq(slackOrgConnections.dmWelcomeSent, false),
        ),
      );
    if (claimed.rowCount === 0) {
      return;
    }
    const sent = await client.postMessage(
      args.channelId,
      `Hi! I'm ${officialSlackBotMention(installation.botUserId)}. Send me a message or mention me in a channel to get started.`,
      {
        blocks: buildWelcomeMessage(installation.botUserId),
      },
    );
    // A provider rejection is safe to retry; an unknown outcome retains the claim.
    if (sent.kind === "slack_error") {
      await set(writeDb$)
        .update(slackOrgConnections)
        .set({ dmWelcomeSent: false })
        .where(eq(slackOrgConnections.id, connection.id));
    }
  },
);

function isSlackUserMessageEvent(
  event: SlackDirectMessageEvent | SlackChannelMessageEvent,
): boolean {
  return (!event.subtype || event.subtype === "file_share") && !event.bot_id;
}

function isSlackDirectAgentMessageEvent(
  event: SlackEventCallback["event"],
): event is SlackDirectMessageEvent {
  return (
    event.type === "message" &&
    event.channel_type === "im" &&
    isSlackUserMessageEvent(event)
  );
}

function slackAgentMessageEvent(
  event: SlackEventCallback["event"],
): SlackAppMentionEvent | SlackDirectMessageEvent | undefined {
  if (event.type === "app_mention") {
    return event;
  }
  if (isSlackDirectAgentMessageEvent(event)) {
    return event;
  }
  return undefined;
}

function slackAppMentionChannelType(
  event: SlackAppMentionEvent,
): SlackChannelType {
  if (event.channel_type === "im") {
    return "dm";
  }
  if (event.channel_type === "mpim") {
    return "group_dm";
  }
  return "channel";
}

const handleAppHomeOpened$ = command(
  async ({ get, set }, workspaceId: string, slackUserId: string) => {
    const installation = await findSlackInstallation(get(db$), workspaceId);
    if (!installation) {
      return;
    }
    await set(refreshOrgAppHome$, installation, slackUserId);
  },
);

const handleEventCallback$ = command(
  ({ set }, payload: SlackEventCallback, signal: AbortSignal): void => {
    const event = payload.event;
    if (event.type === "app_home_opened") {
      if (event.tab === "home") {
        waitUntil(
          "handle_slack_home_opened",
          tapError(
            set(handleAppHomeOpened$, payload.team_id, event.user),
            (error) => {
              L.error("Error handling org app_home_opened", { error });
            },
          ),
        );
      } else {
        waitUntil(
          "handle_slack_messages_opened",
          tapError(
            set(handleMessagesTabOpened$, {
              workspaceId: payload.team_id,
              slackUserId: event.user,
              channelId: event.channel,
            }),
            (error) => {
              L.error("Error handling org messages_tab_opened", { error });
            },
          ),
        );
      }
      return;
    }

    if (
      event.type === "app_uninstalled" ||
      (event.type === "tokens_revoked" && event.tokens.bot?.length)
    ) {
      waitUntil(
        "cleanup_slack_installation",
        tapError(
          set(cleanupWorkspaceInstallation$, payload.team_id, signal),
          (error) => {
            L.error(`Error handling ${event.type}`, { error });
          },
        ),
      );
    }
  },
);

const handleSlackSessionStoppedEvent$ = command(
  async (
    { set },
    args: { readonly payload: SlackEventCallback; readonly isRetry: boolean },
    signal: AbortSignal,
  ): Promise<Response> => {
    const { payload, isRetry } = args;
    const stopped = slackSessionStoppedEventSchema.safeParse(payload.event);
    if (!stopped.success || !payload.team_id) {
      return jsonResponse({ error: "Invalid Slack stop event" }, 400);
    }
    await set(
      stopSlackSession$,
      { workspaceId: payload.team_id, event: stopped.data, isRetry },
      signal,
    );
    signal.throwIfAborted();
    return okResponse();
  },
);

const scheduleSlackLinkUnfurl$ = command(
  ({ get, set }, payload: SlackEventCallback): Response => {
    const shared = slackLinkSharedEventSchema.safeParse(payload.event);
    if (
      !shared.success ||
      typeof payload.team_id !== "string" ||
      !payload.team_id
    ) {
      return jsonResponse({ error: "Invalid Slack link event" }, 400);
    }
    // chat.unfurl updates the same message/URL on redelivery. Acknowledge
    // before loading previews; waitUntil owns completion beyond the response.
    waitUntil(
      "unfurl_slack_artifact_links",
      tapError(
        set(
          unfurlSlackArtifactLinks$,
          { workspaceId: payload.team_id, event: shared.data },
          get(rootSignal$),
        ),
        (error) => {
          L.error("Error unfurling Slack artifact links", { error });
        },
      ),
    );
    const event = shared.data;
    if (
      event.user &&
      event.is_bot_user_member !== false &&
      event.source !== "composer" &&
      event.channel !== "COMPOSER" &&
      !event.is_unfurl_refresh &&
      !get(request$).header("x-slack-retry-num")
    ) {
      waitUntil(
        "prompt_slack_artifact_sharing",
        tapError(
          set(
            promptSlackArtifactChannelSharing$,
            {
              workspaceId: payload.team_id,
              slackUserId: event.user,
              channelId: event.channel,
              messageTs: event.message_ts,
              threadTs: event.thread_ts,
              urls: event.links.map((link) => {
                return link.url;
              }),
            },
            get(rootSignal$),
          ),
          (error) => {
            L.error("Error checking Slack artifact sharing", { error });
          },
        ),
      );
    }
    return okResponse();
  },
);

const processSlackArtifactSharingAction$ = command(
  async (
    { set },
    input: SlackArtifactShareInteraction,
    signal: AbortSignal,
  ) => {
    await replaceSlackEphemeral(
      input.responseUrl,
      "Checking current sharing settings…",
      signal,
    );
    const applied = await settle(
      set(applySlackArtifactChannelSharing$, input, signal),
      signal,
    );
    if (!applied.ok) {
      await replaceSlackEphemeral(
        input.responseUrl,
        "Sharing could not finish. Share the link again to check the current settings.",
        signal,
      );
      throw applied.error;
    }
    const result = applied.value;
    await replaceSlackEphemeral(input.responseUrl, result.text, signal);
    if (result.refresh) {
      await set(
        unfurlSlackArtifactLinks$,
        {
          workspaceId: input.state.workspaceId,
          event: {
            type: "link_shared",
            channel: input.state.channelId,
            message_ts: input.state.messageTs,
            links: [{ url: input.state.url }],
          },
        },
        signal,
      );
      await set(refreshSlackArtifactChannelPreview$, input.state, signal);
    }
    await set(deliverChannelSharingInvitations$, result.invitations, signal);
  },
);

export const handleSlackEvents$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<Response> => {
    const request = get(request$);
    const verified = await verifiedSlackBody(request.raw);
    signal.throwIfAborted();
    if (!verified.ok) {
      return verified.response;
    }

    const parsedPayload = safeJsonParse(verified.body);
    if (parsedPayload === undefined) {
      return jsonResponse({ error: "Invalid JSON payload" }, 400);
    }
    const payload = parsedPayload as SlackEvent;

    if (payload.type === "url_verification") {
      return jsonResponse({ challenge: payload.challenge });
    }

    if (payload.type === "event_callback") {
      const retryNum = request.header("x-slack-retry-num");
      if (payload.event.type === "link_shared") {
        // Unfurl retries are safe and must precede the generic retry guard.
        return set(scheduleSlackLinkUnfurl$, payload);
      }
      if (payload.event.type === "agent_session_stopped") {
        // Stop retries repeat the same time-bounded mutation; do not discard them
        // with the generic non-message retry guard below.
        return await set(
          handleSlackSessionStoppedEvent$,
          { payload, isRetry: Boolean(retryNum) },
          signal,
        );
      }
      const agentEvent = slackAgentMessageEvent(payload.event);
      if (agentEvent) {
        if (!payload.event_id) {
          L.error("Canonical Slack ingress is missing required identity", {
            type: "canonical_slack_ingress_admission",
            success: false,
            hasEventId: false,
            isRetry: Boolean(retryNum),
          });
          return jsonResponse(
            { error: "Canonical Slack event identity is missing" },
            400,
          );
        }
        const channelType =
          agentEvent.type === "app_mention"
            ? slackAppMentionChannelType(agentEvent)
            : "dm";
        const route = await set(
          resolveSlackAgentRouteAdmission$,
          {
            workspaceId: payload.team_id,
            channelId: agentEvent.channel,
            channelType,
            slackUserId: agentEvent.user,
            messageTs: agentEvent.ts,
            ...(agentEvent.thread_ts ? { threadTs: agentEvent.thread_ts } : {}),
            isRetry: Boolean(retryNum),
          },
          signal,
        );
        signal.throwIfAborted();
        if (route.kind === "canonical") {
          const ingress = await onRejection(
            set(
              admitCanonicalSlackChatEvent$,
              {
                routeId: route.routeId,
                eventId: payload.event_id,
                payload: verified.body,
                isRetry: Boolean(retryNum),
                currentTime: nowDate(),
              },
              signal,
            ),
            (error) => {
              L.error("Canonical Slack ingress admission failed", {
                type: "canonical_slack_ingress_admission",
                success: false,
                isRetry: Boolean(retryNum),
                retryNum: retryNum ?? null,
                error,
              });
            },
          );
          signal.throwIfAborted();
          L.debug("Canonical Slack ingress admitted", {
            type: "canonical_slack_ingress_admission",
            success: true,
            isRetry: Boolean(retryNum),
            retryNum: retryNum ?? null,
            outcome: ingress.inserted ? "accepted" : "deduplicated",
            status: ingress.status,
          });
          if (ingress.status !== "processed") {
            // Admission is durable and already acknowledged to Slack. Keep the
            // processor alive if the request signal is cancelled afterward.
            waitUntil(
              "process_slack_ingress",
              tapError(
                set(
                  processCanonicalSlackIngress$,
                  { ingressId: ingress.id },
                  new AbortController().signal,
                ),
                (error) => {
                  L.error(
                    "Canonical Slack ingress background processing failed",
                    {
                      ingressId: ingress.id,
                      error,
                    },
                  );
                },
              ),
            );
          }
          return okResponse();
        }

        return okResponse();
      }

      if (retryNum) {
        return okResponse();
      }
      set(handleEventCallback$, payload, signal);
      return okResponse();
    }

    return okResponse();
  },
);

const handleHomeDisconnect$ = command(
  async ({ set }, payload: SlackInteractivePayload): Promise<void> => {
    const db = set(writeDb$);
    const connection = await findSlackConnection(
      db,
      payload.user.id,
      payload.team.id,
    );
    if (!connection) {
      return;
    }
    await deleteSlackConnection(db, connection.id);
    const installation = await findSlackInstallation(db, payload.team.id);
    if (!installation) {
      return;
    }
    await set(refreshOrgAppHome$, installation, payload.user.id);
  },
);

export const handleSlackInteractive$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<Response> => {
    const request = get(request$);
    const verified = await verifiedSlackBody(request.raw);
    signal.throwIfAborted();
    if (!verified.ok) {
      return verified.response;
    }

    const payloadString = new URLSearchParams(verified.body).get("payload");
    if (!payloadString) {
      return jsonResponse({ error: "Missing payload" }, 400);
    }

    const parsedPayload = safeJsonParse(payloadString);
    if (parsedPayload === undefined) {
      return jsonResponse({ error: "Invalid payload" }, 400);
    }
    const payload = parsedPayload as SlackInteractivePayload;

    const artifactSharing = slackArtifactShareInteraction(parsedPayload);
    if (artifactSharing && artifactSharing.kind !== "action") {
      return jsonResponse({
        response_type: "ephemeral",
        text:
          artifactSharing.kind === "denied"
            ? "You do not have permission to change access to this link."
            : "This sharing action is no longer available. Share the link again to get current settings.",
      });
    }
    if (artifactSharing?.kind === "action") {
      waitUntil(
        "process_slack_artifact_sharing",
        tapError(
          set(
            processSlackArtifactSharingAction$,
            artifactSharing,
            get(rootSignal$),
          ),
          (error) => {
            L.error("Error handling Slack artifact sharing", { error });
          },
        ),
      );
      return emptyResponse();
    }

    const modelRecovery = await set(
      handleSlackModelRecovery$,
      parsedPayload,
      signal,
    );
    if (modelRecovery) {
      return modelRecovery;
    }

    if (payload.type === "block_actions") {
      const action = payload.actions?.[0];
      if (!action) {
        return emptyResponse();
      }
      if (action.action_id === "home_disconnect") {
        await set(handleHomeDisconnect$, payload);
      }
    }
    return emptyResponse();
  },
);
