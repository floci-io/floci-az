# Azure Bot Service and Teams personal conversations

Floci-AZ emulates single-tenant Bot Service registration, the Microsoft Teams channel, personal app
installations, and Connector create/send operations. Recipient object IDs come from the same Entra
directory as Microsoft Graph. Messages are captured locally for tests.

## Run the TypeScript example

The [compatibility scenario](https://github.com/floci-io/floci-az/tree/main/compatibility-tests/sdk-test-bot)
provisions a bot, resolves a synthetic group via Graph, verifies incoming activities with the Bot
Framework SDK, and sends notifications with its `ConnectorClient`. It exercises expired tokens,
client restarts, throttling, and installation and channel changes. Use Java 25, Node.js 24 or later,
OpenSSL, and jq.

```bash
./mvnw package -DskipTests
npm ci --prefix compatibility-tests/sdk-test-bot
npm run typecheck --prefix compatibility-tests/sdk-test-bot
bash compatibility-tests/sdk-test-bot/run.sh
```

The runner starts an isolated emulator and HTTPS receiver with a temporary certificate and
directory. It passes the local certificate to Node via `NODE_EXTRA_CA_CERTS` and imports it into a
Java truststore for outbound callbacks. For custom certificates, trust the emulator's CA on the client
and the receiver's CA in the emulator JVM. The test port defaults are 4577 for the emulator and 8443
for the receiver. CI runs the built test with only a loopback network interface. Override the ports with `FLOCI_AZ_PORT` and `BOT_CALLBACK_PORT`.

## Provision a bot and enable Teams

Set `FLOCI_AZ_SERVICES_BOT_SERVICE_ENABLED=true` before starting the emulator.
Start with a single-tenant application in [the Entra directory](entra.md#startup-directory-seed-file).
The sample uses the application in `compatibility-tests/sdk-test-bot/directory.json`. Use a bot
resource group that belongs to the application's tenant.

```bash
sub=00000000-0000-0000-0000-000000000001
tenant=00000000-0000-0000-0000-000000000002
app=a1000000-0000-4000-8000-000000000001
group=https://127.0.0.1:4577/subscriptions/$sub/resourceGroups/bot-demo
bot="$group/providers/Microsoft.BotService/botServices/notifications"

curl --cacert local-ca.pem -fsS -X PUT "$group?api-version=2021-04-01" \
  -H 'Content-Type: application/json' -d '{"location":"eastus"}'
curl --cacert local-ca.pem -fsS -X PUT "$bot?api-version=2022-09-15" \
  -H 'Content-Type: application/json' -d "{
    \"kind\":\"azurebot\",\"location\":\"global\",\"sku\":{\"name\":\"F0\"},
    \"properties\":{\"displayName\":\"Local notifications\",
      \"msaAppId\":\"$app\",\"msaAppType\":\"SingleTenant\",\"msaAppTenantId\":\"$tenant\",
      \"endpoint\":\"https://127.0.0.1:8443/api/messages\"}
  }"
curl --cacert local-ca.pem -fsS -X PUT "$bot/channels/MsTeamsChannel?api-version=2022-09-15" \
  -H 'Content-Type: application/json' -d '{
    "properties":{"channelName":"MsTeamsChannel","properties":{"isEnabled":true}}
  }'
```

Both resources support `GET`, `PUT`, `PATCH`, and `DELETE`. Update the bot's
`properties.endpoint` with `PATCH` to route subsequent callbacks to a different endpoint.
Setting the channel's nested `properties.properties.isEnabled` to false or deleting it stops
Connector sends and cancels callbacks that have yet to start. Deleting the bot or resetting its test
state also cancels callbacks awaiting delivery.

## Authentication and URLs

| Setting | Purpose |
| --- | --- |
| `FLOCI_AZ_SERVICES_BOT_SERVICE_ENABLED` | Enable Bot Service and Connector routes. Defaults to false. |
| `FLOCI_AZ_SERVICES_BOT_SERVICE_SERVICE_URL` | Reachable Connector origin advertised with a trailing slash. Defaults to the emulator's effective base URL, using HTTPS when enabled. |
| `FLOCI_AZ_SERVICES_BOT_SERVICE_TEST_API_ENABLED` | Enable the emulator-only test controls. Defaults to false. |
| `FLOCI_AZ_SERVICES_BOT_SERVICE_CALLBACK_ENDPOINTS` | Comma-separated full HTTPS URLs explicitly allowed to receive activities. Use literal loopback addresses `127.0.0.1` or `[::1]` and run the receiver in the emulator's network namespace. The list defaults to empty. |
| `FLOCI_AZ_SERVICES_ENTRA_TOKEN_LIFETIME_SECONDS` | Entra token lifetime. Set a short lifetime in isolated tests to exercise renewal. |

Bot-to-Connector calls use Entra client credentials for
`https://api.botframework.com/.default`. Floci-AZ validates client secrets for that audience even
with permissive Entra settings. Use the local issuer `{origin}/{tenantId}` as the MSAL authority
and put the origin's host and port in `knownAuthorities` to bypass public instance discovery.
Pass the access token to the Bot Framework `ConnectorClient` through `signRequest`, restricting it
to the local origin. The example removes the SDK transport retry policy to observe the first failure before retrying.

For Connector-to-bot authentication, set the SDK's `ChannelValidation.OpenIdMetadataEndpoint`
to `{origin}/v3/.well-known/openid-configuration`. Its JWKS at `{origin}/v3/keys` uses a separate
key from Entra. The callback token uses issuer `https://api.botframework.com`, the Entra app ID
as audience, and a `serviceurl` claim matching the activity's `serviceUrl`. Keep auth enabled and
use `authenticateChannelTokenWithServiceUrl`; the example supplies the local metadata endpoint
and a credential provider that requires the bot's app ID. Callback delivery does not follow redirects.

`POST /v3/conversations` takes a tenant ID and a single member identified by an Entra object ID
(`members[0].id` or `members[0].aadObjectId`). The app must have a personal installation for the
user. Save the returned conversation ID and `serviceUrl` or the same fields from a verified activity.
`POST /v3/conversations/{conversationId}/activities` accepts a message and returns its activity ID.
An installation and a create request for the same user and bot share a conversation. The reference
survives a client restart and can be reused after reinstalling or unblocking.

## Installation and test controls

The test API is scoped to `/_floci/bot-service/{subscription}/{resourceGroup}/{botName}`.
Enable it only on a local test emulator. Give concurrent runs separate bot registrations or separate
emulator instances. These controls use the bot's tenant and share Entra user identities with Graph.

| Method and path | Input or result |
| --- | --- |
| `PUT /manifest` | E.g. `{"id":"d0000000-0000-4000-8000-000000000001","bots":[{"botId":"a1000000-0000-4000-8000-000000000001","scopes":["personal"]}]}`. Use a Teams app ID distinct from the Entra app ID. |
| `POST /users/{entraObjectId}/installation` | E.g. `{"action":"install"}`. Actions are `install`, `uninstall`, `block`, and `unblock`. Set `notify: false` to seed an installation without a callback. |
| `PUT /users/{entraObjectId}/failures` | E.g. `{"steps":[{"status":429,"retryAfter":1},{"status":502},{"status":504}]}`. Steps are consumed in order by otherwise valid sends to the recipient. Omit `retryAfter` for a 429 without that header. |
| `GET /observations` | `attempts`, `acceptedActivities`, and `callbacks`, with a per-bot sequence, recipient, conversation, activity ID, scrubbed payload, and outcome. Authentication failures are returned before bot-scoped capture. |
| `DELETE /state` | Clear this bot's manifest, installations, conversation references, fault scripts, and observations. ARM resources remain provisioned. |

Installing with notifications emits `installationUpdate` with `action: add` and a
`conversationUpdate`. Uninstalling emits `installationUpdate` with `action: remove`. The
`authentication` field on an installation change takes `valid` (default), `missing`,
`invalid_signature`, `wrong_audience`, `expired`, or `wrong_service_url`. Inspect the outcome
in `callbacks`. A zero HTTP status indicates that delivery did not reach an HTTP response.

A missing personal install prevents create with `403 ForbiddenOperationException`. A send to an
existing conversation after block or uninstall returns `403 ForbiddenOperationException` with
`error.subCode: MessageWritesBlocked`. Invalid and expired outbound tokens return `401`.
Provisioned ARM resources follow the `bot-service` storage mode. Test state lives in the emulator
process and is cleared by an emulator restart. Graph installed-app operations and Teams clients,
group chats, and channel posts are outside this implementation.
