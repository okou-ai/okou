import { mockDeviceDirectory } from "../../../__tests__/computer-directory-fixture.ts";
import { changeThreadActivity } from "../../../mocks/mock-helpers.ts";
import { customConnectorsContract } from "@okouai/api-contracts/contracts/custom-connectors";
import { connectorAccountFixture } from "../../../mocks/handlers/connector-account-fixtures.ts";
import {
  customConnector,
  mockSavedConnectorAccounts,
} from "./connector-page-test-helpers.ts";
import {
  createRemoteDeviceApprovalHelpers,
  deviceId as computer,
} from "./remote-device-approval-test-helpers.ts";
import { billingStatusContract } from "@okouai/api-contracts/contracts/billing";
import {
  billingPlanCapabilities,
  defaultBillingStatus,
} from "../../../mocks/handlers/api-billing.ts";
import { chatThreadEstimatesContract } from "@okouai/api-contracts/contracts/chat-threads";
import { chatThreadActivitySummaryContract } from "@okouai/api-contracts/contracts/chat-thread-activity-summary";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type {
  LiveRunDiagnostics,
  RunActivity,
} from "@okouai/api-contracts/validators/run-diagnostics";
import {
  mockTunnelNode,
  type PublicationRejection,
} from "../../../__tests__/node-tunnel-fixture.ts";
import userEvent from "@testing-library/user-event";
import { threadNodeContract } from "@okouai/api-contracts/contracts/node-tunnel";
import { act, screen, waitFor, within } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import {
  click,
  fill,
  setupPage,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import { mockMonotonicNow, mockNow, now } from "../../../lib/time.ts";
import { initSentry, setupSentryLogger } from "../../../lib/sentry.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import type { MockChatEventInput } from "./chat-event-test-helpers.ts";
import {
  findEnabledButton,
  assistantEvent,
  completedEvent,
  createChatRunFixtures,
  promptEvent,
  publishRunUpdate,
  usageEvent,
  creditUsage,
  RUN_PATH,
  RUN_THREAD_ID,
  queryButton,
} from "./chat-run-test-fixtures.ts";
const context = testContext();
function historyControls(pane: HTMLElement) {
  return queryAllByRoleFast("button", pane).filter((button) => {
    return /^(Expand|Collapse) work history$/u.test(
      button.getAttribute("aria-label") ?? "",
    );
  });
}
function input(runId: string, seqId: number, text: string, createdAt?: string) {
  return promptEvent({
    id: crypto.randomUUID(),
    runId,
    seqId,
    text,
    createdAt,
  });
}
function output(
  runId: string,
  seqId: number,
  text: string,
  createdAt?: string,
) {
  return assistantEvent({
    id: crypto.randomUUID(),
    runId,
    seqId,
    text,
    createdAt,
  });
}
function end(runId: string, seqId: number, createdAt?: string) {
  return completedEvent({ id: crypto.randomUUID(), runId, seqId, createdAt });
}
async function show(events: MockChatEventInput[], activeRunIds: string[] = []) {
  const service = createChatRunFixtures(context).installRunChat({
    chatEvents: events,
    activeRunIds,
  });
  await setupPage({ context, path: RUN_PATH, host: "app.okou.ai" });
  return service;
}
function transcript(text: HTMLElement) {
  const pane = text.closest<HTMLElement>("[data-chat-thread-container-id]");
  if (!pane) {
    throw new Error("Expected message in conversation");
  }
  return pane;
}
test("chat-run-history-002 expanding the first outline reveals only its own work", async () => {
  const first = crypto.randomUUID(),
    second = crypto.randomUUID();
  await show([
    input(first, 1, "Plan phase one"),
    output(first, 2, "Collected requirements"),
    output(first, 3, "Phase one outline"),
    input(first, 4, "Refine phase one"),
    output(first, 5, "Rechecked totals"),
    output(first, 6, "Phase one revision"),
    end(first, 7),
    input(second, 8, "Plan phase two"),
    output(second, 9, "Compared alternatives"),
    output(second, 10, "Phase two outline"),
    end(second, 11),
  ]);
  const anchor = await screen.findByText("Phase one outline");
  const pane = transcript(anchor);
  const toggle = queryAllByRoleFast("button", pane)
    .filter((el) => {
      return (
        el.getAttribute("aria-label") === "Expand work history" &&
        Boolean(
          el.compareDocumentPosition(anchor) & Node.DOCUMENT_POSITION_FOLLOWING,
        )
      );
    })
    .at(-1);
  expect(toggle).toHaveAttribute("aria-expanded", "false");
  expect(within(pane).queryByText("Collected requirements")).toBeNull();
  click(toggle!);
  const step = await within(pane).findByText("Collected requirements");
  expect(
    within(pane).getByText("Plan phase one").compareDocumentPosition(step) &
      Node.DOCUMENT_POSITION_FOLLOWING,
  ).toBeTruthy();
  expect(
    step.compareDocumentPosition(anchor) & Node.DOCUMENT_POSITION_FOLLOWING,
  ).toBeTruthy();
  expect(within(pane).queryByText("Rechecked totals")).toBeNull();
  expect(within(pane).queryByText("Compared alternatives")).toBeNull();
});
test("The final reply keeps expanded work in order and the history toggle focused", async () => {
  const run = crypto.randomUUID();
  const service = await show(
    [
      input(run, 1, "Audit the invoice"),
      output(run, 2, "Checked quantities"),
      output(run, 3, "Compared prices"),
    ],
    [run],
  );
  const pane = transcript(await screen.findByText("Compared prices"));
  const view = within(pane);
  click(await findEnabledButton("Expand work history", pane));
  await view.findByText("Checked quantities");
  const collapse = await findEnabledButton("Collapse work history", pane);
  collapse.focus();
  service.completeRun("Invoice verified");
  await view.findByText("Invoice verified");
  expect(queryButton("Collapse work history", pane)).toHaveFocus();
  expect(
    view
      .getAllByText(/^(Checked quantities|Compared prices|Invoice verified)$/u)
      .map((message) => {
        return message.textContent;
      }),
  ).toStrictEqual([
    "Checked quantities",
    "Compared prices",
    "Invoice verified",
  ]);
  click(collapse);
  await findEnabledButton("Expand work history", pane);
  expect(view.queryByText("Checked quantities")).toBeNull();
  expect(view.queryByText("Compared prices")).toBeNull();
  expect(view.getByText("Invoice verified")).toBeInTheDocument();
});
test("chat-run-history-003 an active answer has one work label and thinking continues", async () => {
  const run = crypto.randomUUID();
  await show(
    [
      input(run, 1, "Check the first shipment"),
      output(run, 2, "Shipment A is accounted for"),
    ],
    [run],
  );
  const pane = transcript(
    await screen.findByText("Shipment A is accounted for"),
  );
  await waitFor(() => {
    expect(pane.querySelector("[data-thinking-indicator]")).toBeVisible();
    expect(within(pane).getAllByText(/^Working for /)).toHaveLength(1);
  });
  expect(historyControls(pane)).toHaveLength(0);
});
async function showEstimate(
  kind: "image" | "website" | "presentation",
  seconds: number,
  credits: number,
  elapsed = 30,
) {
  const runId = crypto.randomUUID();
  const at = (ago: number) => {
    return new Date(now() - ago * 1000).toISOString();
  };
  const service = createChatRunFixtures(context).installRunChat({
    selectedModel: null,
    runUsage: {
      [runId]: creditUsage(83, [
        {
          kind: "model",
          credits: 83,
          providers: [{ provider: "auto", credits: 83 }],
        },
      ]),
    },
    chatEvents: [
      input(runId, 1, "Create a " + kind, at(elapsed)),
      output(runId, 2, "Choosing a palette", at(elapsed - 5)),
      ...(kind === "image"
        ? []
        : [output(runId, 3, "Setting up the layout", at(elapsed - 10))]),
    ],
    activeRunIds: [runId],
  });
  context.mocks.api(chatThreadEstimatesContract.read, ({ respond }) => {
    return respond(200, {
      runs: [
        {
          runId,
          kind,
          pages: kind === "presentation" ? 10 : null,
          images: kind === "image" ? seconds / 150 : 0,
          estimatedSeconds: seconds,
          estimatedCredits: credits,
        },
      ],
    });
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.RunEstimate]: true },
  });
  return service;
}
test("an active run keeps its work timer without subscribing to disabled estimates", async () => {
  const runId = crypto.randomUUID();
  const start = new Date(now() - 10_000).toISOString();
  createChatRunFixtures(context).installRunChat({
    selectedModel: null,
    chatEvents: [
      input(runId, 1, "Create a website", start),
      output(runId, 2, "Designing the header", start),
    ],
    activeRunIds: [runId],
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.RunEstimate]: false },
  });
  await screen.findByText(/^Working for /u);
  expect(
    context.mocks.ably.hasSubscription(
      `chatThreadEstimatesChanged:${RUN_THREAD_ID}`,
    ),
  ).toBeFalsy();
});
test.each(["notification", "notification after reconnect"])(
  "a late estimate appears on %s without another transcript update",
  async (reason) => {
    const start = now();
    mockNow(start, context.signal);
    const runId = crypto.randomUUID();
    const events = [
      input(
        runId,
        1,
        "Create a website",
        new Date(start - 10_000).toISOString(),
      ),
      output(runId, 2, "Designing the header", new Date(start).toISOString()),
    ];
    createChatRunFixtures(context).installRunChat({
      selectedModel: null,
      chatEvents: events,
      activeRunIds: [runId],
    });
    const firstRead = context.mocks.deferred<void>();
    let ready = false;
    context.mocks.api(chatThreadEstimatesContract.read, ({ respond }) => {
      if (!ready) {
        firstRead.resolve();
        return respond(200, { runs: [] });
      }
      return respond(200, {
        runs: [
          {
            runId,
            kind: "website",
            pages: null,
            images: 3,
            estimatedSeconds: 540,
            estimatedCredits: 420,
          },
        ],
      });
    });
    await setupPage({
      context,
      path: RUN_PATH,
      host: "app.okou.ai",
      featureSwitches: { [FeatureSwitchKey.RunEstimate]: true },
    });
    await firstRead.promise;
    await screen.findByText(/^Working for /u);
    const member = "user-org:test-user-123:org_default:member";
    const topic = `chatThreadEstimatesChanged:${RUN_THREAD_ID}`;
    await waitFor(() => {
      expect(
        context.mocks.ably.hasSubscriptionOnChannel(member, topic),
      ).toBeTruthy();
    });
    ready = true;
    if (reason === "notification after reconnect") {
      await act(() => {
        context.mocks.ably.triggerChannelGap(member);
      });
    }
    expect(screen.getByText(/^Working for /u)).toBeVisible();
    expect(screen.queryByText("Est. 8–10 min · 420 credits")).toBeNull();
    context.mocks.ably.triggerOnChannel(member, topic);
    await expect(
      screen.findByText("Est. 8–10 min · 420 credits"),
    ).resolves.toBeVisible();
  },
);
test("an estimate without steps gives way to settled usage on completion", async () => {
  const service = await showEstimate("image", 150, 115);
  const pane = transcript(
    await screen.findByText("Est. 2–4 min · 115 credits"),
  );
  expect(within(pane).getByText(/^Working for /u)).toBeVisible();
  expect(historyControls(pane)).toHaveLength(0);
  expect(queryButton("Credit usage 83", pane)).toBeNull();
  service.completeRun();
  await findEnabledButton("Credit usage 83", pane);
  expect(within(pane).queryByText(/^Est[.] /u)).toBeNull();
  expect(within(pane).getByText(/^Worked for /u)).toBeVisible();
});
test.each(["limited-free-1", "team"] as const)(
  "%s shows time and credits as a single non-interactive Auto estimate in the latest message actions",
  async (tier) => {
    context.mocks.api(billingStatusContract.get, ({ respond }) => {
      return respond(200, {
        ...defaultBillingStatus(),
        tier,
        ...billingPlanCapabilities(tier),
        onboardingPaymentPending: false,
      });
    });
    await showEstimate("presentation", 400, 90);
    const estimate = await screen.findByText("Est. 2–6 min · 90 credits");
    expect(estimate.closest("button")).toBeNull();
    expect(
      estimate.closest('[data-testid="chat-event-actions"]'),
    ).toBeInTheDocument();
    const history = await findEnabledButton("Expand work history");
    expect(within(history).getByText(/^Working for /u)).toBeVisible();
    expect(history).toHaveTextContent(/·\s*1 step/u);
    click(history);
    await screen.findByText("Choosing a palette");
    expect(screen.getAllByText(/Est. 2–6 min/u)).toHaveLength(1);
  },
);
test.each([
  { kind: "image", seconds: 150, credits: 115, range: "2–4 min" },
  { kind: "image", seconds: 450, credits: 315, range: "7–9 min" },
  { kind: "website", seconds: 480, credits: 120, range: "7–9 min" },
] as const)(
  "Pro Auto $kind estimates show $range and $credits credits",
  async ({ kind, seconds, credits, range }) => {
    await showEstimate(kind, seconds, credits);
    await expect(
      screen.findByText(`Est. ${range} · ${credits} credits`),
    ).resolves.toBeVisible();
  },
);
test("long runs keep the work timer without an expired estimate", async () => {
  await showEstimate("image", 150, 115, 330);
  const pane = transcript(await screen.findByText("Choosing a palette"));
  expect(within(pane).getByText(/^Working for /u)).toBeVisible();
  expect(within(pane).queryByText(/^Est[.] /u)).toBeNull();
});
test("chat-run-history-010 queue time stays outside the running and final work durations", async () => {
  const old = crypto.randomUUID(),
    run = crypto.randomUUID();
  const finish = now();
  mockNow(finish, context.signal);
  const at = (minutesBefore: number) => {
    return new Date(finish - minutesBefore * 60_000).toISOString();
  };
  const queued = {
    ...input(run, 4, "Review the queue ledger", at(132 + 40 / 60)),
    runId: undefined,
  };
  const service = await show(
    [
      input(old, 1, "Audit invoices", at(312)),
      output(old, 2, "Invoice audit ready", at(230)),
      end(old, 3, at(228)),
      queued,
      {
        ...input(run, 5, "Review the queue ledger", at(72)),
        revokesEventId: queued.id,
      },
      output(run, 6, "Reading entries", at(69)),
    ],
    [run],
  );
  const currentOutput = await screen.findByText("Reading entries");
  const view = within(transcript(currentOutput));
  function durationsInTurn(prompt: string, answer: HTMLElement) {
    const start = view.getByText(prompt);
    return view
      .queryAllByText(/^(Working|Worked) for /)
      .filter((label) => {
        return (
          Boolean(
            start.compareDocumentPosition(label) &
            Node.DOCUMENT_POSITION_FOLLOWING,
          ) &&
          Boolean(
            label.compareDocumentPosition(answer) &
            Node.DOCUMENT_POSITION_FOLLOWING,
          )
        );
      })
      .map((label) => {
        return label.textContent;
      });
  }
  await waitFor(() => {
    expect(
      durationsInTurn("Review the queue ledger", currentOutput),
    ).toStrictEqual(["Working for 1 hr 12 min"]);
  });
  expect(
    durationsInTurn("Audit invoices", view.getByText("Invoice audit ready")),
  ).toStrictEqual(["Worked for 1 hr 24 min"]);
  service.completeRun();
  await waitFor(() => {
    expect(
      durationsInTurn(
        "Review the queue ledger",
        view.getByText("Reading entries"),
      ),
    ).toStrictEqual(["Worked for 1 hr 12 min"]);
  });
  expect(
    durationsInTurn("Audit invoices", view.getByText("Invoice audit ready")),
  ).toStrictEqual(["Worked for 1 hr 24 min"]);
});
test("chat-run-history-012 a pending request has no work duration or history yet", async () => {
  const run = crypto.randomUUID();
  await show([input(run, 1, "Calculate supplier balances")], [run]);
  const pane = transcript(
    await screen.findByText("Calculate supplier balances"),
  );
  await waitFor(() => {
    expect(pane.querySelector("[data-thinking-indicator]")).toBeVisible();
  });
  expect(within(pane).queryByText(/^(Working|Worked) for /)).toBeNull();
  expect(historyControls(pane)).toHaveLength(0);
});
test("chat-run-history-018 the waiting turn has no result actions", async () => {
  const run = crypto.randomUUID();
  await show([input(run, 1, "Price the returned stock")], [run]);
  const pane = transcript(await screen.findByText("Price the returned stock"));
  await waitFor(() => {
    expect(pane.querySelector("[data-thinking-indicator]")).toBeVisible();
  });
  expect(within(pane).queryByTestId("chat-event-actions")).toBeNull();
});
test("chat-run-history-015 only the fifth result remains visible after the audit completes", async () => {
  const run = crypto.randomUUID(),
    notes = [
      "Extract quantities",
      "Match vendor",
      "Compare freight",
      "Verify tax",
      "Invoice reconciled",
    ];
  await show([
    input(run, 1, "Review invoice"),
    ...notes.map((note, i) => {
      return output(run, i + 2, note);
    }),
    end(run, 7),
  ]);
  const pane = transcript(await screen.findByText("Invoice reconciled"));
  const view = within(pane);
  expect(view.getAllByText(/^Worked for /)).toHaveLength(1);
  const controls = historyControls(pane);
  expect(controls).toHaveLength(1);
  expect(controls[0]).toHaveAttribute("aria-expanded", "false");
  expect(pane.querySelector("[data-thinking-indicator]")).toBeNull();
  for (const note of notes.slice(0, 4)) {
    expect(view.queryByText(note)).toBeNull();
  }
});
test("chat-run-history-021 the finished answer excludes the run's budget instruction", async () => {
  const run = crypto.randomUUID(),
    notice = "You have 12 minutes left in this run";
  await show([
    input(run, 1, "Report the balance"),
    { ...input(run, 2, notice), eventType: "input.budget" },
    output(run, 3, "Closing balance is forty"),
    end(run, 4),
  ]);
  const pane = transcript(await screen.findByText("Closing balance is forty"));
  expect(within(pane).getByText("Report the balance")).toBeInTheDocument();
  expect(within(pane).queryByText(notice)).toBeNull();
});
test("chat-run-history-022 a settled zero-credit event leaves an idle composer", async () => {
  const run = crypto.randomUUID();
  await show([
    usageEvent({
      id: crypto.randomUUID(),
      seqId: 1,
      runId: run,
      usage: creditUsage(0, []),
    }),
  ]);
  const composer = await screen.findByRole("textbox", { name: "Message" });
  const pane = transcript(composer);
  await within(pane).findByRole("group", { name: "Explore Okou capabilities" });
  expect(queryButton("Send", pane)).toBeVisible();
});
test("chat-run-history-023 the submitted markup is literal text next to its answer", async () => {
  const literal = "<span> 123 </span>";
  const service = await show([]);
  const editor = await screen.findByRole("textbox", { name: "Message" });
  await fill(editor, literal);
  click(await findEnabledButton("Send"));
  await screen.findByText(literal, { selector: '[data-role="user"] *' });
  service.completeRun("Copied your example");
  const view = within(
    transcript(await screen.findByText("Copied your example")),
  );
  expect(view.getByText(literal)).toBeVisible();
});

function mockLiveDiagnostics(
  run: string | (() => string),
  diagnostics: LiveRunDiagnostics,
  onDiagnosticsOpen?: (
    send: (frame: LiveRunDiagnostics) => void,
    disconnect: () => void,
  ) => void,
  relayWakeRequested?: boolean,
) {
  return mockTunnelNode(context, {
    nodeId: RUN_THREAD_ID,
    relayWakeRequested,
    threadRun:
      typeof run === "string"
        ? () => {
            return run;
          }
        : run,
    fs: () => {
      throw new Error("Unexpected filesystem request");
    },
    diagnostics,
    onDiagnosticsOpen,
  });
}

function pendingDiagnostics() {
  const started = context.mocks.deferred<AbortSignal>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(
    threadNodeContract.connectV3,
    async ({ request, respond }) => {
      started.resolve(request.signal);
      await release.promise;
      return respond(404, {
        error: { code: "NOT_FOUND", message: "No published service" },
      });
    },
  );
  return { started, release };
}

test.each(["close", "navigate"])(
  "cancel an on-demand statistics request on %s",
  async (action) => {
    const run = crypto.randomUUID();
    const { started, release } = pendingDiagnostics();
    await show(
      [input(run, 1, "Review order"), output(run, 2, "Reading order")],
      [run],
    );
    const pane = transcript(await screen.findByText("Reading order"));
    const user = userEvent.setup({ delay: null });
    const button = await findEnabledButton("Thinking...", pane);
    await user.hover(button);
    expect(started.settled()).toBeFalsy();
    await user.click(button);
    const signal = await started.promise;
    expect(signal.aborted).toBeFalsy();
    if (action === "close") {
      await user.keyboard("{Escape}");
    } else {
      window.history.pushState(null, "", "/");
      window.dispatchEvent(new PopStateEvent("popstate"));
    }
    await waitFor(() => {
      expect(signal.aborted).toBeTruthy();
    });
    release.resolve();
  },
);

test("dismissing statistics during the handshake releases the tunnel and allows a clean reopen", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  const run = crypto.randomUUID();
  const node = mockLiveDiagnostics(run, speedSample(24));
  const hello = node.withholdNextWelcome();
  await show(
    [input(run, 1, "Review order"), output(run, 2, "Reading order")],
    [run],
  );
  const message = await screen.findByText("Reading order");
  const button = await findEnabledButton("Thinking...", transcript(message));
  const user = userEvent.setup({ delay: null });
  await user.click(button);
  await hello;
  await user.click(message);
  await waitFor(() => {
    expect(node.activeConnections()).toBe(0);
  });

  await user.click(button);
  const panel = within(await screen.findByRole("dialog"));
  await panel.findByText("24.0 t/s");
  expect(node.activeConnections()).toBe(1);
  expect(sentry.reports).toStrictEqual([]);
});

function subscriptionReports(sentry: ReturnType<typeof context.mocks.sentry>) {
  return Promise.all(
    sentry.reports.map(async (report) => {
      const event = await sentry.initializations[0]?.options?.beforeSend?.(
        { type: undefined },
        {
          originalException: report.type === "exception" ? report.error : null,
        },
      );
      return event?.contexts?.node_subscription;
    }),
  );
}

test.each([
  { reason: "publication_withdrawn", reports: [] },
  { reason: "node_shutdown", reports: [] },
  {
    reason: "timeout",
    reports: [
      {
        service: "svc:agent:context",
        phase: "opening",
        owner_closed: false,
        opening_cause: "timeout",
      },
    ],
  },
])(
  "statistics pause and can reconnect after $reason while waiting for OPEN",
  async ({ reason, reports }) => {
    const sentry = context.mocks.sentry();
    initSentry();
    const network = context.mocks.browser.networkState(true);
    const run = crypto.randomUUID();
    const node = mockLiveDiagnostics(run, speedSample(24));
    const opening = node.stallNextDiagnosticsOpen();
    await show(
      [input(run, 1, "Review order"), output(run, 2, "Reading order")],
      [run],
    );
    const pane = transcript(await screen.findByText("Reading order"));
    const user = userEvent.setup({ delay: null });
    await user.click(await findEnabledButton("Thinking...", pane));
    const panel = within(await screen.findByRole("dialog"));
    opening.reject(`iroh-wasm stream read error: ${reason}`);
    await panel.findByText("Live updates paused");
    expect(node.activeConnections()).toBe(0);

    mockNow(now() + 60_000, context.signal);
    network.changeTo(false);
    network.changeTo(true);
    await panel.findByText("24.0 t/s");
    await expect(subscriptionReports(sentry)).resolves.toStrictEqual(reports);
  },
);

function speedSample(value: number) {
  return {
    liveRates: {
      tps: Array.from({ length: 30 }, () => {
        return value;
      }),
    },
  };
}

const dialTimeoutError = "iroh-wasm QUIC connect failed: timed out";
const timeoutMessage =
  "QUIC connection timed out while opening live Run diagnostics";

function timeoutReport(tunnel: Record<string, unknown>) {
  return {
    message: timeoutMessage,
    context: {
      level: "error",
      tags: {
        "tunnel.phase": "quic_connect",
        "tunnel.service": "svc:agent:context",
      },
      contexts: { tunnel },
    },
  };
}

const dialFailures = [
  {
    reason: "timeout",
    error: dialTimeoutError,
    expectedReports: (tunnel: Record<string, unknown>) => {
      return [timeoutReport(tunnel)];
    },
  },
  {
    reason: "peer refusal",
    error:
      "iroh-wasm QUIC connect failed: aborted by peer: the server refused to accept a new connection",
    expectedReports: () => {
      return [];
    },
  },
] as const;

function captureDiagnosticsReports() {
  const sentry = context.mocks.sentry();
  setupSentryLogger();
  // The test console throws on errors, which would create a second daemon report.
  const errors = vi.spyOn(console, "error");
  const original = errors.getMockImplementation();
  errors.mockImplementation((...args) => {
    if (!args.includes(timeoutMessage)) {
      original?.(...args);
    }
  });
  return sentry.reports;
}

test.each(dialFailures)(
  "a statistics dial $reason stops loading until the user opens a fresh subscription",
  async ({ error, expectedReports }) => {
    const reports = captureDiagnosticsReports();
    mockMonotonicNow(100, context.signal);
    const run = crypto.randomUUID();
    const events = [input(run, 1, "Read logs"), output(run, 2, "Reading logs")];
    const network = context.mocks.browser.networkState(true);
    let tickets = 0;
    const node = mockLiveDiagnostics(
      () => {
        tickets++;
        return run;
      },
      speedSample(35),
      undefined,
      false,
    );
    const dial = node.stallNextDial();
    await show(events, [run]);
    const pane = transcript(await screen.findByText("Reading logs"));
    const user = userEvent.setup({ delay: null });
    await user.click(await findEnabledButton("Thinking...", pane));
    const panel = within(await screen.findByRole("dialog"));
    await dial.started;
    expect(panel.getByRole("status", { name: "Loading" })).toBeInTheDocument();

    mockMonotonicNow(30_100, context.signal);
    dial.reject(error);
    await panel.findByText("Live statistics are unavailable.");
    expect(panel.queryByRole("status", { name: "Loading" })).toBeNull();
    mockNow(now() + 60_000, context.signal);
    network.changeTo(false);
    network.changeTo(true);
    events.push(output(run, 3, "Checking results"));
    publishRunUpdate();
    await screen.findByText("Checking results");
    expect(
      panel.getByText("Live statistics are unavailable."),
    ).toBeInTheDocument();
    expect(node.activeConnections()).toBe(0);
    expect(tickets).toBe(1);

    await user.keyboard("{Escape}");
    await user.click(await findEnabledButton("Thinking...", pane));
    await within(await screen.findByRole("dialog")).findByText("35.0 t/s");
    expect(tickets).toBe(2);
    expect(reports).toMatchObject(
      expectedReports({
        run_id: run,
        dial_ms: 30_000,
        relay_candidate_count: 1,
        relay_wake_requested: false,
      }),
    );
  },
);

test.each(dialFailures)(
  "a late $reason from a cancelled dial leaves the new subscription connected",
  async ({ error }) => {
    const reports = captureDiagnosticsReports();
    const run = crypto.randomUUID();
    const connected =
      context.mocks.deferred<(frame: LiveRunDiagnostics) => void>();
    const node = mockLiveDiagnostics(run, speedSample(24), connected.resolve);
    const dial = node.stallNextDial();
    await show(
      [input(run, 1, "Read logs"), output(run, 2, "Reading logs")],
      [run],
    );
    const pane = transcript(await screen.findByText("Reading logs"));
    const user = userEvent.setup({ delay: null });
    await user.click(await findEnabledButton("Thinking...", pane));
    await dial.started;
    await user.keyboard("{Escape}");
    mockNow(now() + 60_000, context.signal);
    await user.click(await findEnabledButton("Thinking...", pane));
    const panel = within(await screen.findByRole("dialog"));
    await panel.findByText("24.0 t/s");
    const send = await connected.promise;
    dial.reject(error);
    send(speedSample(36));
    await panel.findByText("36.0 t/s");
    expect(panel.queryByText("Live statistics are unavailable.")).toBeNull();
    expect(reports).toHaveLength(0);
  },
);

test.each(dialFailures)(
  "a $reason after the statistics stream ends keeps the last sample",
  async ({ error, expectedReports }) => {
    const reports = captureDiagnosticsReports();
    const network = context.mocks.browser.networkState(true);
    const run = crypto.randomUUID();
    const connected = context.mocks.deferred<() => void>();
    const node = mockLiveDiagnostics(
      run,
      speedSample(18),
      (_send, close) => {
        connected.resolve(close);
      },
      true,
    );
    await show(
      [input(run, 1, "Read logs"), output(run, 2, "Reading logs")],
      [run],
    );
    const pane = transcript(await screen.findByText("Reading logs"));
    const user = userEvent.setup({ delay: null });
    await user.click(await findEnabledButton("Thinking...", pane));
    const panel = within(await screen.findByRole("dialog"));
    await panel.findByText("18.0 t/s");
    const close = await connected.promise;
    network.changeTo(false);
    close();
    await waitFor(() => {
      expect(node.activeConnections()).toBe(0);
    });

    const dial = node.stallNextDial();
    mockNow(now() + 60_000, context.signal);
    network.changeTo(true);
    await dial.started;
    dial.reject(error);
    await panel.findByText("Live statistics are unavailable.");
    expect(panel.getByText("18.0 t/s")).toBeInTheDocument();
    expect(reports).toMatchObject(
      expectedReports({ run_id: run, relay_wake_requested: true }),
    );
  },
);

async function openStatistics(
  epochs: readonly string[],
  rejections: readonly PublicationRejection[],
  changeRun = false,
) {
  const run = crypto.randomUUID();
  let discoveries = 0;
  let hellos = 0;
  const node = mockTunnelNode(context, {
    nodeId: RUN_THREAD_ID,
    threadRun() {
      return changeRun && discoveries === 1 ? crypto.randomUUID() : run;
    },
    publication: {
      discover() {
        const epoch = epochs[discoveries];
        discoveries++;
        return epoch.repeat(32);
      },
      hello() {
        const rejection = rejections[hellos];
        hellos++;
        return rejection;
      },
    },
    diagnostics: speedSample(12),
    fs() {
      throw new Error("Unexpected filesystem request");
    },
  });
  await show(
    [input(run, 1, "Review order"), output(run, 2, "Reading order")],
    [run],
  );
  const pane = transcript(await screen.findByText("Reading order"));
  const user = userEvent.setup({ delay: null });
  await user.click(await findEnabledButton("Thinking...", pane));
  return {
    panel: within(await screen.findByRole("dialog")),
    traffic() {
      return { discoveries, hellos, active: node.activeConnections() };
    },
  };
}

test("a stale publication refreshes statistics without another event", async () => {
  const { panel, traffic } = await openStatistics(
    ["a", "b"],
    ["publication_stale"],
  );
  await panel.findByText("12.0 t/s");
  expect(traffic()).toStrictEqual({ discoveries: 2, hellos: 2, active: 1 });
});

test.each([
  "publication_unavailable",
  "shutdown",
  "publication_withdrawn",
] as const)(
  "after %s statistics skip another Run and the retired publication",
  async (reason) => {
    const sentry = context.mocks.sentry();
    setupSentryLogger();
    const network = context.mocks.browser.networkState(true);
    // The first replacement grant belongs to another Run.
    const { panel, traffic } = await openStatistics(
      ["a", "b", "a", "b"],
      [reason],
      true,
    );
    for (const discoveries of [1, 2, 3]) {
      await waitFor(() => {
        expect(traffic()).toStrictEqual({ discoveries, hellos: 1, active: 0 });
      });
      network.changeTo(false);
      network.changeTo(true);
    }
    await panel.findByText("12.0 t/s");
    expect(traffic()).toStrictEqual({ discoveries: 4, hellos: 2, active: 1 });
    expect(sentry.reports).toStrictEqual([]);
  },
);

test.each([
  {
    reason: "unchanged epoch",
    epochs: ["a", "a", "c"],
    errors: ["publication_stale"],
  },
  {
    reason: "different Run",
    epochs: ["a", "b", "c"],
    errors: ["publication_stale"],
  },
  {
    reason: "second change",
    epochs: ["a", "b", "c"],
    errors: ["publication_stale", "publication_stale"],
  },
] as const)(
  "statistics wait for another event after $reason",
  async ({ reason, epochs, errors }) => {
    const network = context.mocks.browser.networkState(true);
    const { panel, traffic } = await openStatistics(
      epochs,
      errors,
      reason === "different Run",
    );
    await waitFor(() => {
      expect(traffic()).toStrictEqual({
        discoveries: epochs.length - 1,
        hellos: errors.length,
        active: 0,
      });
    });
    expect(panel.queryByText("12.0 t/s")).toBeNull();
    network.changeTo(false);
    network.changeTo(true);
    await panel.findByText("12.0 t/s");
    expect(traffic()).toStrictEqual({
      discoveries: epochs.length,
      hellos: errors.length + 1,
      active: 1,
    });
  },
);

test("a new run never displays the previous run's speed with a stale Thread publisher", async () => {
  const first = crypto.randomUUID();
  const second = crypto.randomUUID();
  const events = [
    input(first, 1, "Read logs"),
    output(first, 2, "Reading logs"),
  ];
  const unavailable = context.mocks.deferred<void>();
  let replaced = false;
  const node = mockLiveDiagnostics(() => {
    if (replaced && !unavailable.settled()) {
      unavailable.resolve();
    }
    return first;
  }, speedSample(35));
  createChatRunFixtures(context).installRunChat({
    chatEvents: events,
    activeRunIds: [first, second],
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: {
      [FeatureSwitchKey.ChatRunActivity]: true,
    },
  });
  const pane = transcript(await screen.findByText("Reading logs"));
  const user = userEvent.setup({ delay: null });
  await user.click(await findEnabledButton("Thinking...", pane));
  await screen.findByText("35.0 t/s");
  replaced = true;
  events.push(
    end(first, 3),
    input(second, 4, "Review results"),
    output(second, 5, "Checking results"),
  );
  publishRunUpdate();
  await screen.findByText("Checking results");
  await unavailable.promise;
  await waitFor(() => {
    expect(node.activeConnections()).toBe(0);
    expect(screen.queryByRole("dialog")).toBeNull();
  });
  await user.click(await findEnabledButton("Thinking...", pane));
  const panel = within(await screen.findByRole("dialog"));
  expect(panel.getByRole("status", { name: "Loading" })).toBeVisible();
  expect(panel.queryByText("35.0 t/s")).toBeNull();
});

test.each(["online", "chat event"])(
  "the open statistics panel resumes on the next %s after a stream ends",
  async (trigger) => {
    const network = context.mocks.browser.networkState(true);
    const run = crypto.randomUUID();
    const events = [
      input(run, 1, "Read manifest"),
      output(run, 2, "Checking items"),
    ];
    const closed = context.mocks.deferred<() => void>();
    const resumed =
      context.mocks.deferred<(frame: LiveRunDiagnostics) => void>();
    const activity = trigger === "chat event";
    const initial = activity
      ? { panel: { connectors: ["slack"], connections: [] } }
      : speedSample(10);
    const node = mockLiveDiagnostics(run, initial, (send, close) => {
      if (!closed.settled()) {
        send(speedSample(10));
        closed.resolve(close);
      } else {
        resumed.resolve(send);
      }
    });
    createChatRunFixtures(context).installRunChat({
      chatEvents: events,
      activeRunIds: [run],
    });
    await setupPage({
      context,
      path: RUN_PATH,
      host: "app.okou.ai",
      featureSwitches: {
        [FeatureSwitchKey.ChatRunActivity]: activity,
      },
    });
    const pane = transcript(await screen.findByText("Checking items"));
    const user = userEvent.setup({ delay: null });
    await user.click(await findEnabledButton("Thinking...", pane));
    const panel = within(await screen.findByRole("dialog"));
    await panel.findByText("10.0 t/s");
    if (trigger === "online") {
      network.changeTo(false);
    }
    const close = await closed.promise;
    close();
    await waitFor(() => {
      expect(node.activeConnections()).toBe(0);
    });
    expect(panel.getByText("Peak 10.0 t/s")).toBeVisible();
    mockNow(now() + 60_000, context.signal);
    expect(resumed.settled()).toBeFalsy();
    if (trigger === "online") {
      network.changeTo(true);
    } else {
      events.push(output(run, 3, "Checking totals"));
      publishRunUpdate();
    }
    const send = await resumed.promise;
    if (activity) {
      send({ panel: { connectors: ["github"], connections: [] } });
      await findEnabledButton("Manage GitHub accounts");
    }
    expect(panel.getByText("Peak 10.0 t/s")).toBeVisible();
    send(speedSample(20));
    await panel.findByText("Peak 20.0 t/s");
    expect(node.activeConnections()).toBe(1);
  },
);

test("returning to a tab reconnects once and reports only a stream failure that preceded the tab switch", async () => {
  const { reports } = context.mocks.sentry();
  initSentry();
  const visibility = context.mocks.browser.visibilityState("visible");
  const run = crypto.randomUUID();
  let connections = 0;
  const node = mockLiveDiagnostics(run, {}, (send) => {
    connections++;
    send(speedSample(connections * 10));
  });
  createChatRunFixtures(context).installRunChat({
    chatEvents: [
      input(run, 1, "Read manifest"),
      output(run, 2, "Checking items"),
    ],
    activeRunIds: [run],
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.ChatRunActivity]: true },
  });
  const pane = transcript(await screen.findByText("Checking items"));
  const user = userEvent.setup({ delay: null });
  await user.click(await findEnabledButton("Thinking...", pane));
  const panel = within(await screen.findByRole("dialog"));
  await panel.findByText("10.0 t/s");

  const switchTabs = () => {
    mockNow(now() + 60_000, context.signal);
    visibility.changeTo("hidden");
    visibility.changeTo("visible");
  };
  switchTabs();

  await panel.findByText("20.0 t/s");
  expect(connections).toBe(2);
  expect(node.activeConnections()).toBe(1);
  expect(reports).toStrictEqual([]);

  node.resetSubscription(switchTabs);
  await panel.findByText("30.0 t/s");
  expect(connections).toBe(3);
  expect(node.activeConnections()).toBe(1);
  expect(reports).toMatchObject([
    {
      type: "exception",
      error: {
        diagnostics: {
          service: "svc:agent:context",
          phase: "streaming",
          owner_closed: false,
        },
      },
    },
  ]);
});

test("the thinking indicator shows live usage and releases it when the run finishes", async () => {
  const run = crypto.randomUUID();
  const node = mockLiveDiagnostics(run, {
    harness: { framework: "pi", version: "1.5.2+okou.0123456789ab" },
    liveRates: {
      tps: [
        72,
        ...Array.from({ length: 29 }, () => {
          return 0;
        }),
      ],
      averageTtftMs: 500,
    },
    context: {
      runtime: "pi",
      input: 420,
      window: 1000,
      bytes: {
        user: 25,
        assistant: 0,
        instructions: 0,
        calls: 0,
        results: 75,
      },
    },
    usage: {
      input: 150,
      cacheRead: 100,
      cacheCreation: 50,
      output: 60,
      requests: 2,
      partial: true,
      timing: {
        generated: 60,
        generationMs: 1500,
        firstTokenMs: 325,
        toolCalls: 12,
      },
    },
  });
  const service = await show(
    [
      input(run, 1, "Review order"),
      output(run, 2, "Reading order"),
      output(run, 3, "Checking total"),
    ],
    [run],
  );
  const pane = transcript(await screen.findByText("Checking total"));
  const indicator = await findEnabledButton("Thinking...", pane);
  const user = userEvent.setup({ delay: null });
  await user.click(indicator);
  const panel = within(await screen.findByRole("dialog"));
  expect(panel.getByRole("heading", { name: "Stats for nerds" })).toBeVisible();
  const total = await panel.findByText("Total tokens");
  expect(panel.getByText("Pi").parentElement).toHaveTextContent(
    "1.5.2+okou.0123456789ab",
  );
  expect(total.parentElement).toHaveTextContent("360");
  expect(panel.getByText("Cache hit rate").parentElement).toHaveTextContent(
    "33.3%",
  );
  expect(indicator).not.toHaveTextContent("t/s");
  expect(panel.getByRole("img", { name: "Output speed" })).toBeVisible();
  expect(panel.getByText("Peak 72.0 t/s")).toBeVisible();
  expect(screen.getByText("Average TTFT").parentElement).toHaveTextContent(
    "500 ms",
  );
  expect(screen.getByText("Average speed").parentElement).toHaveTextContent(
    "40.0 t/s",
  );
  expect(screen.getByText("Tool calls").parentElement).toHaveTextContent("12");
  const contextRow = panel.getByText("Context used");
  expect(contextRow.parentElement).toHaveTextContent("42%");
  service.completeRun();
  await expect(within(pane).findByText(/^Worked for /u)).resolves.toBeVisible();
  expect(indicator).not.toBeInTheDocument();
  expect(node.activeConnections()).toBe(0);
  click(await findEnabledButton("Expand work history", pane));
  await expect(within(pane).findByText("Reading order")).resolves.toBeVisible();
});

async function openProgress(enabled: boolean) {
  const stream = context.mocks.deferred<(frame: LiveRunDiagnostics) => void>();
  const run = crypto.randomUUID();
  let connections = 0;
  const node = mockLiveDiagnostics(
    run,
    {
      ...speedSample(0),
      subagents: [
        {
          id: 0,
          name: "Ada",
          task: "review",
          activity: "command",
          status: "running",
          elapsed: 65,
        },
        {
          id: 1,
          name: null,
          task: "tests",
          activity: null,
          status: "completed",
          elapsed: 48,
        },
      ],
    },
    (send) => {
      connections++;
      if (!stream.settled()) {
        stream.resolve(send);
      }
    },
  );
  createChatRunFixtures(context).installRunChat({
    chatEvents: [
      input(run, 1, "Review changes"),
      output(run, 2, "Reading code"),
    ],
    activeRunIds: [run],
  });
  let tasks: RunActivity["panel"]["tasks"] = [
    { id: "read", label: "Read source", status: "completed" },
    { id: "review", label: "Review changes", status: "inProgress" },
    { id: "verify", label: "Verify", status: "pending" },
  ];
  context.mocks.api(
    chatThreadActivitySummaryContract.readActivity,
    ({ respond }) => {
      return respond(200, {
        runId: run,
        completedAt: null,
        activity: { panel: { tasks, connectors: [], connections: [] } },
      });
    },
  );
  const update = (label: string) => {
    tasks = label ? [{ id: "next", label, status: "pending" }] : [];
    changeThreadActivity(RUN_THREAD_ID);
  };
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.ChatRunActivity]: enabled },
  });
  const pane = transcript(await screen.findByText("Reading code"));
  if (enabled) {
    await stream.promise;
    await screen.findByText("Read source");
  }
  const user = userEvent.setup({ delay: null });
  await user.click(await findEnabledButton("Thinking...", pane));
  const panel = within(await screen.findByRole("dialog"));
  await panel.findByRole("img", { name: "Output speed" });
  expect(connections).toBe(1);
  return { panel, send: await stream.promise, update, user, node };
}

async function reconnectDiagnosticsAfter(
  cause: "publication_withdrawn" | "timeout" | "crash",
) {
  const sentry = context.mocks.sentry();
  initSentry();
  const network = context.mocks.browser.networkState(true);
  const { panel, send, node } = await openProgress(true);
  send(speedSample(10));
  await panel.findByText("10.0 t/s");
  const rail = within(
    await screen.findByRole("complementary", { name: "Run activity" }),
  );

  if (cause === "crash") {
    node.crash();
  } else {
    node.closeTransport(cause);
  }
  await panel.findByText("Live updates paused");
  await rail.findByText("Live updates paused");
  expect(rail.getByText("Read source")).toBeInTheDocument();
  expect(panel.queryByText("10.0 t/s")).toBeNull();
  expect(node.activeConnections()).toBe(0);
  expect(sentry.reports).toHaveLength(cause === "crash" ? 1 : 0);

  mockNow(now() + 60_000, context.signal);
  network.changeTo(false);
  network.changeTo(true);
  await panel.findByRole("img", { name: "Output speed" });
  await rail.findByText("Ada");
  expect(node.activeConnections()).toBe(1);
  expect(screen.queryByText("Live updates paused")).toBeNull();
  return sentry;
}

test.each(["publication_withdrawn", "timeout"] as const)(
  "live statistics pause quietly and reconnect after a streaming %s",
  async (cause) => {
    const sentry = await reconnectDiagnosticsAfter(cause);
    expect(sentry.reports).toStrictEqual([]);
  },
);

test("a node crash pauses live statistics and reports the lost stream once", async () => {
  const sentry = await reconnectDiagnosticsAfter("crash");
  await expect(subscriptionReports(sentry)).resolves.toStrictEqual([
    {
      service: "svc:agent:context",
      phase: "streaming",
      owner_closed: false,
      read_cause: "unknown",
    },
  ]);
});

test("a timeout while reconnecting replaces the pause notice in live statistics", async () => {
  const reports = captureDiagnosticsReports();
  const network = context.mocks.browser.networkState(true);
  const { panel, node } = await openProgress(true);
  node.crash();
  await panel.findByText("Live updates paused");

  const dial = node.stallNextDial();
  mockNow(now() + 60_000, context.signal);
  network.changeTo(false);
  network.changeTo(true);
  await dial.started;
  dial.reject(dialTimeoutError);
  await panel.findByText("Live statistics are unavailable.");
  expect(panel.queryByText("Live updates paused")).toBeNull();
  expect(reports).toMatchObject([
    { type: "exception", error: { name: "NodeSubscriptionError" } },
    timeoutReport({ relay_wake_requested: null }),
  ]);
});

test("statistics share the warm stream but leave tasks and subagents in Run activity", async () => {
  const { panel, send, update, user } = await openProgress(true);
  expect(panel.queryByText("Plan")).toBeNull();
  expect(panel.queryByText("Read source")).toBeNull();
  expect(panel.queryByText("Ada")).toBeNull();
  expect(panel.queryByText("Codex")).toBeNull();
  send({
    ...speedSample(1),
    harness: { framework: "codex", version: "0.180.0-rc.1" },
  });
  update("Revised plan");
  expect((await panel.findByText("Codex")).parentElement).toHaveTextContent(
    "0.180.0-rc.1",
  );
  expect(panel.getByText("1.0 t/s")).toBeVisible();
  expect(panel.queryByText("Revised plan")).toBeNull();
  await user.keyboard("{Escape}");
  const rail = within(
    await screen.findByRole("complementary", { name: "Run activity" }),
  );
  await rail.findByText("Revised plan");
  expect(rail.queryByText("Verify")).toBeNull();
  expect(rail.queryByText("Ada")).toBeNull();
});

test("Run activity shows saved task states and live subagent updates", async () => {
  const { send, update, user, node } = await openProgress(true);
  await user.keyboard("{Escape}");
  const rail = within(
    await screen.findByRole("complementary", { name: "Run activity" }),
  );
  expect(rail.getByText("Read source")).toBeVisible();
  expect(rail.getByText("Review changes").parentElement).toHaveTextContent(
    "In progress",
  );
  expect(rail.getByText("Verify").parentElement).toHaveTextContent("Pending");
  expect(rail.getByText("Ada")).toBeVisible();
  expect(rail.getByText("review")).toBeVisible();
  expect(rail.getByText("Running a command")).toBeVisible();
  expect(rail.getByText("1:05")).toBeVisible();
  expect(rail.getByText("Agent 2")).toBeVisible();
  expect(rail.getByText("Agent 2").closest("li")).toHaveTextContent("Done");
  update("");
  send({
    subagents: [
      {
        id: 0,
        name: "Ada",
        task: null,
        activity: null,
        status: "failed",
        elapsed: 82,
      },
    ],
  });
  await rail.findByText("Failed");
  await waitFor(() => {
    expect(rail.queryByText("Read source")).toBeNull();
  });
  expect(rail.getByText("1:22")).toBeVisible();
  node.crash();
  await expect(
    rail.findByText("Live updates paused"),
  ).resolves.toBeInTheDocument();
  expect(rail.queryByText("Ada")).toBeNull();
});

test("the original usage panel ignores subagents when disabled", async () => {
  const { panel } = await openProgress(false);
  expect(panel.queryByText("Plan")).toBeNull();
  expect(panel.queryByText("Ada")).toBeNull();
});

test("the activity panel shows the plan, connectors and computers beside the thinking summary", async () => {
  const run = crypto.randomUUID();
  const stream = context.mocks.deferred<(frame: LiveRunDiagnostics) => void>();
  mockLiveDiagnostics(run, {}, (send) => {
    if (!stream.settled()) {
      stream.resolve(send);
    }
  });
  const custom = customConnector();
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: [custom] });
  });
  mockDeviceDirectory(context, () => {
    return {
      devices: [computer, crypto.randomUUID()].map((id) => {
        const displayName = id === computer ? "Build Mac" : "Other Mac";
        return {
          id,
          displayName,
          sharing: {
            scope:
              id === computer
                ? ("organization" as const)
                : ("private" as const),
          },
          ownerAccess: true,
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [
            {
              id: crypto.randomUUID(),
              kind: "desktop" as const,
              displayName: "Unused connection",
              lastSeenAt: null,
            },
            {
              id,
              kind: "desktop" as const,
              displayName,
              lastSeenAt: null,
            },
          ],
        };
      }),
    };
  });
  const service = createChatRunFixtures(context).installRunChat({
    chatEvents: [
      input(run, 1, "Check launch"),
      output(run, 2, "Checking records"),
    ],
    activeRunIds: [run],
  });
  createRemoteDeviceApprovalHelpers(context).mockResourceHost();
  let label = "Collect launch data";
  context.mocks.api(
    chatThreadActivitySummaryContract.readActivity,
    ({ respond }) => {
      return respond(200, {
        runId: run,
        completedAt: null,
        activity: {
          panel: {
            tasks: [{ id: "research", label, status: "inProgress" }],
            connectors: [],
            connections: [],
          },
        },
      });
    },
  );
  const summary = "Checking launch dates";
  context.mocks.api(
    chatThreadActivitySummaryContract.summarize,
    ({ body, respond }) => {
      return respond(200, {
        runId: body.runId,
        status: "available",
        messages: [{ id: summary, text: summary }],
      });
    },
  );
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.ChatRunActivity]: true },
  });
  const activity = await screen.findByRole("complementary", {
    name: "Run activity",
  });
  const rail = within(activity);
  await rail.findByText("Collect launch data");
  await screen.findByText("Checking launch dates...");
  const send = await stream.promise;
  send({
    panel: {
      connectors: [
        "retired-connector",
        "slack",
        `custom:${crypto.randomUUID()}`,
        "slack",
        `custom:${custom.id}`,
      ],
      connections: [computer, computer],
    },
  });
  const slack = await findEnabledButton("Manage Slack accounts", activity);
  const acme = await findEnabledButton("Manage Acme Search accounts", activity);
  expect(rail.queryByText("Slack")).toBeNull();
  expect(rail.queryByText("Acme Search")).toBeNull();
  const user = userEvent.setup();
  await user.hover(slack);
  await expect(screen.findByText("Slack")).resolves.toBeVisible();
  await user.unhover(slack);
  await rail.findByText("Build Mac");
  const device = await findEnabledButton("Build Mac · Online", activity);
  expect(rail.getByText("Off")).toBeInTheDocument();
  const scope = await findEnabledButton(
    "Build Mac · Sharing scope · Entire organization",
    activity,
  );
  expect(queryAllByRoleFast("button", activity)).toStrictEqual([
    slack,
    acme,
    device,
    scope,
  ]);
  await user.click(scope);
  await screen.findByText("Entire organization");
  expect(location.search).toBe("");
  await user.keyboard("{Escape}");
  expect(rail.queryByText("Other Mac")).toBeNull();
  expect(rail.getByText("Collect launch data")).toBeVisible();
  label = "Review source data";
  changeThreadActivity(RUN_THREAD_ID);
  await rail.findByText("Review source data");
  expect(rail.queryByText("Collect launch data")).toBeNull();
  await user.click(device);
  await screen.findByRole("region", { name: "Build Mac" });
  expect(location.pathname).toBe(RUN_PATH);
  const params = new URLSearchParams(location.search);
  expect(params.get("pnl_type")).toBe("node");
  expect(params.get("pnl_deviceId")).toBe(computer);
  expect(params.get("pnl_threadId")).toBe(RUN_THREAD_ID);
  service.completeRun();
  await waitFor(() => {
    expect(
      screen.queryByRole("complementary", { name: "Run activity" }),
    ).toBeNull();
  });
});

test("side chat activity distinguishes an offline computer from a shared device and opens the shared dashboard", async () => {
  const run = crypto.randomUUID();
  const shared = crypto.randomUUID();
  mockDeviceDirectory(context, () => {
    return {
      devices: [computer, shared].map((id) => {
        const displayName = id === computer ? "Build Mac" : "Studio Mac";
        return {
          id,
          displayName,
          ownerAccess: id === computer,
          sharedWithMe: id === shared,
          accessAllowed: true,
          accessExpiresAt: null,
          connections: [
            {
              id,
              kind: "desktop" as const,
              displayName,
              lastSeenAt: null,
              supportsTerminal: true,
            },
          ],
        };
      }),
    };
  });
  mockLiveDiagnostics(run, {
    panel: { connectors: [], connections: [computer, shared] },
  });
  createChatRunFixtures(context).installRunChat({
    chatEvents: [input(run, 1, "Check builds"), output(run, 2, "Testing")],
    activeRunIds: [run],
  });
  const goOffline =
    createRemoteDeviceApprovalHelpers(context).mockResourceHost();
  const path = `/artifacts?pnl_type=chat&pnl_threadId=${RUN_THREAD_ID}`;
  await setupPage({
    context,
    path,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.ChatRunActivity]: true },
  });
  const activity = await screen.findByRole("complementary", {
    name: "Run activity",
  });
  await findEnabledButton("Build Mac · Online", activity);
  goOffline();
  click(await findEnabledButton("Build Mac · Offline", activity));
  await screen.findByRole("dialog", { name: "Build Mac" });
  expect(location.pathname + location.search).toBe(path);
  const user = userEvent.setup({ delay: null });
  await user.keyboard("{Escape}");
  expect(within(activity).getByText("Shared with me")).toBeInTheDocument();
  const device = await findEnabledButton("Studio Mac", activity);
  device.focus();
  await user.keyboard("{Enter}");
  await screen.findByRole("region", { name: "Studio Mac" });
  expect(location.pathname).toBe("/artifacts");
  expect(new URLSearchParams(location.search).get("pnl_deviceId")).toBe(shared);
});

test.each([RUN_PATH, `/artifacts?pnl_type=chat&pnl_threadId=${RUN_THREAD_ID}`])(
  "Run activity opens the selected connector's accounts without leaving %s",
  async (path) => {
    const run = crypto.randomUUID();
    const custom = customConnector();
    context.mocks.api(customConnectorsContract.list, ({ respond }) => {
      return respond(200, { connectors: [custom] });
    });
    const accounts = [
      connectorAccountFixture(
        { kind: "builtin", connectorSlug: "github" },
        { displayName: "Work GitHub" },
      ),
      connectorAccountFixture(
        { kind: "custom", customConnectorId: custom.id },
        { displayName: "Acme team" },
      ),
    ];
    mockSavedConnectorAccounts(context, () => {
      return accounts;
    });
    mockLiveDiagnostics(run, {
      panel: { connectors: ["github", `custom:${custom.id}`], connections: [] },
    });
    const service = createChatRunFixtures(context).installRunChat({
      chatEvents: [
        input(run, 1, "Check changes"),
        output(run, 2, "Reading changes"),
      ],
      activeRunIds: [run],
    });
    await setupPage({
      context,
      path,
      host: "app.okou.ai",
      featureSwitches: { [FeatureSwitchKey.ChatRunActivity]: true },
    });
    const activity = await screen.findByRole("complementary", {
      name: "Run activity",
    });
    const user = userEvent.setup({ delay: null });
    click(await findEnabledButton("Manage GitHub accounts", activity));
    const github = await screen.findByRole("dialog", {
      name: "Manage GitHub accounts",
    });
    await within(github).findByRole("group", { name: "Work GitHub" });
    await user.keyboard("{Escape}");
    expect(github).not.toBeInTheDocument();
    expect(window.location.pathname + window.location.search).toBe(path);

    const acme = await findEnabledButton(
      "Manage Acme Search accounts",
      activity,
    );
    acme.focus();
    await user.keyboard("{Enter}");
    const dialog = await screen.findByRole("dialog", {
      name: "Manage Acme Search accounts",
    });
    await within(dialog).findByRole("group", { name: "Acme team" });
    service.completeRun();
    await waitFor(() => {
      expect(activity).not.toBeInTheDocument();
    });
    expect(dialog).toBeInTheDocument();
    window.history.pushState(null, "", "/");
    window.dispatchEvent(new PopStateEvent("popstate"));
    await waitFor(() => {
      expect(dialog).not.toBeInTheDocument();
    });
  },
);

test("saved tasks refresh before the first diagnostics frame and hiding the tab cancels the connection", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const run = crypto.randomUUID();
  const { started, release } = pendingDiagnostics();
  createChatRunFixtures(context).installRunChat({
    chatEvents: [
      input(run, 1, "Prepare release notes"),
      output(run, 2, "Collecting changes"),
    ],
    activeRunIds: [run],
  });
  let label = "Draft release notes";
  context.mocks.api(
    chatThreadActivitySummaryContract.readActivity,
    ({ respond }) => {
      return respond(200, {
        runId: run,
        completedAt: null,
        activity: {
          panel: {
            tasks: [{ id: "notes", label, status: "inProgress" }],
            connectors: [],
            connections: [],
          },
        },
      });
    },
  );
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.ChatRunActivity]: true },
  });
  const pending = await started.promise;
  await screen.findByText(label);
  const pane = transcript(await screen.findByText("Collecting changes"));
  const user = userEvent.setup({ delay: null });
  await user.click(await findEnabledButton("Thinking...", pane));
  const panel = within(await screen.findByRole("dialog"));
  expect(panel.getByRole("status", { name: "Loading" })).toBeVisible();
  expect(panel.queryByText(label)).toBeNull();
  label = "Check release notes";
  changeThreadActivity(RUN_THREAD_ID);
  await screen.findByText(label);
  expect(panel.queryByText(label)).toBeNull();
  await user.keyboard("{Escape}");
  expect(pending.aborted).toBeFalsy();
  visibility.changeTo("hidden");
  await waitFor(() => {
    expect(pending.aborted).toBeTruthy();
  });
  release.resolve();
});

test("claiming a queued prompt keeps the last plan until new activity arrives", async () => {
  const prior = crypto.randomUUID();
  const run = crypto.randomUUID();
  const events: MockChatEventInput[] = [
    input(prior, 1, "Previous request"),
    output(prior, 2, "Previous result"),
    end(prior, 3),
  ];
  const node = mockLiveDiagnostics(run, {});
  createChatRunFixtures(context).installRunChat({ chatEvents: events });
  let savedId = prior;
  context.mocks.api(
    chatThreadActivitySummaryContract.readActivity,
    ({ respond }) => {
      const label =
        savedId === prior ? "Previous activity" : "Review the launch metrics";
      return respond(200, {
        runId: savedId,
        completedAt: savedId === prior ? "2026-08-01T10:01:00Z" : null,
        activity: {
          panel: {
            connectors: [],
            connections: [],
            tasks: [{ id: "saved", label, status: "inProgress" }],
          },
        },
      });
    },
  );
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.ChatRunActivity]: true },
  });
  await screen.findByText("Previous activity");
  const prompt = "Prepare the launch report";
  const queued = crypto.randomUUID();
  events.push(promptEvent({ id: queued, seqId: 4, text: prompt }));
  publishRunUpdate();
  await screen.findByText("Waiting for an Okou Computer");
  expect(node.activeConnections()).toBe(0);
  events.push({ ...input(run, 5, prompt), revokesEventId: queued });
  publishRunUpdate();
  await screen.findByText("Thinking...");
  expect(node.activeConnections()).toBe(0);
  expect(screen.getByText("Previous activity")).toBeVisible();
  savedId = run;
  context.mocks.ably.triggerOnChannel(
    "user-org:test-user-123:org_default",
    `threadActivityChanged:${RUN_THREAD_ID}`,
  );
  await screen.findByText("Review the launch metrics");
  expect(screen.queryByText("Previous activity")).toBeNull();
  await waitFor(() => {
    expect(node.activeConnections()).toBe(1);
  });
});

test("background diagnostics wait for output, pause on loss and follow the next Run", async () => {
  const prior = crypto.randomUUID();
  const run = crypto.randomUUID();
  const next = crypto.randomUUID();
  let target = run;
  const events = [
    input(prior, 1, "Previous request"),
    output(prior, 2, "Previous result"),
    end(prior, 3),
    input(run, 4, "Count the orders"),
  ];
  let tickets = 0;
  const node = mockLiveDiagnostics(
    () => {
      tickets++;
      return target;
    },
    {},
    (send) => {
      send({
        panel: {
          connectors: [target === run ? "github" : "slack"],
          connections: [],
        },
      });
    },
  );
  createChatRunFixtures(context).installRunChat({
    chatEvents: events,
    activeRunIds: [run, next],
  });
  context.mocks.api(
    chatThreadActivitySummaryContract.readActivity,
    ({ respond }) => {
      return respond(200, {
        runId: prior,
        completedAt: "2026-08-01T10:01:00Z",
        activity: {
          panel: {
            connectors: [],
            connections: [],
            tasks: [
              { id: "saved", label: "Previous plan", status: "completed" },
            ],
          },
        },
      });
    },
  );
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.ChatRunActivity]: true },
  });
  await screen.findByText("Count the orders");
  await screen.findByText("Previous plan");
  expect(tickets).toBe(0);
  events.push(output(run, 5, "Checking orders"));
  publishRunUpdate();
  await findEnabledButton("Manage GitHub accounts");
  expect(node.activeConnections()).toBe(1);
  node.crash();
  await expect(
    screen.findByText("Live updates paused"),
  ).resolves.toBeInTheDocument();
  expect(screen.queryByText("Previous plan")).toBeNull();

  target = next;
  events.push(
    end(run, 6),
    input(next, 7, "Check notifications"),
    output(next, 8, "Reading notifications"),
  );
  publishRunUpdate();
  await findEnabledButton("Manage Slack accounts");
  expect(tickets).toBe(2);
  expect(node.activeConnections()).toBe(1);
  expect(screen.queryByText("Live updates paused")).toBeNull();
  expect(queryButton("Manage GitHub accounts")).toBeNull();
});

test("opening statistics before the first output still dials on demand", async () => {
  const run = crypto.randomUUID();
  const node = mockLiveDiagnostics(run, speedSample(12));
  createChatRunFixtures(context).installRunChat({
    chatEvents: [input(run, 1, "Check the manifest")],
    activeRunIds: [run],
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.ChatRunActivity]: true },
  });
  const pane = transcript(await screen.findByText("Check the manifest"));
  const user = userEvent.setup({ delay: null });
  await user.click(await findEnabledButton("Thinking...", pane));
  const panel = within(await screen.findByRole("dialog"));
  await panel.findByText("12.0 t/s");
  expect(node.activeConnections()).toBe(1);
});
