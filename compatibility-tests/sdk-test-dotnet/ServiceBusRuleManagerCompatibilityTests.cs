using Azure.Messaging.ServiceBus;
using Azure.Messaging.ServiceBus.Administration;

namespace FlociAz.Compatibility;

[NotInParallel]
public sealed class ServiceBusRuleManagerCompatibilityTests
{
    private const string Subscription = "filtered";

    [Test]
    [Timeout(60_000)]
    public async Task RuleManagerListsAddsAndRemovesTheRulesThatRouteMessages(CancellationToken cancellationToken)
    {
        var admin = new ServiceBusAdministrationClient(ConnectionString(administration: true));
        string topic = $"rules-{Guid.NewGuid():N}";
        await admin.CreateTopicAsync(topic, cancellationToken);
        await admin.CreateSubscriptionAsync(topic, Subscription, cancellationToken);
        await using var client = new ServiceBusClient(ConnectionString());
        try
        {
            await using ServiceBusRuleManager rules = client.CreateRuleManager(topic, Subscription);

            List<RuleProperties> initial = await ListAsync(rules, cancellationToken);
            await Assert.That(initial.Count).IsEqualTo(1);
            await Assert.That(initial[0].Name).IsEqualTo(RuleProperties.DefaultRuleName);
            await Assert.That(initial[0].Filter is TrueRuleFilter).IsTrue();

            var correlation = new CorrelationRuleFilter { Subject = "created" };
            correlation.ApplicationProperties["region"] = "eu";
            correlation.ApplicationProperties["priority"] = 5;
            await rules.CreateRuleAsync(new CreateRuleOptions("by-correlation", correlation), cancellationToken);
            await rules.CreateRuleAsync(
                new CreateRuleOptions("by-sql", new SqlRuleFilter("amount > 10")) { Action = new SqlRuleAction("SET flagged = TRUE") },
                cancellationToken);
            await rules.DeleteRuleAsync(RuleProperties.DefaultRuleName, cancellationToken);

            List<RuleProperties> listed = await ListAsync(rules, cancellationToken);
            await Assert.That(listed.Select(rule => rule.Name)).IsEquivalentTo(["by-correlation", "by-sql"]);
            CorrelationRuleFilter readCorrelation = (CorrelationRuleFilter)listed.Single(rule => rule.Name == "by-correlation").Filter;
            await Assert.That(readCorrelation.Subject).IsEqualTo("created");
            await Assert.That(readCorrelation.ApplicationProperties["region"]).IsEqualTo("eu");
            await Assert.That(readCorrelation.ApplicationProperties["priority"]).IsEqualTo(5);
            RuleProperties sql = listed.Single(rule => rule.Name == "by-sql");
            await Assert.That(((SqlRuleFilter)sql.Filter).SqlExpression).IsEqualTo("amount > 10");
            await Assert.That(((SqlRuleAction)sql.Action).SqlExpression).IsEqualTo("SET flagged = TRUE");

            var managed = new List<string>();
            await foreach (RuleProperties rule in admin.GetRulesAsync(topic, Subscription, cancellationToken))
            {
                managed.Add(rule.Name);
            }
            await Assert.That(managed).IsEquivalentTo(["by-correlation", "by-sql"]);

            ServiceBusException? conflict = await Assert.ThrowsAsync<ServiceBusException>(
                () => rules.CreateRuleAsync("by-sql", new SqlRuleFilter("1=1"), cancellationToken));
            await Assert.That(conflict!.Reason).IsEqualTo(ServiceBusFailureReason.MessagingEntityAlreadyExists);
            ServiceBusException? notFound = await Assert.ThrowsAsync<ServiceBusException>(
                () => rules.DeleteRuleAsync("missing", cancellationToken));
            await Assert.That(notFound!.Reason).IsEqualTo(ServiceBusFailureReason.MessagingEntityNotFound);

            await using ServiceBusSender sender = client.CreateSender(topic);
            var correlated = new ServiceBusMessage("correlated") { Subject = "created" };
            correlated.ApplicationProperties["region"] = "eu";
            correlated.ApplicationProperties["priority"] = 5;
            var expensive = new ServiceBusMessage("expensive");
            expensive.ApplicationProperties["amount"] = 20;
            var neither = new ServiceBusMessage("neither") { Subject = "created" };
            neither.ApplicationProperties["amount"] = 1;
            await sender.SendMessagesAsync([correlated, expensive, neither], cancellationToken);

            await using ServiceBusReceiver receiver = client.CreateReceiver(topic, Subscription);
            var bodies = new List<string>();
            while (bodies.Count < 2)
            {
                ServiceBusReceivedMessage? message = await receiver.ReceiveMessageAsync(TimeSpan.FromSeconds(10), cancellationToken);
                await Assert.That(message).IsNotNull();
                bodies.Add(message!.Body.ToString());
                await receiver.CompleteMessageAsync(message, cancellationToken);
            }
            await Assert.That(bodies).IsEquivalentTo(["correlated", "expensive"]);
            await Assert.That(await receiver.ReceiveMessageAsync(TimeSpan.FromSeconds(2), cancellationToken)).IsNull();
        }
        finally
        {
            await admin.DeleteTopicAsync(topic, CancellationToken.None);
        }
    }

    private static async Task<List<RuleProperties>> ListAsync(ServiceBusRuleManager rules, CancellationToken cancellationToken)
    {
        var listed = new List<RuleProperties>();
        await foreach (RuleProperties rule in rules.GetRulesAsync(cancellationToken))
        {
            listed.Add(rule);
        }
        return listed;
    }

    private static string ConnectionString(bool administration = false)
    {
        string authority = administration
            ? new Uri(Environment.GetEnvironmentVariable("FLOCI_AZ_ENDPOINT") ?? "http://localhost:4577").Authority
            : $"{Environment.GetEnvironmentVariable("SERVICEBUS_HOST") ?? "localhost"}:{Environment.GetEnvironmentVariable("SERVICEBUS_AMQP_PORT") ?? "5673"}";
        return $"Endpoint=sb://{authority};SharedAccessKeyName=RootManageSharedAccessKey;SharedAccessKey=devkey;UseDevelopmentEmulator=true;";
    }
}
