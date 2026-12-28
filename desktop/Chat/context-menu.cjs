"use strict";
const { mkdtempSync, lstatSync } = require("node:fs");
const { execFile } = require("node:child_process");
const path = require("node:path");
const { secure, internal, trustedFrame } = require("./policy.cjs");

// The page chooses available commands, never native selectors, labels or paths.
const labels = {
  preview: "Preview in Side Panel",
  copyImage: "Copy Image",
  saveImage: "Save Image As…",
  saveFile: "Save As…",
  openFile: "Open in Default App",
  reveal: "Show in Finder",
  quote: "Quote in Chat",
  shareFile: "Manage Sharing…",
  copySelection: "Copy",
  forkSelection: "Fork from Selection…",
  lookup: "Look Up",
  copyReply: "Copy Reply",
  forkReply: "Fork from Here…",
  exportPDF: "Export as PDF…",
  shareReply: "Share Reply…",
  copyMessage: "Copy Message",
  reuse: "Insert into Composer",
  copyCode: "Copy Code",
  saveCode: "Save Code As…",
  side: "Open in Side Panel",
  pin: "Pin",
  unpin: "Unpin",
  markRead: "Mark as Read",
  markUnread: "Mark as Unread",
  mute: "Mute",
  unmute: "Unmute",
  fork: "Fork Chat",
  rename: "Rename",
  move: "Move to Project…",
  archive: "Archive",
  unarchive: "Unarchive",
  delete: "Delete…",
};
const separator = { type: "separator" };

function editingMenu(flags) {
  return [
    { role: "undo", enabled: flags.canUndo },
    { role: "redo", enabled: flags.canRedo },
    separator,
    { role: "cut", enabled: flags.canCut },
    { role: "copy", enabled: flags.canCopy },
    { role: "paste", enabled: flags.canPaste },
    { role: "pasteAndMatchStyle", enabled: flags.canPaste },
    separator,
    { role: "selectAll", enabled: flags.canSelectAll },
  ];
}

// Open only documents and media, never a program, script or shortcut.
function canOpen(filename) {
  return /\.(png|jpe?g|gif|webp|heic|avif|tiff?|bmp|pdf|txt|md|csv|docx|xlsx|pptx|mp[34]|mov|m4a|wav)$/i.test(
    filename,
  );
}

function canPreview(filename) {
  return /\.(png|jpe?g|gif|webp|heic|avif|tiff?|bmp|pdf)$/i.test(filename);
}

function fileInfo(filename) {
  try {
    const stat = lstatSync(filename);
    if (stat.isFile()) return { path: filename, ino: stat.ino, dev: stat.dev };
  } catch {
    // A saved file can be moved or its directory can become unavailable.
  }
}

function localCopy(entry) {
  if (!entry) return;
  const stat = fileInfo(entry.path);
  if (stat && stat.ino === entry.ino && stat.dev === entry.dev)
    return entry.path;
}

function installContextMenu(win, origin, ready, electron) {
  const { Menu, ipcMain, shell, dialog, clipboard, ClipboardItem } = electron;
  const contents = win.webContents;
  const saved = new Map();
  const allowed = (event) => ready() && trustedFrame(event, contents, origin);
  const error = (message) => {
    if (!win.isDestroyed()) void dialog.showMessageBox(win, { message });
  };
  const open = async (file) => {
    if (canPreview(file)) {
      // Use the system viewer even when another app owns the file extension.
      execFile(
        "/usr/bin/open",
        ["-a", "/System/Applications/Preview.app", file],
        (failure) => {
          if (failure) error("Could not open this file in Preview.");
        },
      );
      return;
    }
    if (!canOpen(file) || (await shell.openPath(file))) {
      error("Could not open this file.");
    }
  };
  const lookup = () => contents.showDefinitionForSelection();

  // Let Chromium report editability, the actual selection and link target.
  // Web-owned menus that cancel the DOM event never reach this handler.
  contents.on("context-menu", (_, params) => {
    const { frame, isEditable, editFlags, selectionText, linkURL } = params;
    if (
      !ready() ||
      !frame ||
      frame !== contents.mainFrame ||
      !internal(frame.url, origin)
    )
      return;
    const items = isEditable ? editingMenu(editFlags) : [];
    if (!isEditable && selectionText && editFlags.canCopy) {
      items.push({ role: "copy" });
      if (selectionText.trim().length <= 12)
        items.push({ label: labels.lookup, click: lookup });
    }
    if (
      !isEditable &&
      secure(linkURL) &&
      !internal(linkURL, origin) &&
      params.mediaType !== "image"
    ) {
      if (items.length) items.push(separator);
      items.push(
        {
          label: "Open Link in Browser",
          click: () =>
            shell
              .openExternal(linkURL)
              .catch(() => error("Could not open the link.")),
        },
        {
          label: "Copy Link",
          click: () =>
            clipboard
              .writeText(linkURL)
              .catch(() => error("Could not copy the link.")),
        },
      );
    }
    if (items.length) Menu.buildFromTemplate(items).popup({ window: win });
  });

  const pending = new Map();
  const copies = new Set([
    "copyReply",
    "copyMessage",
    "copySelection",
    "copyCode",
  ]);
  const fileActions = new Set([
    "copyImage",
    "saveImage",
    "saveFile",
    "openFile",
  ]);
  let ticket = 0;
  const transfers = new Map();
  contents.on("did-start-navigation", (event) => {
    if (event.isMainFrame && !event.isSameDocument) {
      pending.clear();
      transfers.clear();
    }
  });
  ipcMain.handle("chat:menu", (event, actions, file) => {
    if (
      !allowed(event) ||
      !Array.isArray(actions) ||
      !actions.length ||
      actions.length > 20
    )
      return;
    if (file && (typeof file.key !== "string" || typeof file.name !== "string"))
      return;
    const local = localCopy(saved.get(file?.key));
    const items = [];
    return new Promise((resolve) => {
      for (const action of actions) {
        if (action === "-") {
          if (items.length && items.at(-1).type !== "separator")
            items.push(separator);
          continue;
        }
        if (typeof action !== "string" || !Object.hasOwn(labels, action))
          continue;
        if (fileActions.has(action) && !file) continue;
        if (action === "openFile" && !canOpen(local ?? file.name)) continue;
        if (action === "reveal" && !local) continue;
        let label = labels[action];
        if (action === "openFile") {
          if (canPreview(local ?? file.name)) label = "Open in Preview";
          else if (!local) label = "Save and Open…";
        }
        items.push({
          label,
          ...(action === "copySelection" ? { accelerator: "Command+C" } : {}),
          click: () => {
            if (!allowed(event)) return resolve();
            if (action === "lookup") lookup();
            else if (action === "reveal" || (action === "openFile" && local)) {
              if (localCopy(saved.get(file.key)) !== local)
                error("This file is no longer available.");
              else if (action === "reveal") shell.showItemInFolder(local);
              else void open(local);
            } else if (fileActions.has(action) || copies.has(action)) {
              const id = ++ticket;
              pending.set(id, { action, key: file?.key, name: file?.name });
              setTimeout(() => pending.delete(id), 120000).unref();
              return resolve({ action, ticket: id });
            } else return resolve({ action });
            resolve();
          },
        });
      }
      if (items.at(-1)?.type === "separator") items.pop();
      if (!items.length) return resolve();
      Menu.buildFromTemplate(items).popup({
        window: win,
        callback: () => resolve(),
      });
    });
  });

  // One native choice authorizes exactly one delivery. The renderer resolves
  // the original attachment under the same access rules as a normal download.
  ipcMain.handle("chat:deliver", async (event, id, data) => {
    const request = pending.get(id);
    if (!allowed(event) || !request) return false;
    pending.delete(id);
    const { action } = request;
    if (copies.has(action) || action === "copyImage") {
      try {
        if (action === "copyImage") {
          if (!(data instanceof Uint8Array)) return false;
          await clipboard.write([
            new ClipboardItem({
              "image/png": new Blob([data], { type: "image/png" }),
            }),
          ]);
        } else if (action === "copyMessage") {
          if (typeof data?.text !== "string" || typeof data.html !== "string")
            return false;
          await clipboard.write([
            new ClipboardItem({
              "text/plain": new Blob([data.text], { type: "text/plain" }),
              "text/html": new Blob([data.html], { type: "text/html" }),
            }),
          ]);
        } else {
          if (typeof data !== "string") return false;
          await clipboard.writeText(data);
        }
        return true;
      } catch {
        if (action !== "copyImage") error("Could not copy to the clipboard.");
        return false;
      }
    }
    if (typeof data !== "string" || !secure(data)) return false;
    const url = new URL(data).href;
    if (transfers.has(url)) return false;
    transfers.set(url, request);
    setTimeout(() => {
      if (transfers.get(url) === request) {
        transfers.delete(url);
        error("Could not start this download.");
      }
    }, 30000).unref();
    contents.downloadURL(url);
    return true;
  });

  contents.session.on("will-download", (event, item, owner) => {
    if (owner !== contents) return;
    const [url] = item.getURLChain();
    const request = transfers.get(url);
    if (!request) return;
    transfers.delete(url);
    const name = path.basename(request.name).replace(/[\u0000-\u001f:]/g, "_");
    const temporary = request.action === "openFile" && canPreview(name);
    if (temporary) {
      // Only Preview gets a private temporary copy. Other apps require
      // the user to explicitly choose a destination in the Save panel.
      try {
        const dir = mkdtempSync(
          path.join(electron.app.getPath("temp"), "okou-"),
        );
        item.setSavePath(path.join(dir, name));
      } catch {
        event.preventDefault();
        return error("Could not prepare this preview.");
      }
    } else {
      item.setSaveDialogOptions({
        title: labels[request.action],
        defaultPath: path.join(
          electron.app.getPath("downloads"),
          name || item.getFilename(),
        ),
      });
    }
    item.once("done", (_, state) => {
      if (state === "cancelled" || win.isDestroyed()) return;
      const file = fileInfo(item.getSavePath());
      if (state !== "completed" || !file)
        return error("Could not save this file.");
      if (!temporary) saved.set(request.key, file);
      if (request.action === "openFile") void open(file.path);
    });
  });
}

module.exports = { installContextMenu };
