import { env } from "./env";
export function webUrl(): string {
  return env("OKOU_WEB_URL");
}

/** Result links in external notifications, independently of Marketing navigation. */
export function notificationChatUrl(threadId: string): string {
  const base =
    env("PRODUCT_CHAT_LINKS_USE_APP_ORIGIN") === "true"
      ? env("APP_URL")
      : webUrl();
  return `${base}/chats/${threadId}`;
}
