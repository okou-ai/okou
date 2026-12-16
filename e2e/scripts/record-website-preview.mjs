// From e2e/ after pnpm install and pnpm exec playwright install chromium:
// node scripts/record-website-preview.mjs <output-directory> <slug> [slug...]
// Requires ffmpeg with libx264. Review each loop at card size before adding
// its immutable file to static-files and its URL to the website catalog.
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { chromium } from "@playwright/test";
import { findWebsiteTemplateItem } from "../../turbo/packages/core/src/website-template-items.ts";

const standard = {
  captureWidth: 1280,
  fps: 30,
  step: 32, // Two native animation frames per video frame.
  fade: 0.24,
  crf: 24,
  codecOptions: ["-maxrate", "1250k", "-bufsize", "1650k"],
  extension: "jpg",
};
// Fine serif strokes and fast tumbling labels need more spatial and temporal detail.
const serifStack = {
  captureWidth: 1920,
  fps: 60,
  frames: 120,
  extension: "png",
  fade: 0.1,
  crf: 16,
  // Match a 60 Hz page: one Playwright animation frame per video frame.
  step: 16,
  // Prefilter thin strokes before the browser scales the video down to a card.
  filter: "scale=1280:-2:flags=lanczos,gblur=sigma=0.75:steps=2,eq=gamma=0.9",
};
const viewport = { width: 1440, height: 810 };

function ease(t) {
  return (1 - Math.cos(Math.PI * Math.min(1, Math.max(0, t)))) / 2;
}

// Frame cues are in the output video's time base. Pinned scenes use a fraction
// of the section's scrollable range, so the capture follows the real layout.
const scenes = {
  "blueprint-grid": {
    frames: 105,
    section: ".fx",
    from: 0.22,
    click: '.fx__arrow[data-d="1"]',
    at: [9, 58],
  },
  "coastal-hotel": {
    frames: 140,
    section: ".arc",
    from: 0.77,
    click: ".arc__next",
    at: [6, 38, 70, 102],
  },
  "events-cobalt": { frames: 120, gesture: unfoldSculpture },
  "frosted-scatter": { frames: 114, gesture: movePointer },
  "glass-bloom": { frames: 129, section: ".pin--phone", from: 0.14, to: 0.95 },
  "culture-stickerbomb": { frames: 114, gesture: showStickers },
  "hotel-daylight": {
    frames: 144,
    section: "[data-tunnel]",
    from: 0.15,
    to: 0.885,
  },
  "hotel-cumulus": {
    frames: 138,
    path: "stay/main-house.html",
    section: ".sec--info",
    from: 0.09,
    clicks: {
      9: '[data-tab="1"]',
      55: '[data-tab="2"]',
      101: '[data-tab="0"]',
    },
  },
  "restaurant-roundel": {
    frames: 135,
    section: "[data-specials]",
    from: 0.001,
    to: 0.5,
    stops: 3,
  },
  "beauty-riot": {
    frames: 144,
    click: ".hs-controls [data-next]",
    at: [10, 55, 100],
  },
  "health-monochrome": {
    frames: 114,
    section: '[data-scene="hero"]',
    from: 0,
    to: 0.95,
    wait: 5000,
  },
  "professional-halftone": {
    frames: 114,
    section: ".pin--morph",
    from: 0.22,
    to: 0.8,
    reverse: true,
    wait: 5100,
  },
  "realestate-axon": {
    frames: 120,
    path: "select.html",
    wait: 3000,
    gesture: hoverFloors,
    clicks: {
      45: '[data-floor-btn="4"]',
      74: '[data-floor-pick="6"]',
      103: "[data-floor-back]",
    },
  },
  "creative-orbit": { frames: 96, wait: 2750, gesture: openProject },
  "creator-signature": { frames: 86, introTime: 820 },
  "consumer-ember": {
    frames: 114,
    section: "#benefits",
    from: 0,
    clicks: { 7: "[data-obj]", 14: "#bt-1", 55: "#bt-2", 89: "#bt-0" },
  },
  "saas-glassline": { frames: 129, section: ".stage", from: 0.025, to: 0.185 },
};

function scroll(page, top) {
  return page.evaluate(
    (y) => window.scrollTo({ top: y, behavior: "instant" }),
    Math.round(top),
  );
}

function showStickers(page, i) {
  return scroll(page, 905 * ease((i / standard.fps - 0.86) / 1.9));
}

function movePointer(page, i, progress) {
  const angle = 2 * Math.PI * progress;
  return page.mouse.move(
    720 + 660 * Math.sin(angle),
    405 - 316 * Math.sin(2 * angle),
  );
}

async function hoverFloors(page, i) {
  const floor = { 4: 7, 13: 6, 22: 5, 31: 4 }[i];
  if (!floor) return;
  const box = await page.locator(`[data-floor-btn="${floor}"]`).boundingBox();
  await page.mouse.move(box.x + box.width * 0.55, box.y + box.height * 0.5);
}

async function openProject(page, i) {
  if (i === 0) {
    await page.mouse.move(1190, 550);
    await page.mouse.down();
  }
  if (i <= 42) {
    const travel = ease(i / 42);
    await page.mouse.move(1190 - 855 * travel, 550 - 130 * travel);
  }
  if (i === 43) await page.mouse.up();
  if (i === 52) await page.mouse.click(530, 424);
}

async function unfoldSculpture(page, i) {
  if (i !== 7 && (i < 21 || i > 73) && i !== 81) return;
  const box = await page.locator("[data-iris]").first().boundingBox();
  const x = box.x + box.width / 2,
    y = box.y + box.height / 2;
  if (i === 7 || i === 81) return page.mouse.click(x, y);
  if (i === 21) await page.mouse.down();
  const travel = ease((i - 21) / 52);
  await page.mouse.move(x + 232 * travel, y - 132 * Math.sin(Math.PI * travel));
  if (i === 73) await page.mouse.up();
}

function progressAt(scene, t) {
  if (scene.reverse) return ease((t - 0.045) / 0.38) - ease((t - 0.54) / 0.38);
  if (scene.stops) {
    const step = t * scene.stops;
    return (Math.floor(step) + ease(((step % 1) - 0.12) / 0.68)) / scene.stops;
  }
  return ease((t - 0.055) / 0.815);
}

async function prepareScene(page, scene) {
  let start, range;
  if (scene.section) {
    [start, range] = await page
      .locator(scene.section)
      .first()
      .evaluate((el) => [
        el.getBoundingClientRect().top + scrollY,
        el.offsetHeight - innerHeight,
      ]);
    await scroll(page, start + range * scene.from);
  }
  return async (i) => {
    const t = i / scene.frames;
    if (scene.to !== undefined) {
      const pos = scene.from + (scene.to - scene.from) * progressAt(scene, t);
      await scroll(page, start + pos * range);
    }
    const selector = scene.at?.includes(i) ? scene.click : scene.clicks?.[i];
    if (selector)
      await page
        .locator(selector)
        .first()
        .evaluate((el) => el.click());
    await scene.gesture?.(page, i, t);
  };
}

// The Playwright clock drives JS callbacks. CSS animations otherwise advance
// with screenshot latency, especially on pages using software WebGL.
function animationClock(page, introTime) {
  return page.evaluateHandle((intro) => {
    const offsets = new WeakMap();
    return (ms) => {
      for (const animation of document.getAnimations()) {
        if (
          typeof animation.currentTime !== "number" ||
          animation.playState === "idle"
        )
          continue;
        if (animation.playState === "finished" && !(intro && ms === 0))
          continue;
        if (!offsets.has(animation)) {
          const elapsed =
            ms === 0 ? (intro ?? animation.currentTime) : 1000 / 30;
          offsets.set(animation, ms - elapsed);
          animation.pause();
        }
        animation.currentTime = ms - offsets.get(animation);
      }
    };
  }, introTime);
}

async function record(page, item, dir, format) {
  const { fps, frames, fade, crf, step, extension } = format;
  const duration = frames / fps;
  const url = new URL(format.path ?? item.previewUrl, item.previewUrl).href;
  await page.clock.install();
  const response = await page.goto(url);
  if (!response?.ok()) throw new Error(`Cannot load ${url}`);
  await page.evaluate(() => document.fonts.ready);
  const interact = await prepareScene(page, format);
  await page.waitForTimeout(format.wait ?? 1700);
  await page.clock.pauseAt(
    new Date(await page.evaluate(() => Date.now() + 2500)),
  );
  const tick =
    item.slug === "serif-stack"
      ? undefined
      : await animationClock(page, format.introTime);
  // Replay the same two waves of tags on the isolated recording page.
  // Random starts can leave some tags colliding above the viewport.
  if (item.slug === "serif-stack") {
    await page.evaluate(() => {
      let seed = 3893;
      Math.random = () => {
        seed = (seed * 16807) % 2147483647;
        return seed / 2147483647;
      };
      window.dispatchEvent(new Event("resize"));
    });
    await page.clock.runFor(600);
  }
  for (let i = 0; i < frames; i++) {
    await interact(i);
    await page.clock.runFor(step);
    await tick?.evaluate((advance, ms) => advance(ms), (i * 1000) / fps);
    await page.screenshot({
      path: join(dir, `${String(i).padStart(3, "0")}.${extension}`),
      ...(extension === "jpg" ? { type: "jpeg", quality: 97 } : {}),
    });
  }
  if (item.slug === "serif-stack") {
    const landed = await page.locator(".hero__cloud .tagpill").evaluateAll(
      (tags) =>
        tags.length === 12 &&
        tags.every((tag) => {
          const { top } = tag.getBoundingClientRect();
          return top > innerHeight * 0.7 && top < innerHeight;
        }),
    );
    if (!landed) throw new Error("Serif Stack tags did not finish falling");
  }
  // Dissolve back to the opening frame so even a slideshow can loop.
  const dissolve = `[0][1]xfade=transition=fade:duration=${fade}:offset=${duration - fade}`;
  const file = join(dir, "preview.mp4");
  execFileSync("ffmpeg", [
    "-v",
    "error",
    "-framerate",
    String(fps),
    "-i",
    join(dir, "%03d." + extension),
    "-loop",
    "1",
    "-framerate",
    String(fps),
    "-i",
    join(dir, "000." + extension),
    "-filter_complex",
    format.filter ? `${dissolve},${format.filter}` : dissolve,
    "-frames:v",
    String(frames),
    "-an",
    "-c:v",
    "libx264",
    "-crf",
    String(crf),
    ...(format.codecOptions ?? []),
    "-pix_fmt",
    "yuv420p",
    "-movflags",
    "+faststart",
    file,
  ]);
  return readFile(file);
}

const [, , output, ...slugs] = process.argv;
if (!slugs.length)
  throw new Error("Expected output directory and website slugs");
await mkdir(output, { recursive: true });
const browser = await chromium.launch({
  executablePath: process.env.CHROMIUM_PATH,
});
try {
  for (const slug of slugs) {
    const item = findWebsiteTemplateItem(slug);
    if (!item) throw new Error(`Unknown website template: ${slug}`);
    const scene = scenes[item.slug];
    if (!scene && item.slug !== "serif-stack")
      throw new Error("No recording scene for " + slug);
    const format = scene ? { ...standard, ...scene } : serifStack;
    const page = await browser.newPage({
      viewport,
      deviceScaleFactor: format.captureWidth / viewport.width,
    });
    const dir = await mkdtemp(join(tmpdir(), "website-preview-"));
    try {
      const video = await record(page, item, dir, format);
      const hash = createHash("sha256")
        .update(video)
        .digest("hex")
        .slice(0, 12);
      const name = `${item.slug}-${hash}.mp4`;
      await writeFile(join(output, name), video);
      console.log(
        `https://static.vm0.io/vm0/artifact-templates/website/motion/${name}`,
      );
    } finally {
      await page.close();
      await rm(dir, { recursive: true, force: true });
    }
  }
} finally {
  await browser.close();
}
