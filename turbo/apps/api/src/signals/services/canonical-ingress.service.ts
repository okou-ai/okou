import { discordChatIngress } from "@okouai/db/schema/discord-chat-ingress";
import { feishuChatIngress } from "@okouai/db/schema/feishu-chat-ingress";
import { slackChatIngress } from "@okouai/db/schema/slack-chat-ingress";
import { eq } from "drizzle-orm";
import { writeDb$ } from "../external/db";
import { command } from "ccstate";
import { settle } from "../utils";
import { processCanonicalFeishuIngress$ } from "./canonical-feishu-ingress-processor.service";
import { processCanonicalSlackIngress$ } from "./canonical-slack-ingress-processor.service";
import { processCanonicalDiscordIngress$ } from "./canonical-discord-ingress-processor.service";

interface Ingress {
  readonly kind: "slack-ingress" | "feishu-ingress" | "discord-ingress";
  readonly ingressId: string;
}

const processIngress$ = command(
  async ({ set }, job: Ingress, signal: AbortSignal) => {
    switch (job.kind) {
      case "slack-ingress": {
        return await set(processCanonicalSlackIngress$, job, signal);
      }
      case "feishu-ingress": {
        return await set(processCanonicalFeishuIngress$, job, signal);
      }
      case "discord-ingress": {
        return await set(processCanonicalDiscordIngress$, job, signal);
      }
    }
  },
);

// The canonical ingress owns provider retries and user-facing errors. Once it
// records the disposition, acknowledge that disposition. Propagate failures
// without a receipt to the calling provider.
export const deliverIngress$ = command(
  async ({ set }, job: Ingress, signal: AbortSignal) => {
    const result = await settle(set(processIngress$, job, signal), signal);
    signal.throwIfAborted();
    if (result.ok) {
      return;
    }
    const table =
      job.kind === "discord-ingress"
        ? discordChatIngress
        : job.kind === "slack-ingress"
          ? slackChatIngress
          : feishuChatIngress;
    const [receipt] = await set(writeDb$)
      .select({ status: table.status })
      .from(table)
      .where(eq(table.id, job.ingressId))
      .limit(1);
    signal.throwIfAborted();
    if (
      !receipt ||
      !["terminal", "retryable", "failed"].includes(receipt.status)
    ) {
      throw result.error;
    }
  },
);
