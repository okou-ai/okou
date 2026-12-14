import { randomUUID } from "node:crypto";
import { http, HttpResponse } from "msw";
import { describe, expect, it, vi } from "vitest";
import { testContext } from "../../../test/cli-context";
import { capturedRunToken } from "../../../test/fixtures/captured-run-token";
import { api, conversation, directory } from "./conversation";

const cli = testContext();

describe("finding a WeChat destination", () => {
  it.each(["wechat:write", "discord:read", "wechat:read"])(
    "advertises only authorized commands with %s",
    async (capability) => {
      vi.stubEnv("OKOU_TOKEN", capturedRunToken([capability]));
      const help = await cli.runCli(["--help"]);
      expect(help.code).toBe(0);
      expect(/^\s+wechat\b/m.test(help.stdout)).toBe(
        capability !== "discord:read",
      );
    },
  );
  it("directs the user to Works to finish pairing", async () => {
    vi.stubEnv("OKOU_APP_URL", "https://app.okou.ai");
    const start = await cli.runCli(["wechat", "connect", "--json"]);
    expect(start.code).toBe(0);
    expect(JSON.parse(start.stdout)).toEqual({
      flow: "connect",
      url: "https://app.okou.ai/works",
    });
  });
  it("identifies the same binding in JSON and in the next plain listing", async () => {
    const linked = conversation();
    cli.use(directory(linked));
    const machine = await cli.runCli(["wechat", "channel", "list", "--json"]);
    expect(machine.code).toBe(0);
    expect(JSON.parse(machine.stdout)).toEqual({ channels: [linked] });
    const human = await cli.runCli(["wechat", "channel", "list"]);
    expect(human.code).toBe(0);
    expect(human.stdout).toContain(linked.id);
    expect(human.stdout).toContain("Workspace: Ledger (org_ledger)");
    expect(human.stdout).toContain("WeChat account: account-42");
  });
});

describe("WeChat delivery", () => {
  it.each([
    { state: "unlinked", advice: "No WeChat connection" },
    { state: "expired", advice: "renewed" },
    { state: "ambiguous", advice: "explicit ID" },
  ])(
    "refuses to guess the recipient when me is $state",
    async ({ state, advice }) => {
      const destinations =
        state === "expired"
          ? [conversation("reconnect_required")]
          : state === "ambiguous"
            ? [conversation(), conversation()]
            : [];
      let attempted = false;
      cli.use(
        directory(...destinations),
        http.post(api + "/message", () => {
          attempted = true;
          return HttpResponse.error();
        }),
      );
      const refusal = await cli.runCli([
        "wechat",
        "message",
        "send",
        "--text",
        "Ledger ready",
        "--to",
        "me",
      ]);
      expect(refusal.code).toBe(1);
      expect(refusal.stderr).toContain(advice);
      expect(attempted).toBe(false);
    },
  );

  it.each(["me", "chat ID"])(
    "submits all Unicode text to %s and preserves the operation and receipt",
    async (mode) => {
      const channel = conversation();
      const operationId = randomUUID();
      const id = randomUUID();
      const text = "Monthly result 📈\n".repeat(210);
      const requests: unknown[] = [];
      cli.use(
        directory(channel),
        http.post(api + "/message", async ({ request }) => {
          requests.push(await request.json());
          return HttpResponse.json({
            operationId,
            messages: [
              { id, channelId: channel.id, providerMessageId: null, url: null },
            ],
          });
        }),
      );
      const result = await cli.runCli([
        "wechat",
        "message",
        "send",
        ...(mode === "me" ? [] : ["--json"]),
        "--operation-id",
        operationId,
        "--text",
        text,
        "--to",
        mode === "me" ? "me" : "chat:" + channel.id,
      ]);
      expect(result.code).toBe(0);
      expect(requests).toEqual([{ text, operationId, channelId: channel.id }]);
      if (mode === "me") {
        expect(result.stdout).toContain("Message sent");
        expect(result.stdout).toContain(id);
        expect(result.stdout).toContain(channel.id);
        expect(result.stdout).not.toContain("permalink:");
        return;
      }
      expect(JSON.parse(result.stdout)).toEqual({
        integration: "wechat",
        chatId: channel.id,
        messages: [{ id, url: null }],
      });
    },
  );

  it("distinguishes delivered and uncertain parts without retrying the send", async () => {
    const [operation, delivered, uncertain, target] = [
      randomUUID(),
      randomUUID(),
      randomUUID(),
      randomUUID(),
    ];
    const submissions: unknown[] = [];
    cli.use(
      http.post(api + "/message", async ({ request }) => {
        submissions.push(await request.json());
        return HttpResponse.json(
          {
            error: {
              code: "WECHAT_DELIVERY_UNKNOWN",
              message: "No final acknowledgement",
              uncertainMessageId: uncertain,
              deliveredMessages: [
                {
                  channelId: target,
                  id: delivered,
                  url: null,
                  providerMessageId: null,
                },
              ],
            },
          },
          { status: 502 },
        );
      }),
    );
    const result = await cli.runCli([
      "wechat",
      "message",
      "send",
      "--operation-id",
      operation,
      "--to",
      target,
      "--text",
      "Payment report",
    ]);
    expect(submissions).toHaveLength(1);
    expect(result.code).toBe(1);
    expect(result.stdout).toBe("");
    expect(result.stderr).toContain("Operation: " + operation);
    expect(result.stderr).toContain("do not resend");
    expect(result.stderr).toContain(delivered);
    expect(result.stderr).toContain("Delivery unknown: " + uncertain);
  });
});

describe("WeChat history", () => {
  it("preserves provider IDs and time bounds, then reads a fresh page with defaults", async () => {
    const channelId = randomUUID();
    const before = randomUUID();
    const nextBefore = randomUUID();
    const oldest = "2026-05-01T00:00:00+08:00";
    const latest = "2026-05-02T00:00:00+08:00";
    const page = {
      channelId,
      nextBefore,
      historyScope: "okou_received_and_sent",
      messages: [
        {
          id: randomUUID(),
          providerMessageId: "98765432101234567890",
          direction: "outbound",
          status: "unknown",
          content: "Monthly results",
          quotedText: null,
          timestamp: "2026-05-01T12:00:00Z",
          attachments: [
            { id: "0", kind: "file", filename: "ledger.csv", size: 30 },
          ],
        },
      ],
    };
    const queries: unknown[] = [];
    cli.use(
      http.get(api + "/messages", ({ request }) => {
        queries.push(Object.fromEntries(new URL(request.url).searchParams));
        return HttpResponse.json(page);
      }),
    );
    const history = ["wechat", "message", "history", "--channel-id", channelId];
    const bounded = await cli.runCli([
      ...history,
      "--before",
      before,
      "--limit",
      "7",
      "--json",
      "--latest",
      latest,
      "--oldest",
      oldest,
    ]);
    expect(bounded.code).toBe(0);
    expect(JSON.parse(bounded.stdout)).toEqual(page);
    const plain = await cli.runCli(history);
    expect(plain.code).toBe(0);
    expect(queries).toEqual([
      { channelId, limit: "7", before, oldest, latest },
      { channelId, limit: "50" },
    ]);
    expect(plain.stdout).toContain("recorded by this Okou connection only");
    expect(plain.stdout).toContain("outbound  unknown");
    expect(plain.stdout).toContain("ledger.csv");
    expect(plain.stdout).toContain("--before " + nextBefore);
  });

  it.each([
    { field: "limit", value: "101" },
    { field: "oldest", value: "last week" },
    {
      field: "oldest",
      value: "2026-03-01T00:00:00Z",
      latest: "2026-02-01T00:00:00Z",
    },
    { field: "channelId", value: "bad-id" },
  ])(
    "rejects an invalid $field ($value) before requesting history",
    async ({ field, value, latest }) => {
      const args = [
        "wechat",
        "message",
        "history",
        "--channel-id",
        field === "channelId" ? value : randomUUID(),
      ];
      if (field !== "channelId") args.push("--" + field, value);
      if (latest) args.push("--latest", latest);
      let requested = false;
      cli.use(
        http.get(api + "/messages", () => {
          requested = true;
          return HttpResponse.error();
        }),
      );
      const result = await cli.runCli(args);
      expect(requested).toBe(false);
      expect(result.code).toBe(1);
      expect(result.stderr).toContain(field);
      expect(result.stdout).toBe("");
    },
  );
});

describe("WeChat input", () => {
  it("rejects a whitespace-only message without printing a receipt", async () => {
    const result = await cli.runCli([
      "wechat",
      "message",
      "send",
      "--to",
      randomUUID(),
      "--text",
      " \t ",
    ]);
    expect(result.code).toBe(1);
    expect(result.stderr).toContain("blank");
    expect(result.stdout).toBe("");
  });
});
