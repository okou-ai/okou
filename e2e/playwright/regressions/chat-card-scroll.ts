import assert from "node:assert/strict";
import { mkdir, writeFile } from "node:fs/promises";
import path from "node:path";
import { chromium, webkit, type Page } from "@playwright/test";

// Use a prepared preview chat and private authenticated storage state. This
// script only holds GET responses; it does not create messages or grant access.
// pnpm exec tsx playwright/regressions/chat-card-scroll.ts \
//   <app-origin> <api-origin> <thread-id> <storage-state.json> <output-dir> \
//   <recovery|connector|mail|mail-approval|browser|banking|permission|elicitation|video> <card-count>
// The chat must overflow by at least 240px and contain the selected card family.
// For elicitation, use an unanswered form or one with a receipt outside the loaded transcript.

// For video, enable chatMediaGallery and use a non-16:9 MP4 in the transcript.
const scenarios = {
  video: {
    frame:
      '[data-scroll-container] [data-slot="chat-card"]:has(video[controls])',
    pending: '[data-scroll-container] [data-slot="chat-card"] video[controls]',
    ready: '[data-scroll-container] [data-slot="chat-card"] video[controls]',
    request: /\.mp4$/iu,
  },
  recovery: {
    frame: '[data-testid="assistant-error-card-shell"]',
    pending: '[data-testid="assistant-error-card-loading"]',
    ready: '[data-testid="assistant-error-recovery"]',
    request: /^\/api\/runs\/[0-9a-f-]{36}$/u,
  },
  connector: {
    frame: '[data-testid="connector-action-card-shell"]',
    pending: '[data-testid="connector-action-card-loading"]',
    ready:
      '[data-testid="connector-action-card"], [data-testid="connector-action-card-shell"] [data-testid="unavailable-action-card"]',
    request:
      /^\/api\/connector-catalog\/(?!status$|discovery$|diagnostics$)[^/]+$/u,
  },
  // Use a thread whose action links all resolve to email reviews. Hold the
  // initial type lookup so the comparison spans both reads, including the
  // handoff from a generic request to a single draft or a batch.
  "mail-approval": {
    frame: '[data-testid="chat-action-card"]',
    pending: '[data-testid="chat-action-card"][aria-busy="true"]',
    ready:
      '[data-testid="chat-action-card"] :is([data-mail-draft-status], [data-testid="mail-draft-batch-card-shell"])',
    request: /^\/api\/chat\/actions\/[0-9a-f-]{36}$/u,
  },
  mail: {
    frame: '[data-testid="mail-draft-card-shell"]',
    pending: '[data-testid="mail-draft-card-loading"]',
    ready: "[data-mail-draft-status]",
    request: /^\/api\/mail\/drafts\/[0-9a-f-]{36}$/u,
  },
  browser: {
    frame: '[data-testid="browser-session-card-shell"]',
    pending: '[data-testid="browser-session-card-loading"]',
    ready: "[data-browser-session-card]",
    request: /^\/api\/chat-threads\/[0-9a-f-]{36}\/browser$/u,
  },
  banking: {
    frame: '[data-testid="banking-action-card-shell"]',
    pending: '[data-testid="banking-action-card-loading"]',
    ready:
      '[data-testid="banking-action-card"], [data-testid="banking-action-card-error"]',
    request: /^\/api\/banking\/access-requests\/[0-9a-f-]{36}$/u,
  },
  permission: {
    frame: '[data-testid="permission-action-card-shell"]',
    pending: '[data-testid="permission-action-card"][aria-busy="true"]',
    ready: '[data-testid="permission-action-card"][aria-busy="false"]',
    request: /^\/api\/connector-catalog\/[^/]+\/permissions$/u,
  },
  elicitation: {
    frame: '[data-testid="elicitation-action-card"]',
    pending: '[data-testid="elicitation-action-card"] form[aria-busy="true"]',
    // Submit can still be disabled when a required choice has no selection.
    ready:
      '[data-testid="elicitation-action-card"] form[aria-busy="false"]:has(button:enabled), [data-testid="elicitation-action-card-submitted"]',
    request:
      /^\/api\/chat-threads\/[0-9a-f-]{36}\/inputs\/[0-9a-f-]{36}\/status$/u,
  },
};

function measure(page: Page, selector: string) {
  return page.evaluate((frameSelector) => {
    const scroll = document.querySelector("[data-scroll-container]");
    if (!scroll) {
      throw new Error("Chat scroll container is missing");
    }
    return {
      awayFromBottom:
        document.querySelector("[data-scroll-to-bottom]") !== null,
      scrollTop: scroll.scrollTop,
      scrollHeight: scroll.scrollHeight,
      clientHeight: scroll.clientHeight,
      frames: Array.from(document.querySelectorAll(frameSelector), (frame) => {
        const rect = frame.getBoundingClientRect();
        const geometry = {
          top: rect.top,
          left: rect.left,
          width: rect.width,
          height: rect.height,
        };
        if (!frame.matches('[data-testid="chat-action-card"]')) {
          return geometry;
        }
        const style = getComputedStyle(frame);
        return {
          ...geometry,
          border: style.border,
          radius: style.borderRadius,
          shadow: style.boxShadow,
          background: style.backgroundColor,
        };
      }),
    };
  }, selector);
}

async function painted(page: Page) {
  await page.evaluate(
    () =>
      new Promise<void>((resolve) => {
        requestAnimationFrame(() => requestAnimationFrame(() => resolve()));
      }),
  );
}

async function main() {
  const [appOrigin, apiOrigin, threadId, storageState, outputDir, kind, count] =
    process.argv.slice(2);
  assert(
    appOrigin &&
      apiOrigin &&
      threadId &&
      storageState &&
      outputDir &&
      kind &&
      count,
  );
  assert(Object.hasOwn(scenarios, kind), `Unknown card family: ${kind}`);
  const scenario = scenarios[kind as keyof typeof scenarios];
  const expected = Number(count);
  assert(Number.isInteger(expected) && expected > 0);
  await mkdir(outputDir, { recursive: true });

  for (const engine of [chromium, webkit]) {
    const browser = await engine.launch();
    try {
      for (const viewport of [
        { width: 1440, height: 900 },
        { width: 390, height: 844 },
      ]) {
        for (const position of ["bottom", "history"]) {
          const context = await browser.newContext({ storageState, viewport });
          context.setDefaultTimeout(30_000);
          try {
            const page = await context.newPage();
            for (const cache of ["cold", "warm"]) {
              let release!: () => void;
              const gate = new Promise<void>((resolve) => {
                release = resolve;
              });
              let held = 0;
              await page.route(
                (url) =>
                  (kind === "video" || url.origin === apiOrigin) &&
                  scenario.request.test(url.pathname),
                async (route) => {
                  if (route.request().method() !== "GET") {
                    await route.continue();
                    return;
                  }
                  if (kind === "video") {
                    // Preserve native range requests and streaming responses.
                    held += 1;
                    await gate;
                    await route.continue();
                    return;
                  }
                  const response = await route.fetch();
                  held += 1;
                  await gate;
                  await route.fulfill({ response });
                },
              );
              const label = `${engine.name()}-${kind}-${viewport.width}-${position}-${cache}`;
              try {
                await page.goto(new URL(`/chats/${threadId}`, appOrigin).href);
                await page.waitForFunction(
                  ({ pending, expected }) => {
                    const scroll = document.querySelector(
                      "[data-scroll-container]",
                    );
                    return (
                      document.querySelectorAll(pending).length === expected &&
                      scroll &&
                      scroll.scrollHeight - scroll.clientHeight > 240 &&
                      Math.abs(
                        scroll.scrollHeight -
                          scroll.clientHeight -
                          scroll.scrollTop,
                      ) <= 1
                    );
                  },
                  { pending: scenario.pending, expected },
                );
                await page.evaluate(() =>
                  document.fonts.ready.then(() => undefined),
                );
                if (position === "history") {
                  // The transcript only remembers scrolling initiated by the reader.
                  const pane = page.locator("[data-scroll-container]");
                  await pane.hover();
                  // WebKit animates wheel input. Capture the baseline only
                  // after the reader's scroll has finished.
                  const movement = await pane.evaluateHandle((element) => {
                    const state = { finished: false };
                    element.addEventListener(
                      "scrollend",
                      () => {
                        state.finished = true;
                      },
                      { once: true },
                    );
                    return state;
                  });
                  await page.mouse.wheel(0, -240);
                  await page.waitForFunction((state) => {
                    const scroll = document.querySelector(
                      "[data-scroll-container]",
                    );
                    return (
                      state.finished &&
                      scroll &&
                      scroll.scrollHeight -
                        scroll.clientHeight -
                        scroll.scrollTop >
                        10 &&
                      document.querySelector("[data-scroll-to-bottom]") !== null
                    );
                  }, movement);
                }
                await painted(page);
                assert.equal(
                  await page.locator(scenario.frame).count(),
                  expected,
                );
                const frames = await page
                  .locator(scenario.frame)
                  .elementHandles();
                const before = await measure(page, scenario.frame);
                assert.equal(
                  before.awayFromBottom,
                  position === "history",
                  `${label}: unexpected initial bottom control`,
                );
                const initialGap =
                  before.scrollHeight - before.clientHeight - before.scrollTop;

                if (kind === "video") {
                  assert(
                    await page
                      .locator(scenario.pending)
                      .evaluateAll((nodes) =>
                        nodes.every(
                          (node) =>
                            node instanceof HTMLVideoElement &&
                            node.readyState === 0,
                        ),
                      ),
                    `${label}: metadata already loaded`,
                  );
                }
                release();
                await page.waitForFunction(
                  ({ ready, expected }) =>
                    document.querySelectorAll(ready).length === expected,
                  { ready: scenario.ready, expected },
                );
                await painted(page);
                if (kind === "video") {
                  await page.waitForFunction(
                    ({ selector, expected }) => {
                      const videos = Array.from(
                        document.querySelectorAll<HTMLVideoElement>(selector),
                      );
                      return (
                        videos.length === expected &&
                        videos.every((video) => video.videoHeight > 0) &&
                        videos.some(
                          (video) =>
                            video.videoWidth * 9 !== video.videoHeight * 16,
                        )
                      );
                    },
                    { selector: scenario.ready, expected },
                  );
                  await painted(page);
                  await page
                    .locator(scenario.frame)
                    .evaluateAll((nodes) =>
                      Promise.all(
                        nodes.flatMap((node) =>
                          node
                            .getAnimations()
                            .map((animation) => animation.finished),
                        ),
                      ),
                    );
                }
                for (const frame of frames) {
                  assert(
                    await frame.evaluate((node) => node.isConnected),
                    `${label}: frame replaced`,
                  );
                }
                const after = await measure(page, scenario.frame);
                await writeFile(
                  path.join(outputDir, `${label}.json`),
                  JSON.stringify({ label, held, before, after }, null, 2),
                );
                assert(held > 0, `${label}: no matching response was held`);
                assert.equal(
                  after.scrollHeight,
                  before.scrollHeight,
                  `${label}: transcript height changed`,
                );
                assert.equal(
                  after.clientHeight,
                  before.clientHeight,
                  `${label}: viewport changed`,
                );
                assert(
                  Math.abs(after.scrollTop - before.scrollTop) <= 1,
                  `${label}: reading position moved`,
                );
                assert.deepEqual(
                  after.frames,
                  before.frames,
                  `${label}: card geometry or surface changed`,
                );
                const gap =
                  after.scrollHeight - after.clientHeight - after.scrollTop;
                assert(
                  Math.abs(gap - (position === "bottom" ? 0 : initialGap)) <= 1,
                  `${label}: lost the requested reading position`,
                );
                assert.equal(
                  after.awayFromBottom,
                  before.awayFromBottom,
                  `${label}: bottom control changed`,
                );
                console.log(`${label}: passed`);
              } finally {
                release();
                await page.unrouteAll({ behavior: "wait" });
              }
            }
          } finally {
            await context.close();
          }
        }
      }
    } finally {
      await browser.close();
    }
  }
}

main().catch((error: unknown) => {
  console.error(error);
  process.exitCode = 1;
});
