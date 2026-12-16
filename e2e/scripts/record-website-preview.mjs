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

const fps = 24;
const frames = 5 * fps;
const viewport = { width: 1440, height: 810 };

function ease(t) {
  return (1 - Math.cos(Math.PI * Math.min(1, Math.max(0, t)))) / 2;
}

// Preserve the site's own movement. Only drive input on interactive heroes.
async function interact(page, slug, seconds) {
  if (slug === "creative-orbit") {
    if (seconds === 0) {
      await page.mouse.move(1220, 590);
      await page.mouse.down();
    }
    const travel = ease((seconds - 0.25) / 2) - ease((seconds - 2.5) / 2);
    await page.mouse.move(1220 - 1000 * travel, 590 - 180 * travel);
    if (seconds === 4.75) await page.mouse.up();
  } else if (slug === "serif-stack" && seconds >= 2) {
    // Brush across the settled tags so they scatter under the pointer.
    await page.mouse.move(40 + 1360 * ease((seconds - 2) / 2.4), 780);
  } else if (slug === "restaurant-roundel") {
    const angle = 2 * Math.PI * ease((seconds - 0.2) / 4.3);
    await page.mouse.move(
      940 - 380 * Math.cos(angle),
      470 + 240 * Math.sin(angle),
    );
  } else if (slug === "blueprint-grid" || slug === "saas-glassline") {
    const distance = slug === "saas-glassline" ? 2100 : 1150;
    const progress =
      ease((seconds - 0.55) / 1.65) - ease((seconds - 3.17) / 1.56);
    await page.evaluate(
      (top) => {
        window.scrollTo({ top, behavior: "instant" });
      },
      Math.round(distance * progress),
    );
  } else if (slug === "frosted-scatter") {
    const angle = 2 * Math.PI * ease((seconds - 0.05) / 4.52);
    await page.mouse.move(
      720 + 650 * Math.sin(angle),
      405 - 300 * Math.sin(2 * angle),
    );
  }
}

async function record(page, item, dir) {
  await page.clock.install();
  const response = await page.goto(item.previewUrl);
  if (!response?.ok()) throw new Error(`Cannot load ${item.previewUrl}`);
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(1700);
  await page.clock.pauseAt(
    new Date(await page.evaluate(() => Date.now() + 250)),
  );
  // Serif Stack restarts its falling tags on resize. Replay the entrance
  // after fonts load and slow it down for the small card.
  if (item.slug === "serif-stack") {
    await page.evaluate(() => window.dispatchEvent(new Event("resize")));
    await page.clock.runFor(650);
  }
  const step = item.slug === "serif-stack" ? 32 : 1000 / fps;
  for (let i = 0; i < frames; i++) {
    await interact(page, item.slug, i / fps);
    await page.clock.runFor(Math.round((i + 1) * step) - Math.round(i * step));
    await page.screenshot({
      path: join(dir, `${String(i).padStart(3, "0")}.png`),
    });
  }
  // Dissolve back to the opening frame so even a slideshow can loop.
  const file = join(dir, "preview.mp4");
  execFileSync("ffmpeg", [
    "-v",
    "error",
    "-framerate",
    String(fps),
    "-i",
    join(dir, "%03d.png"),
    "-loop",
    "1",
    "-framerate",
    String(fps),
    "-i",
    join(dir, "000.png"),
    "-filter_complex",
    "[0][1]xfade=transition=fade:duration=0.375:offset=4.625",
    "-frames:v",
    String(frames),
    "-an",
    "-c:v",
    "libx264",
    "-crf",
    "23",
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
    const page = await browser.newPage({ viewport, deviceScaleFactor: 0.4 });
    const dir = await mkdtemp(join(tmpdir(), "website-preview-"));
    try {
      const video = await record(page, item, dir);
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
