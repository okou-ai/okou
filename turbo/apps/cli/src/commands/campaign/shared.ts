import { readFile } from "node:fs/promises";
import { stdin } from "node:process";

import { getOkouChatThreadId } from "../../lib/okou-env";

export function resolveThreadId(explicit?: string): string {
  const threadId = (explicit ?? getOkouChatThreadId())?.trim();
  if (!threadId) {
    throw new Error("OKOU_CHAT_THREAD_ID is not set", {
      cause: new Error(
        "Pass --thread-id <uuid> or run this command from a web chat thread",
      ),
    });
  }
  return threadId;
}

export function resolveOptionalThreadId(explicit?: string): string | undefined {
  const threadId = (explicit ?? getOkouChatThreadId())?.trim();
  return threadId && threadId.length > 0 ? threadId : undefined;
}

export async function readJsonInput(opts: {
  readonly file?: string;
  readonly stdin?: boolean;
}): Promise<unknown> {
  let raw: string;
  if (opts.file) {
    raw = await readFile(opts.file, "utf8");
  } else if (opts.stdin || !stdin.isTTY) {
    const chunks: Buffer[] = [];
    for await (const chunk of stdin) {
      chunks.push(typeof chunk === "string" ? Buffer.from(chunk) : chunk);
    }
    raw = Buffer.concat(chunks).toString("utf8");
  } else {
    throw new Error("No JSON input provided", {
      cause: new Error("Pass --file <path> or pipe JSON via --stdin"),
    });
  }

  try {
    return JSON.parse(raw);
  } catch (error) {
    throw new Error("Input is not valid JSON", { cause: error });
  }
}
