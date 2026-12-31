"use strict";
const { app } = require("electron");
const path = require("node:path");
const { startDesktop } = require("./main.cjs");

// Only this entry point loads native code. Preloads do not get the binding.
const connect = require(
  path.join(process.resourcesPath, "..", "Frameworks", "OkouNative.node"),
);
startDesktop(connect).catch(() => {
  // Errors can include the single-use Clerk URL.
  console.error("Unable to initialize Okou Desktop");
  app.exit(1);
});
