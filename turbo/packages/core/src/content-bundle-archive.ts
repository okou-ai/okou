import { create, WriteEntry } from "tar";
import type { ContentBundleFile } from "./content-bundle";

/** Shared canonical byte encoding; callers own their distinct package limits. */
export async function prepareCanonicalBundleArchive(
  files: readonly ContentBundleFile[],
  defaultMode: 0o600 | 0o644 = 0o600,
): Promise<Buffer> {
  // Workers' temporary filesystem does not preserve chmod in tar headers.
  const entries = files.map(({ path, content, mode }) => {
    return new WriteEntry({ path, mode: mode ?? defaultMode }, content);
  });
  const archive = create(
    { gzip: true, portable: true, mtime: new Date(0) },
    entries,
  );
  return Buffer.from(await new Response(archive).arrayBuffer());
}
