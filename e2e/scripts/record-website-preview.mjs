// From e2e/ after pnpm install and pnpm exec playwright install chromium:
// node scripts/record-website-preview.mjs <output-directory> <slug> [slug...]
// Requires ffmpeg with libx264. Review each loop at card size before adding
// its immutable file to static-files and its URL to the website catalog.
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import {
  copyFile,
  mkdir,
  mkdtemp,
  readFile,
  rm,
  writeFile,
} from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { chromium } from "@playwright/test";
import { findWebsiteTemplateItem } from "../../turbo/packages/core/src/website-template-items.ts";

const standard = {
  captureWidth: 1280,
  fps: 30,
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

// Record only the homepage. Frame cues are in the encoded video's time base.
// trim skips still lead-in. close only applies to reversible CSS masks.
const scenes = {
  "events-cobalt": { frames: 120, gesture: unfoldSculpture, fade: 0.24 },
  "frosted-scatter": { frames: 114, gesture: movePointer, fade: 0.24 },
  "serif-stack": serifStack,
  "culture-stickerbomb": { frames: 210, trim: 0 },
  "hotel-daylight": { frames: 140, trim: 710, close: true },
  "hotel-cumulus": { frames: 96, trim: 380, close: true },
  "restaurant-roundel": { frames: 112, trim: 420, fade: 0.25 },
  "beauty-riot": { frames: 144, gesture: turnCover, fade: 0.24 },
  "health-monochrome": {
    frames: 136,
    section: '[data-scene="hero"]',
    to: 0.95,
    wait: 5400,
  },
  "professional-halftone": { frames: 134, trim: 960, fade: 0.55 },
  "creative-orbit": { frames: 170, gesture: orbit, wait: 1860, step: 32 },
  "creator-signature": { frames: 120, trim: 1020, close: true },
  "consumer-ember": { frames: 240, trim: 4520, gesture: trimHolds },
  "saas-glassline": {
    frames: 174,
    mirror: true,
    section: ".stage",
    to: 0.18,
    wait: 2100,
  },
};

async function turnCover(page, i) {
  if ([10, 55, 100].includes(i))
    await page
      .locator(".hs-controls [data-next]")
      .first()
      .evaluate((el) => el.click());
}

// Keep the four native 1.2 s cross-fades. Trim only static holds.
async function trimHolds(page, i) {
  if (i > 0 && i % 60 === 0) await page.clock.fastForward(3000);
}

function movePointer(page, i, progress) {
  const angle = 2 * Math.PI * progress;
  return page.mouse.move(
    720 + 660 * Math.sin(angle),
    405 - 316 * Math.sin(2 * angle),
  );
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

async function moveScroll(page, top) {
  await page.evaluate((top) => {
    window.scrollTo({ top, behavior: "instant" });
    window.dispatchEvent(new Event("scroll"));
  }, Math.round(top));
}

async function orbit(page, i) {
  if (i === 0) {
    await page.mouse.move(1030, 470);
    await page.mouse.down();
  }
  if (i < 36) await page.mouse.move(1030 - 660 * ease(i / 33), 470);
  if (i === 36) await page.mouse.up();
  if (i === 42) await page.mouse.click(704, 478);
  // The template uses a return marker to fold the mosaic back onto its globe.
  if (i === 86) {
    await page.evaluate(() => {
      const slug = sessionStorage.getItem("orbit:landed");
      if (!slug) throw Error("Expected an open project");
      sessionStorage.setItem("orbit:return", slug);
    });
    await page.reload();
    await page.evaluate(() => document.fonts.ready);
    await page.waitForTimeout(580);
  }
  if (i === 133) {
    await page.mouse.move(460, 470);
    await page.mouse.down();
  }
  if (i >= 133 && i < 168)
    await page.mouse.move(460 + 660 * ease((i - 133) / 33), 470);
  if (i === 168) await page.mouse.up();
}

// Stop both clocks before navigation for introductions. CSS otherwise runs
// ahead of the page's JS clock during font loads and slow screenshots.
async function freezeCSS(page) {
  const client = await page.context().newCDPSession(page);
  await client.send("Animation.enable");
  await client.send("Animation.setPlaybackRate", { playbackRate: 0 });
}

function animationClock(page, opening) {
  return page.evaluateHandle((fromStart) => {
    const offsets = new Map();
    return (ms) => {
      for (const a of document.getAnimations()) {
        if (
          typeof a.currentTime !== "number" ||
          a.playState === "idle" ||
          offsets.has(a)
        )
          continue;
        if (!fromStart && a.playState === "finished") continue;
        const elapsed = fromStart ? 0 : ms === 0 ? a.currentTime : 1000 / 30;
        offsets.set(a, ms - elapsed);
        a.pause();
      }
      for (const [a, origin] of offsets) {
        if (a.playState === "idle") {
          offsets.delete(a);
          continue;
        }
        a.currentTime = Math.max(0, ms - origin);
      }
    };
  }, opening);
}

async function prepare(page, item, scene) {
  await page.clock.install();
  const opening = scene.trim !== undefined;
  const stop = async () =>
    page.clock.pauseAt(new Date(await page.evaluate(() => Date.now() + 1600)));
  if (opening || scene.wait) await stop();
  if (opening) await freezeCSS(page);
  const response = await page.goto(item.previewUrl);
  if (!response?.ok()) throw new Error("Cannot load " + item.previewUrl);
  await page.evaluate(() => document.fonts.ready);
  if (opening || scene.wait) {
    await page.waitForTimeout(420);
    if (scene.wait) {
      await page.clock.fastForward(scene.wait - 170);
      await page.clock.runFor(170);
      await page.waitForTimeout(item.slug === "health-monochrome" ? 3950 : 950);
    } else if (scene.trim) await page.clock.runFor(48);
  } else {
    await page.waitForTimeout(1700);
    await stop();
  }
  if (await page.evaluate(() => window.scrollY !== 0))
    throw new Error("The preview must start at the top");
  const animate =
    opening || (!scene.wait && item.slug !== "serif-stack")
      ? await animationClock(page, opening)
      : undefined;
  if (opening) {
    await animate.evaluate((fn) => fn(0));
    if (scene.trim) await page.clock.runFor(scene.trim);
  }
  const travel = scene.section
    ? (await page
        .locator(scene.section)
        .first()
        .evaluate((el) => el.offsetHeight - innerHeight)) * scene.to
    : 0;
  return async (i) => {
    const t = i / scene.frames;
    if (travel) {
      const position = scene.mirror
        ? ease((i - 7) / 82)
        : ease((t - 0.035) / 0.435) - ease((t - 0.54) / 0.425);
      await moveScroll(page, travel * position);
    }
    await scene.gesture?.(page, i, t);
    const ms = 1000 / scene.fps;
    const delta = scene.step ?? Math.round((i + 1) * ms) - Math.round(i * ms);
    if (i !== 0 || scene.trim !== 0) await page.clock.runFor(delta);
    const phase = scene.close ? Math.min(i, scene.frames - i) : i;
    // Ease the curtain through the loop boundary instead of changing
    // direction in the middle of its fastest movement.
    const frame =
      item.slug === "hotel-cumulus"
        ? phase < 6
          ? (phase * phase) / 12
          : phase - 3
        : phase;
    await animate?.evaluate(
      (fn, time) => fn(time),
      (scene.trim ?? 0) + frame * ms,
    );
  };
}

async function record(page, item, dir, format) {
  const { fps, frames, fade = 0, crf, extension } = format;
  const advance = await prepare(page, item, format);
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
  const framePath = (i) =>
    join(dir, `${String(i).padStart(3, "0")}.${extension}`);
  for (let i = 0; i < frames; i++) {
    // Glassline's reversible scroll animation returns over the same camera path.
    if (format.mirror && i > frames / 2) {
      await copyFile(framePath(frames - i), framePath(i));
      continue;
    }
    await advance(i);
    await page.screenshot({
      path: framePath(i),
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
  // Prefer a closed gesture or a complete reel to a dissolve. A one-way
  // entrance (e.g. falling tags) needs a brief blend instead of reverse playback.
  const offset = (frames - (item.slug === "serif-stack" ? 0 : 2)) / fps - fade;
  const dissolve = `[0][1]xfade=transition=fade:duration=${fade}:offset=${offset}`;
  const file = join(dir, "preview.mp4");
  execFileSync("ffmpeg", [
    "-v",
    "error",
    "-framerate",
    String(fps),
    "-i",
    join(dir, "%03d." + extension),
    ...(fade
      ? [
          "-loop",
          "1",
          "-framerate",
          String(fps),
          "-i",
          join(dir, "000." + extension),
          "-filter_complex",
          format.filter ? `${dissolve},${format.filter}` : dissolve,
        ]
      : []),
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
    if (!scene) throw new Error("No recording scene for " + slug);
    const format =
      scene === serifStack ? serifStack : { ...standard, ...scene };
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
