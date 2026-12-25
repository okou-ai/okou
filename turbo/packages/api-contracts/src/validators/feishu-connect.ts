import type { FeishuPlatform } from "../contracts/feishu-platform";

// App identity permissions for both Feishu and Lark, including the Agent preset.
// These belong in the console's tenant import, not the user OAuth request.
export const FEISHU_TENANT_SCOPES = [
  "application:app_slash_command:read",
  "application:app_slash_command:write",
  "application:application:self_manage",
  "application:bot.menu:write",
  "cardkit:card:read",
  "cardkit:card:write",
  "contact:contact.base:readonly",
  "docs:document.comment:create",
  "docs:document.comment:delete",
  "docs:document.comment:read",
  "docs:document.comment:update",
  "docs:document.comment:write_only",
  "docx:document.block:convert",
  "docx:document:readonly",
  "docx:document:write_only",
  "drive:drive.metadata:readonly",
  "im:chat.members:bot_access",
  "im:chat.members:read",
  "im:chat:create",
  "im:chat:read",
  "im:chat:update",
  "im:message.group_at_msg.include_bot:readonly",
  "im:message.group_at_msg:readonly",
  // Required alongside im:message:readonly to read group chat history.
  "im:message.group_msg",
  "im:message.p2p_msg:readonly",
  "im:message.pins:read",
  "im:message.pins:write_only",
  "im:message.reactions:read",
  "im:message.reactions:write_only",
  "im:message:readonly",
  "im:message:send_as_bot",
  "im:message:send_multi_users",
  "im:message:send_sys_msg",
  "im:message:update",
  "im:resource",
  "im:url_preview.update",
  "wiki:node:read",
] as const;

// Keep the shared, persisted OAuth configuration stable across app upgrades.
export const FEISHU_OAUTH_SCOPES = [
  "offline_access",
  "contact:contact.base:readonly",
  "contact:user.base:readonly",
  "contact:user.id:readonly",
  "contact:user:search",
  "im:chat",
  "im:chat.members:read",
  "im:message.reactions:read",
  "im:message.reactions:write_only",
  "im:resource",
  "drive:drive",
  "drive:file",
  "drive:export:readonly",
  "docx:document",
  "docx:document.block:convert",
  "docs:document:import",
  "docs:document.media:upload",
  "docs:document.media:download",
  "docs:document.comment:create",
  "docs:document.comment:read",
  "docs:document.comment:write_only",
  "sheets:spreadsheet",
  "bitable:app",
  "wiki:wiki",
  "search:docs:read",
  "slides:presentation:read",
  "slides:presentation:write_only",
  "board:whiteboard:node:read",
  "board:whiteboard:node:create",
  "calendar:calendar",
  "calendar:calendar:read",
  "task:task:write",
  "task:tasklist:write",
  "task:comment:write",
  "task:section:write",
] as const;

// Feishu custom apps can enable these independently of the base connection.
export const FEISHU_MINUTES_OAUTH_SCOPES = [
  "minutes:minutes.search:read",
  "minutes:minutes.basic:read",
  "minutes:minutes.artifacts:read",
  "minutes:minutes.transcript:export",
  "vc:meeting.meetingid:read",
  "vc:note:read",
] as const;

export function feishuSetupOAuthScopes(platform: FeishuPlatform) {
  return platform === "feishu"
    ? [...FEISHU_OAUTH_SCOPES, ...FEISHU_MINUTES_OAUTH_SCOPES]
    : [...FEISHU_OAUTH_SCOPES];
}
