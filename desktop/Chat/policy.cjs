"use strict";

function internal(url, origin) {
  return (
    URL.canParse(url) &&
    new URL(url).protocol === "https:" &&
    new URL(url).origin === origin
  );
}

function trustedFrame(event, contents, origin) {
  return (
    event.sender === contents &&
    !!event.senderFrame &&
    event.senderFrame === contents.mainFrame &&
    internal(event.senderFrame.url, origin)
  );
}

// A renderer response may arrive after the window is already back in front.
function canRefresh({ hiddenSince, now, locked, visible, safe }) {
  return (
    safe &&
    !visible &&
    (locked || (hiddenSince !== null && now - hiddenSince >= 600_000))
  );
}

module.exports = { internal, trustedFrame, canRefresh };
