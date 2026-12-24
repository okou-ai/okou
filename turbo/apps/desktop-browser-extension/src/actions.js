import {
  ActionError,
  bytesToBase64,
  check,
  decode,
  maxFile,
  newScope,
  safeName,
  text,
} from "./common.js";
import { catalog, edits, prepareChange, performCatalog } from "./catalog.js";
import { pages, performPage } from "./pages.js";
import { files, performFile, validateUpload, savedDownload } from "./files.js";

const operations = {
  "capabilities.get": "",
  "task.name": "name",
  "task.status": "",
  "task.finish": "",
  "task.stop": "",
  "tabs.release": "tab",
  notify: "",
  "clipboard.write": "text",
  "clipboard.read": "",
  ...pages,
  ...files,
  ...catalog,
};
function validate(op, args) {
  check(
    typeof op === "string" && Object.hasOwn(operations, op),
    "Unsupported operation. Check capabilities.get.",
  );
  check(args && typeof args === "object" && !Array.isArray(args));
  const fields = operations[op].split(" ").filter(Boolean);
  check(fields.every((k) => k.endsWith("?") || Object.hasOwn(args, k)));
  check(
    Object.keys(args).every(
      (k) => fields.includes(k) || fields.includes(k + "?"),
    ),
  );
}

async function perform(job) {
  const { ctx, op, args: a, upload } = job;
  const scope = ctx.scope;
  if (Object.hasOwn(edits, op)) {
    const { detail, apply } = await prepareChange(ctx, op, a);
    check(
      job.preview === undefined || job.preview === detail,
      "Preview expired. Inspect the targets again.",
    );
    ctx.check();
    return apply();
  }
  switch (op) {
    case "capabilities.get": {
      const granted = await chrome.permissions.getAll();
      return {
        protocol: 2,
        version: chrome.runtime.getManifest().version,
        operations,
        reviewInPanel: [],
        granted,
        missing: chrome.runtime
          .getManifest()
          .permissions.filter((p) => !granted.permissions.includes(p)),
        limits: {
          fileBytes: maxFile,
          tabs: 8,
          assetBundle: 8,
          referenceSeconds: 600,
        },
        usage: [
          "Fields ending in ? are optional. Use browser use --tab to hold a tab for input, uploads, viewport, dialogs, logs and network.policy.",
          "People can use a held tab alongside Okou. Leave fields they are editing alone and continue on other targets.",
          "Actions use Desktop Computer Control. Chrome site access is still required. Open extension settings to allow a site.",
          "Use tab IDs from tabs.search. Use ref for tabs.create and bookmarks.create. Use tabs arrays for tab edits.",
          "Organize tabs one window at a time. Use windows.getAll and tabs.query with each window. Skip pinned tabs and report them. Only unpin with tabs.update or transfer between windows with tabs.move when explicitly requested.",
          "Use selector (tag, .class or #id), role, text and zero-based index for elements. For subframes use frame from page.frames.",
          "Use element.openBackground on a held tab to open a plain HTTP(S) link without firing click handlers. Plain new-tab links also open in the background on click. After agent-browser click, task.status opened lists the last verified result per held source. Use browser use --tab on its tab ID. Inspect uncertain outcomes without replaying.",
          "Use --out for screenshots, content.export (text or pdf), downloads.deliver and assets.bundle (JSON). Pick a field with uploads.choose, then attach with --file.",
          "Use network.policy block with image, media or font. An empty array restores loading. Clipboard and logs are task-local.",
        ],
      };
    }
    case "changes.preview": {
      validate(a.op, a.args);
      const { detail } = await prepareChange(ctx, a.op, a.args);
      return {
        op: a.op,
        detail,
        preview: scope.save("preview", { ...a, detail }),
      };
    }
    case "changes.list":
      return { items: scope.audit.slice() };
    case "task.status":
      return {
        name: scope.name,
        held: ctx.held(),
        opened: ctx.opened(),
        changes: scope.audit.length,
      };
    case "task.name":
      scope.name = safeName(text(a.name, 80));
      return { name: scope.name };
    case "task.stop":
    case "task.finish":
      await ctx.detach();
      return { released: true };
    case "tabs.release":
      return ctx.releaseTab(a.tab);
    case "notify":
      await chrome.notifications.create({
        type: "basic",
        iconUrl: "icon.png",
        title: "Okou",
        message: "Open the Okou side panel to check your browser task.",
      });
      return { requested: true };
    case "clipboard.write":
      scope.clipboard = text(a.text, 24000);
      return { written: true };
    case "clipboard.read":
      return { text: scope.clipboard };
  }
  if (Object.hasOwn(catalog, op)) return performCatalog(ctx, op, a);
  if (Object.hasOwn(pages, op)) return performPage(ctx, op, a);
  return performFile(ctx, op, a, upload);
}

function output(job, offset) {
  const { bytes, mime } = job.file;
  check(
    offset === job.offset && bytes.length <= maxFile,
    "Invalid or oversized transfer.",
  );
  const block = bytes.subarray(offset, offset + 384 * 1024);
  job.offset += block.length;
  return {
    chunk: bytesToBase64(block),
    offset,
    ...(job.offset === bytes.length
      ? { result: { size: bytes.length, mime } }
      : { next: "read" }),
  };
}

async function advance(job, message) {
  const { ctx, op, args } = job;
  ctx.check();
  if (job.file) return output(job, message.offset);
  if (op === "downloads.deliver" && args.download !== undefined) {
    const download = await savedDownload(ctx, args);
    ctx.check();
    if (!job.download) {
      job.download = download;
      return { next: "download", download };
    }
    check(
      message.offset === download.size &&
        job.download.path === download.path &&
        job.download.size === download.size,
      "Download changed during transfer.",
    );
    return {
      result: { size: download.size, mime: "application/octet-stream" },
    };
  }
  if (op === "uploads.attach" && !job.running) {
    if (!job.upload) {
      await validateUpload(ctx, args);
      ctx.check();
      job.upload = new Uint8Array(args.file.size);
      return { next: "write", offset: 0 };
    }
    check(
      message.offset === job.offset &&
        typeof message.chunk === "string" &&
        message.chunk.length <= 49152,
    );
    const block = decode(message.chunk);
    check(block.length > 0 && job.offset + block.length <= job.upload.length);
    job.upload.set(block, job.offset);
    job.offset += block.length;
    if (job.offset < job.upload.length)
      return { next: "write", offset: job.offset };
  }
  if (!job.running) {
    // Poll the same operation instead of reissuing a slow command.
    job.running = perform(job).then(
      (result) => {
        job.result = result;
      },
      (error) => {
        job.error = error;
      },
    );
  }
  await Promise.race([
    job.running,
    new Promise((resolve) => setTimeout(resolve, 250)),
  ]);
  ctx.check();
  if (job.error) throw job.error;
  if (!job.result) return { next: "wait" };
  if (job.result.bytes instanceof Uint8Array) {
    job.file = job.result;
    job.offset = 0;
    return output(job, 0);
  }
  return { result: job.result };
}

export function actionManager(worker) {
  const jobs = new Map();
  const scopes = new Map();
  const completed = new Map();
  function release(id) {
    if (jobs.delete(id)) worker.status();
  }
  function stop(run) {
    for (const [id, job] of jobs) if (!run || run === job.run) jobs.delete(id);
    for (const [id, item] of completed)
      if (!run || run === item.run) completed.delete(id);
    if (run) scopes.delete(run);
    else scopes.clear();
    worker.status();
  }
  function prune() {
    for (const [run, scope] of scopes) {
      if (scope.lastUse + 600000 < Date.now() && !worker.held(run).length)
        stop(run);
    }
  }
  function register(run, group) {
    prune();
    const scope = scopes.get(run) ?? newScope();
    check(scopes.has(run) || scopes.size < 32, "Too many active tasks.");
    scope.group = group;
    scope.lastUse = Date.now();
    scopes.set(run, scope);
    return scope;
  }
  function create(message) {
    const { binding, run, op, args, group } = message;
    validate(op, args);
    check(
      run && binding && !jobs.has(binding) && jobs.size < 16,
      "Missing task or too many actions.",
    );
    const scope = register(run, group);
    const job = { binding, run, op, args, offset: 0, locked: true };
    const current = () => {
      check(jobs.get(binding) === job, "Request stopped.");
    };
    job.ctx = {
      ...worker.context(run, current, (owner) => {
        if (op === "tabs.release") return;
        check(
          !job.owner || job.owner === owner,
          "Tab control changed. Review the target again.",
        );
        job.owner = owner;
      }),
      scope,
      check: current,
      completed(id, name) {
        if (completed.size >= 16)
          completed.delete(completed.keys().next().value);
        completed.set(id, { run, name });
      },
      detach() {
        for (const [id, item] of jobs)
          if (item !== job && item.run === run) release(id);
        return worker.detach(run);
      },
    };
    jobs.set(binding, job);
    worker.status();
    return job;
  }
  async function request(message) {
    const { binding } = message;
    let job;
    try {
      if (message.kind === "action") {
        job = create(message);
        if (job.op === "changes.apply") {
          const saved = job.ctx.scope.get("preview", job.args.preview, true);
          job.op = saved.op;
          job.args = saved.args;
          job.preview = saved.detail;
        }
        if (job.op === "dialog.respond") {
          const owner = await job.ctx.bound(job.args.tab);
          job.ctx.dialog = owner.dialog;
        }
      } else {
        job = jobs.get(binding);
        check(job && !job.locked, "Request expired or already complete.");
      }
      job.locked = true;
      job.ctx.scope.lastUse = Date.now();
      const result = await advance(job, message);
      job.locked = false;
      if (!result.next) {
        const { scope } = job.ctx;
        if (Object.hasOwn(edits, job.op)) {
          scope.audit.push({
            op: job.op,
            time: Date.now(),
            count: job.args.tabs?.length ?? 1,
          });
          if (scope.audit.length > 100) scope.audit.shift();
        }
        if (
          !job.op.startsWith("task.") &&
          !["changes.list", "capabilities.get"].includes(job.op)
        )
          scope.last = job.op;
        release(binding);
        if (["task.stop", "task.finish"].includes(job.op)) stop(job.run);
      }
      return result;
    } catch (error) {
      release(binding);
      return {
        error:
          error instanceof ActionError
            ? error.message
            : "Action unavailable. Check the outcome before proceeding.",
      };
    }
  }
  return {
    request,
    release,
    unpin(owner) {
      for (const [id, job] of jobs) if (job.owner === owner) release(id);
    },
    stop,
    register,
    async stopTask(run) {
      if (!scopes.has(run)) return;
      stop(run);
      await worker.detach(run);
    },
    prune,
    active: () => jobs.size,
    // A task can still hold previews and references between requests.
    idle: () => !jobs.size && !scopes.size,
    state: () => ({
      tasks: [...scopes].map(([run, s]) => ({
        run,
        group: s.group,
        name: s.name,
        last: s.last,
        changes: s.audit.length,
        held: worker.held(run).length,
      })),
      downloads: [...completed].map(([id, d]) => ({ id, name: d.name })),
    }),
  };
}
