"use strict";

const crypto = require("node:crypto");
const fs = require("node:fs");

function getInput(name, env = process.env) {
  const key = `INPUT_${name.replace(/ /g, "_").toUpperCase()}`;
  const value = env[key];
  return typeof value === "string" ? value.trim() : "";
}

function getBooleanInput(name, defaultValue = false, env = process.env) {
  const raw = getInput(name, env).toLowerCase();
  if (raw === "") {
    return defaultValue;
  }
  if (raw === "true") {
    return true;
  }
  if (raw === "false") {
    return false;
  }
  throw new Error(`Input '${name}' must be 'true' or 'false', got '${raw}'`);
}

function formatFileCommand(name, value) {
  const key = String(name);
  if (/[\r\n=]/.test(key)) {
    throw new Error(`Invalid GitHub file-command key: ${key}`);
  }
  const text = String(value);
  if (/[\r\n]/.test(text)) {
    let delimiter = `ghadelimiter_${crypto.randomBytes(16).toString("hex")}`;
    while (text.includes(delimiter)) {
      delimiter = `ghadelimiter_${crypto.randomBytes(16).toString("hex")}`;
    }
    return `${key}<<${delimiter}\n${text}\n${delimiter}\n`;
  }
  return `${key}=${text}\n`;
}

function appendFileCommand(envVarName, key, value, env = process.env) {
  const filePath = env[envVarName];
  if (!filePath) {
    return;
  }
  fs.appendFileSync(filePath, formatFileCommand(key, value), "utf8");
}

function setOutput(name, value, env = process.env) {
  appendFileCommand("GITHUB_OUTPUT", name, value, env);
}

function exportVariable(name, value, env = process.env) {
  const str = String(value);
  env[name] = str;
  appendFileCommand("GITHUB_ENV", name, str, env);
}

function saveState(name, value, env = process.env) {
  appendFileCommand("GITHUB_STATE", name, value, env);
}

function getState(name, env = process.env) {
  const value = env[`STATE_${name}`];
  return typeof value === "string" ? value : "";
}

function createLogger(options = {}) {
  const stdout = options.stdout || process.stdout;
  const stderr = options.stderr || process.stderr;
  const isActions = (options.env || process.env).GITHUB_ACTIONS === "true";
  const secrets = new Set();

  function redact(message) {
    let out = String(message);
    for (const secret of secrets) {
      if (secret && out.includes(secret)) {
        out = out.split(secret).join("***");
      }
    }
    return out;
  }

  return {
    addMask(secret) {
      if (typeof secret !== "string" || secret.length === 0) {
        return;
      }
      for (const line of secret.split(/\r?\n/)) {
        if (line.length > 0) {
          secrets.add(line);
          if (isActions) {
            stdout.write(`::add-mask::${line}\n`);
          }
        }
      }
    },
    info(message) {
      stdout.write(`${redact(message)}\n`);
    },
    warning(message) {
      const safe = redact(message);
      if (isActions) {
        stdout.write(`::warning::r2-rust-cache: ${safe}\n`);
      } else {
        stderr.write(`r2-rust-cache warning: ${safe}\n`);
      }
    },
    startGroup(title) {
      if (isActions) {
        stdout.write(`::group::${redact(title)}\n`);
      }
    },
    endGroup() {
      if (isActions) {
        stdout.write("::endgroup::\n");
      }
    },
  };
}

module.exports = {
  getInput,
  getBooleanInput,
  setOutput,
  exportVariable,
  saveState,
  getState,
  createLogger,
};
