import { writeHostedPublicationZip } from "@okouai/core/hosted-publication-zip";
import { readDownloadBlob } from "@okouai/core/download-progress";
import {
  HOSTED_SITE_FILES_PATH,
  HOSTED_SITE_FILE_DOWNLOAD_PATH,
  hostedSiteDownloadManifestSchema,
} from "@okouai/api-contracts/contracts/hosted-site-download";
import {
  HOSTED_SITE_FAVORITE_PATH,
  hostedSiteFavoriteResponseSchema,
} from "@okouai/api-contracts/contracts/hosted-site-favorite";

const banner = document.getElementById("okou-site-banner");
// Use the browser URL so deep links retain their query and fragment without
// serializing private parameters into the banner or its share link.
const site = banner?.nextElementSibling;
if (site instanceof HTMLIFrameElement && site.id === "okou-site-content") {
  site.addEventListener("load", () => {
    const page = site.contentDocument;
    if (!page || page.URL === "about:blank") return;
    // Keep keyboard-driven sites usable without taking focus from banner actions.
    if (document.activeElement === document.body) site.focus();
    const syncUrl = () => {
      const url = site.contentDocument?.URL;
      if (
        url &&
        new URL(url).origin === location.origin &&
        url !== location.href
      )
        history.replaceState(null, "", url);
    };
    syncUrl();
    page.addEventListener("keydown", restoreOnEscape);
    page.defaultView?.addEventListener("hashchange", syncUrl);
    page.defaultView?.addEventListener("popstate", syncUrl);
    page.defaultView?.navigation?.addEventListener(
      "currententrychange",
      syncUrl,
    );
  });
  site.src = location.href;
}

const root = banner?.shadowRoot;
const share = root?.querySelector<HTMLButtonElement>(
  "[data-okou-banner-share]",
);
const fullscreen = root?.querySelector<HTMLButtonElement>(
  "[data-okou-banner-fullscreen]",
);
const download = root?.querySelector<HTMLButtonElement>(
  "[data-okou-banner-download]",
);
const favorite = root?.querySelector<HTMLButtonElement>(
  "[data-okou-banner-favorite]",
);
const status = root?.querySelector<HTMLElement>("[data-okou-banner-status]");
const message = root?.querySelector<HTMLElement>("[data-okou-banner-message]");
let notificationTimer: ReturnType<typeof setTimeout> | undefined;
let activeDownload: AbortController | undefined;
const downloadCleanup = new Set<() => void>();

function notify(text: string, error = false) {
  if (!status || !message) return;
  clearTimeout(notificationTimer);
  status.toggleAttribute("data-error", error);
  message.textContent = text;
  status.hidden = false;
  notificationTimer = setTimeout(() => {
    status.hidden = true;
  }, 3000);
}

window.addEventListener("pagehide", () => {
  clearTimeout(notificationTimer);
  if (status) status.hidden = true;
  activeDownload?.abort();
  for (const release of downloadCleanup) release();
});

function saveDownload(blob: Blob, filename: string) {
  const url = URL.createObjectURL(blob);
  const anchor = document.createElement("a");
  anchor.href = url;
  anchor.download = filename;
  anchor.hidden = true;
  document.body.append(anchor);
  const release = () => {
    clearTimeout(timer);
    anchor.remove();
    URL.revokeObjectURL(url);
    downloadCleanup.delete(release);
  };
  // Safari may consume the bytes after click returns, as in the App downloader.
  const timer = setTimeout(release, 60_000);
  downloadCleanup.add(release);
  anchor.click();
}

function downloadAddress(value: string): URL {
  const url = new URL(value);
  if (
    url.origin !== location.origin ||
    url.pathname !== HOSTED_SITE_FILE_DOWNLOAD_PATH
  ) {
    throw new Error("Invalid Site download address");
  }
  return url;
}

function readDownload(
  url: string | URL,
  signal: AbortSignal,
): Promise<Response> {
  return fetch(url, {
    credentials: "same-origin",
    cache: "no-store",
    signal,
  });
}

function updateDownloadProgress(percent: number | null) {
  const ring = download?.querySelector('[role="progressbar"]');
  const svg = ring?.querySelector("svg");
  const indicator = ring?.querySelector(
    '[data-slot="progress-ring-indicator"]',
  );
  if (!ring || !svg || !indicator) return;
  if (percent === null) ring.removeAttribute("aria-valuenow");
  else ring.setAttribute("aria-valuenow", String(percent));
  svg.classList.toggle("animate-spin", percent === null);
  indicator.setAttribute(
    "stroke-dashoffset",
    String(percent === null ? 75 : 100 - percent),
  );
}

async function downloadPublication(signal: AbortSignal) {
  const response = await readDownload(
    new URL(HOSTED_SITE_FILES_PATH, location.origin),
    signal,
  );
  if (!response.ok) throw new Error("Site download unavailable");
  const publication = hostedSiteDownloadManifestSchema.parse(
    await response.json(),
  );
  signal.throwIfAborted();
  const members = publication.files.map((file) => {
    return {
      ...file,
      deliveryUrl: downloadAddress(file.downloadUrl).href,
    };
  });
  if (members.length === 1) {
    const member = members[0]!;
    const file = await readDownload(member.deliveryUrl, signal);
    if (!file.ok) throw new Error("Site file unavailable");
    const blob = await readDownloadBlob(
      file,
      { size: member.size, onProgress: updateDownloadProgress },
      signal,
    );
    signal.throwIfAborted();
    saveDownload(blob, member.path.slice(member.path.lastIndexOf("/") + 1));
    return;
  }
  const chunks: Uint8Array[] = [];
  const complete = await writeHostedPublicationZip(
    {
      members,
      baseUrl: location.origin,
      read: readDownload,
      onProgress: updateDownloadProgress,
      write: (chunk) => {
        chunks.push(chunk);
      },
    },
    signal,
  );
  signal.throwIfAborted();
  if (!complete) throw new Error("Site file unavailable");
  saveDownload(
    new Blob(chunks as BlobPart[], { type: "application/zip" }),
    `${publication.publicSlug}.zip`,
  );
}

download?.addEventListener("click", async () => {
  const controller = new AbortController();
  activeDownload = controller;
  download.disabled = true;
  download.setAttribute("aria-busy", "true");
  updateDownloadProgress(null);
  try {
    await downloadPublication(controller.signal);
  } catch {
    if (!controller.signal.aborted) notify("Download failed", true);
  } finally {
    activeDownload = undefined;
    download.disabled = false;
    download.removeAttribute("aria-busy");
  }
});

async function changeFavorite(siteId: string, favorited: boolean) {
  const response = await fetch(
    new URL(HOSTED_SITE_FAVORITE_PATH, location.origin),
    {
      method: "POST",
      credentials: "same-origin",
      cache: "no-store",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ siteId, favorited }),
    },
  );
  if (!response.ok) throw new Error("Site favorite unavailable");
  return hostedSiteFavoriteResponseSchema.parse(await response.json())
    .favorited;
}

favorite?.addEventListener("click", async () => {
  const siteId = banner?.dataset.siteId;
  if (!siteId) return;
  favorite.disabled = true;
  favorite.setAttribute("aria-busy", "true");
  try {
    const favorited = await changeFavorite(
      siteId,
      favorite.getAttribute("aria-pressed") !== "true",
    );
    favorite.setAttribute("aria-pressed", String(favorited));
    favorite.setAttribute(
      "aria-label",
      favorited ? "Remove from favorites" : "Add to favorites",
    );
    notify(favorited ? "Added to favorites" : "Removed from favorites");
  } catch {
    notify("Could not update favorites", true);
  } finally {
    favorite.disabled = false;
    favorite.removeAttribute("aria-busy");
  }
});

share?.addEventListener("click", () => {
  const siteUrl = banner?.dataset.siteUrl;
  if (!siteUrl) return;
  if (!navigator.clipboard) {
    notify("Could not copy link", true);
    return;
  }
  return navigator.clipboard.writeText(siteUrl).then(
    () => {
      notify("Link copied");
    },
    () => {
      notify("Could not copy link", true);
    },
  );
});

function setExpanded(expanded: boolean) {
  if (!banner || !fullscreen) return;
  banner.toggleAttribute("data-expanded", expanded);
  fullscreen.setAttribute("aria-pressed", String(expanded));
  fullscreen.setAttribute(
    "aria-label",
    expanded ? "Exit fullscreen" : "Enter fullscreen",
  );
  fullscreen.focus({ preventScroll: true });
}

function restoreOnEscape(event: KeyboardEvent) {
  if (
    event.key !== "Escape" ||
    event.defaultPrevented ||
    event.isComposing ||
    !banner?.isConnected ||
    !banner.hasAttribute("data-expanded") ||
    document.fullscreenElement
  )
    return;
  event.preventDefault();
  setExpanded(false);
}

document.addEventListener("keydown", restoreOnEscape);
fullscreen?.addEventListener("click", () => {
  setExpanded(!banner?.hasAttribute("data-expanded"));
});
