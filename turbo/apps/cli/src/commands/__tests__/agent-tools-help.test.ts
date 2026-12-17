import type { Command, OutputConfiguration } from "commander";
import { afterEach, afterAll, describe, expect, it, vi } from "vitest";

import { chatCommand } from "../chat";
import { connectorCommand } from "../connector";
import { createGenerateCommand } from "../generate";
import { hostCommand } from "../host";
import { mailCommand } from "../mail";
import { presentationCommand as presentationRenderCommand } from "../presentation";
import { presentationTemplateCommand } from "../presentation-template";
import { resourceCommand } from "../resource";
import { webCommand } from "../web";
import { workflowCommand } from "../workflow";

const generateCommand = createGenerateCommand();

const exit = vi.spyOn(process, "exit").mockImplementation((() => {
  throw new Error("CLI exit");
}) as never);

function nestedCommand(root: Command, path: readonly string[]): Command {
  return path.reduce((parent, name) => {
    const child = parent.commands.find((command) => {
      return command.name() === name || command.aliases().includes(name);
    });
    if (!child) {
      throw new Error(`Missing command ${[root.name(), ...path].join(" ")}`);
    }
    return child;
  }, root);
}

async function helpFor(
  root: Command,
  path: readonly string[] = [],
): Promise<string> {
  const target = nestedCommand(root, path);
  const previous: OutputConfiguration = target.configureOutput();
  let output = "";
  target.configureOutput({
    ...previous,
    writeOut: (text) => {
      output += text;
    },
  });
  try {
    await expect(
      root.parseAsync([...path, "--help"], { from: "user" }),
    ).rejects.toThrow("CLI exit");
  } finally {
    target.configureOutput(previous);
  }
  return output.replace(/\s+/gu, " ").trim();
}

afterEach(() => {
  process.exitCode = 0;
  exit.mockClear();
});

afterAll(() => {
  exit.mockRestore();
});

describe("agent-facing operational CLI help", () => {
  it("keeps connector account and permission recovery on exact diagnosed values", async () => {
    const root = await helpFor(connectorCommand);
    expect(root).toContain("exact returned connectionId");
    expect(root).toContain("Diagnose the exact failed URL and method");
    expect(root).toContain("Requesting approval does not grant access");
    expect(root).toContain(
      "Use provider OAuth scopes only in the provider's authorization flow",
    );
    expect(root).toContain(
      "Web Chat permission requests require --callback-prompt",
    );
    expect(root).toContain("Use --batch-file for multiple permissions");

    const accounts = await helpFor(connectorCommand, ["account", "list"]);
    expect(accounts).toContain(
      "Use the exact connectionId returned for the connector",
    );
    expect(accounts).toContain("account already admitted to the current Run");

    const connect = await helpFor(connectorCommand, ["connect"]);
    expect(connect).toContain("--json to inspect Chat allowance");

    const oauth = await helpFor(connectorCommand, ["oauth", "start"]);
    expect(oauth).toContain("--json to inspect Chat allowance");
    expect(oauth).toContain("Return the authorization URL verbatim");

    const disconnect = await helpFor(connectorCommand, [
      "account",
      "disconnect",
    ]);
    expect(disconnect).toContain("connector account impact");
    expect(disconnect).toContain("supplying the API token again");

    const check = await helpFor(connectorCommand, ["check"]);
    expect(check).toContain("omit query strings and fragments");
    expect(check).toContain("okou whoami --permissions");
    expect(check).toContain("missing_scope or needed");
    expect(check).toContain(
      "generating an approval link does not grant access",
    );

    const request = await helpFor(connectorCommand, ["permission-request"]);
    expect(request).toContain("Use one approval link per turn");
    expect(request).toContain("verbatim with all query parameters");
  });

  it("explains independent chat runs and durable workflow automation", async () => {
    const create = await helpFor(chatCommand, ["create"]);
    expect(create).toContain("does not start a run");
    expect(create).toContain("first message must be self-contained");

    const send = await helpFor(chatCommand, ["send"]);
    expect(send).toContain("without waiting for a run to start or finish");
    expect(send).toContain("appear later in the thread as a rejected message");

    const messages = await helpFor(chatCommand, ["messages"]);
    expect(messages).toContain("point-in-time read/sync");
    expect(messages).toContain("not one run ID");
    expect(messages).toContain("workflow's automation thread");

    const workflow = await helpFor(workflowCommand);
    expect(workflow).toContain("persist a durable workflow through the API");
    expect(workflow).toContain("--dir uploads supplementary files only");
    expect(workflow).toContain("will not persist or sync back");
    expect(workflow).toContain("ScheduleWakeup");

    const automation = await helpFor(workflowCommand, ["automation"]);
    expect(automation).toContain("case-insensitive * wildcard");
    expect(automation).toContain("rather than resuming the watched run");
    expect(automation).toContain("until disabled or removed");
  });

  it("routes generation, artifact delivery, template preparation, and mail review", async () => {
    const generate = await helpFor(generateCommand);
    expect(generate).toContain("attached generation template");
    expect(generate).toContain(
      'run "okou generate <type> --help" directly before execution',
    );
    expect(generate).toContain(
      "reuse help already read for the same CLI version and context",
    );
    expect(generate).toContain(
      "only when provider or registry discovery is needed",
    );
    expect(generate).toContain(
      "use --provider <name> directly when the type supports it",
    );
    expect(generate).not.toContain("list every available provider");
    expect(generate).toContain(
      "Music, text, code, and document use connectors",
    );
    expect(generate).toContain("durable job receipt immediately by default");
    expect(generate).toContain(
      'use "okou generate image ... --wait" explicitly',
    );
    expect(generate).toContain(
      "retrieve and deliver the final artifact before marking the task complete",
    );
    expect(generate).toContain(
      "a queued/running receipt is not a completed image",
    );
    expect(generate).toContain("Never submit a duplicate to check progress");
    expect(generate).toContain(
      "For other Okou generations, wait for completion and use the returned artifact",
    );

    const image = await helpFor(generateCommand, ["image"]);
    expect(image).toContain("Returns the generation ID and status immediately");
    expect(image).toContain("use image --wait explicitly");
    expect(image).toContain(
      "retrieve and deliver the final artifact before marking the task complete",
    );
    expect(image).toContain("never regenerate to check progress");
    const get = await helpFor(generateCommand, ["get"]);
    expect(get).toContain("without waiting or submitting another job");
    expect(get).toContain("--refresh");
    expect(get).toContain("Advance this job once before querying");
    expect(get).toContain("--out <path>");

    const connectorGeneration = await helpFor(generateCommand, ["text"]);
    expect(connectorGeneration).toContain(
      "Use --provider <connector-name> to get skill-invocation guidance",
    );
    expect(connectorGeneration).toContain(
      "run with no flags to see every available provider",
    );

    const upload = await helpFor(webCommand, ["upload-file"]);
    expect(upload).toContain("does not publish a static site");
    expect(upload).toContain("Avoid duplicate delivery");

    const host = await helpFor(hostCommand);
    expect(host).toContain("does not deploy a long-running backend");
    expect(host).toContain("--artifact-kind presentation-html");
    expect(host).toContain("user-facing artifact view");

    const pull = await helpFor(resourceCommand, ["pull"]);
    expect(pull).toContain(
      "Pull the guide first with `okou resource pull skill:presentation-reverse-template --dir ./generated/resources`",
    );
    expect(pull).toContain(
      "read `./generated/resources/reverse-template/SKILL.md`",
    );
    expect(pull).toContain("including its page-rendering and publish steps");

    const screenshot = await helpFor(presentationRenderCommand, ["screenshot"]);
    expect(screenshot).toContain("uploads and publishes nothing");
    expect(screenshot).toContain(
      "independent of okou presentation-template publish",
    );

    const publish = await helpFor(presentationTemplateCommand, ["publish"]);
    expect(publish).toContain("publish step, not page rendering");
    expect(publish).toContain("okou presentation screenshot");

    const mail = await helpFor(mailCommand, ["link"]);
    expect(mail).toContain("does not create, update, or send email");
    expect(mail).toContain("do not add a mail callback prompt");
    expect(mail).toContain("verify the provider reports the email as sent");
    expect(mail).toContain("Gmail: the SENT label");
  });
});
