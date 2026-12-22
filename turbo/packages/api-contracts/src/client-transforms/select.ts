import {
  CLIENT_TYPE_DESKTOP,
  CLIENT_TYPE_IOS,
  CLIENT_TYPE_ANDROID,
} from "../contracts/client-headers";
import type { ClientResponseTransform } from "./types";

interface ClientResponseTransformRequest {
  /** The registry to select from; callers inject it rather than reading a global. */
  readonly transforms: readonly ClientResponseTransform[];
  /** The request's `X-Client-Type` header, if any. */
  readonly client: string | undefined;
  /** The request's `X-Client-Version` header, if any. */
  readonly version: string | undefined;
  /** Missing capability headers always preserve installed-reader compatibility. */
  readonly headers?: Headers;
  /** The matched contract route's method and path template. */
  readonly method: string;
  readonly path: string;
  /** The validated response status. */
  readonly status: number;
}

type StableVersion = readonly [number, number, number];

const STABLE_VERSION_PATTERN = /^(\d+)\.(\d+)\.(\d+)$/u;

function parseStableVersion(value: string): StableVersion | null {
  const match = STABLE_VERSION_PATTERN.exec(value);
  if (!match) {
    return null;
  }
  const version = [
    Number(match[1]),
    Number(match[2]),
    Number(match[3]),
  ] as const;
  return version.every(Number.isSafeInteger) ? version : null;
}

function compareStableVersions(
  left: StableVersion,
  right: StableVersion,
): number {
  return left[0] - right[0] || left[1] - right[1] || left[2] - right[2];
}

/** Only `2xx` bodies are transformed; the contract gate shares this rule. */
export function isTransformableStatus(status: number): boolean {
  return status >= 200 && status < 300;
}

/**
 * Returns the response transforms to apply, in registry order, so that a
 * native build up to each transform's `maxVersion` receives the response shape
 * it was built against. Only `2xx` responses to exact `Desktop`, `iOS` or `Android`
 * requests with a stable `x.y.z` version are transformed; every other request
 * selects nothing.
 */
export function selectClientResponseTransforms({
  transforms,
  client,
  version,
  headers,
  method,
  path,
  status,
}: ClientResponseTransformRequest): readonly ClientResponseTransform[] {
  if (
    (client !== CLIENT_TYPE_DESKTOP &&
      client !== CLIENT_TYPE_IOS &&
      client !== CLIENT_TYPE_ANDROID) ||
    version === undefined ||
    !isTransformableStatus(status)
  ) {
    return [];
  }
  const clientVersion = parseStableVersion(version);
  if (!clientVersion) {
    return [];
  }

  return transforms.filter((entry) => {
    if (
      entry.client !==
        (client === CLIENT_TYPE_IOS
          ? "ios"
          : client === CLIENT_TYPE_ANDROID
            ? "android"
            : "desktop") ||
      entry.method !== method ||
      entry.path !== path ||
      entry.status !== status
    ) {
      return false;
    }
    const capability = entry.readerCapability;
    if (capability && headers?.get(capability.header) === capability.value) {
      return false;
    }
    if (entry.maxVersion === null) {
      return true;
    }
    const maxVersion = parseStableVersion(entry.maxVersion);
    if (!maxVersion) {
      throw new Error(
        `Client response transform ${entry.method} ${entry.path} ${String(entry.status)} has a maxVersion that is not a stable x.y.z version: ${entry.maxVersion}`,
      );
    }
    return compareStableVersions(clientVersion, maxVersion) <= 0;
  });
}
