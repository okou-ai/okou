"use strict";
const { app, BrowserWindow, ipcMain, Menu } = require("electron");
const {
  chatCloseAction,
  commandWAction,
  internal,
  trustedFrame,
} = require("./policy.cjs");

// The verified page owns navigation and layout. Only the main process owns
// native actions, shortcuts and the private pipe to the Mac app.
function installApplicationMenu(
  win,
  origin,
  { ready, settings, updates, quit },
) {
  const contents = win.webContents;
  let subscribed = false;
  let list = null;
  let canUpdate = false;
  const active = () =>
    !win.isDestroyed() &&
    ready() &&
    win.isFocused() &&
    internal(contents.getURL(), origin);
  const canReload = () =>
    active() && BrowserWindow.getAllWindows().length === 1;
  const pageItem = (id, label, accelerator) => ({
    id,
    label,
    accelerator,
    click() {
      if (active() && subscribed && item(id).enabled) {
        contents.send("chat:command", id);
      }
    },
  });
  function performClose(action) {
    if (action === "home") contents.send("chat:home");
    if (action === "close") win.close();
  }
  const separator = { type: "separator" };
  const menu = Menu.buildFromTemplate([
    {
      label: app.name,
      submenu: [
        { role: "about" },
        {
          id: "updates",
          label: "Check for Updates…",
          click: () => {
            if (active() && canUpdate) updates();
          },
        },
        separator,
        {
          id: "settings",
          label: "Settings…",
          accelerator: "Command+,",
          click: () => {
            if (active()) settings();
          },
        },
        separator,
        { role: "hide" },
        { role: "hideOthers" },
        { role: "unhide" },
        separator,
        { label: "Quit Chat", accelerator: "Command+Q", click: quit },
      ],
    },
    {
      label: "File",
      submenu: [
        pageItem("newChat", "New Chat", "Shift+Command+O"),
        pageItem("copyLink", "Copy Current Link", "Command+L"),
        separator,
        {
          id: "close",
          label: "Close Window",
          accelerator: "Command+W",
          click() {
            const focused = BrowserWindow.getFocusedWindow();
            if (focused !== win) focused?.close();
            else if (active()) performClose(chatCloseAction(contents, origin));
          },
        },
      ],
    },
    {
      label: "Edit",
      submenu: [
        { role: "undo" },
        { role: "redo" },
        separator,
        { role: "cut" },
        { role: "copy" },
        { role: "paste" },
        { role: "pasteAndMatchStyle" },
        { role: "selectAll" },
        separator,
        pageItem("searchWorkspace", "Search Workspace…", "Shift+Command+F"),
      ],
    },
    {
      label: "View",
      submenu: [
        pageItem("toggleChatList", "Show Chat List", "Command+B"),
        {
          id: "refresh",
          label: "Refresh Okou",
          accelerator: "Command+R",
          click() {
            if (canReload()) contents.reload();
          },
        },
        separator,
        { role: "resetZoom" },
        { role: "zoomIn" },
        { role: "zoomOut" },
        separator,
        { role: "togglefullscreen", id: "fullscreen" },
      ],
    },
    {
      role: "windowMenu",
      submenu: [
        { role: "minimize", id: "minimize" },
        { role: "zoom", id: "zoom" },
        separator,
        { role: "front" },
      ],
    },
    {
      role: "help",
      submenu: [
        // A bare '?' belongs to the editor while typing. The page already
        // handles it when focus is outside a text field.
        {
          ...pageItem("showShortcuts", "Keyboard Shortcuts"),
          toolTip: "Press ? outside a text field",
        },
      ],
    },
  ]);
  const item = (id) => menu.getMenuItemById(id);
  function update() {
    const focused = BrowserWindow.getFocusedWindow();
    const chat = active();
    const page = chat && subscribed;
    const full = focused?.isFullScreen();
    item("settings").enabled = chat;
    item("updates").enabled = chat && canUpdate;
    item("refresh").enabled = canReload();
    item("close").enabled = focused === win ? chat : !!focused;
    item("close").label =
      chat && chatCloseAction(contents, origin) === "home"
        ? "Return Home"
        : "Close Window";
    for (const id of [
      "newChat",
      "copyLink",
      "searchWorkspace",
      "showShortcuts",
    ])
      item(id).enabled = page;
    item("toggleChatList").enabled = page && list !== null;
    item("toggleChatList").label =
      list === "shown" ? "Hide Chat List" : "Show Chat List";
    item("fullscreen").label = full ? "Exit Full Screen" : "Enter Full Screen";
    item("fullscreen").enabled = !!focused;
    item("minimize").enabled = item("zoom").enabled = !!focused && !full;
  }
  Menu.setApplicationMenu(menu);
  update();
  for (const event of ["browser-window-focus", "browser-window-blur"])
    app.on(event, update);
  function observeWindow(window) {
    for (const event of ["enter-full-screen", "leave-full-screen", "closed"])
      window.on(event, update);
  }
  observeWindow(win);
  contents.on("did-create-window", (popup) => {
    observeWindow(popup);
    update();
  });
  contents.on("did-navigate-in-page", update);
  contents.on("did-start-navigation", (event) => {
    if (event.isMainFrame && !event.isSameDocument) {
      subscribed = false;
      list = null;
      update();
    }
  });
  ipcMain.on("chat:menu-state", (event, listening, state) => {
    if (!trustedFrame(event, contents, origin) || !ready()) return;
    subscribed = listening === true;
    list = state === "shown" || state === "hidden" ? state : null;
    update();
  });
  contents.on("before-input-event", (event, input) => {
    if (!active()) return;
    const action = commandWAction(input, contents, origin);
    if (!action) return;
    event.preventDefault();
    performClose(action);
  });
  return (computer) => {
    canUpdate = computer?.canCheckForUpdates === true;
    update();
  };
}

module.exports = { installApplicationMenu };
