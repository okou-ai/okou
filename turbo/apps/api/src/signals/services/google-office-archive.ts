import { zipSync, type Unzipped } from "fflate";

// Drive rebuilds the upload when the member answers a prompt. ZIP timestamps
// are part of the approved bytes. fflate encodes local time starting in 1980.
export function packOfficeImport(entries: Unzipped): Buffer {
  return Buffer.from(zipSync(entries, { mtime: new Date(1980, 0, 1) }));
}
