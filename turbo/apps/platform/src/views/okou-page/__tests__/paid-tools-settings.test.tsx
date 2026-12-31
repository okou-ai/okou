import { mockedClerk } from "../../../__tests__/mock-auth.ts";
import { paidToolsContract } from "@okouai/api-contracts/contracts/paid-tools";
import {
  imageModelPreferenceFieldsFor,
  isImageModelId,
} from "@okouai/api-contracts/contracts/image-models";
import { userModelPreferenceContract } from "@okouai/api-contracts/contracts/user-model-preference";
import type { ImageModel } from "@okouai/core/image-model-catalog";
import { act, screen, waitFor, within } from "@testing-library/react";
import { HttpResponse } from "msw";
import { test, expect } from "vitest";
import {
  click,
  holdElementAnimations,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findAction,
  getAction,
} from "./connector-integrations-test-helpers.ts";
import { billing, setBilling } from "./workspace-billing-fixtures.ts";

const context = testContext();
async function openTools(role: "admin" | "member" = "member") {
  const research = {
    id: "org_default",
    name: "Research team",
  };
  context.mocks.data.org({ ...research, role });
  await setupPage({
    context,
    path: "/?settings=preference",
    auth: {
      user: { id: "test-user-123", fullName: "Mira Lane" },
      organization: { activeOrg: research, memberships: [{ id: research.id }] },
    },
  });
  const settings = await screen.findByRole("dialog");
  await within(settings).findByRole("heading", { name: "Preference" });
  click(getAction("button", "Tools", settings));
  return settings;
}
function storedModel(selectedImageModel: ImageModel | null) {
  context.mocks.data.userModelPreference({
    selectedModel: null,
    serviceTier: null,
    modelSettings: {},
    ...imageModelPreferenceFieldsFor(selectedImageModel),
    updatedAt: null,
  });
}
function rejectImageSave() {
  context.mocks.api(
    userModelPreferenceContract.updateImageModel,
    ({ respond }) => {
      return respond(500, {
        error: {
          code: "SAVE_FAILED",
          message: "Preference service unavailable",
        },
      });
    },
  );
}
async function selectModel(settings: HTMLElement, name: RegExp) {
  const picker = await within(settings).findByRole("combobox", {
    name: "Model",
  });
  await waitFor(() => {
    return expect(picker).toBeEnabled();
  });
  click(picker);
  click(await screen.findByRole("option", { name }));
  return picker;
}
test("paid-tools-settings-001 opening Tools shows current tool states and selects the tools panel", async () => {
  const settings = await openTools();
  const tools = within(settings);
  await tools.findByRole("switch", { name: "Financial data" });
  expect(tools.getByRole("switch", { name: "Web search" })).toBeChecked();
  expect(new URL(location.href).searchParams.get("settings")).toBe("tools");
});
test("paid-tools-settings-003 only Image generation is locked during its confirmation read", async () => {
  const confirmation = context.mocks.deferred<void>();
  const reading = context.mocks.deferred<void>();
  let imageOff = false;
  context.mocks.api(paidToolsContract.get, async ({ respond }) => {
    if (imageOff) {
      reading.resolve();
      await confirmation.promise;
    }
    return respond(200, {
      disabledTools: imageOff ? ["finance", "image-generation"] : ["finance"],
    });
  });
  context.mocks.api(paidToolsContract.update, ({ body, params, respond }) => {
    imageOff = body.disabled;
    return respond(200, { toolId: params.toolId, disabled: body.disabled });
  });
  const settings = await openTools();
  const tool = within(settings);
  const image = await tool.findByRole("switch", { name: "Image generation" });
  const model = tool.getByRole("combobox", { name: "Model" });
  const checkOthers = () => {
    for (const name of [
      "Web search",
      "Advanced data research",
      "People search",
    ]) {
      const toggle = tool.getByRole("switch", { name });
      expect(toggle).toBeChecked();
      expect(toggle).not.toHaveAttribute("aria-readonly", "true");
    }
    const finance = tool.getByRole("switch", { name: "Financial data" });
    expect(finance).not.toBeChecked();
    expect(finance).not.toHaveAttribute("aria-readonly", "true");
  };
  await waitFor(() => {
    return expect(model).toBeEnabled();
  });
  expect(image).toBeChecked();
  checkOthers();
  click(image);
  await reading.promise;
  await tool.findByText("Saving…");
  // The switch shows the choice at once and holds it until it is confirmed.
  expect(image).not.toBeChecked();
  expect(image).toHaveAttribute("aria-readonly", "true");
  expect(model).toBeEnabled();
  checkOthers();
  confirmation.resolve();
  await waitFor(() => {
    return expect(model).toBeDisabled();
  });
  expect(image).not.toBeChecked();
  expect(image).not.toHaveAttribute("aria-readonly", "true");
  checkOthers();
  click(image);
  await waitFor(() => {
    return expect(model).toBeEnabled();
  });
  expect(image).toBeChecked();
});
test("paid-tools-settings-008 reopening Settings keeps the new catalog when the previous discovery finishes late", async () => {
  const pending = context.mocks.deferred<void>();
  const started = context.mocks.deferred<void>();
  let fresh = false;
  context.mocks.http.post(/\/mcp$/u, async () => {
    const title = fresh ? "Current archive" : "Retired archive";
    if (!fresh) {
      started.resolve();
      await pending.promise;
    }
    return HttpResponse.json({
      result: {
        tools: [
          {
            name: "find_archive",
            inputSchema: { type: "object" },
            _meta: { "ai.okou/data": { family: "archives" } },
          },
        ],
        _meta: {
          "ai.okou/data": {
            families: [
              {
                id: "archives",
                title: { "en-US": title },
                description: { "en-US": "Archived material" },
                summary: "Archived material",
              },
            ],
          },
        },
      },
    });
  });
  context.mocks.api(paidToolsContract.get, ({ respond }) => {
    return respond(200, { disabledTools: ["archives"] });
  });
  const settings = await openTools();
  await started.promise;
  const finishExit = holdElementAnimations(settings);
  click(getAction("button", "Close", settings));
  expect(settings).toBeInTheDocument();
  expect(new URL(location.href).searchParams.has("settings")).toBeFalsy();
  fresh = true;
  finishExit();
  await waitFor(() => {
    return expect(settings).not.toBeInTheDocument();
  });
  click(await findAction("button", "Mira Lane"));
  const menu = await screen.findByRole("menu");
  click(within(menu).getByText("Settings"));
  const reopened = await screen.findByRole("dialog");
  click(await findAction("button", "Tools", reopened));
  const view = within(reopened);
  await expect(
    view.findByRole("switch", { name: "Current archive" }),
  ).resolves.not.toBeChecked();
  await act(() => {
    pending.resolve();
    return pending.promise;
  });
  expect(
    view.getByRole("switch", { name: "Current archive" }),
  ).not.toBeChecked();
  expect(view.queryByRole("switch", { name: "Retired archive" })).toBeNull();
  expect(view.getByRole("switch", { name: "Web search" })).toBeChecked();
});

test.each([
  { id: "paid-tools-settings-015", saved: null, label: "Nano Banana 3" },
  {
    id: "paid-tools-settings-016",
    saved: "fal-ai/flux-2-pro",
    label: "FLUX.2 Pro",
  },
] as const)(
  "$id opening Tools displays $label for the member’s saved preference",
  async ({ saved, label }) => {
    storedModel(saved);
    const view = within(await openTools());
    const picker = await view.findByRole("combobox", { name: "Model" });
    await waitFor(() => {
      return expect(picker).toHaveTextContent(label);
    });
    expect(picker).toBeEnabled();
  },
);
test.each([
  [
    "FLUX.2 Pro",
    "fal-ai/flux-2-pro",
    "FLUX 3.1 Image",
    "black-forest-labs/flux-3-1-image",
  ],
  [
    "Seedream 4",
    "fal-ai/bytedance/seedream/v4/text-to-image",
    "Seedream 5.5",
    "bytedance-seed/seedream-5-5",
  ],
] as const)(
  "Tools shows the saved %s label and saves the replacement only on selection",
  async (legacyLabel, legacyModel, replacementLabel, replacementModel) => {
    storedModel(legacyModel);
    setBilling(context, () => {
      return billing("pro", { planKey: "pro" });
    });
    const writes: (string | null)[] = [];
    context.mocks.api(
      userModelPreferenceContract.updateImageModel,
      ({ body, respond }) => {
        writes.push(body.selectedImageModel);
        const preference = {
          selectedModel: null,
          serviceTier: null,
          modelSettings: {},
          ...imageModelPreferenceFieldsFor(body.selectedImageModel),
          updatedAt: "2026-12-04T07:00:00.000Z",
        };
        context.mocks.data.userModelPreference(preference);
        return respond(200, preference);
      },
    );
    await setupPage({
      context,
      path: "/?settings=tools",
    });
    const picker = await screen.findByRole("combobox", { name: "Model" });
    await waitFor(() => {
      expect(picker).toBeEnabled();
      expect(picker.textContent).toBe(legacyLabel);
    });
    click(picker);
    const options = within(await screen.findByRole("listbox"));
    const replacement = await options.findByText(replacementLabel);
    expect(options.queryByText(legacyLabel)).not.toBeInTheDocument();
    expect(writes).toStrictEqual([]);
    click(replacement);
    await waitFor(() => {
      expect(writes).toStrictEqual([replacementModel]);
      expect(picker).toBeEnabled();
      expect(picker).toHaveTextContent(replacementLabel);
    });
  },
);
test.each([
  {
    role: "admin",
    dialogName: "Choose a plan",
    tier: "limited-free-1",
    planKey: "limited-free-1",
  },
  { role: "member", dialogName: "Upgrade to Pro", tier: "pro", planKey: null },
] as const)(
  "a $role without a paid entitlement can open the upgrade dialog without changing the image preference",
  async ({ role, dialogName, tier, planKey }) => {
    setBilling(context, () => {
      return billing(tier, { planKey });
    });
    storedModel("gpt-image-2.5-sunburst");
    const writes: unknown[] = [];
    context.mocks.api(
      userModelPreferenceContract.updateImageModel,
      ({ body, respond }) => {
        writes.push(body);
        return respond(500, {
          error: { code: "SAVE_FAILED", message: "Unexpected write" },
        });
      },
    );
    const settings = await openTools(role);
    const picker = await within(settings).findByRole("combobox", {
      name: "Model",
    });
    await waitFor(() => {
      expect(picker).toBeEnabled();
      expect(picker).toHaveTextContent(/^Nano Banana 3$/u);
    });
    click(picker);
    await expect(
      screen.findByRole("option", { name: /^Nano Banana 3 \$\$$/u }),
    ).resolves.not.toHaveTextContent("Pro");
    const sunburst = await screen.findByRole("option", {
      name: /GPT Image 2\.6 Sunburst/u,
    });
    click(within(sunburst).getByText("Pro"));

    await screen.findByRole("dialog", { name: dialogName });
    expect(writes).toStrictEqual([]);
  },
);
test("paid-tools-settings-017 enabling image generation restores the saved Ideogram choice without offering it in the picker", async () => {
  storedModel("ideogram/v4");
  let disabled = true;
  context.mocks.api(paidToolsContract.get, ({ respond }) => {
    return respond(200, {
      disabledTools: disabled ? ["image-generation"] : [],
    });
  });
  context.mocks.api(paidToolsContract.update, ({ respond, params, body }) => {
    disabled = body.disabled;
    return respond(200, { toolId: params.toolId, disabled });
  });
  const view = within(await openTools());
  const model = await view.findByRole("combobox", { name: "Model" });
  await waitFor(() => {
    return expect(model).toHaveTextContent("Ideogram 4");
  });
  expect(model).toBeDisabled();
  click(view.getByRole("switch", { name: "Image generation" }));
  await waitFor(() => {
    return expect(model).toBeEnabled();
  });
  expect(model).toHaveTextContent("Ideogram 4");
  click(model);
  await screen.findByRole("option", { name: "Qwen Image 3.5 $" });
  expect(screen.queryByRole("option", { name: /Ideogram 4/u })).toBeNull();
});
test("paid-tools-settings-019 a failed preference write leaves Seedream 5.5 selected and explains the failure", async () => {
  rejectImageSave();
  const settings = await openTools();
  const model = await selectModel(settings, /Seedream 5.5/u);
  await within(settings).findByText("Your image model was not saved.");
  expect(model).toHaveTextContent("Seedream 5.5");
});
test("paid-tools-settings-020 disabling image generation discards an unsaved Qwen choice and clears its error", async () => {
  rejectImageSave();
  const settings = await openTools();
  const model = await selectModel(settings, /Qwen Image 3\.5/u);
  const view = within(settings);
  await view.findByText("Your image model was not saved.");
  expect(model).toHaveTextContent("Qwen Image 3.5");
  click(view.getByRole("switch", { name: "Image generation" }));
  await waitFor(() => {
    return expect(model).toBeDisabled();
  });
  expect(model).toHaveTextContent("Nano Banana 3");
  expect(view.queryByText("Your image model was not saved.")).toBeNull();
});
test("paid-tools-settings-022 a model choice from another session replaces the default in the open picker", async () => {
  setBilling(context, () => {
    return billing("pro", { planKey: "pro" });
  });
  const view = within(await openTools());
  const model = await view.findByRole("combobox", { name: "Model" });
  await waitFor(() => {
    expect(model).toBeEnabled();
    return expect(model).toHaveTextContent("Nano Banana 3");
  });
  // During rollback the serving API can still return the previous ID.
  context.mocks.data.userModelPreference({
    selectedModel: null,
    serviceTier: null,
    modelSettings: {},
    selectedImageModel: "gpt-image-2.5-flare",
    updatedAt: null,
  });
  context.mocks.ably.trigger("userPreferenceChanged", {
    kinds: ["defaultImageModel"],
  });
  await waitFor(() => {
    return expect(model).toHaveTextContent(/^GPT Image 2\.6 Sunburst$/u);
  });
});

const saveFields = ["web search", "image model"] as const;

async function startPendingSave(field: (typeof saveFields)[number]) {
  const token = context.mocks.deferred<string>();
  const writes: (string | null)[] = [];
  if (field === "web search") {
    context.mocks.api(
      paidToolsContract.update,
      ({ params, body, request, respond }) => {
        writes.push(request.headers.get("authorization"));
        return respond(200, {
          toolId: params.toolId,
          disabled: body.disabled,
        });
      },
    );
  } else {
    context.mocks.api(
      userModelPreferenceContract.updateImageModel,
      ({ body, request, respond }) => {
        writes.push(request.headers.get("authorization"));
        return respond(200, {
          selectedModel: null,
          serviceTier: null,
          modelSettings: {},
          ...imageModelPreferenceFieldsFor(body.selectedImageModel),
          updatedAt: null,
        });
      },
    );
  }
  const settings = await openTools();
  const tools = within(settings);
  const web = await tools.findByRole("switch", { name: "Web search" });
  await waitFor(() => {
    expect(tools.getByRole("combobox", { name: "Model" })).toBeEnabled();
  });
  const requested = context.mocks.deferred<void>();
  mockedClerk.sessionGetToken.mockImplementationOnce(() => {
    requested.resolve();
    return token.promise;
  });
  if (field === "image model") {
    await selectModel(settings, /Qwen Image 3\.5/);
  } else {
    click(web);
  }
  await tools.findByText("Saving…");
  await requested.promise;
  return { token, writes };
}

test.each(saveFields)(
  "A pending %s save uses the signed-in member's credential when it arrives",
  async (field) => {
    const { token, writes } = await startPendingSave(field);
    token.resolve("research-member");
    await waitFor(() => {
      expect(writes).toStrictEqual(["Bearer research-member"]);
    });
  },
);

test.each(saveFields)(
  "Changing workspace cancels the pending %s save before its token arrives",
  async (field) => {
    const { token, writes } = await startPendingSave(field);
    const clerk = context.mocks.clerk();
    await act(async () => {
      clerk.organization({
        activeOrg: { id: "org_second", name: "Second workspace" },
        memberships: [{ id: "org_second" }],
      });
      clerk.stateChanged();
      token.resolve("research-member");
      await token.promise;
    });
    expect(location.pathname + location.search).toBe("/");
    expect(writes).toStrictEqual([]);
  },
);

test("paid-tools-settings-025 tool rows show the switches and save the selected image model", async () => {
  const saved = context.mocks.deferred<ImageModel | null>();
  context.mocks.api(
    userModelPreferenceContract.updateImageModel,
    ({ body, respond }) => {
      const selectedImageModel = body.selectedImageModel;
      const value = isImageModelId(selectedImageModel)
        ? selectedImageModel
        : null;
      saved.resolve(value);
      return respond(200, {
        selectedModel: null,
        serviceTier: null,
        modelSettings: {},
        ...imageModelPreferenceFieldsFor(value),
        updatedAt: null,
      });
    },
  );
  const settings = await openTools();
  const tools = within(settings);
  await tools.findByRole("switch", { name: "Financial data" });
  expect(tools.getByRole("switch", { name: "Image generation" })).toBeChecked();
  expect(tools.getByRole("switch", { name: "Web search" })).toBeChecked();
  const model = await selectModel(settings, /Qwen Image 3\.5/u);
  await expect(saved.promise).resolves.toBe(
    "alibaba/qwen-image-3/text-to-image",
  );
  await waitFor(() => {
    return expect(model).toBeEnabled();
  });
});
test("paid-tools-settings-026 a rejected change returns the switch and explains the failure in its row", async () => {
  const saving = context.mocks.deferred<void>();
  context.mocks.api(paidToolsContract.update, async ({ respond }) => {
    await saving.promise;
    return respond(500, {
      error: { code: "SAVE_FAILED", message: "Tool service unavailable" },
    });
  });
  const settings = within(await openTools());
  const web = await settings.findByRole("switch", { name: "Web search" });
  await waitFor(() => {
    return expect(web).toBeChecked();
  });
  click(web);
  await settings.findByText(
    "Supported subscriptions still use their own web search.",
  );
  expect(web).not.toBeChecked();
  saving.resolve();
  await settings.findByText("Your change was not saved.");
  expect(web).toBeChecked();
});
test("a confirmed enable supersedes an earlier disable error after another tool refreshes the list", async () => {
  let webOff = false;
  context.mocks.api(paidToolsContract.get, ({ respond }) => {
    return respond(200, {
      disabledTools: webOff ? ["web-search", "image-generation"] : [],
    });
  });
  context.mocks.api(paidToolsContract.update, ({ body, params, respond }) => {
    if (params.toolId === "web-search" && body.disabled) {
      return respond(500, {
        error: { code: "SAVE_FAILED", message: "Unavailable" },
      });
    }
    webOff = params.toolId === "image-generation";
    return respond(200, { toolId: params.toolId, disabled: body.disabled });
  });
  const settings = within(await openTools());
  const web = await settings.findByRole("switch", { name: "Web search" });
  await waitFor(() => {
    return expect(web).toBeChecked();
  });
  click(web);
  await settings.findByText("Your change was not saved.");
  click(settings.getByRole("switch", { name: "Image generation" }));
  await waitFor(() => {
    return expect(web).not.toBeChecked();
  });
  click(web);
  await waitFor(() => {
    expect(web).toBeChecked();
    expect(web).not.toHaveAttribute("aria-readonly", "true");
    expect(settings.queryByText("Your change was not saved.")).toBeNull();
  });
});

test("paid-tools-settings-027 tools sit under their job and a new Router family still gets a row", async () => {
  const settings = within(await openTools());
  await settings.findByRole("switch", { name: "Financial data" });
  const group = (name: string) => {
    return within(settings.getByRole("list", { name }));
  };
  expect(
    group("Everyday").getByRole("switch", { name: "Web search" }),
  ).toBeChecked();
  expect(
    group("Customers and markets").getByRole("switch", {
      name: "Financial data",
    }),
  ).toBeChecked();
  expect(
    group("More tools").getByRole("switch", { name: "People search" }),
  ).toBeChecked();
});
test("paid-tools-settings-028 a failed catalog keeps Okou's own tools usable and can be loaded again", async () => {
  let available = false;
  context.mocks.http.post(/\/mcp$/u, () => {
    if (!available) {
      return new HttpResponse(null, { status: 503 });
    }
    return HttpResponse.json({
      result: {
        tools: [
          {
            name: "finance_quote",
            inputSchema: { type: "object" },
            _meta: { "ai.okou/data": { family: "finance" } },
          },
        ],
        _meta: {
          "ai.okou/data": {
            families: [
              {
                id: "finance",
                title: { "en-US": "Financial data" },
                description: { "en-US": "Look up quotes." },
              },
            ],
          },
        },
      },
    });
  });
  const settings = await openTools();
  const tools = within(settings);
  await tools.findByText("Some tools could not be loaded.");
  expect(tools.getByRole("switch", { name: "Web search" })).toBeChecked();
  available = true;
  click(getAction("button", "Try again", settings));
  await expect(
    tools.findByRole("switch", { name: "Financial data" }),
  ).resolves.toBeChecked();
});
test("paid-tools-settings-029 the usage link leads from Tools to the credit usage records", async () => {
  const settings = await openTools();
  click(await findAction("button", "View usage", settings));
  await within(settings).findByRole("heading", { name: "Credit usage" });
  expect(new URL(location.href).searchParams.get("settings")).toBe(
    "usage-records",
  );
});
test("paid-tools-settings-030 a switch keeps its unsaved position when the catalog fails during the save", async () => {
  const catalog = context.mocks.deferred<void>();
  const saving = context.mocks.deferred<void>();
  context.mocks.http.post(/\/mcp$/u, async () => {
    await catalog.promise;
    return new HttpResponse(null, { status: 503 });
  });
  context.mocks.api(paidToolsContract.update, async ({ params, respond }) => {
    await saving.promise;
    return respond(200, { toolId: params.toolId, disabled: true });
  });
  const settings = within(await openTools());
  const web = () => {
    return settings.getByRole("switch", { name: "Web search" });
  };
  await settings.findByRole("switch", { name: "Web search" });
  await waitFor(() => {
    return expect(web()).toBeChecked();
  });
  click(web());
  await settings.findByText("Saving…");
  catalog.resolve();
  await settings.findByText("Some tools could not be loaded.");
  expect(web()).not.toBeChecked();
  expect(web()).toHaveAttribute("aria-readonly", "true");
  saving.resolve();
});
