import { mkdir, opendir } from "node:fs/promises";
import { uuid } from "zod";

// Remote commands and the context publisher are separate Guest processes.
// Empty directories survive a short-lived tunnel until the Guest is retired.
function directory(runId: string) {
  return "/tmp/okou-computers-" + uuid().parse(runId);
}

export async function recordComputer(runId: string, connectionId: string) {
  try {
    await mkdir(directory(runId) + "/" + uuid().parse(connectionId), {
      recursive: true,
      mode: 0o700,
    });
  } catch {
    // Optional observations must never break an authenticated tunnel.
    console.error("Could not record Computer activity");
  }
}

export async function readComputers(runId: string) {
  const ids: string[] = [];
  try {
    for await (const entry of await opendir(directory(runId))) {
      if (entry.isDirectory() && uuid().safeParse(entry.name).success) {
        ids.push(entry.name);
        if (ids.length === 16) break;
      }
    }
  } catch (error) {
    if (!(
      error instanceof Error &&
      "code" in error &&
      error.code === "ENOENT"
    )) {
      console.error("Could not read Computer activity");
    }
  }
  return ids;
}
