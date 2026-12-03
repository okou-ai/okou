import { beforeEach, expect, it, vi } from "vitest";
import { http, HttpResponse } from "msw";
import { server } from "../../../mocks/server";
import { whatsappCommand } from "../index";

const output = vi.spyOn(console, "log").mockImplementation(() => {});
const errors = vi.spyOn(console, "error").mockImplementation(() => {});
vi.spyOn(process, "exit").mockImplementation(() => {
  throw new Error("process.exit called");
});
beforeEach(() => {
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  vi.stubEnv("OKOU_TOKEN", "test-token");
  for (const command of whatsappCommand.commands.flatMap((parent) => {
    return parent.commands;
  })) {
    command.setOptionValue("taskCompleted", false);
    command.setOptionValue("json", false);
    command.setOptionValue("to", "me");
  }
});

it("prints all WhatsApp part receipts as one JSON envelope", async () => {
  let requestBody: unknown;
  server.use(
    http.post(
      "http://localhost:3000/api/integrations/whatsapp/message",
      async ({ request }) => {
        requestBody = await request.json();
        return HttpResponse.json({
          channel: "whatsapp",
          toNumber: "+4915123456789",
          messages: [{ id: "part-1" }, { id: "part-2" }],
        });
      },
    ),
  );
  await whatsappCommand.parseAsync([
    "node",
    "cli",
    "message",
    "send",
    "--to",
    "me",
    "--text",
    "Hello",
    "--json",
  ]);
  expect(requestBody).toEqual({ text: "Hello" });
  expect(JSON.parse(output.mock.calls.flat().join("\n"))).toEqual({
    integration: "whatsapp",
    chatId: "+4915123456789",
    messages: [
      { id: "part-1", url: null },
      { id: "part-2", url: null },
    ],
  });
});

it("rejects an arbitrary recipient instead of borrowing another connection", async () => {
  await expect(
    whatsappCommand.parseAsync([
      "node",
      "cli",
      "message",
      "send",
      "--to",
      "+12025550123",
      "--text",
      "Hello",
    ]),
  ).rejects.toThrow("process.exit called");
  expect(errors).toHaveBeenCalledWith(
    expect.stringContaining("only go to your independently verified WhatsApp"),
  );
});

it.each([true, false])(
  "reports the actual task-completion send mode (template=%s)",
  async (template) => {
    let requestBody: unknown;
    server.use(
      http.post(
        "http://localhost:3000/api/integrations/whatsapp/message",
        async ({ request }) => {
          requestBody = await request.json();
          return HttpResponse.json({
            channel: "whatsapp",
            toNumber: "+4915123456789",
            messages: [{ id: "completion-receipt" }],
            ...(template ? { template: "okou_task_completed" } : {}),
          });
        },
      ),
    );
    await whatsappCommand.parseAsync([
      "node",
      "cli",
      "message",
      "send",
      "--text",
      "Your report is ready",
      "--task-completed",
      "--json",
    ]);
    expect(requestBody).toEqual({
      text: "Your report is ready",
      taskCompleted: true,
    });
    expect(JSON.parse(output.mock.calls.flat().join("\n"))).toEqual({
      integration: "whatsapp",
      chatId: "+4915123456789",
      messages: [{ id: "completion-receipt", url: null }],
      ...(template ? { template: "okou_task_completed" } : {}),
    });
  },
);

it("identifies a template notification instead of claiming the original text was sent", async () => {
  server.use(
    http.post("http://localhost:3000/api/integrations/whatsapp/message", () => {
      return HttpResponse.json({
        channel: "whatsapp",
        toNumber: "+4915123456789",
        messages: [{ id: "template-receipt" }],
        template: "okou_task_completed",
      });
    }),
  );
  await whatsappCommand.parseAsync([
    "node",
    "cli",
    "message",
    "send",
    "--text",
    "Done",
    "--task-completed",
  ]);
  expect(output.mock.calls.flat().join("\n")).toContain(
    "Task notification accepted",
  );
  expect(output.mock.calls.flat().join("\n")).toContain(
    "original text was not sent",
  );
});

it.each([
  [502, "WHATSAPP_SEND_FAILED"],
  [429, "AGENTPHONE_RATE_LIMITED"],
] as const)(
  "preserves accepted receipts and unknown delivery in JSON when a later part fails (%i)",
  async (status, code) => {
    let attempts = 0;
    server.use(
      http.post(
        "http://localhost:3000/api/integrations/whatsapp/message",
        () => {
          attempts += 1;
          return HttpResponse.json(
            {
              acceptedMessages: [{ id: "accepted-part" }],
              delivery: "unknown",
              error: {
                code,
                ...(status === 429 && { retryAfterSeconds: 25 }),
                message:
                  "The latest send has an unknown outcome. Do not retry automatically.",
              },
            },
            { status },
          );
        },
      ),
    );
    await expect(
      whatsappCommand.parseAsync([
        "node",
        "cli",
        "message",
        "send",
        "--text",
        "Long message",
        "--json",
      ]),
    ).rejects.toThrow("process.exit called");
    expect(attempts).toBe(1);
    expect(JSON.parse(output.mock.calls.flat().join("\n"))).toEqual({
      integration: "whatsapp",
      messages: [{ id: "accepted-part", url: null }],
      delivery: "unknown",
      error: {
        code,
        ...(status === 429 && { retryAfterSeconds: 25 }),
        message: expect.stringContaining("Do not retry"),
        status,
      },
    });
  },
);

it("reports an unconfirmed transport rate limit when a gateway returns plain text", async () => {
  let attempts = 0;
  server.use(
    http.post("http://localhost:3000/api/integrations/whatsapp/message", () => {
      attempts += 1;
      return HttpResponse.text("Too many requests", { status: 429 });
    }),
  );
  await expect(
    whatsappCommand.parseAsync([
      "node",
      "cli",
      "message",
      "send",
      "-t",
      "hello",
      "--json",
    ]),
  ).rejects.toThrow("process.exit");
  expect(attempts).toBe(1);
  expect(JSON.parse(output.mock.calls.flat().join("\n"))).toMatchObject({
    messages: [],
    delivery: "unknown",
    error: { code: "RATE_LIMITED", status: 429 },
  });
});
