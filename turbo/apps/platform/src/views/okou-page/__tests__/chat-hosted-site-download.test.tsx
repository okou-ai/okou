import {
  serveGrantedPublication,
  captureDownloadFailure,
} from "./hosted-download-grant-boundaries.ts";
// @vitest-environment-options {"url":"https://app.okou.ai/","settings":{"disableIframePageLoading":true,"disableCSSFileLoading":true,"handleDisabledFileLoadingAsSuccess":true}}
import { test, expect } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { unzipSync, strFromU8 } from "fflate";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { click } from "../../../__tests__/page-helper.ts";
import { findAction } from "./connector-integrations-test-helpers.ts";
import { conversation, assistantRow } from "./attachment-preview-boundaries.ts";
import {
  artifactFile,
  findNamedMenuItem,
} from "./chat-attachment-test-helpers.ts";
import {
  publication,
  servePublication,
  entryHtml,
  stylesheet,
  catPng,
} from "./hosted-download-boundaries.ts";
const context = testContext();
async function downloadFromLink(
  path: string,
  kind?: "presentation-html" | "hosted-site",
  image = false,
) {
  const url = new URL(path, publication).href;
  const title = "Quarterly launch report";
  const name = image ? "cat.png" : "launch-site.html";
  const label = image ? "View field photo" : "View publication";
  await conversation(context, {
    chatEvents: [assistantRow("[" + label + "](" + url + ")")],
    artifacts: [
      artifactFile(name, {
        url,
        title: kind ? title : undefined,
        artifactKind: kind,
        contentType: image ? "image/png" : "text/html",
      }),
    ],
  });
  click(await findAction("link", label));
  const panel = await screen.findByTestId("artifact-sidebar");
  click(await findAction("button", "Download artifact", panel));
  click(await findNamedMenuItem("Download"));
  return panel;
}
test.each([
  ["chat-hosted-site-download-001", "/"],
  ["chat-hosted-site-download-002", "/notes/spring?locale=en#results"],
] as const)(
  "%s saves the complete published directory from its chat link",
  async (_id, path) => {
    const browser = context.mocks.browser.blobDownload();
    servePublication(context);
    await downloadFromLink(path);
    await waitFor(() => {
      return expect(browser.downloads[0]?.filename).toBe("launch-site.zip");
    });
    const zip = unzipSync(
      new Uint8Array(await browser.downloads[0]!.blob!.arrayBuffer()),
    );
    expect(Object.keys(zip).sort()).toStrictEqual([
      "assets/cat.png",
      "assets/site.css",
      "index.html",
    ]);
    expect(strFromU8(zip["index.html"]!)).toBe(entryHtml);
    expect(strFromU8(zip["assets/site.css"]!)).toBe(stylesheet);
    expect(Array.from(zip["assets/cat.png"]!)).toStrictEqual(
      Array.from(catPng),
    );
  },
);
test.each([
  ["chat-hosted-site-download-008", "hosted-site", "website"],
  ["chat-hosted-site-download-009", "presentation-html", "presentation"],
] as const)(
  "%s preserves the title, HTML and product classification",
  async (_id, kind, product) => {
    const browser = context.mocks.browser.blobDownload(),
      analytics = context.mocks.posthog();
    servePublication(context, "single");
    const panel = await downloadFromLink("/", kind);
    expect(panel).toHaveTextContent("Quarterly launch report");
    await waitFor(() => {
      return expect(browser.downloads[0]?.filename).toBe("launch-site.html");
    });
    await expect(browser.downloads[0]!.blob!.text()).resolves.toBe(entryHtml);
    expect(analytics.events).toContainEqual(
      expect.objectContaining({
        name: "artifact_action_clicked",
        properties: {
          action: "download",
          surface: "page",
          artifact_type: product,
        },
      }),
    );
  },
);
test.each([
  ["chat-hosted-site-download-010", "server-error"],
  ["chat-hosted-site-download-011", "broken-css"],
] as const)(
  "%s reports a failed publication without saving a partial file",
  async (_id, failure) => {
    const browser = context.mocks.browser.blobDownload();
    const sentry = captureDownloadFailure(context);
    servePublication(context, failure);
    await downloadFromLink("/");
    await expect(
      screen.findByText("Download failed"),
    ).resolves.toBeInTheDocument();
    expect(browser.downloads).toStrictEqual([]);
    expect(sentry.reports).toContainEqual(
      expect.objectContaining({
        type: "message",
        message: "Hosted publication download failed",
      }),
    );
  },
);
test("chat-hosted-site-download-013 the public page remains downloadable after its manifest returns not found", async () => {
  const browser = context.mocks.browser.blobDownload();
  servePublication(context, "missing");
  await downloadFromLink("/");
  await waitFor(() => {
    return expect(browser.downloads[0]?.filename).toBe("launch-site.html");
  });
  await expect(browser.downloads[0]!.blob!.text()).resolves.toBe(entryHtml);
});
test.each([
  ["chat-hosted-site-download-014", "/assets/cat.png", "directory"],
  ["chat-hosted-site-download-016", "/image/", "image-route"],
] as const)(
  "%s saves the requested image bytes alone",
  async (_id, path, mode) => {
    const browser = context.mocks.browser.blobDownload();
    servePublication(context, mode);
    await downloadFromLink(path, undefined, true);
    await waitFor(() => {
      return expect(
        browser.downloads.map((d) => {
          return d.filename;
        }),
      ).toStrictEqual(["cat.png"]);
    });
    expect(
      new Uint8Array(await browser.downloads[0]!.blob!.arrayBuffer()),
    ).toStrictEqual(catPng);
  },
);

test.each([false, true])(
  "downloads a single original page through member grants (public: %s)",
  async (publicPage) => {
    const browser = context.mocks.browser.blobDownload();
    serveGrantedPublication(context, { single: true, publicPage });
    await downloadFromLink("/", "hosted-site");
    await waitFor(() => {
      return expect(browser.downloads[0]?.filename).toBe("launch-site.html");
    });
    await expect(browser.downloads[0]!.blob!.text()).resolves.toBe(entryHtml);
  },
);

test.each([false, true])(
  "downloads all original publication bytes through member grants (public: %s)",
  async (publicPage) => {
    const browser = context.mocks.browser.blobDownload();
    serveGrantedPublication(context, { publicPage });
    await downloadFromLink("/", "hosted-site");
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

test.each([
  ["/assets/cat.png", false],
  ["/image/", true],
  ["/%69mage", true],
] as const)(
  "downloads a private member at %s without the rest of its site",
  async (path, imageRoute) => {
    const browser = context.mocks.browser.blobDownload();
    serveGrantedPublication(context, { imageRoute });
    await downloadFromLink(path, undefined, true);
    await waitFor(() => {
      return expect(browser.downloads[0]?.filename).toBe("cat.png");
    });
    expect(
      new Uint8Array(await browser.downloads[0]!.blob!.arrayBuffer()),
    ).toStrictEqual(catPng);
    expect(browser.downloads).toHaveLength(1);
  },
);

test("renews expired member grants during a long download without changing publication bytes", async () => {
  const browser = context.mocks.browser.blobDownload();
  serveGrantedPublication(context, { slow: "renew" });
  await downloadFromLink("/");
  await waitFor(() => {
    return expect(browser.downloads[0]?.filename).toBe("launch-site.zip");
  });
  const files = unzipSync(
    new Uint8Array(await browser.downloads[0]!.blob!.arrayBuffer()),
  );
  expect(strFromU8(files["index.html"]!)).toBe(entryHtml);
  expect(strFromU8(files["assets/site.css"]!)).toBe(stylesheet);
  expect(files["assets/cat.png"]).toStrictEqual(catPng);
});

test.each(["revoked", "redeployed"] as const)(
  "does not save a partial or mixed ZIP when renewal sees %s content",
  async (slow) => {
    const browser = context.mocks.browser.blobDownload();
    const sentry = captureDownloadFailure(context);
    serveGrantedPublication(context, { slow });
    await downloadFromLink("/");
    await expect(
      screen.findByText("Download failed"),
    ).resolves.toBeInTheDocument();
    expect(browser.downloads).toStrictEqual([]);
    expect(sentry.reports).toContainEqual(
      expect.objectContaining({
        type: "message",
        message: "Hosted publication download failed",
      }),
    );
  },
);
