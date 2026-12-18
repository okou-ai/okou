import { changeThreadActivity } from "../../../mocks/mock-helpers.ts";
import { customConnectorsContract } from "@okouai/api-contracts/contracts/custom-connectors";
import { customConnector } from "./connector-page-test-helpers.ts";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import {
  computerUseHostSchema,
  computerUseHostsContract,
} from "@okouai/api-contracts/contracts/computer-use";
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
import { mockRelayNode } from "../../../__tests__/node-tunnel-fixture.ts";
import userEvent from "@testing-library/user-event";
import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import { screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";
import {
  click,
  fill,
  setupPage,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import { mockMonotonicNow, mockNow, now } from "../../../lib/time.ts";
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
test("a late estimate appears on the next update even if the system clock went back", async () => {
  const start = now();
  mockNow(start, context.signal);
  mockMonotonicNow(0, context.signal);
  const runId = crypto.randomUUID();
  const events = [
    input(runId, 1, "Create a website", new Date(start - 10_000).toISOString()),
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
  ready = true;
  mockNow(start - 60_000, context.signal);
  mockMonotonicNow(5000, context.signal);
  events.push(
    output(
      runId,
      3,
      "Drawing three illustrations",
      new Date(start + 5000).toISOString(),
    ),
  );
  publishRunUpdate();
  await screen.findByText("Drawing three illustrations");
  await expect(
    screen.findByText("Est. 8–10 min · 420 credits"),
  ).resolves.toBeVisible();
});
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
    const estimate = await screen.findByText("Est. 6–8 min · 90 credits");
    expect(estimate.closest("button")).toBeNull();
    expect(
      estimate.closest('[data-testid="chat-event-actions"]'),
    ).toBeInTheDocument();
    const history = await findEnabledButton("Expand work history");
    expect(within(history).getByText(/^Working for /u)).toBeVisible();
    expect(history).toHaveTextContent(/·\s*1 step/u);
    click(history);
    await screen.findByText("Choosing a palette");
    expect(screen.getAllByText(/Est. 6–8 min/u)).toHaveLength(1);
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
test("long runs keep the work timer without an expired estimate or a details button", async () => {
  await showEstimate("image", 150, 115, 330);
  const pane = transcript(await screen.findByText("Choosing a palette"));
  expect(within(pane).getByText(/^Working for /u)).toBeVisible();
  expect(within(pane).queryByText(/^Est[.] /u)).toBeNull();
  expect(queryButton("Task details", pane)).toBeNull();
});
test("live work history expands inline even when diagnostics are unavailable", async () => {
  const run = crypto.randomUUID();
  const requestedRun = context.mocks.deferred<string>();
  context.mocks.api(
    nodeTunnelContract.openAgentContext,
    ({ respond, body }) => {
      requestedRun.resolve(body.runId);
      return respond(403, {
        error: { code: "FORBIDDEN", message: "Unavailable" },
      });
    },
  );
  await show(
    [
      input(run, 1, "Check shipments"),
      output(run, 2, "Checked manifest"),
      output(run, 3, "Checking totals"),
    ],
    [run],
  );
  const pane = transcript(await screen.findByText("Checking totals"));
  const user = userEvent.setup({ delay: null });
  const indicator = await findEnabledButton("Thinking...", pane);
  await user.hover(indicator);
  expect(requestedRun.settled()).toBeFalsy();
  await user.click(indicator);
  const panel = within(await screen.findByRole("dialog"));
  await expect(requestedRun.promise).resolves.toBe(run);
  expect(panel.getByRole("status", { name: "Loading" })).toBeVisible();
  await user.keyboard("{Escape}");
  const open = await findEnabledButton("Expand work history", pane);
  open.focus();
  await userEvent.setup({ delay: null }).keyboard("{Enter}");
  await expect(
    within(pane).findByText("Checked manifest"),
  ).resolves.toBeVisible();
  click(await findEnabledButton("Collapse work history", pane));
  await waitFor(() => {
    expect(within(pane).queryByText("Checked manifest")).toBeNull();
  });
  expect(within(pane).getByText("Checking totals")).toBeVisible();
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
  expect(queryButton("Stop", pane)).toBeNull();
  expect(queryButton("Credit usage", pane)).toBeNull();
  expect(within(pane).queryByText(/credits? used/i)).toBeNull();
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
  diagnostics: LiveRunDiagnostics,
  onDiagnosticsOpen?: (
    send: (frame: LiveRunDiagnostics) => void,
    disconnect: () => void,
  ) => void,
) {
  return mockRelayNode(context, {
    nodeId: crypto.randomUUID(),
    fs: () => {
      throw new Error("Unexpected filesystem request");
    },
    diagnostics,
    onDiagnosticsOpen,
  });
}

test.each(["close", "finish", "navigate"])(
  "cancel a pending diagnostics request on %s",
  async (action) => {
    const run = crypto.randomUUID();
    const started = context.mocks.deferred<AbortSignal>();
    const gate = context.mocks.deferred<void>();
    context.mocks.api(
      nodeTunnelContract.openAgentContext,
      async ({ request, respond }) => {
        started.resolve(request.signal);
        await gate.promise;
        return respond(403, {
          error: { code: "FORBIDDEN", message: "Unavailable" },
        });
      },
    );
    const service = await show(
      [input(run, 1, "Review order"), output(run, 2, "Reading order")],
      [run],
    );
    const pane = transcript(await screen.findByText("Reading order"));
    const user = userEvent.setup({ delay: null });
    await user.click(await findEnabledButton("Thinking...", pane));
    const signal = await started.promise;
    expect(signal.aborted).toBeFalsy();
    if (action === "close") {
      await user.keyboard("{Escape}");
    } else if (action === "finish") {
      service.completeRun();
      await within(pane).findByText(/^Worked for /u);
    } else {
      window.history.pushState(null, "", "/");
      window.dispatchEvent(new PopStateEvent("popstate"));
    }
    await waitFor(() => {
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    });
    gate.resolve();
    expect(signal.aborted).toBeTruthy();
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

test("a new run never displays the previous run's speed while its agent is unavailable", async () => {
  const first = crypto.randomUUID();
  const second = crypto.randomUUID();
  const events = [
    input(first, 1, "Read logs"),
    output(first, 2, "Reading logs"),
  ];
  const node = mockLiveDiagnostics(speedSample(35));
  createChatRunFixtures(context).installRunChat({
    chatEvents: events,
    activeRunIds: [first, second],
  });
  await setupPage({
    context,
    path: RUN_PATH,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.ChatRunActivity]: true },
  });
  const pane = transcript(await screen.findByText("Reading logs"));
  const user = userEvent.setup({ delay: null });
  await user.click(await findEnabledButton("Thinking...", pane));
  await screen.findByText("35.0 t/s");
  const requested = context.mocks.deferred<string>();
  context.mocks.api(
    nodeTunnelContract.openAgentContext,
    ({ body, respond }) => {
      if (!requested.settled()) {
        requested.resolve(body.runId);
      }
      return respond(404, {
        error: { code: "NOT_FOUND", message: "No published service" },
      });
    },
  );
  events.push(
    end(first, 3),
    input(second, 4, "Review results"),
    output(second, 5, "Checking results"),
  );
  publishRunUpdate();
  await screen.findByText("Checking results");
  await expect(requested.promise).resolves.toBe(second);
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
    let connections = 0;
    const node = mockLiveDiagnostics(speedSample(10), (send, close) => {
      connections++;
      if (connections === 1) {
        closed.resolve(close);
      } else {
        send(speedSample(20));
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
        [FeatureSwitchKey.ChatRunActivity]: trigger === "chat event",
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
    expect(connections).toBe(1);
    if (trigger === "online") {
      network.changeTo(true);
    } else {
      events.push(output(run, 3, "Checking totals"));
      publishRunUpdate();
    }
    await panel.findByText("Peak 20.0 t/s");
    expect(connections).toBe(2);
  },
);

test("the thinking popover keeps loading when the first snapshot lacks speed samples", async () => {
  const run = crypto.randomUUID();
  mockLiveDiagnostics({
    usage: {
      input: 200,
      cacheRead: 0,
      cacheCreation: 0,
      output: 60,
      requests: 1,
      partial: true,
    },
  });
  await show(
    [input(run, 1, "Review order"), output(run, 2, "Reading order")],
    [run],
  );
  const pane = transcript(await screen.findByText("Reading order"));
  const user = userEvent.setup({ delay: null });
  await user.click(await findEnabledButton("Thinking...", pane));
  const panel = within(await screen.findByRole("dialog"));
  expect(panel.queryByText("Unavailable")).not.toBeInTheDocument();
  expect(panel.getByRole("status", { name: "Loading" })).toBeInTheDocument();
});

test("estimated speed appears only inside the thinking popover", async () => {
  const run = crypto.randomUUID();
  mockLiveDiagnostics({
    liveRates: {
      tps: [
        ...Array.from({ length: 29 }, () => {
          return 0;
        }),
        55,
      ],
      averageTtftMs: 200,
    },
  });
  await show(
    [input(run, 1, "Review order"), output(run, 2, "Reading order")],
    [run],
  );
  const pane = transcript(await screen.findByText("Reading order"));
  const indicator = await findEnabledButton("Thinking...", pane);
  const user = userEvent.setup({ delay: null });
  await user.click(indicator);
  await within(await screen.findByRole("dialog")).findByText("55.0 t/s");
  expect(indicator).not.toHaveTextContent("t/s");
  await expect(
    screen.findByRole("img", { name: "Output speed" }),
  ).resolves.toBeVisible();
  expect(screen.getByText("Average TTFT").parentElement).toHaveTextContent(
    "200 ms",
  );
});

test("the thinking indicator shows live usage and releases it when the run finishes", async () => {
  const run = crypto.randomUUID();
  mockLiveDiagnostics({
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
  await user.hover(indicator);
  expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  await user.click(indicator);
  const panel = within(await screen.findByRole("dialog"));
  expect(panel.getByRole("heading", { name: "Stats for nerds" })).toBeVisible();
  const total = await panel.findByText("Total tokens");
  expect(total.parentElement).toHaveTextContent("360");
  expect(panel.getByText("Cache hit rate").parentElement).toHaveTextContent(
    "33.3%",
  );
  expect(screen.getByText("Peak 72.0 t/s")).toBeVisible();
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
  click(await findEnabledButton("Expand work history", pane));
  await expect(within(pane).findByText("Reading order")).resolves.toBeVisible();
});

async function openProgress(enabled: boolean) {
  const stream = context.mocks.deferred<(frame: LiveRunDiagnostics) => void>();
  const run = crypto.randomUUID();
  let connections = 0;
  mockLiveDiagnostics(
    {
      liveRates: {
        tps: Array.from({ length: 30 }, () => {
          return 0;
        }),
      },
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
      stream.resolve(send);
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
  await userEvent
    .setup({ delay: null })
    .click(await findEnabledButton("Thinking...", pane));
  const panel = within(await screen.findByRole("dialog"));
  await panel.findByRole("img", { name: "Output speed" });
  expect(connections).toBe(1);
  return { panel, send: await stream.promise, update };
}

test("thinking popover uses the warm diagnostics stream and refreshes saved tasks over Ably", async () => {
  const { panel, send, update } = await openProgress(true);
  expect(panel.getByText("1 / 3")).toBeVisible();
  expect(panel.getByText("Read source")).toBeVisible();
  expect(panel.getByText("Review changes").parentElement).toHaveTextContent(
    "In progress",
  );
  expect(panel.getByText("Verify").parentElement).toHaveTextContent("Pending");
  expect(panel.getByText("Ada")).toBeVisible();
  expect(panel.getByText("review")).toBeVisible();
  expect(panel.getByText("Running a command")).toBeVisible();
  expect(panel.getByText("1:05")).toBeVisible();
  expect(panel.getByText("Agent 2")).toBeVisible();
  expect(panel.getByText("Agent 2").closest("li")).toHaveTextContent("Done");
  send({
    subagents: [],
    liveRates: {
      tps: Array.from({ length: 30 }, () => {
        return 1;
      }),
    },
  });
  update("Revised plan");
  await panel.findByText("Revised plan");
  expect(panel.getByText("0 / 1")).toBeVisible();
  expect(panel.queryByText("1 / 3")).toBeNull();
  expect(panel.queryByText("Verify")).toBeNull();
  expect(panel.queryByText("Subagents")).toBeNull();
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
  await panel.findByText("Failed");
  await waitFor(() => {
    expect(panel.queryByText("Plan")).toBeNull();
  });
  expect(panel.getByText("1:22")).toBeVisible();
});

test("the original usage panel ignores subagents when disabled", async () => {
  const { panel } = await openProgress(false);
  expect(panel.queryByText("Plan")).toBeNull();
  expect(panel.queryByText("Subagents")).toBeNull();
});

test("the activity panel shows the plan, connectors and computers beside the thinking summary", async () => {
  const run = crypto.randomUUID();
  const stream = context.mocks.deferred<(frame: LiveRunDiagnostics) => void>();
  mockLiveDiagnostics({}, (send) => {
    if (!stream.settled()) {
      stream.resolve(send);
    }
  });
  const custom = customConnector();
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: [custom] });
  });
  const computer = crypto.randomUUID();
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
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
              id,
              kind: "desktop" as const,
              displayName,
              lastSeenAt: null,
              sshDependencyIds: [],
            },
          ],
        };
      }),
    });
  });
  const service = createChatRunFixtures(context).installRunChat({
    chatEvents: [
      input(run, 1, "Check launch"),
      output(run, 2, "Checking records"),
    ],
    activeRunIds: [run],
  });
  context.mocks.api(computerUseHostsContract.get, ({ params, respond }) => {
    return params.hostId === computer
      ? respond(
          200,
          computerUseHostSchema.parse({
            id: computer,
            displayName: "Build Mac",
            status: "online",
            lastSeenAt: "2026-08-01T10:00:00Z",
            createdAt: "2026-08-01T10:00:00Z",
            appVersion: "1.10.0",
            osVersion: "macOS 15",
            supportedCapabilities: [],
            permissions: { accessibility: true, screenRecording: true },
          }),
        )
      : respond(404, {
          error: { code: "NOT_FOUND", message: "Computer-use host not found" },
        });
  });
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
  const rail = within(
    await screen.findByRole("complementary", { name: "Run activity" }),
  );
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
  const slack = await rail.findByRole("img", { name: "Slack" });
  const acme = await rail.findByRole("img", { name: "Acme Search" });
  expect(rail.getAllByRole("img")).toStrictEqual([slack, acme]);
  expect(rail.queryByText("Slack")).toBeNull();
  expect(rail.queryByText("Acme Search")).toBeNull();
  const user = userEvent.setup();
  await user.hover(slack);
  await expect(screen.findByText("Slack")).resolves.toBeVisible();
  await user.unhover(slack);
  await rail.findByText("Build Mac");
  await rail.findByText("Shared");
  await rail.findByText("Online");
  expect(rail.queryByText("Other Mac")).toBeNull();
  expect(rail.getByText("Collect launch data")).toBeVisible();
  label = "Review source data";
  changeThreadActivity(RUN_THREAD_ID);
  await rail.findByText("Review source data");
  expect(rail.queryByText("Collect launch data")).toBeNull();
  service.completeRun();
  await waitFor(() => {
    expect(
      screen.queryByRole("complementary", { name: "Run activity" }),
    ).toBeNull();
  });
});

test("saved tasks refresh before the first diagnostics frame and hiding the tab cancels the connection", async () => {
  const visibility = context.mocks.browser.visibilityState("visible");
  const run = crypto.randomUUID();
  const started = context.mocks.deferred<AbortSignal>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(
    nodeTunnelContract.openAgentContext,
    async ({ request, respond }) => {
      started.resolve(request.signal);
      await release.promise;
      return respond(403, {
        error: { code: "FORBIDDEN", message: "Unavailable" },
      });
    },
  );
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
  await panel.findByText(label);
  label = "Check release notes";
  changeThreadActivity(RUN_THREAD_ID);
  await panel.findByText(label);
  await user.keyboard("{Escape}");
  expect(pending.aborted).toBeFalsy();
  visibility.changeTo("hidden");
  await waitFor(() => {
    expect(pending.aborted).toBeTruthy();
  });
  release.resolve();
});

test.each(["empty", "completed"])(
  "a queued prompt starts activity in the same %s thread when claimed",
  async (initial) => {
    const prior = crypto.randomUUID();
    const events: MockChatEventInput[] =
      initial === "empty"
        ? []
        : [
            input(prior, 1, "Previous request"),
            output(prior, 2, "Previous result"),
            end(prior, 3),
          ];
    const stream =
      context.mocks.deferred<(frame: LiveRunDiagnostics) => void>();
    const disconnect = context.mocks.deferred<() => void>();
    mockLiveDiagnostics({}, (send, close) => {
      if (!stream.settled()) {
        stream.resolve(send);
        disconnect.resolve(close);
      }
    });
    createChatRunFixtures(context).installRunChat({ chatEvents: events });
    const run = crypto.randomUUID();
    let finished = false;
    let savedId = initial === "empty" ? null : prior;
    context.mocks.api(
      chatThreadActivitySummaryContract.readActivity,
      ({ respond }) => {
        return respond(
          200,
          savedId
            ? {
                runId: savedId,
                completedAt:
                  savedId === prior || finished ? "2026-08-01T10:01:00Z" : null,
                activity: {
                  panel: {
                    connectors: [],
                    connections: [],
                    tasks: [
                      {
                        id: "saved",
                        label:
                          savedId === prior
                            ? "Previous activity"
                            : finished
                              ? "Report review"
                              : "Review the launch metrics",
                        status: "inProgress",
                      },
                    ],
                  },
                },
              }
            : null,
        );
      },
    );
    await setupPage({
      context,
      path: RUN_PATH,
      host: "app.okou.ai",
      featureSwitches: { [FeatureSwitchKey.ChatRunActivity]: true },
    });
    if (initial === "empty") {
      await screen.findByRole("textbox", { name: "Message" });
    } else {
      await screen.findByText("Previous result");
      await screen.findByText("Previous activity");
    }
    const seq = events.length + 1;
    const prompt = "Prepare the launch report";
    const queued = crypto.randomUUID();
    events.push(promptEvent({ id: queued, seqId: seq, text: prompt }));
    publishRunUpdate();
    await screen.findByText("Waiting in");
    expect(stream.settled()).toBeFalsy();
    events.push({ ...input(run, seq + 1, prompt), revokesEventId: queued });
    publishRunUpdate();
    await findEnabledButton("Stop");
    await stream.promise;
    if (initial === "completed") {
      await screen.findByText("Previous activity");
    }
    savedId = run;
    changeThreadActivity(RUN_THREAD_ID);
    await screen.findByText("Review the launch metrics");
    const live = within(
      await screen.findByRole("complementary", { name: "Run activity" }),
    );
    expect(live.getByText("In progress")).toBeInTheDocument();
    expect(screen.queryByText("Previous activity")).toBeNull();
    if (initial === "completed") {
      const close = await disconnect.promise;
      close();
      await screen.findByText("Review the launch metrics");
    }
    savedId = null;
    events.push(output(run, seq + 2, "Report ready"), end(run, seq + 3));
    publishRunUpdate();
    await screen.findByText("Report ready");
    await waitFor(() => {
      expect(screen.queryByText("Review the launch metrics")).toBeNull();
    });
    savedId = run;
    finished = true;
    changeThreadActivity(RUN_THREAD_ID);
    await screen.findByText("Report review");
    const history = within(
      await screen.findByRole("complementary", { name: "Run activity" }),
    );
    expect(history.getByText("In progress")).toBeInTheDocument();
    expect(screen.queryByText("Review the launch metrics")).toBeNull();
  },
);
