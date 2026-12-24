import { randomUUID } from "node:crypto";
import { readFile, rm, writeFile } from "node:fs/promises";
import { createServer } from "node:net";
import { join } from "node:path";
import { http, HttpResponse } from "msw";
import { expect, it, onTestFinished, vi } from "vitest";
import { testContext } from "../../../test/cli-context";
import { pluginInput } from "../../../test/fixtures/agent-browser-plugin";
import { capturedRunToken } from "../../../test/fixtures/captured-run-token";
import { guestStreams } from "../../../test/fixtures/guest-streams";
import { endpointId, target, tickets } from "../../__tests__/forwarding";

const cli = testContext();

it("explains the plugin payload without connecting to Chrome", async () => {
  using _stdin = pluginInput("help", {});
  const result = await cli.runCli(["browser", "__plugin"]);
  expect(JSON.parse(result.stdout)).toMatchObject({
    protocol: "agent-browser.plugin.v1",
    success: true,
    usage: expect.arrayContaining([
      expect.stringContaining(
        "agent-browser plugin run okou capabilities.get --payload",
      ),
    ]),
  });
});

it.each([
  [
    "credential.read",
    { connectionId: randomUUID(), profileId: randomUUID() },
    "command.run",
  ],
  [
    "command.run",
    { connectionId: randomUUID(), args: { query: "sensitive" } },
    "profileId",
  ],
  [
    "command.run",
    {
      connectionId: randomUUID(),
      profileId: randomUUID(),
      args: { query: "sensitive" },
      output: "wrong",
    },
    "profileId",
  ],
])(
  "rejects invalid %s requests without printing their data",
  async (capability, request, error) => {
    using _stdin = pluginInput("history.search", request, capability);
    const result = await cli.runCli(["browser", "__plugin"]);
    expect(JSON.parse(result.stdout)).toMatchObject({
      success: false,
      error: expect.stringContaining(error),
    });
    expect(result.stdout + result.stderr).not.toContain("sensitive");
  },
);

it.each([
  "complete",
  "denied",
  "wrong reference",
  "truncated",
  "stopped",
  "profile discovery",
  "upload",
])(
  "uses the selected Chrome profile for transfers and discovery (%s)",
  async (scenario) => {
    const run = randomUUID();
    const connectionId = randomUUID();
    const profileId = randomUUID();
    const nodeId = randomUUID();
    const download = randomUUID();
    const path = "/Downloads/private report.txt";
    const out = join(await cli.directory(), "copy.txt");
    const ticketExp = Math.floor(Date.now() / 1000) + 300;
    const issued: unknown[] = [];
    const requests: unknown[] = [];
    const guest = createServer().listen("/tmp/okou-node-" + run + ".sock");
    onTestFinished(async () => {
      guest.close();
      await rm("/tmp/okou-computers-" + run, { recursive: true, force: true });
    });
    vi.stubEnv(
      "OKOU_TOKEN",
      capturedRunToken(["computer-use:shell:write"], run),
    );
    cli.use(
      http.post(tickets, async ({ request }) => {
        issued.push(await request.json());
        if (scenario === "denied" && issued.length === 2)
          return HttpResponse.json(
            { error: { code: "FORBIDDEN", message: "Access denied" } },
            { status: 403 },
          );
        guestStreams(
          run,
          {
            control: () => {
              return {
                type: "welcome",
                version: 3,
                endpointId,
                nodeId,
                kind: "desktop",
                nodeVersion: "1.8.0",
                sessionId: randomUUID(),
                ticketExp,
                services: ["svc:control"],
                limits: { maxStreams: 128 },
              };
            },
            async open(stream, route) {
              await stream.accept();
              if (route.operation === "chrome") {
                requests.push(await stream.readHeader());
                if (scenario === "upload") {
                  await stream.sendHeader({ next: "write", offset: 0 });
                  requests.push(await stream.readControl());
                  await stream.sendHeader({ result: { attached: true } });
                  return;
                }
                if (scenario === "profile discovery") {
                  await stream.sendHeader({
                    result: {
                      usage: ["Use element.click and page.screenshot."],
                      operations: {
                        "history.search": "query",
                        "downloads.deliver": "download",
                        "tabs.readMany": "tabs",
                        "element.click": "tab",
                        "page.screenshot": "tab",
                        "input.key": "tab key",
                      },
                    },
                  });
                  return;
                }
                await stream.sendHeader({
                  next: "download",
                  download: {
                    ref:
                      scenario === "wrong reference" ? randomUUID() : download,
                    path,
                    size: 5,
                  },
                });
                const ack = await stream.readControl();
                if (!ack) return;
                requests.push(ack);
                await stream.sendHeader(
                  scenario === "stopped"
                    ? { error: "Request stopped." }
                    : { result: { size: 5, mime: "application/octet-stream" } },
                );
                return;
              }
              const { readable, writable } = stream.body();
              requests.push(
                (await new Response(readable).text()).split("\r\n")[0],
              );
              const file = scenario === "truncated" ? "no" : "notes";
              await new Blob([
                "HTTP/1.1 200 OK\r\nContent-Length: " +
                  file.length +
                  "\r\n\r\n" +
                  file,
              ])
                .stream()
                .pipeTo(writable);
            },
          },
          guest,
        );
        return HttpResponse.json({
          target: target(nodeId),
          service: "control",
          ticket: "control-ticket",
          ticketExp,
        });
      }),
    );
    const chrome = { connectionId, services: ["svc:chrome"] };
    if (scenario === "upload") {
      const field = randomUUID();
      await writeFile(out, "notes");
      using _stdin = pluginInput("uploads.attach", {
        connectionId,
        profileId,
        args: { field },
        file: out,
      });
      const result = await cli.runCli(["browser", "__plugin"]);
      expect(JSON.parse(result.stdout)).toMatchObject({
        success: true,
        result: { attached: true },
      });
      expect(issued).toEqual([chrome]);
      expect(requests).toEqual([
        {
          kind: "action",
          profileId,
          op: "uploads.attach",
          args: { field, file: { name: "copy.txt", size: 5 } },
        },
        { offset: 0, chunk: Buffer.from("notes").toString("base64") },
      ]);
      return;
    }
    if (scenario === "profile discovery") {
      using _stdin = pluginInput("capabilities.get", {
        connectionId,
        profileId,
      });
      const catalog = await cli.runCli(["browser", "__plugin"]);
      expect(catalog.code, catalog.stderr).toBe(0);
      expect(catalog.stdout).toContain("agent-browser --session");
      expect(catalog.stdout).not.toContain("element.click");
      expect(catalog.stdout).not.toContain("page.screenshot");
      expect(JSON.parse(catalog.stdout)).toEqual({
        protocol: "agent-browser.plugin.v1",
        success: true,
        op: "capabilities.get",
        connectionId,
        profileId,
        result: {
          usage: expect.arrayContaining([
            expect.stringContaining("task.status"),
          ]),
          operations: {
            "history.search": "query",
            "downloads.deliver": "download",
          },
        },
      });
      return;
    }
    using _stdin = pluginInput("downloads.deliver", {
      connectionId,
      profileId,
      args: { download },
      out,
    });
    const result = await cli.runCli(["browser", "__plugin"]);
    const fs = { connectionId, services: ["svc:fs"] };
    expect(issued, result.stderr).toEqual(
      scenario === "wrong reference" ? [chrome] : [chrome, fs],
    );
    expect(result.stdout + result.stderr).not.toContain(path);
    if (scenario === "complete") {
      expect(result.code, result.stderr).toBe(0);
      expect(JSON.parse(result.stdout)).toMatchObject({
        success: true,
        connectionId,
        profileId,
        op: "downloads.deliver",
        result: { path: out, size: 5 },
      });
      expect(await readFile(out, "utf8")).toBe("notes");
      expect(requests).toEqual([
        {
          kind: "action",
          profileId,
          op: "downloads.deliver",
          args: { download },
        },
        "GET /v1/fs/read?path=" + encodeURIComponent(path) + " HTTP/1.1",
        { offset: 5 },
      ]);
    } else {
      expect(JSON.parse(result.stdout)).toMatchObject({
        success: false,
        error: expect.any(String),
      });
      if (scenario === "denied")
        expect(result.stdout).toContain("Access denied");
      if (scenario === "wrong reference")
        expect(result.stdout).toContain("reference changed");
      if (scenario === "truncated")
        expect(result.stdout).toContain("Incomplete Chrome download");
      if (scenario === "stopped")
        expect(result.stdout).toContain("Request stopped");
      await expect(readFile(out)).rejects.toMatchObject({ code: "ENOENT" });
    }
  },
);
