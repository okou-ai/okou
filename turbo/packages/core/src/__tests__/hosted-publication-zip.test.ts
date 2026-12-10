import { expect, it, vi } from "vitest";
import { strFromU8, unzipSync } from "fflate";
import { writeHostedPublicationZip } from "../hosted-publication-zip";

const baseUrl = "https://publication.okou.app/";

function deferred() {
  let resolve!: () => void;
  const promise = new Promise<void>((complete) => {
    resolve = complete;
  });
  return { promise, resolve };
}

it("keeps four member downloads in flight while writing a complete ZIP to an asynchronous sink", async () => {
  const members = Array.from({ length: 9 }, (_, index) => {
    return {
      path: `/assets/${index}.txt`,
      contentType: "text/plain",
      size:
        index === 0 ? 0 : new TextEncoder().encode(`Member ${index}`).length,
    };
  });
  const releases = members.map(deferred);
  const requested: string[] = [];
  const chunks: Uint8Array[] = [];
  let active = 0;
  let peak = 0;
  let writing = false;
  const result = writeHostedPublicationZip(
    {
      baseUrl,
      members,
      read: async (url, signal) => {
        const path = new URL(url).pathname;
        const index = members.findIndex((member) => {
          return member.path === path;
        });
        requested.push(path);
        peak = Math.max(peak, ++active);
        await releases[index]!.promise;
        signal.throwIfAborted();
        active--;
        // Include an empty member and response bodies split across chunks.
        return new Response(
          new ReadableStream<Uint8Array>({
            start(controller) {
              if (index > 0) {
                controller.enqueue(new TextEncoder().encode("Member "));
                controller.enqueue(new TextEncoder().encode(String(index)));
              }
              controller.close();
            },
          }),
        );
      },
      write: async (chunk) => {
        if (writing) throw new Error("Overlapping ZIP writes");
        writing = true;
        await Promise.resolve();
        chunks.push(chunk);
        writing = false;
      },
    },
    new AbortController().signal,
  );
  try {
    await vi.waitFor(() => {
      return expect(requested).toHaveLength(4);
    });
    releases[3]!.resolve();
    await vi.waitFor(() => {
      return expect(requested).toHaveLength(5);
    });
  } finally {
    for (const release of releases) release.resolve();
  }
  await expect(result).resolves.toBe(true);
  expect(peak).toBe(4);
  const archive = unzipSync(
    new Uint8Array(await new Blob(chunks as BlobPart[]).arrayBuffer()),
  );
  expect(Object.keys(archive)).toEqual(
    members.map((member) => {
      return member.path.slice(1);
    }),
  );
  for (const [index, member] of members.entries()) {
    expect(strFromU8(archive[member.path.slice(1)]!)).toBe(
      index === 0 ? "" : `Member ${index}`,
    );
  }
});

it.each(["member failure", "navigation"])(
  "cancels and awaits every active reader after %s",
  async (failure) => {
    const controller = new AbortController();
    const started = deferred();
    let active = 0;
    const result = writeHostedPublicationZip(
      {
        baseUrl,
        members: Array.from({ length: 8 }, (_, index) => {
          return {
            path: `/${index}.html`,
            contentType: "text/html",
            size: 1,
          };
        }),
        read: async (url, signal) => {
          if (++active === 4) started.resolve();
          try {
            if (
              failure === "member failure" &&
              new URL(url).pathname === "/0.html"
            ) {
              await started.promise;
              return new Response(null, { status: 403 });
            }
            return await new Promise<Response>((_resolve, reject) => {
              signal.addEventListener(
                "abort",
                () => {
                  return reject(signal.reason);
                },
                {
                  once: true,
                },
              );
            });
          } finally {
            active--;
          }
        },
        write: () => {},
      },
      controller.signal,
    );
    await started.promise;
    if (failure === "navigation") {
      controller.abort();
      await expect(result).rejects.toMatchObject({ name: "AbortError" });
    } else {
      await expect(result).resolves.toBe(false);
    }
    expect(active).toBe(0);
  },
);
