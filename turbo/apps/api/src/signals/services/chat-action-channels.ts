import { teamsFileAccount } from "./teams-custom-connector.service";
import { command } from "ccstate";
import { and, eq, gt, isNull, isNotNull, sql } from "drizzle-orm";
import { object, uuid } from "zod";
import {
  INTEGRATION_SETTINGS_PATHS,
  type IntegrationChannel,
} from "@okouai/core/integration-routes";
import { chatActionRequests as actions } from "@okouai/db/schema/chat-action-request";
import { agentphoneUserLinks } from "@okouai/db/schema/agentphone-user-link";
import { whatsappUserLinks } from "@okouai/db/schema/whatsapp";
import { telegramOfficialUserLinks } from "@okouai/db/schema/telegram-official-user-link";
import { emailUserLinks } from "@okouai/db/schema/email-integration";
import { wechatConnections } from "@okouai/db/schema/wechat";
import { githubInstallations } from "@okouai/db/schema/github-installation";
import { githubUserLinks } from "@okouai/db/schema/github-user-link";
import { feishuOrgConnections } from "@okouai/db/schema/feishu-org-connection";
import { feishuOrgInstallations } from "@okouai/db/schema/feishu-org-installation";
import { slackOrgConnections } from "@okouai/db/schema/slack-org-connection";
import { slackOrgInstallations } from "@okouai/db/schema/slack-org-installation";
import { discordOrgConnections } from "@okouai/db/schema/discord-org-connection";
import { discordOrgInstallations } from "@okouai/db/schema/discord-org-installation";
import { teamsOrgConnections } from "@okouai/db/runtime/teams-org-connection";
import { teamsOrgInstallations } from "@okouai/db/schema/teams-org-installation";
import { parseRawRows } from "../../lib/db-raw-rows";
import { env } from "../../lib/env";
import { nowDate } from "../../lib/time";
import { setAuthContext$ } from "../auth/auth-context";
import { writeDb$ } from "../external/db";
import { publishChatActionResolvedSafely$ } from "../external/realtime";
import { getMemberRoleAndUpdateCache$ } from "./auth.service";
import {
  decisionWrite$,
  ownerCondition,
  sourceQuery,
  type ActionRow,
} from "./chat-action-continuation";
import { dispatchChatAction$ } from "./dispatch-chat-action";

// Opening settings only records intent. A durable link owned by the same
// member and workspace is the receipt, including if the browser is closed.
export const openChannelAction$ = command(
  async (
    { set },
    row: ActionRow,
    channel: IntegrationChannel,
    signal: AbortSignal,
  ) => {
    const [armed] = await set(writeDb$)
      .update(actions)
      .set({ openedAt: sql`coalesce(opened_at,statement_timestamp())` })
      .where(
        and(
          ownerCondition(row, row.id),
          eq(actions.schemaVersion, 1),
          isNull(actions.outcome),
          gt(actions.expiresAt, nowDate()),
          eq(actions.actionType, "channel.connect"),
          sql`arguments->>'channel'=${channel}`,
          row.chatThreadId ? sql`EXISTS (${sourceQuery(row)})` : undefined,
        ),
      )
      .returning({ id: actions.id });
    signal.throwIfAborted();
    return armed
      ? new URL(INTEGRATION_SETTINGS_PATHS[channel], env("APP_URL")).href
      : undefined;
  },
);

function channelReceipt() {
  const channel = sql`${actions.arguments}->>'channel'`;
  const files = teamsFileAccount({
    orgId: sql`${actions.orgId}`,
    userId: sql`${actions.userId}`,
  });
  const target = sql`${actions.arguments}->'teamsFiles'`;
  const owned = sql`c.user_id=${actions.userId} AND c.org_id=${actions.orgId}`;
  // An explicit click also covers a user who connected in another tab.
  // A later explicit setup for the same account supersedes the earlier one.
  return sql`${actions.openedAt} IS NOT NULL AND NOT EXISTS (
 SELECT 1 FROM ${actions} newer WHERE newer.org_id=${actions.orgId} AND newer.user_id=${actions.userId}
 AND newer.action_type='channel.connect' AND newer.arguments->>'channel'=${channel}
 AND (newer.opened_at,newer.id)>(${actions.openedAt},${actions.id}))
 AND CASE ${channel}
 WHEN 'agentphone' THEN EXISTS(SELECT 1 FROM ${agentphoneUserLinks} c WHERE ${owned})
 WHEN 'whatsapp' THEN EXISTS(SELECT 1 FROM ${whatsappUserLinks} c WHERE ${owned})
 WHEN 'email' THEN EXISTS(SELECT 1 FROM ${emailUserLinks} c WHERE ${owned} AND c.disconnected_at IS NULL)
 WHEN 'telegram' THEN EXISTS(SELECT 1 FROM ${telegramOfficialUserLinks} c WHERE ${owned})
 WHEN 'wechat' THEN EXISTS(SELECT 1 FROM ${wechatConnections} c WHERE ${owned} AND c.status='active')
 WHEN 'github' THEN EXISTS(SELECT 1 FROM ${githubUserLinks} c JOIN ${githubInstallations} i ON i.id=c.installation_id
 WHERE i.org_id=${actions.orgId} AND c.user_id=${actions.userId} AND i.status='active')
 WHEN 'slack' THEN EXISTS(SELECT 1 FROM ${slackOrgConnections} c JOIN ${slackOrgInstallations} i ON i.slack_workspace_id=c.slack_workspace_id
 WHERE i.org_id=${actions.orgId} AND c.user_id=${actions.userId} AND (c.org_id IS NULL OR c.org_id=i.org_id))
 WHEN 'teams' THEN CASE WHEN ${target} IS NOT NULL THEN
 EXISTS(SELECT 1 FROM ${files}
 WHERE ${files.customConnectorId}::text=${target}->>'customConnectorId'
 AND (${target}->>'connectionId' IS NULL OR ${files.connectionId}::text=${target}->>'connectionId'))
 ELSE EXISTS(SELECT 1 FROM ${teamsOrgConnections} c JOIN ${teamsOrgInstallations} i ON i.teams_tenant_id=c.teams_tenant_id
 WHERE ${owned} AND i.org_id=c.org_id) END
 WHEN 'discord' THEN EXISTS(SELECT 1 FROM ${discordOrgConnections} c JOIN ${discordOrgInstallations} i ON i.guild_id=c.guild_id
 WHERE ${owned} AND i.org_id=c.org_id)
 WHEN 'lark' THEN EXISTS(SELECT 1 FROM ${feishuOrgConnections} c JOIN ${feishuOrgInstallations} i ON i.id=c.installation_id
 WHERE ${owned} AND i.org_id=c.org_id AND i.platform=${channel})
 WHEN 'feishu' THEN EXISTS(SELECT 1 FROM ${feishuOrgConnections} c JOIN ${feishuOrgInstallations} i ON i.id=c.installation_id
 WHERE ${owned} AND i.org_id=c.org_id AND i.platform=${channel})
 ELSE FALSE END`;
}

export const reconcileChannelActions$ = command(
  async ({ set }, signal: AbortSignal) => {
    const db = set(writeDb$);
    const receipt = channelReceipt();
    const rows = await db
      .select()
      .from(actions)
      .where(
        and(
          eq(actions.actionType, "channel.connect"),
          eq(actions.schemaVersion, 1),
          isNull(actions.outcome),
          isNotNull(actions.openedAt),
          gt(actions.expiresAt, nowDate()),
          receipt,
        ),
      )
      .orderBy(actions.expiresAt)
      .limit(25);
    signal.throwIfAborted();
    let completed = 0;
    for (const row of rows) {
      const membership = await set(
        getMemberRoleAndUpdateCache$,
        row.orgId,
        row.userId,
        signal,
      );
      signal.throwIfAborted();
      if (membership.kind !== "member") {
        continue;
      }
      set(setAuthContext$, {
        tokenType: "session",
        orgId: row.orgId,
        userId: row.userId,
        orgRole: membership.role,
      });
      const write = await set(
        decisionWrite$,
        row,
        { choice: "approve" },
        signal,
      );
      signal.throwIfAborted();
      if (!write) {
        continue;
      }
      const [saved] = parseRawRows(
        object({ id: uuid() }),
        await db.execute(
          sql`WITH claimed AS (${write.claim(receipt)})${write.continuation} SELECT id FROM claimed`,
        ),
      );
      signal.throwIfAborted();
      if (!saved) {
        continue;
      }
      completed++;
      await set(publishChatActionResolvedSafely$, row, {
        actionId: row.id,
        status: "approved",
      });
      signal.throwIfAborted();
      if (row.chatThreadId && row.resumeOn === "approved") {
        await set(dispatchChatAction$, row.orgId, row.chatThreadId, signal);
      }
    }
    return { completed };
  },
);
