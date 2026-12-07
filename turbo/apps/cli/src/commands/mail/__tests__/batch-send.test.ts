import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { HttpResponse, http } from "msw";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import { server } from "../../../mocks/server";
import { batchSendCommand } from "../batch-send";
import { mailCommand } from "../index";

const API = "http://localhost:3000";
const APP = "https://app.okou.ai";
const LINK_URL = `${API}/api/mail/drafts/link`;
const FEATURES_URL = `${API}/api/feature-switches/enabled`;
const THREAD_ID = "550e8400-e29b-41d4-a716-446655440001";
const GMAIL_DRAFT_ID = "550e8400-e29b-41d4-a716-446655440002";
const OUTLOOK_DRAFT_ID = "550e8400-e29b-41d4-a716-446655440003";
const THIRD_DRAFT_ID = "550e8400-e29b-41d4-a716-446655440004";

function resetOptions(): void {
  batchSendCommand.setOptionValue("provider", undefined);
  batchSendCommand.setOptionValue("title", "Batch email");
  batchSendCommand.setOptionValue("json", undefined);
}

function run(args: string[]) {
  return mailCommand.parseAsync(["node", "okou", "batch-send", ...args]);
}

function batchUrl(ids: readonly string[], title = "Batch email"): string {
  const url = new URL("/mail/drafts/batch", APP);
  url.searchParams.set("ids", ids.join(","));
  url.searchParams.set("title", title);
  return url.href;
}

describe("okou mail batch-send", () => {
  const stdout = vi.spyOn(console, "log").mockImplementation(() => {});
  const stderr = vi.spyOn(console, "error").mockImplementation(() => {});
  const parserStderr = vi.spyOn(process.stderr, "write").mockReturnValue(true);
  const exit = vi.spyOn(process, "exit").mockImplementation(() => {
    throw new Error("command exited");
  });
  const previousExitCode = process.exitCode;
  let requests: string[] = [];

  function recordRequest({ request }: { request: Request }): void {
    requests.push(`${request.method} ${request.url}`);
  }

  function stubLinkedDrafts(ids: readonly string[]): unknown[] {
    const bodies: unknown[] = [];
    server.use(
      http.post(LINK_URL, async ({ request }) => {
        expect(request.headers.get("authorization")).toBe("Bearer test-token");
        bodies.push(await request.json());
        const id = ids[bodies.length - 1];
        if (!id) {
          return HttpResponse.json(
            { error: { code: "UNKNOWN", message: "Unexpected extra link" } },
            { status: 500 },
          );
        }
        return HttpResponse.json({
          mailDraftId: id,
          mailDraftUrl: `${APP}/mail/drafts/${id}?source=mail`,
        });
      }),
    );
    return bodies;
  }

  function expectJsonBatch(
    ids: readonly string[],
    title = "Batch email",
  ): void {
    expect(stdout).toHaveBeenCalledOnce();
    expect(JSON.parse(String(stdout.mock.calls[0]?.[0]))).toStrictEqual({
      batchUrl: batchUrl(ids, title),
      mailDraftIds: [...ids],
      title,
    });
    expect(stderr).not.toHaveBeenCalled();
    expect(exit).not.toHaveBeenCalled();
  }

  async function expectFailure(args: string[], message: string): Promise<void> {
    await expect(run(args)).rejects.toThrow("command exited");
    expect(exit).toHaveBeenCalledExactlyOnceWith(1);
    expect(stderr.mock.calls.flat().join("\n")).toContain(message);
    expect(stdout).not.toHaveBeenCalled();
  }

  beforeEach(() => {
    resetOptions();
    requests = [];
    vi.stubEnv("OKOU_API_BACKEND_URL", API);
    vi.stubEnv("OKOU_APP_URL", APP);
    vi.stubEnv("OKOU_TOKEN", "test-token");
    vi.stubEnv("OKOU_CHAT_THREAD_ID", THREAD_ID);
    server.use(
      http.get(FEATURES_URL, ({ request }) => {
        expect(request.headers.get("authorization")).toBe("Bearer test-token");
        return HttpResponse.json({
          enabled: [FeatureSwitchKey.MailBatchSend],
        });
      }),
    );
    server.events.on("request:start", recordRequest);
  });

  afterEach(() => {
    server.events.removeListener("request:start", recordRequest);
    resetOptions();
    stdout.mockClear();
    stderr.mockClear();
    parserStderr.mockClear();
    exit.mockClear();
    process.exitCode = previousExitCode;
    vi.unstubAllEnvs();
  });

  it("checks access before preparing one internal draft with a standalone URL, without linking or sending", async () => {
    vi.stubEnv("OKOU_APP_URL", undefined);
    vi.stubEnv("OKOU_API_BACKEND_URL", "https://api.okou.ai");
    server.use(
      http.get("https://api.okou.ai/api/feature-switches/enabled", () => {
        return HttpResponse.json({
          enabled: [FeatureSwitchKey.MailBatchSend],
        });
      }),
    );

    await run([GMAIL_DRAFT_ID]);

    expect(stdout).toHaveBeenCalledOnce();
    const output = String(stdout.mock.calls[0]?.[0]);
    expect(output.match(/https?:\/\/\S+/gu)).toEqual([
      batchUrl([GMAIL_DRAFT_ID]),
    ]);
    expect(output.split("\n").at(-1)).toBe(batchUrl([GMAIL_DRAFT_ID]));
    expect(output).toContain("no emails have been sent");
    expect(output).toContain("drafts remain editable");
    expect(output).toContain("End the turn");
    expect(stderr).not.toHaveBeenCalled();
    expect(exit).not.toHaveBeenCalled();
    expect(requests).toEqual([
      "GET https://api.okou.ai/api/feature-switches/enabled",
    ]);
  });

  it("accepts mixed-provider internal UUIDs and preserves first occurrence order after trimming and case-insensitive deduplication", async () => {
    await run([
      ` ${OUTLOOK_DRAFT_ID.toUpperCase()} `,
      GMAIL_DRAFT_ID,
      OUTLOOK_DRAFT_ID,
      GMAIL_DRAFT_ID,
      THIRD_DRAFT_ID,
      "--json",
    ]);

    expectJsonBatch([OUTLOOK_DRAFT_ID, GMAIL_DRAFT_ID, THIRD_DRAFT_ID]);
    expect(requests).toEqual([`GET ${FEATURES_URL}`]);
  });

  it("accepts 20 positional UUIDs and a 120-character title in the exact JSON result", async () => {
    const ids = Array.from({ length: 20 }, (_, index) => {
      return `550e8400-e29b-41d4-a716-${String(index + 10).padStart(12, "0")}`;
    });
    const title = "Follow-ups & review / 会议? #1 ".padEnd(120, "x");

    await run([...ids, "--title", title, "--json"]);

    expectJsonBatch(ids, title);
    expect(requests).toEqual([`GET ${FEATURES_URL}`]);
  });

  it("groups 90 provider drafts in one review URL without putting the membership in the HTTP request", async () => {
    const ids = Array.from({ length: 90 }, (_, i) => {
      return `550e8400-e29b-41d4-a716-${String(i + 1).padStart(12, "0")}`;
    });
    const providerIds = ids.map((_, i) => {
      return `r-${String(i + 1)}`;
    });
    const linked = stubLinkedDrafts(ids);
    await run([
      ...providerIds,
      providerIds[0]!,
      "--provider",
      "gmail",
      "--json",
    ]);
    expect(linked).toHaveLength(90);
    const result = JSON.parse(String(stdout.mock.calls[0]?.[0]));
    expect(result).toStrictEqual({
      title: "Batch email",
      mailDraftIds: ids,
      batchUrl: `${APP}/mail/drafts/batch?title=Batch+email#mailBatchIds=90,${ids.join(",")}`,
    });
    expect(requests).toEqual([
      `GET ${FEATURES_URL}`,
      ...ids.map(() => {
        return `POST ${LINK_URL}`;
      }),
    ]);
  });

  it("links explicit Gmail IDs in order, treats UUID-shaped input as raw, and deduplicates resolved UUID aliases", async () => {
    vi.stubEnv("OKOU_APP_URL", "https://staging-app.omby.ai");
    const bodies = stubLinkedDrafts([
      OUTLOOK_DRAFT_ID.toUpperCase(),
      GMAIL_DRAFT_ID,
      OUTLOOK_DRAFT_ID,
      THIRD_DRAFT_ID,
    ]);
    const title = "Partner follow-ups & 会议";

    await run([
      " r-first ",
      GMAIL_DRAFT_ID,
      "r-first",
      "r-alias",
      "r-third",
      "--provider",
      "gmail",
      "--title",
      title,
      "--json",
    ]);

    expect(bodies).toStrictEqual([
      { threadId: THREAD_ID, gmailDraftId: "r-first" },
      { threadId: THREAD_ID, gmailDraftId: GMAIL_DRAFT_ID },
      { threadId: THREAD_ID, gmailDraftId: "r-alias" },
      { threadId: THREAD_ID, gmailDraftId: "r-third" },
    ]);
    expectJsonBatch([OUTLOOK_DRAFT_ID, GMAIL_DRAFT_ID, THIRD_DRAFT_ID], title);
    expect(requests).toEqual([
      `GET ${FEATURES_URL}`,
      `POST ${LINK_URL}`,
      `POST ${LINK_URL}`,
      `POST ${LINK_URL}`,
      `POST ${LINK_URL}`,
    ]);
  });

  it("links opaque Outlook IDs through the existing link POST and prints only the batch URL", async () => {
    const bodies = stubLinkedDrafts([OUTLOOK_DRAFT_ID, THIRD_DRAFT_ID]);
    const rawIds = ["AAMkAGI2/AAAB+Q==", "AAMkAGI3/BBBC+R=="];

    await run([...rawIds, "--provider", "outlook"]);

    expect(bodies).toStrictEqual(
      rawIds.map((outlookMessageId) => {
        return { threadId: THREAD_ID, provider: "outlook", outlookMessageId };
      }),
    );
    expect(stdout).toHaveBeenCalledOnce();
    const output = String(stdout.mock.calls[0]?.[0]);
    expect(output.match(/https?:\/\/\S+/gu)).toEqual([
      batchUrl([OUTLOOK_DRAFT_ID, THIRD_DRAFT_ID]),
    ]);
    expect(output.split("\n").at(-1)).toBe(
      batchUrl([OUTLOOK_DRAFT_ID, THIRD_DRAFT_ID]),
    );
    expect(stderr).not.toHaveBeenCalled();
    expect(exit).not.toHaveBeenCalled();
    expect(requests).toEqual([
      `GET ${FEATURES_URL}`,
      `POST ${LINK_URL}`,
      `POST ${LINK_URL}`,
    ]);
  });

  it.each([
    {
      name: "disabled",
      status: 200,
      enabled: [] as string[],
    },
    { name: "unavailable", status: 500, enabled: [] as string[] },
  ])(
    "refuses $name access before linking provider drafts or printing a URL",
    async ({ status, enabled }) => {
      const bodies = stubLinkedDrafts([GMAIL_DRAFT_ID]);
      server.use(
        http.get(FEATURES_URL, () => {
          return HttpResponse.json(
            status === 200
              ? { enabled }
              : {
                  error: {
                    code: "INTERNAL_SERVER_ERROR",
                    message: "Unable to verify batch email access.",
                  },
                },
            { status },
          );
        }),
      );

      await expectFailure(
        ["r-first", "--provider", "gmail", "--json"],
        status === 200
          ? "Batch email review is not available"
          : "Unable to verify batch email access",
      );

      expect(bodies).toEqual([]);
      expect(requests).toEqual([`GET ${FEATURES_URL}`]);
    },
  );

  it("rejects a raw provider ID without --provider before making any request", async () => {
    await expectFailure(
      [GMAIL_DRAFT_ID, "r-needs-explicit-provider"],
      "Without --provider, pass only Okou draft UUIDs.",
    );

    expect(stderr.mock.calls.flat().join("\n")).toContain(
      "specify --provider gmail or --provider outlook",
    );
    expect(requests).toEqual([]);
  });

  it("rejects an unsupported explicit provider rather than assuming Gmail", async () => {
    await expectFailure(
      ["raw-draft", "--provider", "imap"],
      "Unsupported mail provider: imap",
    );

    expect(stderr.mock.calls.flat().join("\n")).toContain(
      "Use gmail or outlook",
    );
    expect(requests).toEqual([]);
  });

  it.each([
    { name: "blank title", ids: ["r-first"], title: "   " },
    {
      name: "title over 120 characters",
      ids: ["r-first"],
      title: "x".repeat(121),
    },
    { name: "empty draft ID", ids: ["r-first", " "], title: "Valid title" },
  ])(
    "rejects $name before linking any provider draft",
    async ({ ids, title }) => {
      await expectFailure(
        [...ids, "--provider", "gmail", "--title", title],
        "Supply at least one nonempty draft ID and a title of 1–120 characters.",
      );

      expect(requests).toEqual([]);
    },
  );

  it("requires at least one positional ID through Commander before linking", async () => {
    await expect(run(["--provider", "gmail"])).rejects.toThrow(
      "command exited",
    );

    expect(exit).toHaveBeenCalledExactlyOnceWith(1);
    expect(parserStderr.mock.calls.flat().join("\n")).toContain(
      "missing required argument 'draft-ids'",
    );
    expect(stdout).not.toHaveBeenCalled();
    expect(requests).toEqual([]);
  });

  it("requires the current chat thread before linking or printing any URL", async () => {
    vi.stubEnv("OKOU_CHAT_THREAD_ID", "   ");

    await expectFailure(
      ["r-first", "--provider", "gmail", "--json"],
      "OKOU_CHAT_THREAD_ID is not set",
    );

    expect(stderr.mock.calls.flat().join("\n")).toContain(
      "Run this command from a web chat thread",
    );
    expect(requests).toEqual([]);
  });

  it("stops on a later link failure without printing a partial batch or retrying", async () => {
    const bodies: unknown[] = [];
    server.use(
      http.post(LINK_URL, async ({ request }) => {
        bodies.push(await request.json());
        if (bodies.length === 1) {
          return HttpResponse.json({
            mailDraftId: GMAIL_DRAFT_ID,
            mailDraftUrl: `${APP}/mail/drafts/${GMAIL_DRAFT_ID}`,
          });
        }
        return HttpResponse.json(
          { error: { code: "NOT_FOUND", message: "Draft no longer exists" } },
          { status: 404 },
        );
      }),
    );

    await expectFailure(
      [
        "r-first",
        "r-missing",
        "r-not-reached",
        "--provider",
        "gmail",
        "--json",
      ],
      "Draft no longer exists",
    );

    expect(bodies).toStrictEqual([
      { threadId: THREAD_ID, gmailDraftId: "r-first" },
      { threadId: THREAD_ID, gmailDraftId: "r-missing" },
    ]);
    expect(requests).toEqual([
      `GET ${FEATURES_URL}`,
      `POST ${LINK_URL}`,
      `POST ${LINK_URL}`,
    ]);
  });
});
