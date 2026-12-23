import assert from "node:assert/strict";
import { once } from "node:events";
import { execFile } from "node:child_process";
import { mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { promisify } from "node:util";
import { createServer } from "node:https";
import { randomUUID } from "node:crypto";
import { setTimeout as delay } from "node:timers/promises";
import { ChannelValidation, SimpleCredentialProvider } from "botframework-connector";
import { accessToken, botId, botSecret, connector, localAuthority, origin, serviceUrl, tenant,
  type Reference } from "./teams/client";

const teamsTest = process.env.FLOCI_AZ_TEAMS_COMPAT === "1" ? test : test.skip;
const callbackOrigin = `https://127.0.0.1:${process.env.BOT_CALLBACK_PORT ?? 8443}`;
const subscription = "00000000-0000-0000-0000-000000000001";
const secondBotId = "a1000000-0000-4000-8000-000000000002";
const secondBotSecret = "synthetic-second-bot-secret";
const appId = "d0000000-0000-4000-8000-000000000001";
const groupId = "c0000000-0000-4000-8000-000000000001";
const users = [
  "b0000000-0000-4000-8000-000000000001",
  "b0000000-0000-4000-8000-000000000002",
  "b0000000-0000-4000-8000-000000000003",
];
const query = "?api-version=2022-09-15";

type Observation = {
  sequence: number;
  operation: "create" | "send" | "callback";
  status: number;
  outcome: string;
  recipient: string | null;
  conversationId: string | null;
  activityId: string | null;
  payload: { text?: string };
};
type Report = {
  attempts: Observation[];
  acceptedActivities: Observation[];
  callbacks: Observation[];
};
type Callback = {
  id: string;
  type: string;
  action?: string;
  channelId: string;
  serviceUrl: string;
  from: { id: string; aadObjectId: string };
  recipient: { id: string };
  conversation: { id: string; conversationType: string; tenantId: string };
  channelData: { tenant: { id: string } };
};

async function http<T = unknown>(
  path: string, method: string, status: number, body?: unknown, token?: string,
): Promise<T> {
  const response = await fetch(origin + path, {
    method,
    redirect: "error",
    headers: {
      ...(body !== undefined ? { "Content-Type": "application/json" } : {}),
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  assert.equal(response.status, status,
    `${method} ${path} returned ${response.status}, expected ${status}`);
  const content = await response.text();
  return content ? JSON.parse(content) as T : undefined as T;
}

function createParameters(user: string) {
  return {
    isGroup: false, tenantId: tenant, channelData: { tenant: { id: tenant } },
    bot: { id: "28:" + botId, name: "Local Teams bot" },
    members: [{ id: user, name: "Synthetic recipient" }],
  };
}

function message(text: string) {
  return { type: "message", text };
}

function isConnectorError(
  statusCode: number, code?: string, subCode?: string, retryAfter?: string | null,
) {
  return (failure: unknown) => {
    const error = failure as {
      statusCode: number;
      response?: { bodyAsText?: string; headers: { get(name: string): string | undefined } };
    };
    assert.equal(error.statusCode, statusCode);
    if (retryAfter !== undefined) {
      assert.equal(error.response?.headers.get("retry-after") ?? null, retryAfter);
    }
    if (code) {
      const details = JSON.parse(error.response?.bodyAsText ?? "{}").error;
      assert.equal(details?.code, code);
      if (subCode) assert.equal(details?.subCode, subCode);
    }
    return true;
  };
}

teamsTest("proactive Teams notifications through MSAL, Graph and the Bot Connector SDK", async () => {
  const callbackActivities: Callback[] = [];
  const callbackPaths: string[] = [];
  let afterInstallation: (() => Promise<unknown>) | undefined;
  ChannelValidation.OpenIdMetadataEndpoint = serviceUrl + "v3/.well-known/openid-configuration";
  const credentials = new SimpleCredentialProvider(botId, botSecret);
  const receiver = createServer({
    cert: await readFile(process.env.BOT_CALLBACK_CERT ?? "dev-tls/callback.pem"),
    key: await readFile(process.env.BOT_CALLBACK_KEY ?? "dev-tls/callback-key.pem"),
  }, async (request, response) => {
    callbackPaths.push(request.url ?? "");
    if (request.url === "/redirect") {
      response.writeHead(307, { Location: "/api/messages" }).end();
      return;
    }
    try {
      const chunks: Buffer[] = [];
      for await (const chunk of request) chunks.push(chunk);
      const activity: Callback = JSON.parse(Buffer.concat(chunks).toString("utf8"));
      await ChannelValidation.authenticateChannelTokenWithServiceUrl(
        request.headers.authorization ?? "", credentials, activity.serviceUrl, activity.channelId,
      );
      callbackActivities.push(activity);
      if (activity.type === "installationUpdate" && activity.action === "add" && afterInstallation) {
        await afterInstallation();
      }
      response.writeHead(200).end();
    } catch {
      response.writeHead(401).end();
    }
  });
  receiver.listen(Number(process.env.BOT_CALLBACK_PORT ?? 8443), "127.0.0.1");
  await once(receiver, "listening");

  const group = "bot-compat-" + randomUUID();
  const resourceGroup = `/subscriptions/${subscription}/resourceGroups/${group}`;
  const botResource = resourceGroup + "/providers/Microsoft.BotService/botServices/notifications";
  const secondBot = resourceGroup + "/providers/Microsoft.BotService/botServices/other";
  const channel = botResource + "/channels/MsTeamsChannel";
  const controls = `/_floci/bot-service/${subscription}/${group}/notifications`;
  const otherControls = `/_floci/bot-service/${subscription}/${group}/other`;
  const observations = () => http<Report>(controls + "/observations", "GET", 200);
  const install = (id: string, action: string, options = {}) =>
    http(`${controls}/users/${id}/installation`, "POST", 204, { action, ...options });
  const failures = (id: string, steps: { status: number; retryAfter?: number }[]) =>
    http(`${controls}/users/${id}/failures`, "PUT", 204, { steps });
  const channelProperties = (isEnabled: boolean) => ({
    properties: { channelName: "MsTeamsChannel", properties: { isEnabled } },
  });
  const provision = (id: string) => ({
    kind: "azurebot", sku: { name: "F0" }, location: "global",
    properties: { displayName: "Local Teams bot", msaAppId: id, msaAppType: "SingleTenant",
      msaAppTenantId: tenant, endpoint: callbackOrigin + "/api/messages" },
  });

  try {
    const msal = localAuthority(botId, botSecret);
    const graphToken = await accessToken(msal, "https://graph.microsoft.com/.default");
    const groups = await http<{ value: { id: string; members: { id: string }[] }[] }>(
      "/v1.0/groups?$expand=members", "GET", 200, undefined, graphToken);
    const groupMembers = groups.value.find(candidate => candidate.id === groupId)?.members;
    assert.deepEqual(groupMembers?.map(({ id }) => id).sort(), users);
    const [alice, bob, charlie] = users;
    await http(resourceGroup + "?api-version=2021-04-01", "PUT", 201, { location: "eastus" });
    const provider = await http<{ resourceTypes: { resourceType: string }[] }>(
      `/subscriptions/${subscription}/providers/Microsoft.BotService${query}`, "GET", 200);
    assert.deepEqual(provider.resourceTypes.map(type => type.resourceType), ["botServices", "botServices/channels"]);
    await http("/v3/conversations", "POST", 401, createParameters(alice));
    const { displayName, ...otherProperties } = provision(botId).properties;
    for (const properties of [otherProperties, { ...otherProperties, displayName: 42 }]) {
      const rejected = await http<{ error: { code: string; message: string } }>(
        botResource + query, "PUT", 400, { ...provision(botId), properties });
      assert.equal(rejected.error.code, "InvalidRequestContent");
      assert.match(rejected.error.message, /properties\.displayName/);
      await http(botResource + query, "GET", 404);
    }
    const createdBot = await http<ReturnType<typeof provision>>(botResource + query, "PUT", 201, provision(botId));
    assert.equal(createdBot.properties.displayName, displayName);
    await http(botResource + query, "PATCH", 400, { properties: { displayName: null } });
    const persistedBot = await http<ReturnType<typeof provision>>(botResource + query, "GET", 200);
    assert.equal(persistedBot.properties.displayName, displayName);
    await http(secondBot + query, "PUT", 201, provision(secondBotId));
    await http(channel + query, "PUT", 201, channelProperties(true));
    const channelRead = await http<ReturnType<typeof channelProperties>>(channel + query, "GET", 200);
    assert.equal(channelRead.properties.properties.isEnabled, true);

    await http(controls + "/manifest", "PUT", 400, { id: botId, bots: [{ botId, scopes: ["personal"] }] });
    await http(controls + "/manifest", "PUT", 400, { id: appId, bots: [{ botId, scopes: ["team"] }] });
    await http(controls + "/manifest", "PUT", 400, {
      id: appId, bots: [{ botId: secondBotId, scopes: ["personal"] }],
    });
    const manifest = { id: appId, bots: [{ botId, scopes: ["personal"] }] };
    await http(controls + "/manifest", "PUT", 204, manifest);
    await install(alice, "install");
    await install(bob, "install", { notify: false });
    const [installation, conversationUpdate] = callbackActivities;
    assert.equal(callbackActivities.length, 2);
    assert.equal(installation.type, "installationUpdate");
    assert.equal(installation.action, "add");
    assert.equal(installation.from.aadObjectId, alice);
    assert.match(installation.from.id, /^29:/);
    assert.equal(installation.recipient.id, "28:" + botId);
    assert.equal(installation.conversation.tenantId, tenant);
    assert.equal(installation.conversation.conversationType, "personal");
    assert.equal(installation.channelData.tenant.id, tenant);
    assert.equal(installation.serviceUrl, serviceUrl);
    assert.equal(conversationUpdate.type, "conversationUpdate");
    assert.deepEqual(conversationUpdate.conversation, installation.conversation);
    const reference: Reference = { id: installation.conversation.id, serviceUrl: installation.serviceUrl };

    const client = connector(serviceUrl, () => accessToken(msal));
    const created = await client.conversations.createConversation(createParameters(bob));
    assert.equal(created.serviceUrl, serviceUrl);
    assert.notEqual(created.id, reference.id);
    const bobReference: Reference = { id: created.id, serviceUrl: created.serviceUrl! };
    await assert.rejects(client.conversations.createConversation(createParameters(charlie)),
      isConnectorError(403, "ForbiddenOperationException"));
    await assert.rejects(client.conversations.createConversation(createParameters(randomUUID())),
      isConnectorError(404, "UserNotFound"));
    await assert.rejects(client.conversations.createConversation({ ...createParameters(bob), tenantId: randomUUID() }),
      isConnectorError(403, "Forbidden"));
    const [firstAlice, firstBob] = await Promise.all([
      client.conversations.sendToConversation(reference.id, message("first Alice")),
      client.conversations.sendToConversation(bobReference.id, message("first Bob")),
    ]);
    assert.notEqual(firstAlice.id, firstBob.id);
    await assert.rejects(connector(serviceUrl, async () => graphToken).conversations
      .sendToConversation(reference.id, message("graph token")), isConnectorError(401, "Unauthorized"));
    const secondMsal = localAuthority(secondBotId, secondBotSecret);
    await assert.rejects(connector(serviceUrl, () => accessToken(secondMsal)).conversations
      .sendToConversation(reference.id, message("other bot")), isConnectorError(404, "ConversationNotFound"));
    await assert.rejects(accessToken(localAuthority(botId, "wrong-test-secret")),
      { errorCode: "invalid_client" });

    // Save only the references. A separate Node process reopens them and acquires new credentials.
    const stored = await mkdtemp(join(tmpdir(), "floci-bot-references-"));
    const referencesFile = join(stored, "conversations.json");
    try {
      await writeFile(referencesFile, JSON.stringify([reference, bobReference]), { mode: 0o600 });
      const expiringToken = await accessToken(msal);
      const expires = JSON.parse(Buffer.from(expiringToken.split(".")[1], "base64url").toString()).exp * 1000;
      await delay(Math.max(0, expires - Date.now()) + 100);
      await assert.rejects(connector(serviceUrl, async () => expiringToken).conversations
        .sendToConversation(reference.id, message("expired token")), isConnectorError(401, "Unauthorized"));
      await promisify(execFile)(process.execPath, [
        join(__dirname, "teams", "reopen.ts"), referencesFile,
      ]);
    } finally {
      await rm(stored, { recursive: true, force: true });
    }
    const restartedMsal = localAuthority(botId, botSecret);
    const restarted = connector(serviceUrl, () => accessToken(restartedMsal));

    await failures(alice, [{ status: 429, retryAfter: 0 }]);
    await Promise.all([
      assert.rejects(restarted.conversations.sendToConversation(reference.id, message("throttled Alice")),
        isConnectorError(429, "TooManyRequests", undefined, "0")),
      restarted.conversations.sendToConversation(bobReference.id, message("independent Bob")),
    ]);
    const retried = await restarted.conversations.sendToConversation(reference.id, message("throttled Alice"));
    const report = await observations();
    assert.equal(report.acceptedActivities.find(event => event.payload.text === "throttled Alice")?.activityId, retried.id);
    assert.deepEqual(report.attempts.filter(event => event.payload.text === "throttled Alice")
      .map(event => [event.recipient, event.status]), [[alice, 429], [alice, 200]]);
    assert.equal(report.acceptedActivities.filter(event => event.payload.text === "throttled Alice").length, 1);
    assert.deepEqual(report.attempts.filter(event => event.operation === "create" && event.outcome === "accepted")
      .map(event => [event.recipient, event.conversationId]), [[bob, bobReference.id]]);
    assert.deepEqual(report.acceptedActivities.map(event => [event.recipient, event.conversationId, event.payload.text])
      .sort(), [
      [alice, reference.id, "first Alice"], [alice, reference.id, "renewed Alice"],
      [alice, reference.id, "throttled Alice"], [bob, bobReference.id, "first Bob"],
      [bob, bobReference.id, "independent Bob"], [bob, bobReference.id, "reopened Bob"],
    ].sort());
    assert.equal((await http<Report>(otherControls + "/observations", "GET", 200)).acceptedActivities.length, 0);

    const sendPath = `/v3/conversations/${encodeURIComponent(reference.id)}/activities`;
    const connectorToken = await accessToken(msal);
    await http(sendPath, "POST", 400, {
      type: "typing", text: "Bearer synthetic-test-bearer", clientSecret: "synthetic-test-secret",
    }, connectorToken);
    const captured = JSON.stringify(await observations());
    assert.ok(!captured.includes("synthetic-test-bearer"));
    assert.ok(!captured.includes("synthetic-test-secret"));
    const tokenParts = connectorToken.split(".");
    tokenParts[2] = (tokenParts[2][0] === "A" ? "B" : "A") + tokenParts[2].slice(1);
    await http(sendPath, "POST", 401, message("invalid signature"), tokenParts.join("."));

    await failures(alice, [{ status: 429 }, { status: 502 }, { status: 502 }, { status: 504 }]);
    for (const status of [429, 502, 502, 504]) {
      await assert.rejects(restarted.conversations.sendToConversation(reference.id, message("scripted outage")),
        isConnectorError(status, undefined, undefined, null));
    }
    await restarted.conversations.sendToConversation(reference.id, message("outage recovered"));

    for (const authentication of ["missing", "invalid_signature", "wrong_audience", "expired", "wrong_service_url"]) {
      const accepted: number = callbackActivities.length;
      await install(alice, "uninstall", { authentication });
      assert.equal(callbackActivities.length, accepted);
      assert.equal((await observations()).callbacks.at(-1)?.status, 401);
      await install(alice, "install", { notify: false });
    }
    await install(alice, "uninstall");
    assert.equal(callbackActivities.at(-1)?.action, "remove");
    await assert.rejects(restarted.conversations.sendToConversation(reference.id, message("removed")),
      isConnectorError(403, "ForbiddenOperationException", "MessageWritesBlocked"));
    await install(alice, "install");
    assert.equal(callbackActivities.at(-1)?.conversation.id, reference.id);
    await restarted.conversations.sendToConversation(reference.id, message("reinstalled"));
    await install(alice, "block");
    await assert.rejects(restarted.conversations.sendToConversation(reference.id, message("blocked")),
      isConnectorError(403, "ForbiddenOperationException", "MessageWritesBlocked"));
    await install(alice, "unblock");
    await restarted.conversations.sendToConversation(reference.id, message("unblocked"));

    await http(botResource + query, "PATCH", 200, { properties: { endpoint: callbackOrigin + "/redirect" } });
    const beforeRedirect = callbackPaths.length;
    await install(alice, "uninstall");
    assert.deepEqual(callbackPaths.slice(beforeRedirect), ["/redirect"]);
    assert.equal((await observations()).callbacks.at(-1)?.status, 307);
    await http(botResource + query, "PATCH", 200, { properties: { endpoint: callbackOrigin + "/unlisted" } });
    const beforeDenied = callbackPaths.length;
    await install(alice, "install");
    assert.equal(callbackPaths.length, beforeDenied);
    assert.equal((await observations()).callbacks.at(-1)?.outcome, "destinationNotAllowed");

    await http(channel + query, "PATCH", 200, channelProperties(false));
    await assert.rejects(restarted.conversations.sendToConversation(reference.id, message("channel disabled")),
      isConnectorError(403, "ChannelDisabled"));
    await http(channel + query, "DELETE", 200);
    await http(channel + query, "GET", 404);
    await assert.rejects(restarted.conversations.sendToConversation(reference.id, message("channel deleted")),
      isConnectorError(403, "ChannelDisabled"));
    await http(channel + query, "PUT", 201, channelProperties(true));
    await http(controls + "/state", "DELETE", 204);
    assert.deepEqual(await observations(), { attempts: [], acceptedActivities: [], callbacks: [] });
    await assert.rejects(restarted.conversations.sendToConversation(reference.id, message("stale")),
      isConnectorError(404, "ConversationNotFound"));
    await http(botResource + query, "PATCH", 200, { properties: { endpoint: callbackOrigin + "/api/messages" } });
    await http(controls + "/manifest", "PUT", 204, manifest);
    afterInstallation = async () => {
      await http(channel + query, "PATCH", 200, channelProperties(false));
      await http(channel + query, "PATCH", 200, channelProperties(true));
    };
    let delivered = callbackPaths.length;
    await install(alice, "install");
    assert.equal(callbackPaths.length, delivered + 1);
    assert.deepEqual((await observations()).callbacks.map(event => [event.status, event.outcome]),
      [[200, "delivered"], [0, "cancelled"]]);

    afterInstallation = () => http(controls + "/state", "DELETE", 204);
    delivered = callbackPaths.length;
    await install(bob, "install");
    assert.equal(callbackPaths.length, delivered + 1);
    assert.deepEqual(await observations(), { attempts: [], acceptedActivities: [], callbacks: [] });

    await http(controls + "/manifest", "PUT", 204, manifest);
    afterInstallation = () => http(botResource + query, "DELETE", 200);
    delivered = callbackPaths.length;
    await install(alice, "install");
    assert.equal(callbackPaths.length, delivered + 1);
    await http(botResource + query, "GET", 404);
    await http(channel + query, "GET", 404);
  } finally {
    receiver.closeAllConnections();
    receiver.close();
    await fetch(origin + secondBot + query, { method: "DELETE" });
    await fetch(origin + botResource + query, { method: "DELETE" });
    await fetch(origin + resourceGroup + "?api-version=2021-04-01", { method: "DELETE" });
  }
}, 60_000);
