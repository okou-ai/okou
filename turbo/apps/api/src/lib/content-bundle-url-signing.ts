import { createHash, createHmac } from "node:crypto";
import { isIPv4 } from "node:net";

const ALGORITHM = "AWS4-HMAC-SHA256";

interface BundleSigningConfig {
  readonly bucket: string;
  readonly region: string;
  readonly endpoint: string;
  readonly forcePathStyle: boolean;
  readonly credentials: {
    readonly accessKeyId: string;
    readonly secretAccessKey: string;
    readonly sessionToken?: string;
  };
  readonly responseCacheControl?: string;
  readonly expiresIn: number;
}

function bundleAddress({
  bucket,
  endpoint,
  forcePathStyle,
}: BundleSigningConfig) {
  const url = new URL(endpoint);
  // Delegate special buckets and ambiguous addressing rules to the SDK.
  if (
    (url.protocol !== "https:" && url.protocol !== "http:") ||
    url.username ||
    url.password ||
    url.search ||
    url.hash ||
    url.hostname.startsWith("[") ||
    !/^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$/u.test(bucket) ||
    bucket.includes("..") ||
    // Express and Outposts can change the signing service even on custom endpoints.
    /--(?:x|xa|op)-s3$/u.test(bucket) ||
    (!forcePathStyle && url.protocol === "http:" && bucket.includes("."))
  ) {
    return undefined;
  }

  if (forcePathStyle || bucket.includes(".") || isIPv4(url.hostname)) {
    const prefix = url.pathname.endsWith("/")
      ? url.pathname
      : `${url.pathname}/`;
    return {
      host: url.host,
      path: `${prefix}${bucket}/`,
      protocol: url.protocol,
    };
  }
  // The SDK appends the object path verbatim to a virtual host's non-root prefix.
  return {
    host: `${bucket}.${url.host}`,
    path: url.pathname === "/" ? "/" : `${url.pathname}/`,
    protocol: url.protocol,
  };
}

function escapeQuery(value: string) {
  return encodeURIComponent(value).replace(/[!'()*]/gu, (character) => {
    return `%${character.charCodeAt(0).toString(16).toUpperCase()}`;
  });
}

function compileSigner(
  config: BundleSigningConfig,
  address: {
    readonly host: string;
    readonly path: string;
    readonly protocol: string;
  },
  signingDate: Date,
  checksumEnabled = true,
) {
  const { credentials, region, expiresIn, responseCacheControl } = config;
  const { host, path, protocol } = address;
  const timestamp = signingDate.toISOString().replace(/[:-]|\.\d{3}/gu, "");
  const date = timestamp.slice(0, 8);
  const scope = `${date}/${region}/s3/aws4_request`;
  const credential = escapeQuery(`${credentials.accessKeyId}/${scope}`);
  // Keep the SDK's sorted wire order. Only the final URL includes X-Amz-Signature.
  const before = `X-Amz-Algorithm=${ALGORITHM}&X-Amz-Content-Sha256=UNSIGNED-PAYLOAD&X-Amz-Credential=${credential}&X-Amz-Date=${timestamp}&X-Amz-Expires=${expiresIn}`;
  const cache = responseCacheControl
    ? `&response-cache-control=${escapeQuery(responseCacheControl)}`
    : "";
  const checksum = checksumEnabled ? "&x-amz-checksum-mode=ENABLED" : "";
  const after = `&X-Amz-SignedHeaders=host${cache}${checksum}&x-id=GetObject`;
  const signedRequestSuffix = `\n${before}${after}\nhost:${host}\n\nhost\nUNSIGNED-PAYLOAD`;
  const stringToSignPrefix = `${ALGORITHM}\n${timestamp}\n${scope}\n`;
  const urlPrefix = `${protocol}//${host}${path}`;
  const dateKey = createHmac("sha256", `AWS4${credentials.secretAccessKey}`)
    .update(date)
    .digest();
  const regionKey = createHmac("sha256", dateKey).update(region).digest();
  const serviceKey = createHmac("sha256", regionKey).update("s3").digest();
  const signingKey = createHmac("sha256", serviceKey)
    .update("aws4_request")
    .digest();
  return (key: string) => {
    const requestHash = createHash("sha256")
      .update(`GET\n${path}${key}${signedRequestSuffix}`)
      .digest("hex");
    const signature = createHmac("sha256", signingKey)
      .update(stringToSignPrefix + requestHash)
      .digest("hex");
    return `${urlPrefix}${key}?${before}&X-Amz-Signature=${signature}${after}`;
  };
}

/** Reuse SDK-resolved signing settings only for an exact match. */
export function matchContentBundleUrlSigner(
  config: BundleSigningConfig,
  signingDate: Date,
  firstKey: string,
  firstUrl: string,
) {
  const url = new URL(firstUrl);
  // The SDK can resolve a different signing region, e.g. aws-global uses us-east-1.
  const region = url.searchParams
    .get("X-Amz-Credential")
    ?.match(/\/\d{8}\/([^/]+)\/s3\/aws4_request$/u)?.[1];
  if (
    !region ||
    !url.pathname.endsWith(`/${firstKey}`) ||
    config.credentials.sessionToken !== undefined
  ) {
    return undefined;
  }
  const sign = compileSigner(
    { ...config, region },
    {
      host: url.host,
      path: url.pathname.slice(0, -firstKey.length),
      protocol: url.protocol,
    },
    signingDate,
    url.searchParams.has("x-amz-checksum-mode"),
  );
  return sign(firstKey) === firstUrl ? sign : undefined;
}

/** The caller supplies validated contentBundleKey paths, which need no URI escaping. */
export function createContentBundleUrlSigner(config: BundleSigningConfig) {
  const address = bundleAddress(config);
  if (
    !address ||
    config.credentials.sessionToken !== undefined ||
    !/^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/u.test(config.region) ||
    config.region === "aws-global" ||
    config.region.includes("fips")
  ) {
    return undefined;
  }

  let current:
    { readonly at: number; readonly sign: (key: string) => string } | undefined;
  return (keys: readonly string[], signingDate: Date) => {
    const at = signingDate.getTime();
    if (current?.at !== at) {
      current = { at, sign: compileSigner(config, address, signingDate) };
    }
    return keys.map(current.sign);
  };
}
