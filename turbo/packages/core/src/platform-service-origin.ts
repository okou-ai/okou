export type PlatformService = "api" | "www" | "app" | "platform";

const OKOU_PRODUCTION_DOMAIN = "okou.ai";
const OKOU_PREVIEW_DOMAIN = "omby.ai";
const PLATFORM_SERVICE_LABELS = ["platform", "app", "www", "api"] as const;
const OKOU_APP_WORKER_PREVIEW_HOST_PATTERN =
  /^((?:staging|pr-[1-9][0-9]*))-app-okou-app-preview\.vm0\.workers\.dev$/u;

function isDomainOrSubdomain(hostname: string, domain: string): boolean {
  return hostname === domain || hostname.endsWith(`.${domain}`);
}

export function okouAppWorkerPreviewJobRef(hostname: string): string | null {
  return (
    OKOU_APP_WORKER_PREVIEW_HOST_PATTERN.exec(hostname.toLowerCase())?.[1] ??
    null
  );
}

export function okouAppPreviewJobRef(hostname: string): string | null {
  return (
    okouAppWorkerPreviewJobRef(hostname) ??
    /^(staging|pr-[1-9][0-9]*)-app\.omby\.ai$/iu.exec(hostname)?.[1] ??
    null
  );
}

export function okouApiWorkerPreviewJobRef(hostname: string): string | null {
  return (
    /^okou-api-preview-(staging|pr-[1-9][0-9]*)\.vm0\.workers\.dev$/iu.exec(
      hostname,
    )?.[1] ?? null
  );
}

export function isOkouProductionHostname(hostname: string): boolean {
  return isDomainOrSubdomain(hostname.toLowerCase(), OKOU_PRODUCTION_DOMAIN);
}

export function rewritePlatformHostname(
  hostname: string,
  target: PlatformService,
): string {
  const labels = hostname.split(".");
  const serviceLabelIndex = labels.length - 3;
  if (serviceLabelIndex < 0) {
    return hostname;
  }

  const serviceLabel = labels[serviceLabelIndex];
  if (!serviceLabel) {
    return hostname;
  }

  if ((PLATFORM_SERVICE_LABELS as readonly string[]).includes(serviceLabel)) {
    labels[serviceLabelIndex] = target;
    return labels.join(".");
  }

  for (const label of PLATFORM_SERVICE_LABELS) {
    const suffix = `-${label}`;
    if (serviceLabel.endsWith(suffix)) {
      labels[serviceLabelIndex] =
        `${serviceLabel.slice(0, -label.length)}${target}`;
      return labels.join(".");
    }
  }

  return hostname;
}

function rewritePreviewServiceHostname(
  hostname: string,
  target: PlatformService,
): string {
  const ref =
    okouAppPreviewJobRef(hostname) ?? okouApiWorkerPreviewJobRef(hostname);
  if (!ref) {
    return rewritePlatformHostname(hostname, target);
  }
  if (target === "api") {
    return `okou-api-preview-${ref}.vm0.workers.dev`;
  }
  if (target === "app" && okouAppWorkerPreviewJobRef(hostname)) {
    return hostname;
  }
  return `${ref}-${target}.${OKOU_PREVIEW_DOMAIN}`;
}

export function derivePlatformServiceOrigin(
  currentOrigin: string,
  target: PlatformService,
  options?: { usePreviewGateway?: boolean },
): string {
  const url = new URL(currentOrigin);
  // An opted-in Desktop preview can only use its own public API peer.
  if (
    target === "api" &&
    options?.usePreviewGateway &&
    url.protocol === "https:" &&
    !url.port
  ) {
    const ref = okouAppPreviewJobRef(url.hostname);
    if (ref) {
      return `https://${ref}-api.${OKOU_PREVIEW_DOMAIN}`;
    }
  }
  url.hostname = isOkouProductionHostname(url.hostname)
    ? `${target}.${OKOU_PRODUCTION_DOMAIN}`
    : rewritePreviewServiceHostname(url.hostname, target);

  return url.origin;
}
