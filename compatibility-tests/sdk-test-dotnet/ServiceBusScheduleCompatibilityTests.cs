using Azure.Messaging.ServiceBus;
using Azure.Messaging.ServiceBus.Administration;

namespace FlociAz.Compatibility;

[NotInParallel]
public sealed class ServiceBusScheduleCompatibilityTests
{
    private static readonly string[] Subscriptions = ["first", "second"];

    [Test]
    [Arguments(false)]
    [Arguments(true)]
    [Timeout(60_000)]
    public async Task ScheduledMessageIsReceivedOnlyAfterItsScheduledTime(bool topic, CancellationToken cancellationToken)
    {
        await using var entity = await Entity.CreateAsync(topic, cancellationToken);
        await using ServiceBusSender sender = entity.Client.CreateSender(entity.Name);
        DateTimeOffset scheduledTime = DateTimeOffset.UtcNow.AddSeconds(4);

        long sequenceNumber = await sender.ScheduleMessageAsync(
            new ServiceBusMessage("scheduled") { MessageId = "scheduled" }, scheduledTime, cancellationToken);
        IReadOnlyList<long> batch = await sender.ScheduleMessagesAsync(
            [new ServiceBusMessage("batch-0"), new ServiceBusMessage("batch-1")], scheduledTime, cancellationToken);

        await Assert.That(batch.Count).IsEqualTo(2);
        await Assert.That(batch.Append(sequenceNumber).Distinct().Count()).IsEqualTo(3);
        List<ServiceBusReceiver> receivers = entity.Receivers().ToList();
        foreach (ServiceBusReceiver receiver in receivers)
        {
            // A queue peeks its scheduled messages; a topic holds them, so a subscription shows none.
            IReadOnlyList<ServiceBusReceivedMessage> peeked = await receiver.PeekMessagesAsync(10, cancellationToken: cancellationToken);
            if (topic)
            {
                await Assert.That(peeked.Count).IsEqualTo(0);
            }
            else
            {
                await Assert.That(peeked.Select(message => message.State).Distinct()).IsEquivalentTo([ServiceBusMessageState.Scheduled]);
                await Assert.That(peeked.Select(message => message.SequenceNumber).Order())
                    .IsEquivalentTo(batch.Append(sequenceNumber).Order());
            }
            await Assert.That(await receiver.ReceiveMessageAsync(TimeSpan.FromSeconds(1), cancellationToken)).IsNull();
        }
        foreach (ServiceBusReceiver receiver in receivers)
        {
            await using (receiver)
            {
                var received = new List<ServiceBusReceivedMessage>();
                while (received.Count < 3)
                {
                    ServiceBusReceivedMessage? message =
                        await receiver.ReceiveMessageAsync(TimeSpan.FromSeconds(10), cancellationToken);
                    await Assert.That(message).IsNotNull();
                    await Assert.That(DateTimeOffset.UtcNow >= scheduledTime.AddMilliseconds(-500)).IsTrue();
                    received.Add(message!);
                    await receiver.CompleteMessageAsync(message!, cancellationToken);
                }
                ServiceBusReceivedMessage first = received.Single(message => message.MessageId == "scheduled");
                await Assert.That(first.Body.ToString()).IsEqualTo("scheduled");
            }
        }
    }

    [Test]
    [Arguments(false)]
    [Arguments(true)]
    [Timeout(60_000)]
    public async Task CancelledScheduledMessageIsNeverReceived(bool topic, CancellationToken cancellationToken)
    {
        await using var entity = await Entity.CreateAsync(topic, cancellationToken);
        await using ServiceBusSender sender = entity.Client.CreateSender(entity.Name);
        DateTimeOffset scheduledTime = DateTimeOffset.UtcNow.AddSeconds(2);

        long cancelled = await sender.ScheduleMessageAsync(
            new ServiceBusMessage("cancelled") { MessageId = "cancelled" }, scheduledTime, cancellationToken);
        long kept = await sender.ScheduleMessageAsync(
            new ServiceBusMessage("kept") { MessageId = "kept" }, scheduledTime, cancellationToken);
        await sender.CancelScheduledMessageAsync(cancelled, cancellationToken);
        // As in Azure: a number no longer scheduled fails the whole request, and the scheduled one beside it stays scheduled.
        ServiceBusException notFound = await Assert.ThrowsAsync<ServiceBusException>(
            () => sender.CancelScheduledMessagesAsync([kept, cancelled], cancellationToken));
        await Assert.That(notFound.Reason).IsEqualTo(ServiceBusFailureReason.MessageNotFound);

        foreach (ServiceBusReceiver receiver in entity.Receivers())
        {
            await using (receiver)
            {
                ServiceBusReceivedMessage? message =
                    await receiver.ReceiveMessageAsync(TimeSpan.FromSeconds(10), cancellationToken);
                await Assert.That(message).IsNotNull();
                await Assert.That(message!.MessageId).IsEqualTo("kept");
                await receiver.CompleteMessageAsync(message, cancellationToken);
                await Assert.That(await receiver.ReceiveMessageAsync(TimeSpan.FromSeconds(3), cancellationToken)).IsNull();
            }
        }
    }

    private sealed class Entity : IAsyncDisposable
    {
        private readonly ServiceBusAdministrationClient _admin;
        private readonly bool _topic;

        private Entity(ServiceBusAdministrationClient admin, ServiceBusClient client, string name, bool topic)
        {
            _admin = admin;
            Client = client;
            Name = name;
            _topic = topic;
        }

        public ServiceBusClient Client { get; }

        public string Name { get; }

        public static async Task<Entity> CreateAsync(bool topic, CancellationToken cancellationToken)
        {
            var admin = new ServiceBusAdministrationClient(ConnectionString(administration: true));
            string name = $"schedule-{Guid.NewGuid():N}";
            if (topic)
            {
                await admin.CreateTopicAsync(name, cancellationToken);
                foreach (string subscription in Subscriptions)
                {
                    await admin.CreateSubscriptionAsync(name, subscription, cancellationToken);
                }
            }
            else
            {
                await admin.CreateQueueAsync(name, cancellationToken);
            }
            return new Entity(admin, new ServiceBusClient(ConnectionString()), name, topic);
        }

        public IEnumerable<ServiceBusReceiver> Receivers() => _topic
            ? Subscriptions.Select(subscription => Client.CreateReceiver(Name, subscription))
            : [Client.CreateReceiver(Name)];

        public async ValueTask DisposeAsync()
        {
            await Client.DisposeAsync();
            if (_topic)
            {
                await _admin.DeleteTopicAsync(Name);
            }
            else
            {
                await _admin.DeleteQueueAsync(Name);
            }
        }
    }

    private static string ConnectionString(bool administration = false)
    {
        string authority = administration
            ? new Uri(Environment.GetEnvironmentVariable("FLOCI_AZ_ENDPOINT") ?? "http://localhost:4577").Authority
            : $"{Environment.GetEnvironmentVariable("SERVICEBUS_HOST") ?? "localhost"}:{Environment.GetEnvironmentVariable("SERVICEBUS_AMQP_PORT") ?? "5673"}";
        return $"Endpoint=sb://{authority};SharedAccessKeyName=RootManageSharedAccessKey;SharedAccessKey=devkey;UseDevelopmentEmulator=true;";
    }
}
