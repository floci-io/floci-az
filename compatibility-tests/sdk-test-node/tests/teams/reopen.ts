import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { accessToken, botId, botSecret, connector, localAuthority, type Reference } from "./client.ts";

async function reopen() {
  const [alice, bob]: Reference[] = JSON.parse(await readFile(process.argv[2], "utf8"));
  const msal = localAuthority(botId, botSecret);
  for (const [reference, text] of [[alice, "renewed Alice"], [bob, "reopened Bob"]] as const) {
    const client = connector(reference.serviceUrl, () => accessToken(msal));
    const response = await client.conversations.sendToConversation(reference.id, { type: "message", text });
    assert.ok(response.id);
  }
}

reopen().catch(error => {
  console.error(error);
  process.exitCode = 1;
});
