package io.floci.az.services.recoveryservices;

import io.floci.az.core.arm.ArmErrors;
import io.floci.az.core.arm.ArmJson;
import jakarta.ws.rs.core.Response;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The {@code properties} of a backup policy for a database in a virtual machine: SQL Server, SAP HANA or SAP ASE. Such
 * a policy has a part for each type of backup. What Azure refuses and answers was recorded unless a comment says
 * otherwise.
 */
final class WorkloadPolicyRules {

    static final String WORKLOAD_TYPE = "workLoadType";
    private static final String SQL = "SQLDataBase";
    private static final String ASE = "SAPAseDatabase";
    /** Snapshots of a HANA instance have a policy of another shape, which is not served. */
    private static final String HANA_INSTANCE = "SAPHanaDBInstance";
    private static final Set<String> SERVED = Set.of(SQL, ASE, "SAPHanaDatabase");

    private static final String SETTINGS = "settings";
    private static final String COMPRESSION = "isCompression";
    private static final String SQL_COMPRESSION = "issqlcompression";
    private static final String PARTS = "subProtectionPolicy";

    private static final String FULL = "Full";
    private static final String DIFFERENTIAL = "Differential";
    private static final String INCREMENTAL = "Incremental";
    private static final String LOG = "Log";
    /** The types of a part, in the order Azure answers them. */
    private static final List<String> PART_TYPES = List.of(FULL, DIFFERENTIAL, INCREMENTAL, LOG);

    private static final String LOG_MINUTES = "scheduleFrequencyInMins";
    private static final int MIN_LOG_DAYS = 7;
    private static final int MAX_LOG_DAYS = 35;
    private static final int MIN_PART_DAYS = 7;
    private static final int MAX_PART_DAYS = 180;

    private WorkloadPolicyRules() {
    }

    /** Why the write of {@code sent} is refused, before its name and its change of a stored policy are looked at. */
    static Optional<Response> invalid(Map<String, Object> sent) {
        Object workload = sent.get(WORKLOAD_TYPE);
        if (HANA_INSTANCE.equals(workload)) {
            return Optional.of(ArmErrors.error(501, "NotImplemented",
                    "floci-az does not serve backup policies for snapshots of SAP HANA instances."));
        }
        if (!(workload instanceof String type) || !SERVED.contains(type)) {
            return Optional.of(RecoveryServicesErrors.invalidWorkloadType());
        }
        Map<String, Map<String, Object>> parts = parts(sent.get(PARTS));
        if (!WindowsTimeZones.contains(ArmJson.cast(sent.get(SETTINGS)).get(BackupPolicyRules.TIME_ZONE))
                || !parts.containsKey(FULL) || !PART_TYPES.containsAll(parts.keySet())) {
            return Optional.of(RecoveryServicesErrors.invalidPolicyInput());
        }
        if (SQL.equals(type) && parts.containsKey(INCREMENTAL)) {
            return Optional.of(RecoveryServicesErrors.unsupportedBackupType());
        }
        if (parts.containsKey(INCREMENTAL) && (ASE.equals(type) || parts.containsKey(DIFFERENTIAL))
                || !BackupPolicyRules.validSchedule(schedule(parts.get(FULL)), retention(parts.get(FULL)), false)) {
            return Optional.of(RecoveryServicesErrors.invalidPolicyInput());
        }
        Map<String, Object> between = parts.getOrDefault(DIFFERENTIAL, parts.get(INCREMENTAL));
        if (between != null && !validBetween(between, parts.get(FULL))) {
            return Optional.of(RecoveryServicesErrors.invalidPolicyInput());
        }
        // Recorded for 180 days next to a full backup of 8 weeks. That the full one is the limit is inferred.
        if (between != null && days(between) > BackupPolicyRules.vaultedDays(retention(parts.get(FULL)))) {
            return Optional.of(SQL.equals(type) ? RecoveryServicesErrors.partRetentionUnsupported()
                    : RecoveryServicesErrors.invalidPolicyInput());
        }
        return parts.containsKey(LOG) ? invalidLog(parts, between) : Optional.empty();
    }

    /**
     * Whether a differential or incremental backup runs on days of the week without a full one. Azure refuses one next
     * to a daily full backup.
     */
    private static boolean validBetween(Map<String, Object> part, Map<String, Object> full) {
        Map<String, Object> schedule = schedule(part);
        Set<String> days = BackupPolicyRules.names(schedule.get(BackupPolicyRules.RUN_DAYS), BackupPolicyRules.DAYS);
        Set<LocalTime> times = BackupPolicyRules.times(schedule.get(BackupPolicyRules.RUN_TIMES));
        return "Weekly".equals(schedule.get(BackupPolicyRules.FREQUENCY)) && !days.isEmpty()
                && BackupPolicyRules.onTheHalfHour(times)
                && "Weekly".equals(schedule(full).get(BackupPolicyRules.FREQUENCY))
                && Collections.disjoint(days, BackupPolicyRules.names(
                        schedule(full).get(BackupPolicyRules.RUN_DAYS), BackupPolicyRules.DAYS))
                && BackupPolicyRules.between(duration(part).get(BackupPolicyRules.COUNT), MIN_PART_DAYS, MAX_PART_DAYS);
    }

    /** Azure checks how long a log is kept, and takes any number of minutes between two of them. */
    private static Optional<Response> invalidLog(Map<String, Map<String, Object>> parts, Map<String, Object> between) {
        int days = days(parts.get(LOG));
        if (days < MIN_LOG_DAYS || days > MAX_LOG_DAYS) {
            return Optional.of(RecoveryServicesErrors.logRetentionOutOfRange());
        }
        if (days > BackupPolicyRules.vaultedDays(retention(parts.get(FULL)))) {
            return Optional.of(RecoveryServicesErrors.logLongerThanFull());
        }
        return between != null && days > days(between)
                ? Optional.of(RecoveryServicesErrors.logLongerThanDifferential()) : Optional.empty();
    }

    /** That an immutable vault refuses a shorter retention here too is inferred from the policies for machines. */
    static Optional<Response> invalidChange(Map<String, Object> stored, Map<String, Object> sent, boolean immutable) {
        return immutable && shortens(stored, sent)
                ? Optional.of(RecoveryServicesErrors.retentionReduced()) : Optional.empty();
    }

    private static boolean shortens(Map<String, Object> stored, Map<String, Object> sent) {
        Map<String, Map<String, Object>> before = parts(stored.get(PARTS));
        Map<String, Map<String, Object>> after = parts(sent.get(PARTS));
        return before.entrySet().stream().anyMatch(part -> {
            Map<String, Object> now = after.getOrDefault(part.getKey(), Map.of());
            return FULL.equals(part.getKey())
                    ? BackupPolicyRules.shortens(retention(part.getValue()), retention(now))
                    : days(now) < days(part.getValue());
        });
    }

    /** The properties to store for the valid {@code sent}. Azure keeps the workload type a policy was created with. */
    static Map<String, Object> toStore(Map<String, Object> sent, Optional<Map<String, Object>> stored) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put(BackupPolicyRules.MANAGEMENT_TYPE, BackupPolicyRules.WORKLOAD);
        properties.put(WORKLOAD_TYPE, stored.orElse(sent).get(WORKLOAD_TYPE));
        Map<String, Object> settings = ArmJson.cast(sent.get(SETTINGS));
        boolean compressed = Boolean.TRUE.equals(settings.get(COMPRESSION))
                || Boolean.TRUE.equals(settings.get(SQL_COMPRESSION));
        Map<String, Object> answered = new LinkedHashMap<>();
        answered.put(BackupPolicyRules.TIME_ZONE, settings.get(BackupPolicyRules.TIME_ZONE));
        answered.put(SQL_COMPRESSION, compressed);
        answered.put(COMPRESSION, compressed);
        properties.put(SETTINGS, answered);
        Map<String, Map<String, Object>> parts = parts(sent.get(PARTS));
        List<Map<String, Object>> ordered = new ArrayList<>();
        for (String type : PART_TYPES) {
            if (parts.containsKey(type)) {
                ordered.add(part(type, parts.get(type)));
            }
        }
        properties.put(PARTS, ordered);
        return properties;
    }

    private static Map<String, Object> part(String type, Map<String, Object> sent) {
        Map<String, Object> part = new LinkedHashMap<>();
        part.put(BackupPolicyRules.POLICY_TYPE, type);
        Map<String, Object> schedule = withoutNulls(schedule(sent));
        if (!LOG.equals(type)) {
            schedule.putIfAbsent("scheduleWeeklyFrequency", 0);
            part.put(BackupPolicyRules.SCHEDULE, schedule);
        } else if (schedule.get(LOG_MINUTES) instanceof Integer minutes && minutes != 0) {
            part.put(BackupPolicyRules.SCHEDULE, schedule);
        }
        part.put(BackupPolicyRules.RETENTION, withoutNulls(retention(sent)));
        return part;
    }

    private static Map<String, Object> withoutNulls(Map<String, Object> sent) {
        Map<String, Object> kept = new LinkedHashMap<>(sent);
        kept.values().removeIf(value -> value == null);
        return kept;
    }

    /** The parts by type. Azure answers one of two equal parts; that the first of two different ones counts is inferred. */
    private static Map<String, Map<String, Object>> parts(Object sent) {
        Map<String, Map<String, Object>> parts = new LinkedHashMap<>();
        if (sent instanceof List<?> list) {
            for (Object value : list) {
                Map<String, Object> part = ArmJson.cast(value);
                parts.putIfAbsent(String.valueOf(part.get(BackupPolicyRules.POLICY_TYPE)), part);
            }
        }
        return parts;
    }

    private static Map<String, Object> schedule(Map<String, Object> part) {
        return ArmJson.cast(part.get(BackupPolicyRules.SCHEDULE));
    }

    private static Map<String, Object> retention(Map<String, Object> part) {
        return ArmJson.cast(part.get(BackupPolicyRules.RETENTION));
    }

    private static Map<String, Object> duration(Map<String, Object> part) {
        return ArmJson.cast(retention(part).get(BackupPolicyRules.RETENTION_DURATION));
    }

    private static int days(Map<String, Object> part) {
        return duration(part).get(BackupPolicyRules.COUNT) instanceof Integer days ? days : 0;
    }
}
