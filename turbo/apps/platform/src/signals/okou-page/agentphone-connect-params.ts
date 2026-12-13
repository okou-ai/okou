import { i18n } from "../../i18n/index.ts";

interface AgentPhoneConnectParams {
  phoneHandle: string;
  agentphoneAgentId: string;
  timestamp: number;
  signature: string;
  channel?: string;
}

type ParsedAgentPhoneConnectParams =
  | {
      ok: true;
      params: AgentPhoneConnectParams;
      channel: string | null;
    }
  | { ok: false; error: { message: string } };

export function isUnreliableAgentPhoneConnectChannel(
  channel: string | null | undefined,
): boolean {
  const normalized = channel?.trim().toLowerCase();
  return normalized === "sms" || normalized === "mms";
}

function isValidSignature(value: string): boolean {
  return /^[0-9a-f]{64}$/i.test(value);
}

function parseTimestamp(value: string): number | undefined {
  if (!/^\d+$/.test(value)) {
    return undefined;
  }
  const timestamp = Number(value);
  return Number.isSafeInteger(timestamp) && timestamp > 0
    ? timestamp
    : undefined;
}

export function parseAgentPhoneConnectParams(
  searchParams: URLSearchParams,
): ParsedAgentPhoneConnectParams {
  const phoneHandle = searchParams.get("handle")?.trim();
  const agentphoneAgentId = searchParams.get("agent")?.trim();
  const tsRaw = searchParams.get("ts")?.trim();
  const signature = searchParams.get("sig")?.trim();
  const channel = searchParams.get("channel")?.trim().toLowerCase();

  if (!phoneHandle || !agentphoneAgentId || !tsRaw || !signature) {
    return {
      ok: false,
      error: {
        message: i18n.t(($) => {
          return $.connectors.providerConnect.agentphone.incompleteDescription;
        }),
      },
    };
  }

  const timestamp = parseTimestamp(tsRaw);
  if (timestamp === undefined) {
    return {
      ok: false,
      error: {
        message: i18n.t(($) => {
          return $.connectors.providerConnect.agentphone.invalidTimestamp;
        }),
      },
    };
  }

  if (!isValidSignature(signature)) {
    return {
      ok: false,
      error: {
        message: i18n.t(($) => {
          return $.connectors.providerConnect.agentphone.invalidSignature;
        }),
      },
    };
  }

  const params: AgentPhoneConnectParams = {
    phoneHandle,
    agentphoneAgentId,
    timestamp,
    signature,
    ...(channel ? { channel } : {}),
  };

  return {
    ok: true,
    params,
    channel: channel || null,
  };
}
