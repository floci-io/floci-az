package io.floci.az.services.mysql;

import com.fasterxml.jackson.databind.JsonNode;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The server properties a request can set that no container carries: storage options, backup, high availability,
 * maintenance window and replication role. A block or field never set reads Azure's default, and so does one missing
 * from a record stored before it was kept.
 *
 * <p>azurerm dereferences some of these without a nil check ({@code storage.autoGrow}, {@code storage.autoIoScaling},
 * {@code storage.logOnDisk}, {@code backup.geoRedundantBackup}, {@code highAvailability.mode}), so each block is
 * always answered whole.
 */
@RegisterForReflection
public record MySqlServerSettings(
        Storage storage,
        Backup backup,
        HighAvailability highAvailability,
        MaintenanceWindow maintenanceWindow,
        String replicationRole
) {
    private static final String ENABLED = "Enabled";
    private static final String DISABLED = "Disabled";

    public static final MySqlServerSettings DEFAULTS = new MySqlServerSettings(null, null, null, null, null);

    public MySqlServerSettings {
        storage = storage != null ? storage : new Storage(null, null, null, null);
        backup = backup != null ? backup : new Backup(null, null, null);
        highAvailability = highAvailability != null ? highAvailability : new HighAvailability(null, null);
        maintenanceWindow = maintenanceWindow != null ? maintenanceWindow : new MaintenanceWindow(null, 0, 0, 0);
        replicationRole = replicationRole != null ? replicationRole : "None";
    }

    /** The settings a create's {@code properties} name. The spec makes {@code maintenanceWindow} update-only. */
    public static MySqlServerSettings created(JsonNode props) {
        MySqlServerSettings sent = DEFAULTS.updated(props);
        return new MySqlServerSettings(sent.storage, sent.backup, sent.highAvailability,
            DEFAULTS.maintenanceWindow, sent.replicationRole);
    }

    /** These settings with the fields an update's {@code properties} name; an omitted field is kept. */
    public MySqlServerSettings updated(JsonNode props) {
        return new MySqlServerSettings(
            storage.updated(props.path("storage")),
            backup.updated(props.path("backup")),
            highAvailability.updated(props.path("highAvailability")),
            maintenanceWindow.updated(props.path("maintenanceWindow")),
            text(props, "replicationRole", replicationRole));
    }

    private static String text(JsonNode node, String field, String stored) {
        return node.path(field).asText(stored);
    }

    private static Integer integer(JsonNode node, String field, Integer stored) {
        return node.hasNonNull(field) ? Integer.valueOf(node.path(field).asInt()) : stored;
    }

    private static void putIfPresent(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    /** Storage options; the size is the server's own field. The defaults are the 2023-12-30 spec's. */
    @RegisterForReflection
    public record Storage(Integer iops, String autoGrow, String autoIoScaling, String logOnDisk) {
        public Storage {
            autoGrow = autoGrow != null ? autoGrow : DISABLED;
            autoIoScaling = autoIoScaling != null ? autoIoScaling : ENABLED;
            logOnDisk = logOnDisk != null ? logOnDisk : DISABLED;
        }

        private Storage updated(JsonNode node) {
            return new Storage(integer(node, "iops", iops), text(node, "autoGrow", autoGrow),
                text(node, "autoIoScaling", autoIoScaling), text(node, "logOnDisk", logOnDisk));
        }

        Map<String, Object> response(int sizeGB) {
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("storageSizeGB", sizeGB);
            putIfPresent(response, "iops", iops);
            response.put("autoGrow", autoGrow);
            response.put("autoIoScaling", autoIoScaling);
            response.put("logOnDisk", logOnDisk);
            return response;
        }
    }

    @RegisterForReflection
    public record Backup(Integer backupRetentionDays, Integer backupIntervalHours, String geoRedundantBackup) {
        public Backup {
            backupRetentionDays = backupRetentionDays != null ? backupRetentionDays : Integer.valueOf(7);
            geoRedundantBackup = geoRedundantBackup != null ? geoRedundantBackup : DISABLED;
        }

        private Backup updated(JsonNode node) {
            return new Backup(integer(node, "backupRetentionDays", backupRetentionDays),
                integer(node, "backupIntervalHours", backupIntervalHours),
                text(node, "geoRedundantBackup", geoRedundantBackup));
        }

        /** floci-az takes no backups, so the earliest restore point is the server's creation. */
        Map<String, Object> response(Instant createdAt) {
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("backupRetentionDays", backupRetentionDays);
            putIfPresent(response, "backupIntervalHours", backupIntervalHours);
            response.put("geoRedundantBackup", geoRedundantBackup);
            response.put("earliestRestoreDate", createdAt.toString());
            return response;
        }
    }

    @RegisterForReflection
    public record HighAvailability(String mode, String standbyAvailabilityZone) {
        public HighAvailability {
            mode = mode != null ? mode : DISABLED;
        }

        /** A standby zone belongs to the mode it was set for, so a change of mode drops the stored one. */
        private HighAvailability updated(JsonNode node) {
            String newMode = text(node, "mode", mode);
            String keptZone = newMode.equals(mode) ? standbyAvailabilityZone : null;
            return new HighAvailability(newMode, text(node, "standbyAvailabilityZone", keptZone));
        }

        Map<String, Object> response() {
            boolean disabled = DISABLED.equalsIgnoreCase(mode);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("mode", mode);
            response.put("state", disabled ? "NotEnabled" : "Healthy");
            if (!disabled) {
                putIfPresent(response, "standbyAvailabilityZone", standbyAvailabilityZone);
            }
            return response;
        }
    }

    @RegisterForReflection
    public record MaintenanceWindow(String customWindow, int dayOfWeek, int startHour, int startMinute) {
        public MaintenanceWindow {
            customWindow = customWindow != null ? customWindow : DISABLED;
        }

        private MaintenanceWindow updated(JsonNode node) {
            String window = text(node, "customWindow", customWindow);
            if (DISABLED.equalsIgnoreCase(window)) {
                return new MaintenanceWindow(window, 0, 0, 0);
            }
            return new MaintenanceWindow(window, integer(node, "dayOfWeek", dayOfWeek),
                integer(node, "startHour", startHour), integer(node, "startMinute", startMinute));
        }

        Map<String, Object> response() {
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("customWindow", customWindow);
            response.put("dayOfWeek", dayOfWeek);
            response.put("startHour", startHour);
            response.put("startMinute", startMinute);
            return response;
        }
    }
}
