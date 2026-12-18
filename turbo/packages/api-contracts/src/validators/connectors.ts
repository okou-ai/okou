import {
  discriminatedUnion,
  enum as zEnum,
  literal,
  object,
  url,
  uuid,
  type infer as zInfer,
} from "zod";

export const builtinConnectorAutomaticResponseSchema = discriminatedUnion(
  "result",
  [
    object({
      result: literal("connected"),
      connectionId: uuid(),
    }),
    object({
      result: literal("authorization"),
      authorizationUrl: url(),
      oauthAttemptId: uuid(),
      nativeCallbackUrl: url().optional(),
      connectionId: uuid().optional(),
    }),
  ],
);

export const connectorNativeCallbackSchema = zEnum([
  "ios-https",
  "android-https",
]);

export type ConnectorNativeCallback = zInfer<
  typeof connectorNativeCallbackSchema
>;

export const connectorNativePlatformSchema = zEnum(["ios", "android"]);

export type ConnectorNativePlatform = zInfer<
  typeof connectorNativePlatformSchema
>;

export const connectorNativeHttpsReturnHostSchema = zEnum([
  "app.okou.ai",
  "staging-app.omby.ai",
]);

export const connectorNativeAppReturnSchema = object({
  platform: connectorNativePlatformSchema,
  attemptId: uuid(),
  httpsHost: connectorNativeHttpsReturnHostSchema.optional(),
});

export type ConnectorNativeAppReturn = zInfer<
  typeof connectorNativeAppReturnSchema
>;

export function connectorNativeAppReturnUrl(
  value: zInfer<typeof connectorNativeAppReturnSchema>,
): string {
  const parsed = connectorNativeAppReturnSchema.parse(value);
  if (parsed.httpsHost) {
    const url = new URL(
      "/native/connector-authorization",
      `https://${parsed.httpsHost}`,
    );
    url.searchParams.set("attemptId", parsed.attemptId);
    if (parsed.platform !== "ios") {
      url.searchParams.set("platform", parsed.platform);
    }
    return url.toString();
  }
  return `ai.okou.${parsed.platform}://connector-authorization/${parsed.attemptId}`;
}
