import { command } from "ccstate";
import { eq } from "drizzle-orm";
import { v5 as uuidv5 } from "uuid";
import { emailChannelMessages } from "@okouai/db/schema/email-integration";
import { conflict } from "../../lib/error";
import { writeDb$ } from "../external/db";
import { buildEmailChannelOutbound } from "./email-channel-delivery.service";
import type { OutboundEmail } from "./email-common.service";

import type { EmailRunSource } from "./email-run-source.service";

const EMAIL_FILE_NAMESPACE = "e53641d0-d394-4fc5-858c-d5cfc557c60c";

/**
 * Record the deterministic outbound receipt once; only the winning insert
 * returns an outbound email to fire-and-forget via Resend.
 */
export const prepareEmailFile$ = command(
  async (
    { set },
    args: {
      readonly uploadId: string;
      readonly destination: EmailRunSource;
      readonly file: {
        readonly filename: string;
        readonly contentType: string;
        readonly path: string;
      };
      readonly text?: string;
    },
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const source = args.destination;
    const id = uuidv5(
      `${source.routeId}:${args.uploadId}`,
      EMAIL_FILE_NAMESPACE,
    );
    const caption = args.text ?? `Attached file: ${args.file.filename}`;
    const [inserted] = await db
      .insert(emailChannelMessages)
      .values({
        id,
        providerEmailId: `outbound:${id}`,
        sender: source.emailAddress,
        messageId: `<${id}@okou.io>`,
        subject: source.subject,
        text: caption,
        authenticated: true,
        routeId: source.routeId,
        inReplyTo: source.messageId,
        references: [...source.references, source.messageId],
      })
      .onConflictDoNothing()
      .returning({ id: emailChannelMessages.id });
    signal.throwIfAborted();

    if (!inserted) {
      const [existing] = await db
        .select({ text: emailChannelMessages.text })
        .from(emailChannelMessages)
        .where(eq(emailChannelMessages.id, id))
        .limit(1);
      signal.throwIfAborted();
      if (existing && args.text !== undefined && args.text !== existing.text) {
        return conflict(
          "This upload already has a different caption. Resume it without changing --text.",
        );
      }
      return {
        operationId: id,
        delivery: { status: "accepted" as const, providerId: id },
        outbound: null as OutboundEmail | null,
      };
    }

    const outbound = buildEmailChannelOutbound({
      id,
      to: source.emailAddress,
      subject: /^re:/iu.test(source.subject)
        ? source.subject
        : `Re: ${source.subject}`,
      text: caption,
      messageId: `<${id}@okou.io>`,
      inReplyTo: source.messageId,
      references: source.references,
      userLinkId: source.userLinkId,
      attachment: args.file,
    });
    return {
      operationId: id,
      delivery: { status: "accepted" as const, providerId: id },
      outbound,
    };
  },
);
