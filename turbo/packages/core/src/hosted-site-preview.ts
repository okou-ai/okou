// One DNS label preserves both the wildcard certificate and per-site origins.
// Only deployment configuration selects the storage namespace and authority.
export function hostedPreviewScope(ref: string) {
  if (!/^(?:pr-[1-9][0-9]{0,6}|staging)$/u.test(ref)) {
    throw new Error("Invalid hosted site preview reference");
  }
  return {
    suffix: `--${ref}`,
    prefix: `previews/${ref}/`,
  };
}

export function hostedPreviewRef(hostname: string): string | undefined {
  return /^[a-z0-9][a-z0-9-]*--(pr-[1-9][0-9]{0,6}|staging)\.sites\.vm7\.io$/u.exec(
    hostname,
  )?.[1];
}

/** Clients send the logical site label and the original hostname separately. */
export function hostedSiteLabel(hostname: string): string {
  const label = hostname.split(".")[0]!;
  const ref = hostedPreviewRef(hostname);
  return ref ? label.slice(0, -(ref.length + 2)) : label;
}
