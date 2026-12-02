using Azure.Messaging.ServiceBus;
using Azure.Messaging.ServiceBus.Administration;

namespace FlociAz.Compatibility;

public sealed class ServiceBusSessionDeliveryCompatibilityTests
{
    // Sessions are independent in Service Bus: a receiver that holds one session's message and asks
    // for no more must not delay another session, even when its own next message is queued first.
    [Test]
    [Timeout(60_000)]
    public async Task ABusySessionDoesNotHoldBackTheSessionsQueuedBehindIt(CancellationToken cancellationToken)
    {
        string endpoint = Environment.GetEnvironmentVariable("FLOCI_AZ_ENDPOINT") ?? "http://localhost:4577";
        string host = Environment.GetEnvironmentVariable("SERVICEBUS_HOST") ?? "localhost";
        string port = Environment.GetEnvironmentVariable("SERVICEBUS_AMQP_PORT") ?? "5673";
        const string credentials = "SharedAccessKeyName=RootManageSharedAccessKey;SharedAccessKey=devkey;UseDevelopmentEmulator=true;";
        var admin = new ServiceBusAdministrationClient($"Endpoint=sb://{new Uri(endpoint).Authority};{credentials}");
        await using var client = new ServiceBusClient($"Endpoint=sb://{host}:{port};{credentials}",
            new ServiceBusClientOptions { RetryOptions = { MaxRetries = 0, TryTimeout = TimeSpan.FromSeconds(10) } });
        string queue = $"dotnet-session-delivery-{Guid.NewGuid():N}";
        await admin.CreateQueueAsync(new CreateQueueOptions(queue) { RequiresSession = true }, cancellationToken);
        try
        {
            await using ServiceBusSender sender = client.CreateSender(queue);
            await sender.SendMessageAsync(new ServiceBusMessage("busy-0") { SessionId = "busy" }, cancellationToken);
            await sender.SendMessageAsync(new ServiceBusMessage("busy-1") { SessionId = "busy" }, cancellationToken);
            await sender.SendMessageAsync(new ServiceBusMessage("behind-0") { SessionId = "behind" }, cancellationToken);

            await using ServiceBusSessionReceiver busy =
                await client.AcceptSessionAsync(queue, "busy", cancellationToken: cancellationToken);
            ServiceBusReceivedMessage held = (await busy.ReceiveMessageAsync(TimeSpan.FromSeconds(5), cancellationToken))!;
            await Assert.That(held.Body.ToString()).IsEqualTo("busy-0");

            // "busy-1" is now first in the queue, and its receiver has no credit while it works on "busy-0".
            await using ServiceBusSessionReceiver behind =
                await client.AcceptSessionAsync(queue, "behind", cancellationToken: cancellationToken);
            ServiceBusReceivedMessage? delivered = await behind.ReceiveMessageAsync(TimeSpan.FromSeconds(5), cancellationToken);
            await Assert.That(delivered?.Body.ToString()).IsEqualTo("behind-0");
            await behind.CompleteMessageAsync(delivered!, cancellationToken);

            // The busy session still gets its own messages in order.
            await busy.CompleteMessageAsync(held, cancellationToken);
            ServiceBusReceivedMessage next = (await busy.ReceiveMessageAsync(TimeSpan.FromSeconds(5), cancellationToken))!;
            await Assert.That(next.Body.ToString()).IsEqualTo("busy-1");
            await busy.CompleteMessageAsync(next, cancellationToken);
        }
        finally
        {
            await admin.DeleteQueueAsync(queue, CancellationToken.None);
        }
    }
}
