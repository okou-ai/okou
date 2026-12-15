import { isTimestampValid, verifyHmacSignature } from "./hmac";

/**
 * Verify an incoming HMAC-signed webhook request.
 */
export function verifyCallbackRequest(
  body: string,
  secret: string,
  signature: string | null,
  timestamp: string | null,
): boolean {
  if (!signature || !timestamp) {
    return false;
  }

  const timestampNum = Number.parseInt(timestamp, 10);
  if (Number.isNaN(timestampNum) || !isTimestampValid(timestampNum)) {
    return false;
  }

  return verifyHmacSignature(body, secret, timestampNum, signature);
}
