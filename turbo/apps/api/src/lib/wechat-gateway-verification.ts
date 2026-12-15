import { verifyTimestampedHmacHex } from "./signed-token";

export function verifyWechatGatewaySignature(
  secret: string,
  timestamp: string | null,
  signature: string | null,
  body: string,
): boolean {
  return verifyTimestampedHmacHex({ secret, timestamp, signature, body });
}
