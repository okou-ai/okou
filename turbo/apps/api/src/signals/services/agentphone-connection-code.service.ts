import { createHmac, randomInt, randomUUID } from "node:crypto";

import { whatsappConnectionCodes } from "@okouai/db/schema/whatsapp";
import { linkWhatsappIdentity$ } from "./whatsapp-link.service";
import { agentphoneConnectionCodes } from "@okouai/db/schema/agentphone-connection-code";
import { and, eq } from "drizzle-orm";

import { nowDate } from "../../lib/time";
import type { AgentPhoneChannel } from "./agentphone-shared.service";
import {
  findUniqueActiveConnectionCode$,
  linkAgentPhoneIdentity$,
  type ActiveConnectionCode,
} from "./agentphone-link.service";
import { command } from "ccstate";
import { writeDb$ } from "../external/db";

const AGENTPHONE_CONNECTION_CODE_DIGITS = 8;
const AGENTPHONE_CONNECTION_CODE_LIMIT =
  10 ** AGENTPHONE_CONNECTION_CODE_DIGITS;
const AGENTPHONE_CONNECTION_CODE_TTL_MS = 10 * 60 * 1000;
const AGENTPHONE_CONNECTION_CODE_PATTERN = /^\d{8}$/u;
const AGENTPHONE_CONNECTION_CODE_HASH_DOMAIN = "agentphone-connection-code:v1";
const AGENTPHONE_CONNECTION_CODE_GENERATION_ATTEMPTS = 5;

export interface AgentPhoneConnectionCode {
  readonly linkAttemptId?: string;
  readonly code: string;
  readonly expiresAt: Date;
}

export type AgentPhoneCodeResolution =
  | { readonly kind: "invalid" }
  | {
      readonly kind: "code";
      readonly channel: AgentPhoneChannel;
      readonly candidate: ActiveConnectionCode;
    };

export type AgentPhoneConnectionCodeConsumeResult =
  | { readonly kind: "invalid" }
  | {
      readonly kind: "conflict";
      readonly reason: "phone-handle-linked" | "org-linked" | "conflict";
    }
  | {
      readonly kind: "linked";
      readonly userId: string;
      readonly orgId: string;
      readonly phoneHandle: string;
      readonly userLinkId: string;
      readonly getStartedTaskEventId?: string;
    };

function generateAgentPhoneConnectionCode(): string {
  return randomInt(AGENTPHONE_CONNECTION_CODE_LIMIT)
    .toString()
    .padStart(AGENTPHONE_CONNECTION_CODE_DIGITS, "0");
}

export function normalizeAgentPhoneConnectionCode(
  value: string,
): string | null {
  const normalized = value.trim();
  return AGENTPHONE_CONNECTION_CODE_PATTERN.test(normalized)
    ? normalized
    : null;
}

function hashAgentPhoneConnectionCode(
  code: string,
  secret: string,
  channel?: AgentPhoneChannel,
): string {
  return createHmac("sha256", secret)
    .update(
      `${channel === "whatsapp" ? "whatsapp-connection-code:v1" : AGENTPHONE_CONNECTION_CODE_HASH_DOMAIN}:${code}`,
    )
    .digest("hex");
}

function generateFreshAgentPhoneConnectionCode(
  secret: string,
  currentCodeHash?: string,
  channel?: AgentPhoneChannel,
): { readonly code: string; readonly codeHash: string } {
  for (
    let attempt = 0;
    attempt < AGENTPHONE_CONNECTION_CODE_GENERATION_ATTEMPTS;
    attempt += 1
  ) {
    const code = generateAgentPhoneConnectionCode();
    const codeHash = hashAgentPhoneConnectionCode(code, secret, channel);
    if (codeHash !== currentCodeHash) {
      return { code, codeHash };
    }
  }

  throw new Error("AgentPhone connection code generation failed");
}

export const createAgentPhoneConnectionCode$ = command(
  async (
    { set },
    args: {
      readonly userId: string;
      readonly orgId: string;
      readonly secret: string;
      readonly channel?: AgentPhoneChannel;
    },
    signal: AbortSignal,
  ): Promise<AgentPhoneConnectionCode> => {
    const db = set(writeDb$);
    const codes =
      args.channel === "whatsapp"
        ? whatsappConnectionCodes
        : agentphoneConnectionCodes;
    const [currentCode] = await db
      .select({ codeHash: codes.codeHash })
      .from(codes)
      .where(and(eq(codes.userId, args.userId), eq(codes.orgId, args.orgId)))
      .limit(1);
    signal.throwIfAborted();

    const { code, codeHash } = generateFreshAgentPhoneConnectionCode(
      args.secret,
      currentCode?.codeHash,
      args.channel,
    );

    const createdAt = nowDate();
    const expiresAt = new Date(
      createdAt.getTime() + AGENTPHONE_CONNECTION_CODE_TTL_MS,
    );
    // A replacement QR supersedes the last attempt. Rotate its public ID in
    // the same upsert so an older chat cannot resume on the new code.
    const attempt = args.channel === "whatsapp" ? {} : { id: randomUUID() };
    await db
      .insert(codes)
      .values({
        ...attempt,
        codeHash,
        userId: args.userId,
        orgId: args.orgId,
        expiresAt,
        createdAt,
        updatedAt: createdAt,
      })
      .onConflictDoUpdate({
        target: [codes.userId, codes.orgId],
        set: {
          ...attempt,
          codeHash,
          expiresAt,
          consumedAt: null,
          consumedPhoneHandle: null,
          createdAt,
          updatedAt: createdAt,
        },
      });

    signal.throwIfAborted();
    return { code, expiresAt, linkAttemptId: attempt.id };
  },
);

export const resolveAgentPhoneConnectionCode$ = command(
  async (
    { set },
    args: {
      readonly code: string;
      readonly channel: AgentPhoneChannel;
      readonly secret: string;
    },
    signal: AbortSignal,
  ): Promise<AgentPhoneCodeResolution> => {
    const { channel } = args;
    const candidate = await set(
      findUniqueActiveConnectionCode$,
      {
        table:
          channel === "whatsapp"
            ? whatsappConnectionCodes
            : agentphoneConnectionCodes,
        codeHash: hashAgentPhoneConnectionCode(args.code, args.secret, channel),
        at: nowDate(),
      },
      signal,
    );
    return candidate
      ? { kind: "code", channel, candidate }
      : { kind: "invalid" };
  },
);

export const consumeAgentPhoneConnectionCode$ = command(
  async (
    { set },
    resolution: AgentPhoneCodeResolution,
    phoneHandle: string,
    signal: AbortSignal,
  ): Promise<AgentPhoneConnectionCodeConsumeResult> => {
    if (resolution.kind === "invalid") {
      return resolution;
    }
    const { channel, candidate } = resolution;
    const result =
      channel === "whatsapp"
        ? {
            ...(await set(
              linkWhatsappIdentity$,
              { candidate, phoneHandle },
              signal,
            )),
            getStartedTaskEventId: undefined,
          }
        : await set(
            linkAgentPhoneIdentity$,
            { source: resolution, phoneHandle, channel },
            signal,
          );
    if (result.kind !== "linked") {
      return result;
    }
    return {
      kind: "linked",
      userId: result.userLink.userId,
      orgId: result.userLink.orgId,
      phoneHandle: result.userLink.phoneHandle,
      userLinkId: result.userLink.id,
      getStartedTaskEventId: result.getStartedTaskEventId,
    };
  },
);
