import { initSentry } from "../../../lib/sentry.ts";
import {
  serveGrantedPublication,
  grantedPublicationMembers,
} from "./hosted-download-grant-boundaries.ts";
// @vitest-environment-options {"url":"https://app.okou.ai/","settings":{"disableIframePageLoading":true,"disableCSSFileLoading":true,"handleDisabledFileLoadingAsSuccess":true}}
import { test, expect } from "vitest";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { unzipSync, strFromU8 } from "fflate";
import { HttpResponse } from "msw";
import { hostContract } from "@okouai/api-contracts/contracts/host";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { click } from "../../../__tests__/page-helper.ts";
import { findAction } from "./connector-integrations-test-helpers.ts";
import {
  conversation,
  assistantRow,
  listedSite,
} from "./attachment-preview-boundaries.ts";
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
async function startDownload(
  container: HTMLElement,
  label = "Download artifact",
) {
  click(await findAction("button", label, container));
  click(await findNamedMenuItem("Download"));
}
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
  const panel = await screen.findByTestId("attachment-lightbox-panel");
  await startDownload(panel, "Download options");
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
test("downloads the remaining publication members while the first file is still pending", async () => {
  const browser = context.mocks.browser.blobDownload();
  const release = context.mocks.deferred<void>();
  let released = false;
  servePublication(context);
  const files = [
    { path: "/index.html", body: entryHtml },
    { path: "/assets/site.css", body: stylesheet },
    { path: "/assets/cat.png", body: catPng },
  ];
  context.mocks.http.get(
    new URL(`/.okou/download/${"a".repeat(48)}`, publication).href,
    async ({ request }) => {
      const file = files.find((member) => {
        return member.path === new URL(request.url).searchParams.get("path");
      })!;
      if (file.path === "/index.html") {
        await release.promise;
      }
      if (file.path === "/assets/cat.png" && !released) {
        released = true;
        release.resolve();
      }
      return new HttpResponse(file.body);
    },
  );
  await downloadFromLink("/");
  try {
    await waitFor(() => {
      expect(browser.downloads[0]?.filename).toBe("launch-site.zip");
    });
  } finally {
    if (!released) {
      released = true;
      release.resolve();
    }
  }
  const archive = unzipSync(
    new Uint8Array(await browser.downloads[0]!.blob!.arrayBuffer()),
  );
  expect(strFromU8(archive["index.html"]!)).toBe(entryHtml);
  expect(strFromU8(archive["assets/site.css"]!)).toBe(stylesheet);
  expect(archive["assets/cat.png"]).toStrictEqual(catPng);
});
test("shows byte-weighted progress while a publication member is still streaming", async () => {
  const browser = context.mocks.browser.blobDownload();
  const release = context.mocks.deferred<void>();
  servePublication(context);
  const html = new TextEncoder().encode(entryHtml);
  const split = Math.floor(html.length / 2);
  context.mocks.http.get(
    new URL(`/.okou/download/${"a".repeat(48)}`, publication).href,
    ({ request }) => {
      const path = new URL(request.url).searchParams.get("path");
      return new HttpResponse(
        path === "/index.html"
          ? new ReadableStream<Uint8Array>({
              async start(controller) {
                controller.enqueue(html.slice(0, split));
                await release.promise;
                controller.enqueue(html.slice(split));
                controller.close();
              },
            })
          : path === "/assets/site.css"
            ? stylesheet
            : catPng,
      );
    },
  );
  const panel = await downloadFromLink("/");
  try {
    const ring = await within(panel).findByRole("progressbar", {
      name: "Download options",
    });
    const otherBytes =
      new TextEncoder().encode(stylesheet).length + catPng.length;
    await waitFor(() => {
      expect(ring).toHaveAttribute(
        "aria-valuenow",
        String(
          Math.floor(((split + otherBytes) / (html.length + otherBytes)) * 100),
        ),
      );
    });
    expect(browser.downloads).toHaveLength(0);
  } finally {
    release.resolve();
  }
  await waitFor(() => {
    expect(browser.downloads[0]?.filename).toBe("launch-site.zip");
    expect(within(panel).queryByRole("progressbar")).not.toBeInTheDocument();
  });
  const archive = unzipSync(
    new Uint8Array(await browser.downloads[0]!.blob!.arrayBuffer()),
  );
  expect(strFromU8(archive["index.html"]!)).toBe(entryHtml);
});
test.each([
  ["the same URL", publication, "75"],
  ["different URLs with the same filename", publication + "notes", "25"],
] as const)(
  "overlapping downloads of %s keep the earlier transfer visible after the later one finishes",
  async (_case, secondUrl, sidebarPercent) => {
    const browser = context.mocks.browser.blobDownload();
    const analytics = context.mocks.posthog();
    servePublication(context, "single");
    const html = new TextEncoder().encode(entryHtml);
    const first = context.mocks.deferred<void>();
    const second = context.mocks.deferred<void>();
    const transfers = [
      { split: Math.ceil(html.length / 4), release: first.promise },
      { split: Math.ceil((html.length * 3) / 4), release: second.promise },
    ];
    context.mocks.http.get(
      new URL(`/.okou/download/${"a".repeat(48)}`, publication).href,
      () => {
        const { split, release } = transfers.shift()!;
        return new HttpResponse(
          new ReadableStream<Uint8Array>({
            async start(controller) {
              controller.enqueue(html.slice(0, split));
              await release;
              controller.enqueue(html.slice(split));
              controller.close();
            },
          }),
        );
      },
    );
    await conversation(context, {
      chatEvents: [
        assistantRow(`[Overview](${publication}) and [Notes](${secondUrl})`),
      ],
      artifacts: [...new Set([publication, secondUrl])].map((url) => {
        if (url === publication) {
          return listedSite(context, url, "launch-site.html");
        }
        return artifactFile("launch-site.html", {
          id: crypto.randomUUID(),
          url,
          contentType: "text/html",
        });
      }),
    });
    click(await findAction("link", "Overview"));
    const panel = await screen.findByTestId("artifact-sidebar");
    await startDownload(panel);
    const ring = await within(panel).findByRole("progressbar", {
      name: "Download artifact",
    });
    try {
      expect(analytics.events).toContainEqual(
        expect.objectContaining({
          name: "artifact_action_clicked",
          properties: {
            action: "download",
            surface: "page",
            artifact_type: "website",
          },
        }),
      );
      await waitFor(() => {
        expect(ring).toHaveAttribute("aria-valuenow", "25");
      });
      await userEvent.hover(await findAction("link", "Notes"));
      const card = await screen.findByTestId("artifact-link-hover-card");
      await startDownload(card);
      try {
        await waitFor(() => {
          expect(within(card).getByRole("progressbar")).toHaveAttribute(
            "aria-valuenow",
            "75",
          );
          expect(ring).toHaveAttribute("aria-valuenow", sidebarPercent);
        });
      } finally {
        second.resolve();
      }
      await waitFor(() => {
        expect(browser.downloads).toHaveLength(1);
        expect(ring).toHaveAttribute("aria-valuenow", "25");
      });
    } finally {
      first.resolve();
    }
    await waitFor(() => {
      expect(browser.downloads).toMatchObject([
        { filename: "launch-site.html" },
        { filename: "launch-site.html" },
      ]);
      expect(ring).not.toBeInTheDocument();
    });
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
          surface: "dialog",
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
    const sentry = context.mocks.sentry();
    initSentry();
    servePublication(context, failure);
    await downloadFromLink("/");
    await expect(
      screen.findByText("Download failed"),
    ).resolves.toBeInTheDocument();
    expect(browser.downloads).toStrictEqual([]);
    expect(sentry.reports).toMatchObject([{ type: "exception" }]);
  },
);
test("an unavailable publication reports failure without downloading its readable preview", async () => {
  const browser = context.mocks.browser.blobDownload();
  servePublication(context, "missing");
  await downloadFromLink("/");
  await expect(
    screen.findByText("Download failed"),
  ).resolves.toBeInTheDocument();
  expect(browser.downloads).toHaveLength(0);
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

test.each([true, false])(
  "shows streaming byte progress for authorized downloads (single: %s)",
  async (single) => {
    const browser = context.mocks.browser.blobDownload();
    const metadata = serveGrantedPublication(context, { single });
    const release = context.mocks.deferred<void>();
    const html = new TextEncoder().encode(entryHtml);
    const split = Math.floor(html.length / 2);
    const site = metadata();
    context.mocks.http.get(
      `${new URL(site.files[0]!.downloadUrl).origin}/.okou/download/:token`,
      ({ request }) => {
        const member = grantedPublicationMembers().find((file) => {
          return file.path === new URL(request.url).searchParams.get("path");
        })!;
        return new HttpResponse(
          member.path === "/index.html"
            ? new ReadableStream<Uint8Array>({
                async start(controller) {
                  controller.enqueue(html.slice(0, split));
                  await release.promise;
                  controller.enqueue(html.slice(split));
                  controller.close();
                },
              })
            : member.bytes,
          { headers: { "Content-Type": member.contentType } },
        );
      },
    );
    const panel = await downloadFromLink("/");
    try {
      const ring = await within(panel).findByRole("progressbar", {
        name: "Download options",
      });
      await waitFor(() => {
        expect(ring).toHaveAttribute(
          "aria-valuenow",
          String(
            Math.floor(((site.size - html.length + split) / site.size) * 100),
          ),
        );
      });
      expect(browser.downloads).toHaveLength(0);
    } finally {
      release.resolve();
    }
    await waitFor(() => {
      expect(browser.downloads[0]?.filename).toBe(
        single ? "launch-site.html" : "launch-site.zip",
      );
      expect(within(panel).queryByRole("progressbar")).not.toBeInTheDocument();
    });
    const bytes = new Uint8Array(
      await browser.downloads[0]!.blob!.arrayBuffer(),
    );
    const savedHtml = single ? bytes : unzipSync(bytes)["index.html"]!;
    expect(strFromU8(savedHtml)).toBe(entryHtml);
  },
);

test("renews expired grants for the next parallel batch and preserves every member", async () => {
  const browser = context.mocks.browser.blobDownload();
  const metadata = serveGrantedPublication(context, { slow: "renew" });
  const requested = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  let lists = 0;
  context.mocks.api(hostContract.files, async ({ respond }) => {
    lists += 1;
    if (lists > 1) {
      if (lists === 2) {
        requested.resolve();
      }
      await release.promise;
    }
    return respond(200, metadata());
  });
  await downloadFromLink("/");
  try {
    await requested.promise;
    expect(browser.downloads).toHaveLength(0);
  } finally {
    release.resolve();
  }
  await waitFor(() => {
    return expect(browser.downloads[0]?.filename).toBe("launch-site.zip");
  });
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
});

test.each(["revoked", "redeployed"] as const)(
  "does not save a partial or mixed ZIP when renewal sees %s content",
  async (slow) => {
    const browser = context.mocks.browser.blobDownload();
    const sentry = context.mocks.sentry();
    initSentry();
    serveGrantedPublication(context, { slow });
    await downloadFromLink("/");
    await expect(
      screen.findByText("Download failed"),
    ).resolves.toBeInTheDocument();
    expect(browser.downloads).toStrictEqual([]);
    expect(sentry.reports).toMatchObject([{ type: "exception" }]);
  },
);

test("Hosted download diagnostics omit member grants and paths", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  const site = serveGrantedPublication(context, { single: true })();
  const url = site.files[0]!.downloadUrl;
  const options = sentry.initializations[0]?.options;
  const breadcrumb = options?.beforeBreadcrumb?.(
    { category: "fetch", data: { method: "GET", url, status_code: 403 } },
    {},
  );
  expect(breadcrumb?.data?.url).toBe(
    `${new URL(url).origin}/[hosted-download]`,
  );
  const event = await options?.beforeSend?.(
    {
      type: undefined,
      exception: {
        values: [{ type: "TypeError", value: `Failed to fetch ${url}` }],
      },
    },
    {},
  );
  expect(event?.exception?.values?.[0]?.value).toBe(
    "Hosted publication download failed",
  );
});
