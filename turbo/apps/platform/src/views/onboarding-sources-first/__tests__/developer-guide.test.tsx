// @vitest-environment-options {"url":"https://app.okou.ai/","settings":{"disableIframePageLoading":true,"disableCSSFileLoading":true,"handleDisabledFileLoadingAsSuccess":true}}
import { billingStatusContract } from "@okouai/api-contracts/contracts/billing";
import {
  computerUseHostsContract,
  computerUseHostSchema,
} from "@okouai/api-contracts/contracts/computer-use";
import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  TestNode,
  type TestStream,
} from "@okouai/core/node-tunnel/__tests__/test-node";
import { screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";
import { mockDeviceDirectory } from "../../../__tests__/computer-directory-fixture.ts";
import { mockOnboardingDraft } from "../../../__tests__/mock-onboarding-draft.ts";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { now } from "../../../lib/time.ts";
import {
  billingPlanCapabilities,
  defaultBillingStatus,
} from "../../../mocks/handlers/api-billing.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { setPureBrowserIrohDialer$ } from "../../../signals/node-tunnel-transport.ts";
import {
  findAction,
  queryAction,
} from "../../okou-page/__tests__/connector-integrations-test-helpers.ts";
import {
  mockOnboardingConnectorCatalog,
  onboardingOAuth,
  onboardingSourceItem,
} from "./onboarding-catalog-test-helpers.ts";

const context = testContext();

async function start(
  path = "/onboarding?flow=developer",
  tier: "limited-free-1" | "pro" = "pro",
) {
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
  context.mocks.api(billingStatusContract.get, ({ respond }) => {
    return respond(200, {
      ...defaultBillingStatus(),
      tier,
      ...billingPlanCapabilities(tier),
    });
  });
  await setupPage({
    context,
    path,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.DeveloperTaskOnboarding]: true },
  });
}

const clientId = "test-user-123";

function mockComputers(names: Readonly<Record<string, "online" | "offline">>) {
  const rows = Object.entries(names).map(([displayName, status]) => {
    const id = crypto.randomUUID();
    const channelName = `computer-use-host:${clientId}:org:${id}:first`;
    context.mocks.ably.setPresenceMembers(
      channelName,
      status === "online" ? [clientId] : [],
    );
    return { id, displayName, status, presence: { channelName, clientId } };
  });
  mockDeviceDirectory(context, () => {
    return {
      devices: rows.map(({ id, displayName, presence }) => {
        return {
          id,
          displayName,
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [
            {
              id,
              kind: "desktop",
              displayName,
              lastSeenAt: null,
              presence,
              supportsTerminal: true,
              supportsAgent: true,
            },
          ],
        };
      }),
    };
  });
  context.mocks.api(computerUseHostsContract.get, ({ params, respond }) => {
    const row = rows.find((item) => {
      return item.id === params.hostId;
    });
    const lastSeenAt = "2026-11-03T16:30:00Z";
    return respond(
      200,
      computerUseHostSchema.parse({
        id: params.hostId,
        displayName: row?.displayName,
        status: row?.status,
        lastSeenAt,
        createdAt: lastSeenAt,
        appVersion: "1.10.0",
        osVersion: "macOS 15",
        supportedCapabilities: [],
        permissions: { accessibility: true, screenRecording: true },
      }),
    );
  });
  return rows;
}

interface AgentSession {
  readonly name: string;
  readonly agent: string;
  readonly cwd: string;
  readonly state: string;
  readonly resumable: boolean;
}

/** One computer that lists, installs and starts agent sessions. */
function mockAgentHost(initial: {
  readonly agents: readonly string[];
  readonly sessions: readonly AgentSession[];
}) {
  const row = mockComputers({ "Studio Mac": "online" })[0]!;
  const endpointId = "f".repeat(64);
  const sessionId = crypto.randomUUID();
  const ticketExp = Math.floor(now() / 1000) + 300;
  const publishers = new Set<(event: unknown) => Promise<void>>();
  let { agents, sessions } = initial;
  const catalog = () => {
    return { type: "agents", agents, sessions, canInstall: true };
  };
  context.mocks.browser.visibilityState("visible");
  context.mocks.api(remoteDevicesContract.agentHosts, ({ query, respond }) => {
    const reset = query.since === undefined;
    return respond(200, {
      reset,
      throughSeq: 1,
      more: false,
      upserts: reset
        ? [{ id: row.id, displayName: row.displayName, presence: row.presence }]
        : [],
      deletes: [],
    });
  });
  context.mocks.api(nodeTunnelContract.connectV3, ({ body, respond }) => {
    return respond(200, {
      service: "control",
      ticket: "ticket",
      ticketExp,
      target: {
        nodeId: body.deviceId,
        endpointId,
        relayUrls: ["https://wnam.relay.okou.site"],
        directAddrs: [],
      },
    });
  });
  context.mocks.api(nodeTunnelContract.authorizeStream, ({ respond }) => {
    const id = crypto.randomUUID();
    return respond(200, { id, ticket: `grant-${id}` });
  });
  async function serve(stream: TestStream) {
    await stream.accept();
    const body = stream.body();
    const reader = body.readable.getReader();
    const writer = body.writable.getWriter();
    const publish = (event: unknown) => {
      const payload = Buffer.from(JSON.stringify(event));
      const size = Buffer.alloc(4);
      size.writeUInt32BE(payload.length);
      return writer.write(Buffer.concat([size, payload]));
    };
    publishers.add(publish);
    for (;;) {
      const { value } = await reader.read();
      if (!value) {
        publishers.delete(publish);
        return;
      }
      const request = JSON.parse(Buffer.from(value).subarray(4).toString());
      if (request.type === "list") {
        await publish(catalog());
      }
      if (request.type === "install") {
        agents = [...agents, request.agent];
        await publish({ type: "installResult", success: true, agents });
      }
      if (request.type === "start") {
        const { name, agent, cwd } = request;
        sessions = [
          ...sessions,
          {
            name,
            agent,
            cwd,
            state: "idle",
            resumable: true,
          },
        ];
        await publish({
          type: "snapshot",
          id: crypto.randomUUID(),
          name,
          cols: 80,
          rows: 24,
        });
        for (const send of publishers) {
          await send(catalog());
        }
      }
    }
  }
  context.store.set(setPureBrowserIrohDialer$, ({ target }) => {
    const node = new TestNode({
      control() {
        return {
          type: "welcome",
          version: 3,
          endpointId,
          nodeId: target.nodeId,
          kind: "desktop",
          nodeVersion: "1.18.0",
          streamGrants: true,
          services: ["svc:control"],
          limits: { maxStreams: 4 },
          sessionId,
          ticketExp,
        };
      },
      open: serve,
    });
    return Promise.resolve({ link: node });
  });
  return row;
}

function session(name: string, state: string): AgentSession {
  return {
    name,
    agent: "claude",
    cwd: `~/Projects/${name}`,
    state,
    resumable: true,
  };
}

test("the web role choice keeps Work on standard onboarding", async () => {
  await start("/onboarding");
  await expect(findAction("button", "Continue")).resolves.toBeDisabled();
  click(await screen.findByText("Work"));
  click(await findAction("button", "Continue"));
  await expect(
    screen.findByRole("heading", { name: "What kind of work do you do?" }),
  ).resolves.toBeInTheDocument();
});

test("Builder replaces Developer and Back returns to the role choice", async () => {
  await start("/onboarding");
  click(await screen.findByText("Builder"));
  click(await findAction("button", "Continue"));
  await screen.findByText("What would you like to do first?");
  click(await findAction("button", "Back"));
  await expect(screen.findByText("Work")).resolves.toBeInTheDocument();
});

test("a free member sees the cloud computer first and can use the Okou model", async () => {
  await start(undefined, "limited-free-1");
  await screen.findByRole("heading", {
    name: "Claim your free cloud computer",
  });
  expect(queryAction("button", "Next")).not.toBeInTheDocument();
  expect(queryAction("button", "Skip")).not.toBeInTheDocument();
  click(await screen.findByText("Use Okou’s model on your cloud computer"));
  await screen.findByText("What would you like to do first?");
  click(await findAction("button", "Skip"));
  await screen.findByRole("textbox", { name: "Message" });
  expect(location.pathname + location.search).toBe("/");
});

test("a coding agent gets a prompt for the only computer that is online", async () => {
  mockComputers({ "Studio Mac": "online", "Old laptop": "offline" });
  const clipboard = context.mocks.browser.clipboardWriteText();
  await start();
  click(await screen.findByText("Control another computer"));
  click(await screen.findByText("Let my coding agent control it"));
  click(await findAction("tab", "Claude Code"));
  click(await findAction("button", "Copy command"));
  await waitFor(() => {
    expect(clipboard.writes).toStrictEqual([
      "claude mcp add --transport http okou https://okou.ai/mcp",
    ]);
  });
  click(await findAction("button", "Continue"));
  await expect(
    screen.findByRole("radio", { name: /Old laptop/ }),
  ).resolves.toHaveAttribute("aria-disabled", "true");
  await waitFor(() => {
    expect(screen.getByRole("radio", { name: /Studio Mac/ })).toBeChecked();
  });
  await screen.findByRole("heading", {
    name: "Which computer do you want to control?",
  });
  click(await findAction("button", "Get prompt"));
  await screen.findByRole("heading", { name: "Try a task on “Studio Mac”" });
  await expect(
    findAction("button", "Open this device"),
  ).resolves.toBeDisabled();
  click(await findAction("button", "Copy prompt"));
  await screen.findByText(
    "Paste the prompt into Claude Code when you’re ready.",
  );
  expect(clipboard.writes.at(-1)).toContain("Studio Mac");
  expect(location.search).not.toContain("Studio");
  await expect(findAction("button", "Open this device")).resolves.toBeEnabled();
  click(await findAction("tab", "Latest build"));
  await screen.findByText(/passed in 38 seconds/);
  await expect(
    findAction("button", "Open this device"),
  ).resolves.toBeDisabled();
});

test("setup waits only after the command is copied, and Back returns to the computers", async () => {
  mockComputers({ "Studio Mac": "offline" });
  context.mocks.browser.clipboardWriteText();
  await start(
    "/onboarding/experience?flow=developer&devGoal=remote&devMode=self&devStage=device",
  );
  await screen.findByText("Offline. Wake the computer and reopen Okou.");
  await expect(
    findAction("button", "Open this device"),
  ).resolves.toBeDisabled();
  click(await findAction("button", "Add another computer"));
  await screen.findByRole("heading", { name: "Connect another computer" });
  click(await findAction("tab", "Linux"));
  await screen.findByText("curl -fsSL https://node.okou.ai | sh");
  expect(screen.queryByText(/Waiting for your computer/)).toBeNull();
  click(await findAction("button", "Copy command"));
  await screen.findByText(/Waiting for your computer/);
  click(await findAction("button", "Back"));
  await expect(screen.findByText("Studio Mac")).resolves.toBeInTheDocument();
});

test("opening a computer finishes setup with that computer beside the chat", async () => {
  const id = mockComputers({ "Studio Mac": "online" })[0]!.id;
  await start(
    "/onboarding/experience?flow=developer&devGoal=remote&devMode=self&devStage=device",
  );
  await waitFor(() => {
    expect(screen.getByRole("radio", { name: /Studio Mac/ })).toBeChecked();
  });
  await screen.findByRole("heading", { name: "Studio Mac is ready" });
  // Opening it yourself ends here: role, task, who and computer.
  for (const bar of screen.getAllByRole("progressbar")) {
    expect(bar).toHaveAttribute("aria-valuenow", "4");
    expect(bar).toHaveAttribute("aria-valuemax", "4");
  }
  await expect(
    findAction("button", "Add another computer"),
  ).resolves.toBeInTheDocument();
  click(await findAction("button", "Open this device"));
  await waitFor(() => {
    expect(location.pathname).toBe("/");
  });
  const params = new URLSearchParams(location.search);
  expect(params.get("pnl_type")).toBe("node");
  expect(params.get("pnl_deviceId")).toBe(id);
});

test("a coding agent checks a running session without its name reaching the URL", async () => {
  mockAgentHost({
    agents: ["claude"],
    sessions: [session("checkout", "blocked"), session("dashboard", "working")],
  });
  await start(
    "/onboarding/experience?flow=developer&devGoal=phone&devMode=agent&devTool=codex&devStage=device",
  );
  await waitFor(() => {
    expect(screen.getByRole("radio", { name: /Studio Mac/ })).toBeChecked();
  });
  click(await findAction("button", "View sessions"));
  await screen.findByText("Needs input");
  await expect(findAction("button", "Get prompt")).resolves.toBeDisabled();
  click(await screen.findByRole("radio", { name: /checkout/ }));
  await waitFor(() => {
    expect(queryAction("button", "Get prompt")).toBeEnabled();
  });
  click(await findAction("button", "Get prompt"));
  await screen.findByRole("heading", { name: "Check on “checkout”" });
  await screen.findByText(
    /Claude Code session “checkout” in checkout on Studio Mac/,
  );
  expect(location.search).not.toContain("checkout");
});

test("a first session starts from a folder and is ready to open", async () => {
  const row = mockAgentHost({ agents: [], sessions: [] });
  await start(
    "/onboarding/experience?flow=developer&devGoal=phone&devMode=self&devStage=device",
  );
  await waitFor(() => {
    expect(screen.getByRole("radio", { name: /Studio Mac/ })).toBeChecked();
  });
  click(await findAction("button", "View sessions"));
  await screen.findByText("No sessions yet");
  click(await findAction("button", "Start an agent session"));
  const dialog = await screen.findByRole("dialog", {
    name: "Start an agent session",
  });
  click(await findAction("button", "Install Codex"));
  const folder = await within(dialog).findByLabelText("Working folder");
  const submit = await findAction("button", "Start session");
  expect(submit).toBeDisabled();
  await fill(folder, "~/Projects/website");
  const name = within(dialog).getByLabelText("Session name");
  expect(name).toHaveAttribute("placeholder", "website");
  await fill(name, "Website");
  await within(dialog).findByText(/Start with a lowercase letter/);
  expect(submit).toBeDisabled();
  await fill(name, "");
  await waitFor(() => {
    expect(submit).toBeEnabled();
  });
  click(submit);
  await waitFor(() => {
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });
  await waitFor(() => {
    expect(screen.getByRole("radio", { name: /website/ })).toBeChecked();
  });
  click(await findAction("button", "Open this session"));
  await waitFor(() => {
    expect(location.pathname).toBe("/");
  });
  const params = new URLSearchParams(location.search);
  expect(params.get("pnl_deviceId")).toBe(row.id);
  expect(params.get("pnl_tool")).toBe("agent");
  expect(params.get("pnl_agentSession")).toBe("website");
});

test("a connected app goes straight to a prompt", async () => {
  mockOnboardingConnectorCatalog(context, [
    onboardingSourceItem({
      slug: "github",
      label: "GitHub",
      description: "Review changes",
      hasAccount: true,
    }),
    onboardingSourceItem({
      slug: "slack",
      label: "Slack",
      description: "Discuss changes",
      hasAccount: false,
    }),
  ]);
  context.mocks.browser.clipboardWriteText();
  await start();
  click(await screen.findByText("Use my apps in a coding agent"));
  click(await findAction("tab", "Cursor"));
  await screen.findByText(/mcpServers/);
  click(await findAction("button", "Continue"));
  click(await screen.findByLabelText("Connect Slack"));
  await screen.findByRole("dialog", { name: "Connect Slack to Okou?" });
  click(await findAction("button", "Close"));
  await waitFor(() => {
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });
  click(await screen.findByText("GitHub"));
  await screen.findByRole("heading", { name: "Try GitHub in Cursor" });
  click(await findAction("tab", "Failed checks"));
  await screen.findByText(/most recent failed check/);
  click(await findAction("button", "Copy prompt"));
  await screen.findByText(/Paste the prompt into Cursor/);
  click(await findAction("button", "Open Okou"));
  await screen.findByRole("textbox", { name: "Message" });
  expect(location.pathname + location.search).toBe("/");
});

test("an app opens its prompt once authorization completes", async () => {
  const auth = onboardingOAuth(context, "github", "GitHub");
  await start(
    "/onboarding/experience?flow=developer&devGoal=apps&devTool=claude&devStage=apps",
  );
  click(await screen.findByLabelText("Connect GitHub"));
  await screen.findByRole("dialog", { name: "Connect GitHub to Okou?" });
  click(await findAction("button", "Connect GitHub"));
  await waitFor(() => {
    expect(auth.popup.location.href).toBe(auth.url);
  });
  expect(queryAction("button", "Copy prompt")).not.toBeInTheDocument();
  auth.authorize();
  await screen.findByRole("heading", { name: "Try GitHub in Claude Code" });
});

test("a reload without the earlier choice returns to the step that asks for it", async () => {
  mockComputers({ "Studio Mac": "online" });
  await start(
    "/onboarding/experience?flow=developer&devGoal=remote&devStage=prompt",
  );
  await expect(
    screen.findByRole("heading", { name: "Studio Mac is ready" }),
  ).resolves.toBeInTheDocument();
});

test("a saved plan still resumes computer setup when the task switch is enabled", async () => {
  mockOnboardingDraft(context, {
    step: "ready",
    answers: {
      flow: "developer",
      industry: null,
      experienced: false,
      provider: null,
      startingPromptDraft: "",
      startingPromptKey: "",
      startingPromptOutput: null,
      recommendationJobId: null,
      recommendationStartedAt: null,
    },
  });
  await start("/onboarding");
  await screen.findByRole("heading", { name: "Connect your computer" });
  expect(location.pathname).toBe("/onboarding/ready");
  expect(
    screen.queryByText("What would you like to do first?"),
  ).not.toBeInTheDocument();
});
