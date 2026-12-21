export const APNS_TIMEOUT_MS = 5000;

export interface SignedApnsNotification {
  readonly environment: "production" | "sandbox";
  readonly deviceToken: string;
  readonly notificationId: string;
  readonly payload: string;
  readonly jwt: string;
  readonly id: string;
  readonly expiration: string;
}

/** One Apple request. Never follow a redirect with a signed notification. */
export function postApnsNotification(
  notification: SignedApnsNotification,
  signal: AbortSignal,
): Promise<Response> {
  if (!/^(?:[0-9a-f]{2}){32,256}$/u.test(notification.deviceToken)) {
    throw new TypeError("Invalid APNs device token");
  }
  const origin =
    notification.environment === "production"
      ? "https://api.push.apple.com"
      : "https://api.sandbox.push.apple.com";
  return fetch(`${origin}/3/device/${notification.deviceToken}`, {
    method: "POST",
    headers: {
      authorization: `bearer ${notification.jwt}`,
      "content-type": "application/json",
      "apns-topic": "ai.okou.ios",
      "apns-push-type": "alert",
      "apns-priority": "10",
      "apns-expiration": notification.expiration,
      "apns-collapse-id": notification.notificationId,
      "apns-id": notification.id,
    },
    body: notification.payload,
    redirect: "manual",
    signal,
  });
}
