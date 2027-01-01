package io.floci.az.services.servicebus;

import io.floci.core.xml.XmlParser;


import java.time.Duration;
import java.time.format.DateTimeParseException;

/**
 * Parses and validates settings shared by Service Bus queue and topic descriptions.
 * The {@code parse*} methods take an XML description body; the {@code *Of} methods take
 * already-extracted values and hold the validation rules, so non-XML callers (the JSON
 * topology loader) apply exactly the same constraints as the management API.
 */
final class ServiceBusEntityXml {

    static final long DEFAULT_DUPLICATE_DETECTION_HISTORY_SECONDS = Duration.ofMinutes(10).toSeconds();
    static final long DEFAULT_MESSAGE_TTL_MILLIS = Duration.ofDays(14).toMillis();
    private static final Duration DEFAULT_DUPLICATE_DETECTION_HISTORY =
            Duration.ofSeconds(DEFAULT_DUPLICATE_DETECTION_HISTORY_SECONDS);
    private static final long MIN_DUPLICATE_DETECTION_HISTORY_SECONDS = Duration.ofSeconds(20).toSeconds();
    private static final long MAX_DUPLICATE_DETECTION_HISTORY_SECONDS = Duration.ofDays(7).toSeconds();
    private static final int MAX_DELIVERY_COUNT_LIMIT = 2000;
    private static final long MAX_LOCK_DURATION_SECONDS = Duration.ofMinutes(5).toSeconds();
    /** Longest queue or topic name, from {@code resource-name-rules.md}. */
    private static final int MAX_ENTITY_NAME_LENGTH = 260;
    /** Longest subscription or rule name, from {@code resource-name-rules.md}. */
    private static final int MAX_SUBSCRIPTION_OR_RULE_NAME_LENGTH = 50;

    private ServiceBusEntityXml() {}

    static void checkEntityName(String name) {
        checkNameLength(name, MAX_ENTITY_NAME_LENGTH);
    }

    static void checkSubscriptionOrRuleName(String name) {
        checkNameLength(name, MAX_SUBSCRIPTION_OR_RULE_NAME_LENGTH);
    }

    private static void checkNameLength(String name, int maxLength) {
        if (name.length() > maxLength) {
            throw new IllegalArgumentException(
                    "The name is " + name.length() + " characters long; the limit is " + maxLength);
        }
    }

    static DuplicateDetectionSettings duplicateDetection(String xml) {
        boolean enabled = Boolean.parseBoolean(
                XmlParser.extractFirst(xml, "RequiresDuplicateDetection", "false").trim());
        String rawHistory = XmlParser.extractFirst(
                xml, "DuplicateDetectionHistoryTimeWindow",
                DEFAULT_DUPLICATE_DETECTION_HISTORY.toString());
        return duplicateDetectionOf(enabled, rawHistory);
    }

    /** @param isoHistory ISO-8601 duration; {@code null} falls back to the PT10M default */
    static DuplicateDetectionSettings duplicateDetectionOf(boolean enabled, String isoHistory) {
        String rawHistory = isoHistory == null
                ? DEFAULT_DUPLICATE_DETECTION_HISTORY.toString()
                : isoHistory.trim();
        long historySeconds;
        try {
            Duration history = Duration.parse(rawHistory);
            if (history.isNegative() || history.isZero() || history.getNano() != 0) {
                throw new IllegalArgumentException(
                        "DuplicateDetectionHistoryTimeWindow must be a whole positive number of seconds");
            }
            historySeconds = history.getSeconds();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(
                    "DuplicateDetectionHistoryTimeWindow must be an ISO-8601 duration", e);
        }
        if (historySeconds < MIN_DUPLICATE_DETECTION_HISTORY_SECONDS
                || historySeconds > MAX_DUPLICATE_DETECTION_HISTORY_SECONDS) {
            throw new IllegalArgumentException(
                    "DuplicateDetectionHistoryTimeWindow must be between PT20S and P7D");
        }
        return new DuplicateDetectionSettings(enabled, historySeconds);
    }

    record DuplicateDetectionSettings(boolean enabled, long historySeconds) {}

    static MessageLifetimeSettings parseMessageLifetime(String xml) {
        String value = XmlParser.extractFirst(xml, "DefaultMessageTimeToLive", "P14D");
        boolean deadLetterOnExpiration = Boolean.parseBoolean(
                XmlParser.extractFirst(xml, "DeadLetteringOnMessageExpiration", "false").trim());
        return messageLifetimeOf(value, deadLetterOnExpiration);
    }

    /** @param isoTtl ISO-8601 duration; {@code null} falls back to the P14D default */
    static MessageLifetimeSettings messageLifetimeOf(String isoTtl, boolean deadLetterOnExpiration) {
        String value = isoTtl == null ? "P14D" : isoTtl.trim();
        final long ttlMillis;
        try {
            ttlMillis = Duration.parse(value).toMillis();
        } catch (DateTimeParseException | ArithmeticException e) {
            throw new IllegalArgumentException(
                    "DefaultMessageTimeToLive must be a valid ISO 8601 duration", e);
        }
        if (ttlMillis <= 0) {
            throw new IllegalArgumentException("DefaultMessageTimeToLive must be positive");
        }
        return new MessageLifetimeSettings(ttlMillis, deadLetterOnExpiration);
    }

    record MessageLifetimeSettings(long ttlMillis, boolean deadLetterOnExpiration) {}

    /**
     * Parses the per-entity delivery settings from a queue or subscription description.
     * Null components mean the element was absent from the payload; the handler falls
     * back to the configured emulator-wide defaults in that case.
     */
    static DeliverySettings parseDelivery(String xml) {
        Integer maxDeliveryCount = null;
        String rawCount = XmlParser.extractFirst(xml, "MaxDeliveryCount", null);
        if (rawCount != null) {
            try {
                maxDeliveryCount = Integer.valueOf(rawCount.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("MaxDeliveryCount must be an integer", e);
            }
        }
        return deliveryOf(maxDeliveryCount, XmlParser.extractFirst(xml, "LockDuration", null));
    }

    /** Null components fall back to the configured emulator-wide defaults in the handler. */
    static DeliverySettings deliveryOf(Integer maxDeliveryCount, String isoLockDuration) {
        if (maxDeliveryCount != null
                && (maxDeliveryCount < 1 || maxDeliveryCount > MAX_DELIVERY_COUNT_LIMIT)) {
            throw new IllegalArgumentException(
                    "MaxDeliveryCount must be between 1 and " + MAX_DELIVERY_COUNT_LIMIT);
        }
        Long lockDurationSeconds = null;
        if (isoLockDuration != null) {
            final Duration lock;
            try {
                lock = Duration.parse(isoLockDuration.trim());
            } catch (DateTimeParseException e) {
                throw new IllegalArgumentException("LockDuration must be an ISO-8601 duration", e);
            }
            if (lock.isNegative() || lock.isZero() || lock.getNano() != 0
                    || lock.getSeconds() > MAX_LOCK_DURATION_SECONDS) {
                throw new IllegalArgumentException("LockDuration must be between PT1S and PT5M");
            }
            lockDurationSeconds = lock.getSeconds();
        }
        return new DeliverySettings(maxDeliveryCount, lockDurationSeconds);
    }

    record DeliverySettings(Integer maxDeliveryCount, Long lockDurationSeconds) {}

    /**
     * Parses the settings Azure fixes at creation (RequiresSession, RequiresDuplicateDetection).
     * A null component means the element was absent from the payload, which an update may do
     * without changing the stored value.
     */
    static FixedSettings parseFixedSettings(String xml) {
        return new FixedSettings(
                optionalBoolean(xml, "RequiresSession"),
                optionalBoolean(xml, "RequiresDuplicateDetection"));
    }

    private static Boolean optionalBoolean(String xml, String element) {
        String raw = XmlParser.extractFirst(xml, element, null);
        return raw == null ? null : Boolean.valueOf(raw.trim());
    }

    record FixedSettings(Boolean requiresSession, Boolean requiresDuplicateDetection) {

        boolean changesRequiresSession(boolean stored) {
            return requiresSession != null && requiresSession != stored;
        }

        boolean changesRequiresDuplicateDetection(boolean stored) {
            return requiresDuplicateDetection != null && requiresDuplicateDetection != stored;
        }
    }

    /**
     * Parses the descriptive settings Azure stores and echoes back but the broker does not act on:
     * MaxSizeInMegabytes, AutoDeleteOnIdle, EnableBatchedOperations, UserMetadata and (topics only)
     * SupportOrdering. Absent elements take the Azure defaults.
     */
    static EntityMetadata parseMetadata(String xml) {
        long maxSize = EntityMetadata.DEFAULT_MAX_SIZE_IN_MEGABYTES;
        String rawSize = XmlParser.extractFirst(xml, "MaxSizeInMegabytes", null);
        if (rawSize != null) {
            try {
                maxSize = Long.parseLong(rawSize.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("MaxSizeInMegabytes must be an integer", e);
            }
            if (maxSize <= 0) {
                throw new IllegalArgumentException("MaxSizeInMegabytes must be positive");
            }
        }
        String autoDelete = XmlParser.extractFirst(xml, "AutoDeleteOnIdle", null);
        if (autoDelete != null) {
            autoDelete = autoDelete.trim();
            try {
                if (Duration.parse(autoDelete).compareTo(Duration.ofMinutes(5)) < 0) {
                    throw new IllegalArgumentException("AutoDeleteOnIdle must be at least PT5M");
                }
            } catch (DateTimeParseException e) {
                throw new IllegalArgumentException("AutoDeleteOnIdle must be an ISO-8601 duration", e);
            }
        }
        boolean batched = Boolean.parseBoolean(
                XmlParser.extractFirst(xml, "EnableBatchedOperations", "true").trim());
        String userMetadata = XmlParser.extractFirst(xml, "UserMetadata", null);
        boolean supportOrdering = Boolean.parseBoolean(
                XmlParser.extractFirst(xml, "SupportOrdering", "false").trim());
        return new EntityMetadata(maxSize, autoDelete, batched, userMetadata, supportOrdering);
    }

    record EntityMetadata(long maxSizeInMegabytes, String autoDeleteOnIdle,
                          boolean enableBatchedOperations, String userMetadata,
                          boolean supportOrdering) {
        static final long DEFAULT_MAX_SIZE_IN_MEGABYTES = 1024;
        /** TimeSpan.MaxValue, the Azure default for AutoDeleteOnIdle. */
        static final String DEFAULT_AUTO_DELETE_ON_IDLE = "P10675199DT2H48M5.4775807S";
        static final EntityMetadata DEFAULTS =
                new EntityMetadata(DEFAULT_MAX_SIZE_IN_MEGABYTES, null, true, null, false);
    }
}
