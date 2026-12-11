import { createHash, createHmac } from "node:crypto";

const SIGNATURE_FIELD = "X-Amz-Signature=";
const ALGORITHM = "AWS4-HMAC-SHA256";

/** Reuse the SDK's serialized GET request for objects whose keys differ only by digest. */
export async function compileContentBundleUrlSigner(
  firstUrl: string,
  firstKey: string,
  secretAccessKey: () => Promise<string>,
) {
  const url = new URL(firstUrl);
  const scope = /^[^/]+\/([0-9]{8})\/([^/]+)\/s3\/aws4_request$/u.exec(
    url.searchParams.get("X-Amz-Credential") ?? "",
  );
  const [, date, region] = scope ?? [];
  const timestamp = url.searchParams.get("X-Amz-Date");
  const queryAt = firstUrl.indexOf("?");
  const rawPath = firstUrl.slice(0, queryAt);
  if (
    date === undefined ||
    region === undefined ||
    !timestamp ||
    queryAt === -1 ||
    !rawPath.endsWith(`/${firstKey}`) ||
    !url.pathname.endsWith(`/${firstKey}`) ||
    url.hash ||
    url.searchParams.get("X-Amz-Algorithm") !== ALGORITHM ||
    url.searchParams.get("X-Amz-SignedHeaders") !== "host" ||
    url.searchParams.get("X-Amz-Content-Sha256") !== "UNSIGNED-PAYLOAD"
  ) {
    return undefined;
  }
  const query = firstUrl.slice(queryAt + 1).split("&");
  const signatureIndex = query.findIndex((field) => {
    return field.startsWith(SIGNATURE_FIELD);
  });
  const originalSignature = query[signatureIndex]?.slice(
    SIGNATURE_FIELD.length,
  );
  if (!originalSignature) {
    return undefined;
  }
  const beforeSignature = query.slice(0, signatureIndex);
  const afterSignature = query.slice(signatureIndex + 1);
  const canonicalQuery = [...beforeSignature, ...afterSignature].join("&");
  const pathPrefix = url.pathname.slice(0, -firstKey.length);
  const urlPrefix = rawPath.slice(0, -firstKey.length);
  const signedRequestSuffix = `\n${canonicalQuery}\nhost:${url.host}\n\nhost\nUNSIGNED-PAYLOAD`;
  const signingScope = `${date}/${region}/s3/aws4_request`;
  const stringToSignPrefix = `${ALGORITHM}\n${timestamp}\n${signingScope}\n`;
  const dateKey = createHmac("sha256", `AWS4${await secretAccessKey()}`)
    .update(date)
    .digest();
  const regionKey = createHmac("sha256", dateKey).update(region).digest();
  const serviceKey = createHmac("sha256", regionKey).update("s3").digest();
  const signingKey = createHmac("sha256", serviceKey)
    .update("aws4_request")
    .digest();
  const sign = (key: string) => {
    const requestHash = createHash("sha256")
      .update(`GET\n${pathPrefix}${key}${signedRequestSuffix}`)
      .digest("hex");
    return createHmac("sha256", signingKey)
      .update(stringToSignPrefix + requestHash)
      .digest("hex");
  };
  // Use the SDK for other signing shapes and if its canonicalization changes.
  if (sign(firstKey) !== originalSignature) {
    return undefined;
  }
  const signatureAt =
    firstUrl.indexOf(SIGNATURE_FIELD + originalSignature, queryAt) +
    SIGNATURE_FIELD.length;
  const queryPrefix = firstUrl.slice(queryAt, signatureAt);
  const querySuffix = firstUrl.slice(signatureAt + originalSignature.length);
  return (key: string) => {
    return `${urlPrefix}${key}${queryPrefix}${sign(key)}${querySuffix}`;
  };
}
