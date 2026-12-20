import assert from "node:assert/strict";
import { Client } from "pg";

export async function validateIrohRelayStorage(databaseUrl: string) {
  const client = new Client({ connectionString: databaseUrl });
  await client.connect();
  const insert = (hostname: string) => {
    return client.query(
      "INSERT INTO relay_probe (hostname, scope) VALUES ($1, 'test')",
      [hostname],
    );
  };
  try {
    // Exercise the actual checks without relying on the current directory contents.
    await client.query(
      "CREATE TEMP TABLE relay_probe (LIKE iroh_relay_nodes INCLUDING DEFAULTS INCLUDING CONSTRAINTS)",
    );
    await insert("relay.example.org");
    await insert("1.1.1.1");
    await insert("192.0.0.9");

    for (const hostname of [
      "0.0.0.0",
      "10.1.2.3",
      "100.64.0.1",
      "127.0.0.1",
      "169.254.169.254",
      "172.31.255.255",
      "192.168.0.1",
      "198.18.0.1",
      "203.0.113.1",
      "224.0.0.1",
      "255.255.255.255",
      "001.1.1.1",
      "1.1.1",
      "1.1.1.256",
      "1.1.1.1/32",
      "1.1.1.1:443",
      "relay.iroh.link",
    ]) {
      await assert.rejects(
        insert(hostname),
        { code: "23514", constraint: "iroh_relay_nodes_hostname" },
        hostname,
      );
    }
  } finally {
    await client.end();
  }
}
