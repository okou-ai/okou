import { userExportContract } from "@okouai/api-contracts/contracts/user-export";
import { screen } from "@testing-library/react";
import { expect, test, vi } from "vitest";

import { setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";

const context = testContext();

test.each([
  ["Web", undefined, "https://pr-431-api.omby.ai"],
  ["Desktop", true, "https://pr-431-api.omby.ai"],
  ["legacy Desktop", false, "https://okou-api-preview-pr-431.vm0.workers.dev"],
] as const)(
  "Trusted preview access reaches the matching preview API for %s",
  async (_client, usePreviewGateway, origin) => {
    if (usePreviewGateway !== undefined) {
      vi.stubGlobal("okouDesktop", {
        usePreviewGateway,
        verify: () => {
          return Promise.resolve(true);
        },
        failed: vi.fn<() => void>(),
        manageAccount: vi.fn<() => void>(),
        onRefreshCheck: () => {
          return vi.fn<() => void>();
        },
      } satisfies NonNullable<Window["okouDesktop"]>);
    }
    const secret = "preview-secret-431";
    const statusRequest: {
      latest: { origin: string; bypass: string | null } | null;
    } = { latest: null };
    context.mocks.api(userExportContract.get, ({ request, respond }) => {
      statusRequest.latest = {
        origin: new URL(request.url).origin,
        bypass: request.headers.get("x-vercel-protection-bypass"),
      };
      return respond(200, { job: null, canExport: true, nextExportAt: null });
    });

    await setupPage({
      context,
      path: `/export?x-vercel-protection-bypass=${secret}`,
      host: "pr-431-app.omby.ai",
    });

    await expect(
      screen.findByRole("heading", { name: "Export data" }),
    ).resolves.toBeInTheDocument();
    await expect(
      screen.findByText("Export my data"),
    ).resolves.toBeInTheDocument();
    expect(statusRequest.latest).toStrictEqual({
      origin,
      bypass: secret,
    });
  },
);
