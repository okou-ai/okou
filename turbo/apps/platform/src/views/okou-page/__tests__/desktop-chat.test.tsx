import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import { waitFor, within } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findButton } from "./chat-run-test-fixtures.ts";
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
