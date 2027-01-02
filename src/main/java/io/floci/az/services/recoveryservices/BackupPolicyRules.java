package io.floci.az.services.recoveryservices;

import io.floci.az.core.arm.ArmJson;
import io.floci.az.services.recoveryservices.RecoveryServicesModels.BackupPolicy;
import jakarta.ws.rs.core.Response;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The {@code properties} of a VM backup policy: what Azure refuses, how it answers them, and the policies every new
 * vault has. The limits were recorded from Azure unless a comment says otherwise.
 */
final class BackupPolicyRules {

    static final String MANAGEMENT_TYPE = "backupManagementType";
    static final String VM = "AzureIaasVM";
    static final String WORKLOAD = "AzureWorkload";
    /** The spec's {@code BackupManagementType} values. */
    static final Set<String> MANAGEMENT_TYPES = Set.of(VM, WORKLOAD, "MAB", "DPM", "AzureBackupServer", "AzureSql",
            "AzureStorage", "DefaultBackup");

    static final String POLICY_TYPE = "policyType";
    private static final String V1 = "V1";
    private static final String V2 = "V2";
    private static final String SNAPSHOT_CONSISTENCY = "snapshotConsistencyType";
    private static final String INSTANT_RP_DETAILS = "instantRPDetails";
    static final String INSTANT_RP_DAYS = "instantRpRetentionRangeInDays";
    private static final String TIERING = "tieringPolicy";
    static final String TIME_ZONE = "timeZone";
    static final String SCHEDULE = "schedulePolicy";
    private static final String SCHEDULE_TYPE = "schedulePolicyType";
    private static final String SIMPLE_SCHEDULE = "SimpleSchedulePolicy";
    private static final String SIMPLE_SCHEDULE_V2 = "SimpleSchedulePolicyV2";
    static final String FREQUENCY = "scheduleRunFrequency";
    static final String RUN_DAYS = "scheduleRunDays";
    static final String RUN_TIMES = "scheduleRunTimes";
    static final String RETENTION = "retentionPolicy";
    private static final String RETENTION_TYPE = "retentionPolicyType";
    private static final String LONG_TERM = "LongTermRetentionPolicy";
    private static final String RETENTION_TIMES = "retentionTimes";
    static final String RETENTION_DURATION = "retentionDuration";
    static final String COUNT = "count";
    private static final String DURATION_TYPE = "durationType";
    private static final String DAYS_OF_WEEK = "daysOfTheWeek";
    private static final String DAILY = "dailySchedule";
    private static final String WEEKLY = "weeklySchedule";
    private static final String MONTHLY = "monthlySchedule";
    private static final String YEARLY = "yearlySchedule";
    private static final String HOURLY = "hourlySchedule";

    /**
     * How long each schedule can keep a backup. All were recorded but the minimum of a year.
     */
    private static final Map<String, Limit> LIMITS = Map.of(
            DAILY, new Limit("Days", 7, 9999),
            WEEKLY, new Limit("Weeks", 1, 5163),
            MONTHLY, new Limit("Months", 1, 1188),
            YEARLY, new Limit("Years", 1, 99));
    private static final List<String> RETENTION_SCHEDULES = List.of(DAILY, WEEKLY, MONTHLY, YEARLY);

    private static final Set<Integer> HOURLY_INTERVALS = Set.of(4, 6, 8, 12);
    private static final int MAX_WINDOW_HOURS = 24;
    static final Set<String> DAYS =
            Set.of("Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday");
    private static final Set<String> WEEKS = Set.of("First", "Second", "Third", "Fourth", "Last");
    private static final Set<String> MONTHS = Set.of("January", "February", "March", "April", "May", "June", "July",
            "August", "September", "October", "November", "December");
    private static final String TIERING_MODE = "tieringMode";
    private static final String DURATION = "duration";
    private static final Map<String, Integer> DAYS_IN = Map.of("Days", 1, "Weeks", 7, "Months", 30, "Years", 365);
    private static final int MIN_DAYS_BEFORE_ARCHIVE = 90;
    private static final int MIN_DAYS_IN_ARCHIVE = 180;
    private static final Set<String> TIERING_MODES = Set.of("TierRecommended", "TierAfter", "DoNotTier");

    /** Azure's message allows no special character. That a name can start with a digit or a hyphen is not recorded. */
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9-]{3,150}");

    private static final Pattern TIME_ONLY = Pattern.compile("\\d{2}:\\d{2}:\\d{2}Z");

    private BackupPolicyRules() {
    }

    private record Limit(String unit, int min, int max) {
    }

    /**
     * {@code sent} as the service reads it. A time without a date, {@code 23:00:00Z}, gets the day of the write. A
     * V1 policy keeps its days of instant restore when a write leaves them out; a V2 policy goes back to 7.
     */
    static Map<String, Object> read(Map<String, Object> sent, Optional<BackupPolicy> stored, LocalDate today) {
        Map<String, Object> read = new LinkedHashMap<>(ArmJson.cast(dated(sent, today)));
        if (read.get(INSTANT_RP_DAYS) == null) {
            stored.map(BackupPolicy::properties)
                    .filter(properties -> V1.equals(policyType(properties)))
                    .ifPresent(properties -> copy(properties, read, INSTANT_RP_DAYS));
        }
        return read;
    }

    private static Object dated(Object value, LocalDate today) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> dated = new LinkedHashMap<>();
            map.forEach((key, part) -> dated.put((String) key, dated(part, today)));
            return dated;
        }
        if (value instanceof List<?> list) {
            List<Object> dated = new ArrayList<>();
            list.forEach(part -> dated.add(dated(part, today)));
            return dated;
        }
        return value instanceof String text && TIME_ONLY.matcher(text).matches() ? today + "T" + text : value;
    }

    // ── Refusals ─────────────────────────────────────────────────────────────

    /**
     * Why Azure refuses to write {@code sent}, the properties of a VM policy as {@link #read} gives them, as the
     * policy {@code name}. The checks are in the order Azure was seen to make them: a bad name is reported last.
     *
     * @param instantDays the days of instant restore in the request, or null. Only these have to be in range: a weekly
     *     policy can have 2 or 3, by default or from when it was a daily one, and yet Azure refuses a write of them.
     */
    static Optional<Response> invalid(String name, Map<String, Object> sent, Object instantDays) {
        boolean v2 = V2.equals(policyType(sent));
        Map<String, Object> schedule = ArmJson.cast(sent.get(SCHEDULE));
        int minInstantDays = "Weekly".equals(schedule.get(FREQUENCY)) ? 5 : 1;
        int maxInstantDays = v2 ? 30 : 5;
        if (!Set.of(V1, V2).contains(policyType(sent))
                || !WindowsTimeZones.contains(sent.get(TIME_ZONE))
                || !(v2 ? SIMPLE_SCHEDULE_V2 : SIMPLE_SCHEDULE).equals(schedule.get(SCHEDULE_TYPE))
                || !LONG_TERM.equals(ArmJson.cast(sent.get(RETENTION)).get(RETENTION_TYPE))
                || instantDays != null && !between(instantDays, minInstantDays, maxInstantDays)
                || !validTiering(sent.get(TIERING))) {
            return Optional.of(RecoveryServicesErrors.invalidRequestParameter());
        }
        Map<String, Object> retention = ArmJson.cast(sent.get(RETENTION));
        if (!validConsistency(sent.get(SNAPSHOT_CONSISTENCY), v2) || !validSchedule(schedule, retention, v2)
                || !fitsTiering(ArmJson.cast(sent.get(TIERING)), retention)) {
            return Optional.of(RecoveryServicesErrors.invalidPolicyInput());
        }
        if (instantDays(sent) >= vaultedDays(retention)) {
            return Optional.of(RecoveryServicesErrors.instantRestoreTooLong());
        }
        return invalidName(name);
    }

    static Optional<Response> invalidName(String name) {
        return NAME.matcher(name).matches() ? Optional.empty()
                : Optional.of(RecoveryServicesErrors.invalidPolicyName());
    }

    /** Why Azure refuses to replace {@code stored} with the valid {@code sent}. */
    static Optional<Response> invalidChange(Map<String, Object> stored, Map<String, Object> sent, boolean immutable) {
        if (!policyType(sent).equals(policyType(stored))) {
            return Optional.of(RecoveryServicesErrors.policyTypeChanged());
        }
        return immutable && shortens(ArmJson.cast(stored.get(RETENTION)), ArmJson.cast(sent.get(RETENTION)))
                ? Optional.of(RecoveryServicesErrors.retentionReduced()) : Optional.empty();
    }

    /** Whether the policy {@code next} keeps a recovery point for less time than {@code old}. */
    static boolean keepsLess(Map<String, Object> old, Map<String, Object> next) {
        return shortens(ArmJson.cast(old.get(RETENTION)), ArmJson.cast(next.get(RETENTION)));
    }

    /** Whether a schedule keeps less than before. One that is gone counts as shorter, which is inferred. */
    static boolean shortens(Map<String, Object> stored, Map<String, Object> sent) {
        for (String schedule : RETENTION_SCHEDULES) {
            if (stored.get(schedule) != null && count(sent, schedule) < count(stored, schedule)) {
                return true;
            }
        }
        return false;
    }

    static boolean validSchedule(Map<String, Object> schedule, Map<String, Object> retention, boolean v2) {
        Object frequency = schedule.get(FREQUENCY);
        String nested = "Hourly".equals(frequency) ? HOURLY : "Weekly".equals(frequency) ? WEEKLY : DAILY;
        Map<String, Object> run = v2 ? ArmJson.cast(schedule.get(nested)) : schedule;
        Object runTimes = run.get(RUN_TIMES);
        if ("Hourly".equals(frequency) && v2) {
            Object start = run.get("scheduleWindowStartTime");
            if (!(run.get("interval") instanceof Integer interval) || !HOURLY_INTERVALS.contains(interval)
                    || !between(run.get("scheduleWindowDuration"), interval, MAX_WINDOW_HOURS)
                    || start == null) {
                return false;
            }
            runTimes = List.of(start);
        } else if (!"Daily".equals(frequency) && !"Weekly".equals(frequency)) {
            return false;
        }
        Set<LocalTime> times = times(runTimes);
        if (!onTheHalfHour(times)) {
            return false;
        }
        if ("Weekly".equals(frequency)) {
            Set<String> days = names(run.get(RUN_DAYS), DAYS);
            if (days.isEmpty() || retention.get(DAILY) != null
                    || !days.equals(names(ArmJson.cast(retention.get(WEEKLY)).get(DAYS_OF_WEEK), DAYS))) {
                return false;
            }
        } else if (retention.get(DAILY) == null) {
            return false;
        }
        return RETENTION_SCHEDULES.stream().allMatch(name -> retention.get(name) == null
                || validRetention(name, ArmJson.cast(retention.get(name)), times));
    }

    /** Whether there are times, and all of them are on the hour or half past. */
    static boolean onTheHalfHour(Set<LocalTime> times) {
        return !times.isEmpty() && times.stream().allMatch(time -> time.equals(LocalTime.of(time.getHour(),
                time.getMinute() < 30 ? 0 : 30)));
    }

    /** Whether the retention schedule {@code name} is complete and keeps the backups taken at {@code times}. */
    private static boolean validRetention(String name, Map<String, Object> retention, Set<LocalTime> times) {
        Map<String, Object> duration = ArmJson.cast(retention.get(RETENTION_DURATION));
        Limit limit = LIMITS.get(name);
        if (!limit.unit().equals(duration.get(DURATION_TYPE)) || !between(duration.get(COUNT), limit.min(), limit.max())
                || !times.equals(times(retention.get(RETENTION_TIMES)))) {
            return false;
        }
        return switch (name) {
            case DAILY -> true;
            case WEEKLY -> !names(retention.get(DAYS_OF_WEEK), DAYS).isEmpty();
            case MONTHLY -> validDays(retention);
            default -> validDays(retention) && !names(retention.get("monthsOfYear"), MONTHS).isEmpty();
        };
    }

    /** The days a monthly or yearly schedule keeps: weekdays of some weeks, or dates of the month. */
    private static boolean validDays(Map<String, Object> retention) {
        Object format = retention.get("retentionScheduleFormatType");
        if ("Weekly".equals(format)) {
            Map<String, Object> weekly = ArmJson.cast(retention.get("retentionScheduleWeekly"));
            return !names(weekly.get(DAYS_OF_WEEK), DAYS).isEmpty()
                    && !names(weekly.get("weeksOfTheMonth"), WEEKS).isEmpty();
        }
        return "Daily".equals(format)
                && ArmJson.cast(retention.get("retentionScheduleDaily")).get("daysOfTheMonth") instanceof List<?> days
                && !days.isEmpty()
                && days.stream().allMatch(day -> Boolean.TRUE.equals(ArmJson.cast(day).get("isLast"))
                        || between(ArmJson.cast(day).get("date"), 1, 31));
    }

    private static boolean validConsistency(Object sent, boolean v2) {
        return sent == null || "".equals(sent) || v2 && "OnlyCrashConsistent".equals(sent);
    }

    private static boolean validTiering(Object sent) {
        return sent == null || sent instanceof Map<?, ?> tiers && tiers.values().stream()
                .allMatch(tier -> ArmJson.cast(tier).get(TIERING_MODE) instanceof String mode
                        && TIERING_MODES.contains(mode));
    }

    /**
     * Whether backups can move to the archive tier when a {@code TierAfter} says. Azure refused 2 months, a policy
     * without monthly or yearly retention, and 3 months with a retention of 7, and accepted 3 with 12. The limits are
     * the documented ones: after at least 3 months, with at least 6 left. What {@code TierRecommended} needs is not
     * recorded.
     */
    private static boolean fitsTiering(Map<String, Object> tiers, Map<String, Object> retention) {
        int longest = Math.max(count(retention, MONTHLY) * DAYS_IN.get("Months"),
                count(retention, YEARLY) * DAYS_IN.get("Years"));
        return tiers.values().stream().map(ArmJson::cast)
                .allMatch(tier -> {
                    if (!"TierAfter".equals(tier.get(TIERING_MODE))) {
                        return tier.get(DURATION) == null || tier.get(DURATION) instanceof Integer;
                    }
                    if (!(tier.get(DURATION) instanceof Integer duration)
                            || !(tier.get(DURATION_TYPE) instanceof String unit) || !DAYS_IN.containsKey(unit)) {
                        return false;
                    }
                    long after = (long) duration * DAYS_IN.get(unit);
                    return after >= MIN_DAYS_BEFORE_ARCHIVE && after + MIN_DAYS_IN_ARCHIVE <= longest;
                });
    }

    // ── Answers ──────────────────────────────────────────────────────────────

    /**
     * The properties to store for the valid {@code sent}. Azure keeps a tiering policy the write leaves out, but
     * not the consistency type and the name of the snapshots' resource group.
     */
    static Map<String, Object> toStore(Map<String, Object> sent, Optional<BackupPolicy> stored) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put(MANAGEMENT_TYPE, VM);
        copy(sent, properties, SNAPSHOT_CONSISTENCY);
        copy(sent, properties, POLICY_TYPE);
        properties.put(INSTANT_RP_DETAILS, ArmJson.cast(sent.get(INSTANT_RP_DETAILS)));
        Map<String, Object> schedule = new LinkedHashMap<>(ArmJson.cast(sent.get(SCHEDULE)));
        schedule.values().removeIf(value -> value == null);
        if (V1.equals(policyType(sent))) {
            schedule.putIfAbsent("scheduleWeeklyFrequency", 0);
        }
        properties.put(SCHEDULE, schedule);
        Map<String, Object> retention = new LinkedHashMap<>(ArmJson.cast(sent.get(RETENTION)));
        retention.values().removeIf(value -> value == null);
        properties.put(RETENTION, retention);
        Object tiering = sent.get(TIERING) != null ? tiers(ArmJson.cast(sent.get(TIERING)))
                : stored.map(policy -> policy.properties().get(TIERING)).orElse(null);
        if (tiering != null) {
            properties.put(TIERING, tiering);
        }
        properties.put(INSTANT_RP_DAYS, instantDays(sent));
        properties.put(TIME_ZONE, sent.get(TIME_ZONE));
        return properties;
    }

    /** The tiers of {@code sent}. One without a duration is answered with 0 and {@code Invalid}. */
    private static Map<String, Object> tiers(Map<String, Object> sent) {
        Map<String, Object> tiers = new LinkedHashMap<>();
        sent.forEach((name, value) -> {
            Map<String, Object> tier = new LinkedHashMap<>(ArmJson.cast(value));
            tier.putIfAbsent(DURATION, 0);
            tier.putIfAbsent(DURATION_TYPE, "Invalid");
            tiers.put(name, tier);
        });
        return tiers;
    }

    /** The three policies Azure puts in a new vault, by name. Their times are dated {@code day}. */
    static Map<String, Map<String, Object>> defaults(LocalDate day) {
        String early = day + "T03:30:00Z";
        String morning = day + "T08:00:00Z";
        Map<String, Object> earlyDaily = new LinkedHashMap<>();
        earlyDaily.put(SCHEDULE_TYPE, SIMPLE_SCHEDULE);
        earlyDaily.put(FREQUENCY, "Daily");
        earlyDaily.put(RUN_TIMES, List.of(early));
        earlyDaily.put("scheduleWeeklyFrequency", 0);

        Map<String, Object> full = new LinkedHashMap<>();
        full.put(POLICY_TYPE, "Full");
        full.put(SCHEDULE, earlyDaily);
        full.put(RETENTION, thirtyDays(early));
        Map<String, Object> log = new LinkedHashMap<>();
        log.put(POLICY_TYPE, "Log");
        log.put(SCHEDULE, Map.of(SCHEDULE_TYPE, "LogSchedulePolicy", "scheduleFrequencyInMins", 60));
        log.put(RETENTION, Map.of(RETENTION_TYPE, "SimpleRetentionPolicy", RETENTION_DURATION,
                Map.of(COUNT, 30, DURATION_TYPE, "Days")));
        Map<String, Object> hourlyLog = new LinkedHashMap<>();
        hourlyLog.put(MANAGEMENT_TYPE, WORKLOAD);
        hourlyLog.put("workLoadType", "SQLDataBase");
        hourlyLog.put("settings", Map.of(TIME_ZONE, "UTC", "issqlcompression", false, "isCompression", false));
        hourlyLog.put("subProtectionPolicy", List.of(full, log));

        Map<String, Object> window = new LinkedHashMap<>();
        window.put("interval", 4);
        window.put("scheduleWindowStartTime", morning);
        window.put("scheduleWindowDuration", 12);
        Map<String, Object> hourly = new LinkedHashMap<>();
        hourly.put(SCHEDULE_TYPE, SIMPLE_SCHEDULE_V2);
        hourly.put(FREQUENCY, "Hourly");
        hourly.put(HOURLY, window);

        Map<String, Map<String, Object>> policies = new LinkedHashMap<>();
        policies.put("HourlyLogBackup", hourlyLog);
        policies.put("DefaultPolicy", defaultVmPolicy(V1, earlyDaily, thirtyDays(early)));
        policies.put("EnhancedPolicy", defaultVmPolicy(V2, hourly, thirtyDays(morning)));
        return policies;
    }

    private static Map<String, Object> defaultVmPolicy(String type, Map<String, Object> schedule,
                                                       Map<String, Object> retention) {
        Map<String, Object> sent = new LinkedHashMap<>();
        sent.put(POLICY_TYPE, type);
        sent.put(SCHEDULE, schedule);
        sent.put(RETENTION, retention);
        // The enhanced one too, although a V2 policy that names no number of days gets 7.
        sent.put(INSTANT_RP_DAYS, 2);
        sent.put(TIME_ZONE, "UTC");
        return toStore(sent, Optional.empty());
    }

    private static Map<String, Object> thirtyDays(String time) {
        Map<String, Object> daily = new LinkedHashMap<>();
        daily.put(RETENTION_TIMES, List.of(time));
        daily.put(RETENTION_DURATION, Map.of(COUNT, 30, DURATION_TYPE, "Days"));
        Map<String, Object> retention = new LinkedHashMap<>();
        retention.put(RETENTION_TYPE, LONG_TERM);
        retention.put(DAILY, daily);
        return retention;
    }

    // ── Reading ──────────────────────────────────────────────────────────────

    /** {@code V1} when the write names no type. */
    private static Object policyType(Map<String, Object> properties) {
        Object type = properties.get(POLICY_TYPE);
        return type == null ? V1 : type;
    }

    private static int instantDays(Map<String, Object> properties) {
        return properties.get(INSTANT_RP_DAYS) instanceof Integer days ? days
                : V2.equals(policyType(properties)) ? 7 : 2;
    }

    /** How many days the daily schedule, or without one the weekly, keeps a backup in the vault. */
    static int vaultedDays(Map<String, Object> retention) {
        return retention.get(DAILY) != null ? count(retention, DAILY) : count(retention, WEEKLY) * 7;
    }

    private static int count(Map<String, Object> retention, String schedule) {
        return VaultProperties.at(retention, schedule, RETENTION_DURATION, COUNT) instanceof Integer count
                ? count : 0;
    }

    /** Whether {@code value} is a whole number in the range. That Azure refuses a fraction like this is inferred. */
    static boolean between(Object value, int min, int max) {
        return value instanceof Integer number && number >= min && number <= max;
    }

    /** The times of day in {@code sent}; empty when one of them is not a time. */
    static Set<LocalTime> times(Object sent) {
        Set<LocalTime> times = new HashSet<>();
        if (sent instanceof List<?> list) {
            for (Object value : list) {
                try {
                    times.add(OffsetDateTime.parse(String.valueOf(value)).toLocalTime());
                } catch (DateTimeParseException e) {
                    return Set.of();
                }
            }
        }
        return times;
    }

    /** The names in {@code sent}; empty when one of them is not in {@code allowed}. */
    static Set<String> names(Object sent, Set<String> allowed) {
        Set<String> names = new HashSet<>();
        if (sent instanceof List<?> list) {
            for (Object value : list) {
                if (!(value instanceof String name) || !allowed.contains(name)) {
                    return Set.of();
                }
                names.add(name);
            }
        }
        return names;
    }

    private static void copy(Map<String, Object> from, Map<String, Object> to, String key) {
        if (from.get(key) != null) {
            to.put(key, from.get(key));
        }
    }
}
