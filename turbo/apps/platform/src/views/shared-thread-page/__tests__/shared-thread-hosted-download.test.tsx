import { HttpResponse } from "msw";
// @vitest-environment-options {"url":"https://app.okou.ai/","settings":{"disableIframePageLoading":true,"disableCSSFileLoading":true,"handleDisabledFileLoadingAsSuccess":true}}
import { expect, test } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { strFromU8, unzipSync } from "fflate";
import { sharedThreadsContract } from "@okouai/api-contracts/contracts/shared-threads";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { click } from "../../../__tests__/page-helper.ts";
import { findAction } from "../../okou-page/__tests__/connector-integrations-test-helpers.ts";
import {
  serveGrantedPublication,
  grantedPublicationMembers,
  captureDownloadFailure,
} from "../../okou-page/__tests__/hosted-download-grant-boundaries.ts";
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

async function openPublication(kind: "site" | "reference" = "reference") {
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
  return panel;
}

test.each(["site", "reference"] as const)(
  "a signed-out reader downloads the complete %s publication",
  async (kind) => {
    const browser = context.mocks.browser.blobDownload();
    serveGrantedPublication(context);
    await openPublication(kind);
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

test.each(["site", "reference"] as const)(
  "a public %s downloads later batches while the first member is held, with at most four requests",
  async (kind) => {
    const browser = context.mocks.browser.blobDownload();
    const metadata = serveGrantedPublication(context, { multiBatch: true });
    const first = context.mocks.deferred<void>();
    const others = context.mocks.deferred<void>();
    const requested = new Set<string>();
    let active = 0;
    let maximum = 0;
    let othersReleased = false;
    context.mocks.http.get(
      `${new URL(metadata().files[0]!.downloadUrl).origin}/.okou/download/:token`,
      async ({ request }) => {
        const member = grantedPublicationMembers().find((file) => {
          return file.path === new URL(request.url).searchParams.get("path");
        })!;
        requested.add(member.path);
        active += 1;
        maximum = Math.max(maximum, active);
        try {
          await (member.path === "/index.html"
            ? first.promise
            : others.promise);
          return new HttpResponse(member.bytes, {
            headers: { "Content-Type": member.contentType },
          });
        } finally {
          active -= 1;
        }
      },
    );
    await openPublication(kind);
    try {
      await waitFor(() => {
        return expect(requested.size).toBe(4);
      });
      expect(maximum).toBe(4);
      others.resolve();
      othersReleased = true;
      await waitFor(() => {
        return expect(requested.size).toBe(9);
      });
      expect(browser.downloads).toHaveLength(0);
    } finally {
      first.resolve();
      if (!othersReleased) {
        others.resolve();
      }
    }
    await waitFor(() => {
      return expect(browser.downloads[0]?.filename).toBe("launch-site.zip");
    });
    expect(maximum).toBe(4);
    const files = unzipSync(
      new Uint8Array(await browser.downloads[0]!.blob!.arrayBuffer()),
    );
    expect(Object.keys(files).sort()).toStrictEqual(
      grantedPublicationMembers()
        .map((file) => {
          return file.path.slice(1);
        })
        .sort(),
    );
    for (const member of grantedPublicationMembers()) {
      expect(files[member.path.slice(1)]).toStrictEqual(member.bytes);
    }
  },
);

test("closing a public preview cancels all parallel transfers and a later download completes independently", async () => {
  const browser = context.mocks.browser.blobDownload();
  const metadata = serveGrantedPublication(context, { multiBatch: true });
  const requested = context.mocks.deferred<void>();
  const reads = new Set<string>();
  const cancelled = new Set<string>();
  const release = context.mocks.deferred<void>();
  let block = true;
  context.mocks.http.get(
    `${new URL(metadata().files[0]!.downloadUrl).origin}/.okou/download/:token`,
    async ({ request }) => {
      const member = grantedPublicationMembers().find((file) => {
        return file.path === new URL(request.url).searchParams.get("path");
      })!;
      if (block) {
        reads.add(member.path);
        request.signal.addEventListener(
          "abort",
          () => {
            cancelled.add(member.path);
          },
          {
            once: true,
          },
        );
        if (reads.size === 4) {
          requested.resolve();
        }
        await release.promise;
      }
      return new HttpResponse(member.bytes, {
        headers: { "Content-Type": member.contentType },
      });
    },
  );
  const first = await openPublication();
  const card = await screen.findByTestId("markdown-artifact-preview-html");
  try {
    await requested.promise;
    click(await findAction("button", "Close", first));
    await waitFor(() => {
      return expect(cancelled.size).toBe(4);
    });
  } finally {
    block = false;
    release.resolve();
  }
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
  for (const member of grantedPublicationMembers()) {
    expect(files[member.path.slice(1)]).toStrictEqual(member.bytes);
  }
});

test("a failed public member cancels sibling reads and the download action recovers", async () => {
  const browser = context.mocks.browser.blobDownload();
  captureDownloadFailure(context);
  const metadata = serveGrantedPublication(context, { multiBatch: true });
  const firstBatch = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const requested = new Set<string>();
  const cancelled = new Set<string>();
  let failing = true;
  context.mocks.http.get(
    `${new URL(metadata().files[0]!.downloadUrl).origin}/.okou/download/:token`,
    async ({ request }) => {
      const member = grantedPublicationMembers().find((file) => {
        return file.path === new URL(request.url).searchParams.get("path");
      })!;
      if (failing) {
        requested.add(member.path);
        if (member.path !== "/assets/site.css") {
          request.signal.addEventListener(
            "abort",
            () => {
              return cancelled.add(member.path);
            },
            { once: true },
          );
        }
        if (requested.size === 4) {
          firstBatch.resolve();
        }
        await firstBatch.promise;
        if (member.path === "/assets/site.css") {
          return new HttpResponse(null, { status: 404 });
        }
        await release.promise;
      }
      return new HttpResponse(member.bytes, {
        headers: { "Content-Type": member.contentType },
      });
    },
  );
  const panel = await openPublication();
  try {
    await waitFor(() => {
      return expect(cancelled.size).toBe(3);
    });
  } finally {
    failing = false;
    release.resolve();
  }
  await expect(
    screen.findByText("Download failed"),
  ).resolves.toBeInTheDocument();
  expect(browser.downloads).toHaveLength(0);
  const download = await findAction("button", "Download", panel);
  await waitFor(() => {
    return expect(download).toBeEnabled();
  });
  click(download);
  await waitFor(() => {
    return expect(browser.downloads[0]?.filename).toBe("launch-site.zip");
  });
  const files = unzipSync(
    new Uint8Array(await browser.downloads[0]!.blob!.arrayBuffer()),
  );
  for (const member of grantedPublicationMembers()) {
    expect(files[member.path.slice(1)]).toStrictEqual(member.bytes);
  }
});

test.each(["revoked", "redeployed"] as const)(
  "an anonymous download stops when renewal sees %s content",
  async (slow) => {
    const browser = context.mocks.browser.blobDownload();
    captureDownloadFailure(context);
    serveGrantedPublication(context, { slow });
    await openPublication();
    await expect(
      screen.findByText("Download failed"),
    ).resolves.toBeInTheDocument();
    expect(browser.downloads).toHaveLength(0);
  },
);
