import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  OKOU_CHATGPT_PLUGIN_URL,
  OKOU_MCP_ENDPOINT,
} from "../connect-mcp-dialog.tsx";
import { mcpHeroDemoPoster, mcpHeroDemoVideo } from "../platform-assets.ts";

const context = testContext();

function setupWorkspaceHome() {
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  return setupPage({
    context,
    path: "/",
    featureSwitches: {
      [FeatureSwitchKey.WorkspaceMode]: true,
    },
  });
}

function findFastControlByLabel(
  role: "button" | "tab" | "link",
  label: string,
  container?: HTMLElement,
): HTMLElement {
  const match = queryAllByRoleFast(role, container).find((el) => {
    return (
      el.getAttribute("aria-label") === label || el.textContent.trim() === label
    );
  });
  if (!match) {
    throw new Error(`Missing ${role} "${label}"`);
  }
  return match;
}

test("opens the Connect MCP dialog from the workspace sidebar footer and switches across all five agents", async () => {
  const writeText = vi.fn<(text: string) => Promise<void>>(() => {
    return Promise.resolve();
  });
  Object.defineProperty(navigator, "clipboard", {
    configurable: true,
    value: { writeText },
  });

  await setupWorkspaceHome();

  const trigger = await waitFor(() => {
    return findFastControlByLabel("button", "Connect MCP");
  });
  expect(trigger).toHaveTextContent("MCP");
  click(trigger);

  const dialog = await screen.findByRole("dialog", {
    name: "Connect any AI agent",
  });
  const video = dialog.querySelector("video");
  expect(video).not.toBeNull();
  expect(video?.getAttribute("src")).toBe(mcpHeroDemoVideo);
  expect(video?.getAttribute("poster")).toBe(mcpHeroDemoPoster);

  for (const label of [
    "ChatGPT",
    "Codex",
    "Claude",
    "Antigravity",
    "Other agents",
  ]) {
    expect(findFastControlByLabel("tab", label, dialog)).toBeInTheDocument();
  }

  const chatGptLink = findFastControlByLabel("link", "Add to ChatGPT", dialog);
  expect(chatGptLink).toHaveAttribute("href", OKOU_CHATGPT_PLUGIN_URL);

  click(findFastControlByLabel("tab", "Codex", dialog));
  click(findFastControlByLabel("button", "Copy setup prompt", dialog));
  await waitFor(() => {
    expect(writeText).toHaveBeenCalledWith(
      expect.stringContaining(`codex mcp add okou --url ${OKOU_MCP_ENDPOINT}`),
    );
  });

  click(findFastControlByLabel("tab", "Claude", dialog));
  click(findFastControlByLabel("button", "Copy setup prompt", dialog));
  await waitFor(() => {
    expect(writeText).toHaveBeenCalledWith(
      expect.stringContaining(
        `claude mcp add --transport http okou ${OKOU_MCP_ENDPOINT}`,
      ),
    );
  });

  click(findFastControlByLabel("tab", "Antigravity", dialog));
  expect(dialog).toHaveTextContent("/mcp");
  click(findFastControlByLabel("button", "Copy setup prompt", dialog));
  await waitFor(() => {
    expect(writeText).toHaveBeenCalledWith(
      expect.stringContaining(
        `agy mcp add --type http okou ${OKOU_MCP_ENDPOINT}`,
      ),
    );
    expect(writeText).toHaveBeenCalledWith(expect.stringContaining("/mcp"));
  });

  click(findFastControlByLabel("tab", "Other agents", dialog));
  click(findFastControlByLabel("button", "Copy MCP URL", dialog));
  await waitFor(() => {
    expect(writeText).toHaveBeenCalledWith(OKOU_MCP_ENDPOINT);
  });
});

test("keeps the MCP trigger hidden when workspace mode is off", async () => {
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  await setupPage({
    context,
    path: "/",
    featureSwitches: {
      [FeatureSwitchKey.WorkspaceMode]: false,
    },
  });

  expect(
    queryAllByRoleFast("button").find((el) => {
      return el.getAttribute("aria-label") === "Connect MCP";
    }),
  ).toBeUndefined();
});
