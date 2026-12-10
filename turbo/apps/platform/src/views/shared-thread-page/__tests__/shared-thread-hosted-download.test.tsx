import { HttpResponse } from "msw";
// @vitest-environment-options {"url":"https://app.okou.ai/","settings":{"disableIframePageLoading":true,"disableCSSFileLoading":true,"handleDisabledFileLoadingAsSuccess":true}}
import { expect, test } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { strFromU8, unzipSync } from "fflate";
import { sharedThreadsContract } from "@okouai/api-contracts/contracts/shared-threads";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { click } from "../../../__tests__/page-helper.ts";
import { findAction } from "../../okou-page/__tests__/connector-integrations-test-helpers.ts";
import { serveGrantedPublication } from "../../okou-page/__tests__/hosted-download-grant-boundaries.ts";
import {
  catPng,
  entryHtml,
  publication,
  stylesheet,
} from "../../okou-page/__tests__/hosted-download-boundaries.ts";
import {
  sharedThread,
  setupSharedThreadPage,
} from "./shared-thread-test-helpers.ts";
import {
  publicConversation,
  sharedBody,
  sharedFile,
} from "./shared-preview-boundaries.ts";

const context = testContext();

test.each(["site", "reference"] as const)(
  "a signed-out reader downloads the complete %s publication",
  async (kind) => {
    const browser = context.mocks.browser.blobDownload();
    serveGrantedPublication(context);
    if (kind === "reference") {
      const site = sharedFile("lightsite1.html", "text/html");
      await publicConversation(
        context,
        [site],
        [sharedBody(`![Publication](${site.original})`)],
      );
    } else {
      context.mocks.api(sharedThreadsContract.get, ({ respond }) => {
        return respond(
          200,
          sharedThread({
            messages: [
              {
                role: "assistant",
                messageIndex: 0,
                content: `![Publication](${publication})`,
              },
            ],
          }),
        );
      });
      await setupSharedThreadPage(context, { host: "app.okou.ai" });
    }
    click(await screen.findByTestId("markdown-artifact-preview-html"));
    const panel = await screen.findByTestId("public-artifact-lightbox");
    click(await findAction("button", "Download", panel));
    await waitFor(() => {
      return expect(browser.downloads[0]?.filename).toBe("launch-site.zip");
    });
    const files = unzipSync(
      new Uint8Array(await browser.downloads[0]!.blob!.arrayBuffer()),
    );
    expect(Object.keys(files).sort()).toStrictEqual([
      "assets/cat.png",
      "assets/site.css",
      "index.html",
    ]);
    expect(strFromU8(files["index.html"]!)).toBe(entryHtml);
    expect(strFromU8(files["assets/site.css"]!)).toBe(stylesheet);
    expect(files["assets/cat.png"]).toStrictEqual(catPng);
  },
);

test("closing a public preview cancels its transfer and a later download completes independently", async () => {
  const browser = context.mocks.browser.blobDownload();
  const metadata = serveGrantedPublication(context);
  const requested = context.mocks.deferred<void>();
  const cancelled = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  let block = true;
  context.mocks.http.get(
    metadata().files[0]!.downloadUrl,
    async ({ request }) => {
      if (block) {
        block = false;
        request.signal.addEventListener(
          "abort",
          () => {
            return cancelled.resolve();
          },
          {
            once: true,
          },
        );
        requested.resolve();
        await release.promise;
      }
      return HttpResponse.html(entryHtml);
    },
  );
  const site = sharedFile("lightsite1.html", "text/html");
  await publicConversation(
    context,
    [site],
    [sharedBody(`![Publication](${site.original})`)],
  );
  const card = await screen.findByTestId("markdown-artifact-preview-html");
  click(card);
  const first = await screen.findByTestId("public-artifact-lightbox");
  click(await findAction("button", "Download", first));
  await requested.promise;
  click(await findAction("button", "Close", first));
  await cancelled.promise;
  release.resolve();
  await waitFor(() => {
    return expect(first).not.toBeInTheDocument();
  });
  click(card);
  const second = await screen.findByTestId("public-artifact-lightbox");
  click(await findAction("button", "Download", second));
  await waitFor(() => {
    return expect(browser.downloads[0]?.filename).toBe("launch-site.zip");
  });
  expect(browser.downloads).toHaveLength(1);
  const files = unzipSync(
    new Uint8Array(await browser.downloads[0]!.blob!.arrayBuffer()),
  );
  expect(strFromU8(files["index.html"]!)).toBe(entryHtml);
});
