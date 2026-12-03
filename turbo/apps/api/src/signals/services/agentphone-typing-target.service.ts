import type { internalRunCallbackKindForRecord } from "../services/internal-run-callback";

export interface AgentPhoneTypingTarget {
  readonly conversationId: string;
}

function parseAgentPhoneTypingTarget(
  payload: unknown,
): AgentPhoneTypingTarget | undefined {
  if (!payload || typeof payload !== "object") {
    return undefined;
  }

  const data = payload as Record<string, unknown>;
  const conversationId = data.conversationId;
  if (
    (data.channel !== "imessage" && data.channel !== "whatsapp") ||
    typeof conversationId !== "string" ||
    conversationId.length === 0
  ) {
    return undefined;
  }
  return { conversationId };
}

function parseCanonicalAgentPhoneTypingTarget(
  payload: unknown,
): AgentPhoneTypingTarget | undefined {
  if (!payload || typeof payload !== "object") {
    return undefined;
  }
  return parseAgentPhoneTypingTarget(
    (payload as Record<string, unknown>).agentphoneDelivery,
  );
}

export function agentPhoneTypingTargetForCallback(args: {
  readonly internalKind: ReturnType<typeof internalRunCallbackKindForRecord>;
  readonly payload: unknown;
}): AgentPhoneTypingTarget | undefined {
  if (args.internalKind === "chat") {
    return parseCanonicalAgentPhoneTypingTarget(args.payload);
  }
  if (args.internalKind === "agentphone:chat") {
    return parseAgentPhoneTypingTarget(args.payload);
  }
  return undefined;
}
