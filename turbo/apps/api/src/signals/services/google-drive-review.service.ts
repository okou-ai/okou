import { createHash, randomUUID } from "node:crypto";
import { command } from "ccstate";
import { and, eq, gt } from "drizzle-orm";
import {
  array,
  literal,
  number,
  object,
  string,
  enum as zEnum,
  type infer as Infer,
} from "zod";
import { mcpElicitations } from "@okouai/db/schema/mcp-elicitation";
import type {
  DriveUploadAnswer,
  DriveUploadApproval,
} from "@okouai/api-contracts/contracts/artifact-google-drive";
import {
  isSingleSelectEnumField,
  mcpElicitationFieldOptions,
  mcpElicitationPayloadSchema,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import { writeDb$ } from "../external/db";
import { nowDate } from "../../lib/time";
import {
  decryptPersistentSecretValue,
  encryptPersistentSecretValue,
} from "./crypto.utils";
import { DRIVE_MCP } from "./google-workspace-access";
import { workspacePromptSchema } from "./google-workspace-mcp";

const stepSchema = object({
  phase: zEnum(["previous", "find", "folder", "upload", "download"]),
  index: number().int().nonnegative(),
  parent: string().min(1),
});
export type DriveStep = Infer<typeof stepSchema>;

interface DriveReviewOwner {
  readonly orgId: string;
  readonly userId: string;
  readonly chatThreadId: string;
  readonly connectionId: string;
  readonly email: string;
  readonly fingerprint: string;
}

const pending = object({
  kind: literal("drive-file"),
  fingerprint: string(),
  step: stepSchema,
  state: string().min(1),
  choices: array(string()),
});

// The encrypted continuation stores no file bytes. Rebuild the request from
// the authorized immutable source on every member action.
export function uploadFingerprint(metadata: object, bytes: Buffer | null) {
  return createHash("sha256")
    .update(JSON.stringify(metadata))
    .update(bytes ?? "")
    .digest("hex");
}

export const requestDriveApproval$ = command(
  async (
    { set },
    owner: DriveReviewOwner,
    {
      step,
      toolName,
      result,
    }: {
      readonly step: DriveStep;
      readonly toolName: DriveUploadApproval["toolName"];
      readonly result: unknown;
    },
    signal: AbortSignal,
  ): Promise<DriveUploadApproval | null> => {
    const prompt = workspacePromptSchema.safeParse(result).data;
    if (!prompt) {
      return null;
    }
    const { message, requestedSchema } =
      prompt.inputRequests.approval_choice.params;
    const payload = mcpElicitationPayloadSchema.safeParse({
      v: 1,
      source: DRIVE_MCP,
      message,
      requestedSchema,
    }).data;
    const field = payload?.requestedSchema.properties.approval_choice;
    if (
      !payload ||
      !field ||
      !isSingleSelectEnumField(field) ||
      !payload.requestedSchema.required?.includes("approval_choice") ||
      Object.keys(payload.requestedSchema.properties).length !== 1
    ) {
      return null;
    }
    const choices = mcpElicitationFieldOptions(field)?.map(({ value }) => {
      return value;
    });
    if (
      !choices?.includes("ALLOW_ONCE") ||
      !choices.includes("DENY_ONCE") ||
      choices.some((value) => {
        return !/^(?:(?:ALLOW|DENY)_ONCE|ALLOW_(?:RESOURCE|TOOL|OWNER|AUDIENCE)_ALWAYS)$/u.test(
          value,
        );
      })
    ) {
      return null;
    }
    const { userId, orgId, chatThreadId, connectionId, fingerprint, email } =
      owner;
    const requestId = randomUUID();
    const encryptedInvocation = await encryptPersistentSecretValue(
      JSON.stringify(
        pending.parse({
          kind: "drive-file",
          fingerprint,
          step,
          state: prompt.requestState,
          choices,
        }),
      ),
      owner,
      signal,
    );
    await set(writeDb$)
      .insert(mcpElicitations)
      .values({
        id: requestId,
        orgId,
        userId,
        chatThreadId,
        connectionId,
        encryptedInvocation,
        expiresAt: new Date(nowDate().getTime() + 600_000),
      });
    signal.throwIfAborted();
    return { requestId, email, toolName, payload };
  },
);

export const consumeDriveAnswer$ = command(
  async (
    { set },
    owner: DriveReviewOwner,
    answer: DriveUploadAnswer,
    signal: AbortSignal,
  ) => {
    const { userId, orgId, chatThreadId, connectionId, fingerprint } = owner;
    const binding = and(
      eq(mcpElicitations.id, answer.requestId),
      eq(mcpElicitations.userId, userId),
      eq(mcpElicitations.orgId, orgId),
      eq(mcpElicitations.chatThreadId, chatThreadId),
      eq(mcpElicitations.connectionId, connectionId),
    );
    const [row] = await set(writeDb$)
      .select()
      .from(mcpElicitations)
      .where(and(binding, gt(mcpElicitations.expiresAt, nowDate())));
    signal.throwIfAborted();
    if (!row) {
      return null;
    }
    const review = pending.safeParse(
      JSON.parse(
        await decryptPersistentSecretValue(row.encryptedInvocation, owner),
      ),
    ).data;
    signal.throwIfAborted();
    if (
      !review ||
      review.fingerprint !== fingerprint ||
      !review.choices.includes(answer.choice)
    ) {
      return null;
    }
    const [consumed] = await set(writeDb$)
      .delete(mcpElicitations)
      .where(
        and(
          binding,
          eq(mcpElicitations.encryptedInvocation, row.encryptedInvocation),
          gt(mcpElicitations.expiresAt, nowDate()),
        ),
      )
      .returning({ id: mcpElicitations.id });
    signal.throwIfAborted();
    if (!consumed) {
      return null;
    }
    return {
      step: review.step,
      replay: {
        requestState: review.state,
        inputResponses: {
          approval_choice: {
            action: "accept",
            content: { approval_choice: answer.choice },
          },
        },
      },
    };
  },
);
