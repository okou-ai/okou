import { env, optionalEnv } from "../../lib/env";
import { isAgentPhoneWhatsappNumberEnabled } from "../external/agentphone-client";

export function whatsappPhoneNumber(): string | null {
  return optionalEnv("AGENTPHONE_PHONE_NUMBER") ?? null;
}

export async function whatsappConfigured(
  signal: AbortSignal,
): Promise<boolean> {
  const number = whatsappPhoneNumber();
  if (
    !number ||
    !optionalEnv("AGENTPHONE_WEBHOOK_SECRET") ||
    !optionalEnv("AGENTPHONE_AGENT_ID") ||
    !optionalEnv("AGENTPHONE_API_BASE_URL") ||
    !optionalEnv("AGENTPHONE_API_KEY")
  ) {
    return false;
  }
  return await isAgentPhoneWhatsappNumberEnabled(number, signal);
}

export function isWhatsappSupportedHandle(handle: string): boolean {
  const prefixes = env("WHATSAPP_ALLOWED_COUNTRY_PREFIXES");
  return (
    prefixes.length === 0 ||
    prefixes.some((prefix) => {
      return handle.startsWith(prefix);
    })
  );
}
