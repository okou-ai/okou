import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { builtinConnectorOauthStartContract } from "@okouai/api-contracts/contracts/connectors";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import { screen, waitFor, within } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  createChatRunFixtures,
  findButton,
  findEnabledButton,
  RUN_PATH,
  sendText,
} from "./chat-run-test-fixtures.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import {
  acme,
  design,
  directory,
  switchButton,
  switchMenu,
} from "./switcher-directory-fixture.ts";

const context = testContext();

function desktop() {
  const checks = new Set<() => Promise<boolean>>();
  const bridge = {
    verify: vi.fn<NonNullable<Window["okouDesktop"]>["verify"]>(() => {
      return Promise.resolve(true);
    }),
    failed: vi.fn<() => void>(),
    manageAccount: vi.fn<() => void>(),
    onRefreshCheck: (check: () => Promise<boolean>) => {
      checks.add(check);
      return () => {
        checks.delete(check);
      };
    },
  } satisfies NonNullable<Window["okouDesktop"]>;
  vi.stubGlobal("okouDesktop", bridge);
  return {
    ...bridge,
    canRefresh() {
      const [check] = checks;
      if (checks.size !== 1 || !check) {
        throw new Error("Expected a single mounted composer");
      }
      return check();
    },
  };
}

test("the Mac window verifies the owner and directs workspace changes to Desktop", async () => {
  const bridge = desktop();
  await directory(context, () => {
    return Promise.resolve();
  });
  const menu = await switchMenu();
  expect(bridge.verify).toHaveBeenCalledWith("taylor", acme.id);
  click(await within(menu).findByText(design.name));
  expect(bridge.manageAccount).toHaveBeenCalledTimes(1);
  const trigger = await switchButton();
  expect(
    within(trigger).getByRole("img", { name: acme.name }),
  ).toBeInTheDocument();
});

test("connector recovery asks Desktop to manage the account only on a click", async () => {
  const bridge = desktop();
  await setupPage({ context, path: "/connectors/oauth/confirm" });
  const button = await findButton("Switch account");
  expect(bridge.manageAccount).not.toHaveBeenCalled();
  click(button);
  expect(bridge.manageAccount).toHaveBeenCalledTimes(1);
});

test("confirmation keeps the provider in Desktop's cookie partition and a blocked popup leaves the request usable", async () => {
  desktop();
  const attemptId = crypto.randomUUID();
  const authorizationUrl = "https://github.example.test/approval";
  const external = context.mocks.browser.locationAssign();
  const blocked = context.mocks.browser.open(null);
  let starts = 0;
  context.mocks.api(connectorAccountsContract.inspect, ({ respond }) => {
    return respond(200, {
      results: [],
      pendingAuthorization: {
        connector: "GitHub",
        target: { kind: "builtin", connectorSlug: "github" },
        authMethod: "oauth",
        family: "builtin",
        account: { intent: "add" },
        source: "agent",
        scopes: ["read:user"],
      },
    });
  });
  context.mocks.api(
    builtinConnectorOauthStartContract.start,
    ({ request, respond }) => {
      starts++;
      expect(request.credentials).toBe("include");
      return respond(200, { authorizationUrl, oauthAttemptId: attemptId });
    },
  );
  await setupPage({
    context,
    path: `/connectors/oauth/confirm?attemptId=${attemptId}`,
  });
  click(await findButton("Connect"));
  await screen.findByRole("alert");
  expect(blocked.calls[0]?.url).toBe("about:blank");
  expect(starts).toBe(0);
  const popup = context.mocks.browser.authWindow();
  Object.defineProperty(popup, "location", { value: { href: "about:blank" } });
  context.mocks.browser.open(popup);
  click(await findButton("Connect"));
  await waitFor(() => {
    expect(popup.location.href).toBe(authorizationUrl);
  });
  expect(external.calls).toStrictEqual([]);
  expect(starts).toBe(1);
  await screen.findByText(/GitHub opens in a new window/u);
});

test.each(["completion", "stop"])(
  "Mac refresh is safe again after sending and run %s",
  async (outcome) => {
    const bridge = desktop();
    const gate = context.mocks.deferred<void>();
    const run = createChatRunFixtures(context).installRunChat({
      sendGate: gate.promise,
    });
    await setupPage({ context, path: RUN_PATH });
    await sendText("Review the launch plan.");
    await expect(bridge.canRefresh()).resolves.toBeFalsy();
    gate.resolve();
    const stop = await findEnabledButton("Stop");
    if (outcome === "stop") {
      click(stop);
      await screen.findByText("Run paused — resume anytime.");
    } else {
      run.completeRun("The plan is ready.");
      await screen.findByText("The plan is ready.");
    }
    await findButton("Send");
    await waitFor(async () => {
      await expect(bridge.canRefresh()).resolves.toBeTruthy();
    });
  },
);

test("Mac refresh is safe after the audio worklet fails to start", async () => {
  const bridge = desktop();
  const opening = context.mocks.deferred<void>();
  const worklet = context.mocks.deferred<void>();
  context.mocks.browser.voiceInput({
    rms: 0.25,
    pcmWorkletReady: () => {
      opening.resolve();
      return worklet.promise;
    },
  });
  await setupPage({ context, path: "/" });
  click(await findEnabledButton("Voice input"));
  await opening.promise;
  await screen.findByText("Opening microphone...");
  await expect(bridge.canRefresh()).resolves.toBeFalsy();
  worklet.reject(new Error("Failed to load the recording worklet"));
  await findEnabledButton("Voice input");
  await waitFor(async () => {
    await expect(bridge.canRefresh()).resolves.toBeTruthy();
  });
});

test("a pending draft holds the Mac refresh until the server acknowledges it", async () => {
  const bridge = desktop();
  const received = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(composerDraftContract.patch, async ({ respond }) => {
    received.resolve();
    await release.promise;
    return respond(204);
  });
  await setupPage({ context, path: "/" });
  const editor = await findComposerEditor();
  await expect(bridge.canRefresh()).resolves.toBeTruthy();
  await fill(editor, "Keep my last edit");
  await expect(bridge.canRefresh()).resolves.toBeFalsy();
  await received.promise;
  await expect(bridge.canRefresh()).resolves.toBeFalsy();
  release.resolve();
  await waitFor(async () => {
    await expect(bridge.canRefresh()).resolves.toBeTruthy();
  });
  expect(editor).toHaveTextContent("Keep my last edit");
});
