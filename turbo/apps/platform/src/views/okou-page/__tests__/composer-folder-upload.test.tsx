import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { strFromU8, unzipSync } from "fflate";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";

const context = testContext();

function directory(name: string, ...batches: object[][]) {
  return {
    name,
    isDirectory: true,
    createReader() {
      return {
        readEntries(done: (entries: object[]) => void) {
          done(batches.shift() ?? []);
        },
      };
    },
  };
}

function note(text: string) {
  return {
    name: "note.txt",
    isFile: true,
    file(done: (file: File) => void) {
      done(new File([text], this.name));
    },
  };
}

function transfer(entry: {
  name: string;
  isDirectory: boolean;
  createReader: () => object;
}) {
  const data = new DataTransfer();
  data.items.add(new File([], entry.name));
  Object.defineProperty(data.items[0], "webkitGetAsEntry", {
    value: () => {
      return entry;
    },
  });
  return data;
}

async function start(enabled = true) {
  const uploads = new Map<string, Uint8Array>();
  const origin = "https://storage.example.test";
  context.mocks.api(uploadsContract.prepare, ({ body, respond }) => {
    const id = crypto.randomUUID();
    return respond(200, {
      ...body,
      id,
      url: origin + "/" + id,
      uploadUrl: origin + "/" + body.filename,
      uploadHeaders: {},
    });
  });
  context.mocks.http.put(origin + "/:filename", async ({ request }) => {
    uploads.set(
      new URL(request.url).pathname.slice(1),
      new Uint8Array(await request.arrayBuffer()),
    );
    return new HttpResponse(null, { status: 200 });
  });
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.ComposerFolderUpload]: enabled },
  });
  const editor = await findComposerEditor();
  editor.focus();
  return { editor, uploads };
}

test("paste preserves text and packages every directory batch in one attachment", async () => {
  const { editor, uploads } = await start();
  const data = transfer(
    directory(
      "Reports",
      [note("root")],
      [directory("子目录", [note("nested")]), directory("empty")],
    ),
  );
  data.setData("text/plain", "Summarize");
  fireEvent.paste(editor, { clipboardData: data });
  await findFastControl("button", "Remove Reports.zip");
  expect(editor).toHaveTextContent("Summarize");
  await waitFor(() => {
    expect(uploads.has("Reports.zip")).toBeTruthy();
  });
  const files = unzipSync(uploads.get("Reports.zip")!);
  expect(strFromU8(files["Reports/note.txt"]!)).toBe("root");
  expect(strFromU8(files["Reports/子目录/note.txt"]!)).toBe("nested");
  expect(files["Reports/empty/"]).toHaveLength(0);
});

test("dropping a folder alongside a regular file keeps separate attachments", async () => {
  const { editor, uploads } = await start();
  const data = transfer(directory("Photos"));
  data.items.add(new File(["hello"], "caption.txt"));
  fireEvent.drop(editor, { dataTransfer: data });
  await findFastControl("button", "Remove Photos.zip");
  await findFastControl("button", "Remove caption.txt");
  await waitFor(() => {
    expect(uploads.size).toBe(2);
  });
  expect(unzipSync(uploads.get("Photos.zip")!)["Photos/"]).toHaveLength(0);
  expect(strFromU8(uploads.get("caption.txt")!)).toBe("hello");
});

test("a failed read discards the whole folder instead of uploading a partial archive", async () => {
  const { editor, uploads } = await start();
  const data = transfer(
    directory(
      "Drafts",
      [note("first")],
      [
        {
          name: "missing.txt",
          isFile: true,
          file(_done: FileCallback, fail: ErrorCallback) {
            fail(new DOMException("Missing", "NotFoundError"));
          },
        },
      ],
    ),
  );
  fireEvent.paste(editor, { clipboardData: data });
  await screen.findByText("Failed to upload Drafts.zip.");
  expect(uploads.size).toBe(0);
});

test("with folder uploads disabled a drop still uses the original file", async () => {
  const { editor } = await start(false);
  fireEvent.drop(editor, { dataTransfer: transfer(directory("Reports")) });
  await expect(
    findFastControl("button", "Remove Reports"),
  ).resolves.toBeInTheDocument();
});

test("cancelling during traversal ignores a late directory result", async () => {
  const { editor, uploads } = await start();
  const reading = context.mocks.deferred<(items: object[]) => void>();
  const data = transfer({
    name: "Pending",
    isDirectory: true,
    createReader() {
      return { readEntries: reading.resolve };
    },
  });
  fireEvent.drop(editor, { dataTransfer: data });
  const done = await reading.promise;
  const cancel = await findFastControl("button", "Cancel upload Pending.zip");
  click(cancel);
  done([]);
  await waitFor(() => {
    expect(cancel).not.toBeInTheDocument();
  });
  expect(uploads.size).toBe(0);
});

test("a folder with an oversized member reports the attachment limit", async () => {
  const { editor } = await start();
  const data = transfer(
    directory("Media", [
      {
        name: "movie.mp4",
        isFile: true,
        file(done: FileCallback) {
          const file = new File([], "movie.mp4");
          Object.defineProperty(file, "size", { value: 5 * 1024 ** 3 + 1 });
          done(file);
        },
      },
    ]),
  );
  fireEvent.paste(editor, { clipboardData: data });
  await expect(
    screen.findByText("Media.zip exceeds the 5 GB limit"),
  ).resolves.toBeInTheDocument();
});
