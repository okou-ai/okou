import { connectorAccountsContract } from "@okouai/api-contracts/client/connector-accounts";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import { setupPage } from "../../__tests__/page-helper.ts";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { testContext } from "./test-helpers.ts";

const context = testContext();

test("connector-proxy-001 only an Okou 426 can force the app to reload", async () => {
  const reload = vi.spyOn(window.location, "reload");
  let source: string | undefined;
  context.mocks.http.get("*" + connectorAccountsContract.proxyGet.path, () => {
    return new HttpResponse("Upgrade required", {
      status: 426,
      headers: source ? { "X-Okou-Response-Source": source } : {},
    });
  });
  await setupPage({ context, path: "/connectors" });
  const client = context.store.get(apiClient$)(connectorAccountsContract);
  function read() {
    return accept(
      client.proxyGet({
        params: { connectionId: context.resourceId },
        query: { kind: "builtin", connectorSlug: "github" },
        headers: { "x-okou-target-url": "https://api.github.com/user" },
        fetchOptions: { signal: context.signal },
      }),
      [426],
      context.signal,
    );
  }

  for (source of ["upstream", undefined, "unknown"]) {
    const response = await read();
    expect(response.status).toBe(426);
    await expect(response.text()).resolves.toBe("Upgrade required");
  }
  expect(reload).not.toHaveBeenCalled();
  expect(window._okou?.rootSignal.aborted).toBeFalsy();

  source = "okou";
  await expect(read()).rejects.toThrow("Client upgrade required");
  expect(window._okou?.rootSignal.aborted).toBeTruthy();
  expect(reload).toHaveBeenCalledTimes(1);
});
