package io.floci.az.services.sql;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The singleton settings Azure SQL keeps on a server or a database: child resources with one fixed name, which
 * exist from the moment their parent does. A GET of one never written answers its defaults, a PUT replaces its
 * writable properties, and a PATCH (where the spec declares one) merges them.
 *
 * <p>Shapes and names come from the {@code Microsoft.Sql} 2023-08-01-preview Swagger (the api-version azurerm 4.x
 * and 5.x pin; azurerm 3.x pins 2023-02-01-preview, whose shapes for these are the same). Each fixed name is the
 * spec's single enum value for the name parameter, matched case-insensitively since azurerm sends
 * {@code geoBackupPolicies/default} where the spec declares {@code Default}.
 *
 * <p>Every PUT answers {@code 200}: the setting already exists, and {@code 200} is the one status every spec entry
 * and every azurerm client declares (the retention policies and the connection policy accept 200 or 202 only).
 */
enum SqlSettingType {

    /** {@code ServerConnectionPolicies.json}; "Default" is azurerm's {@code connection_policy} default. */
    CONNECTION_POLICY(Parent.SERVER, "connectionPolicies", "default", "Microsoft.Sql/servers/connectionPolicies",
        Map.of("connectionType", "Default"),
        Set.of("connectionType"), false),

    /**
     * {@code ServerAzureADAdministrators.json}: the server's one Microsoft Entra administrator. Unlike the other
     * settings it does not exist until it is written: a GET of it is a 404, the list is empty, and a DELETE removes
     * it. Metadata only: the administrator cannot sign in to the SQL Server container.
     */
    ADMINISTRATOR(Parent.SERVER, "administrators", "ActiveDirectory", "Microsoft.Sql/servers/administrators",
        Map.of("administratorType", "ActiveDirectory"),
        Set.of("administratorType", "login", "sid", "tenantId", "principalType"), false, true),

    /**
     * {@code ServerAzureADOnlyAuthentications.json}: whether SQL authentication is switched off in favour of
     * Microsoft Entra. Azure SQL reports it as {@code properties.administrators.azureADOnlyAuthentication} on the
     * server, which is where Resource Graph and the discovery function read it.
     */
    AZURE_AD_ONLY_AUTHENTICATION(Parent.SERVER, "azureADOnlyAuthentications", "Default",
        "Microsoft.Sql/servers/azureADOnlyAuthentications",
        Map.of("azureADOnlyAuthentication", false),
        Set.of("azureADOnlyAuthentication"), false),

    /**
     * {@code SqlVulnerabilityAssessmentsSettings.json}, Express vulnerability assessment; "Disabled" is azurerm's
     * {@code express_vulnerability_assessment_enabled = false}.
     */
    SQL_VULNERABILITY_ASSESSMENT(Parent.SERVER, "sqlVulnerabilityAssessments", "default",
        "Microsoft.Sql/servers/sqlVulnerabilityAssessments",
        Map.of("state", "Disabled"),
        Set.of("state"), false),

    /** {@code TransparentDataEncryptions.json}; a new database has TDE on (the spec example, azurerm's default). */
    TRANSPARENT_DATA_ENCRYPTION(Parent.DATABASE, "transparentDataEncryption", "current",
        "Microsoft.Sql/servers/databases/transparentDataEncryption",
        Map.of("state", "Enabled"),
        Set.of("state"), false),

    /**
     * {@code DatabaseSecurityAlertPolicies.json}; "Disabled" with no alerts addressed is what azurerm writes when no
     * {@code threat_detection_policy} is set. {@code storageAccountAccessKey} is accepted but never read back,
     * as azurerm expects ("the API does not return it for security reasons").
     */
    SECURITY_ALERT_POLICY(Parent.DATABASE, "securityAlertPolicies", "default",
        "Microsoft.Sql/servers/databases/securityAlertPolicies",
        ordered("state", "Disabled", "emailAccountAdmins", false, "retentionDays", 0),
        Set.of("state", "disabledAlerts", "emailAddresses", "emailAccountAdmins", "storageEndpoint",
            "retentionDays"), false),

    /**
     * {@code BackupShortTermRetentionPolicies.json}. 7 days is the spec example's and azurerm's default; 12 hours is
     * azurerm's {@code backup_interval_in_hours} default (the spec example shows 24, one of the two allowed values).
     */
    BACKUP_SHORT_TERM_RETENTION(Parent.DATABASE, "backupShortTermRetentionPolicies", "default",
        "Microsoft.Sql/servers/databases/backupShortTermRetentionPolicies",
        ordered("retentionDays", 7, "diffBackupIntervalInHours", 12),
        Set.of("retentionDays", "diffBackupIntervalInHours"), true),

    /**
     * {@code LongTermRetentionPolicies.json}: no long-term backups. azurerm reads {@code PT0S} as "none" and a
     * {@code weekOfYear} of 0 as unset.
     */
    BACKUP_LONG_TERM_RETENTION(Parent.DATABASE, "backupLongTermRetentionPolicies", "default",
        "Microsoft.Sql/servers/databases/backupLongTermRetentionPolicies",
        ordered("weeklyRetention", "PT0S", "monthlyRetention", "PT0S", "yearlyRetention", "PT0S", "weekOfYear", 0),
        Set.of("weeklyRetention", "monthlyRetention", "yearlyRetention", "weekOfYear", "makeBackupsImmutable"),
        false),

    /**
     * {@code GeoBackupPolicies.json}, read by azurerm for Data Warehouse and Free SKUs; "the default geo backup
     * policy configuration for a new resource is 'enabled'" ({@code mssql_database_resource.go}).
     */
    GEO_BACKUP_POLICY(Parent.DATABASE, "geoBackupPolicies", "Default",
        "Microsoft.Sql/servers/databases/geoBackupPolicies",
        Map.of("state", "Enabled"),
        Set.of("state"), false);

    /** The resource a setting belongs to. */
    enum Parent { SERVER, DATABASE }

    private final Parent parent;
    private final String segment;
    private final String fixedName;
    private final String armType;
    private final Map<String, Object> defaults;
    private final Set<String> writable;
    private final boolean patchable;
    private final boolean optional;

    SqlSettingType(Parent parent, String segment, String fixedName, String armType, Map<String, Object> defaults,
                   Set<String> writable, boolean patchable) {
        this(parent, segment, fixedName, armType, defaults, writable, patchable, false);
    }

    SqlSettingType(Parent parent, String segment, String fixedName, String armType, Map<String, Object> defaults,
                   Set<String> writable, boolean patchable, boolean optional) {
        this.optional = optional;
        this.parent = parent;
        this.segment = segment;
        this.fixedName = fixedName;
        this.armType = armType;
        this.defaults = defaults;
        this.writable = writable;
        this.patchable = patchable;
    }

    /** The setting type of {@code parent} whose path segment is {@code segment}, ignoring case. */
    static Optional<SqlSettingType> of(Parent parent, String segment) {
        for (SqlSettingType type : values()) {
            if (type.parent == parent && type.segment.equalsIgnoreCase(segment)) {
                return Optional.of(type);
            }
        }
        return Optional.empty();
    }

    Parent parent() {
        return parent;
    }

    String segment() {
        return segment;
    }

    String fixedName() {
        return fixedName;
    }

    String armType() {
        return armType;
    }

    boolean patchable() {
        return patchable;
    }

    /** Whether the setting exists only once written (and can be deleted), as the Entra administrator does. */
    boolean optional() {
        return optional;
    }

    /** The key a stored setting is kept under on its parent's record. */
    String key() {
        return segment.toLowerCase(Locale.ROOT);
    }

    boolean isNamed(String name) {
        return fixedName.equalsIgnoreCase(name);
    }

    /** The properties of {@code stored}, or the defaults when it was never written. */
    Map<String, Object> properties(SqlState.SqlSetting stored) {
        return stored == null || stored.properties() == null ? defaults : stored.properties();
    }

    /**
     * Why a write of {@code body} must be refused, or empty when it may proceed: the Entra administrator needs a
     * {@code login} and a {@code sid} and has one type, {@code ActiveDirectory} (omitted means that); the Entra-only
     * setting needs a boolean {@code azureADOnlyAuthentication}. Every other setting takes what it is sent.
     */
    Optional<String> validate(Map<String, Object> body) {
        if (this == ADMINISTRATOR) {
            Object type = body.get("administratorType");
            if (type != null && !(type instanceof String text && "ActiveDirectory".equalsIgnoreCase(text))) {
                return Optional.of("The administrator type must be 'ActiveDirectory'.");
            }
            if (!(body.get("login") instanceof String login) || login.isBlank()
                    || !(body.get("sid") instanceof String sid) || sid.isBlank()) {
                return Optional.of("The administrator needs a 'login' and a 'sid'.");
            }
        }
        if (this == AZURE_AD_ONLY_AUTHENTICATION && !(body.get("azureADOnlyAuthentication") instanceof Boolean)) {
            return Optional.of("'azureADOnlyAuthentication' must be true or false.");
        }
        return Optional.empty();
    }

    /**
     * The properties a write leaves: a PUT ({@code replace}) puts the body's writable properties over the defaults,
     * a PATCH over {@code current}. A property the type does not declare writable is dropped.
     */
    SqlState.SqlSetting write(Map<String, Object> current, Map<String, Object> body, boolean replace) {
        Map<String, Object> merged = new LinkedHashMap<>(replace ? defaults : current);
        body.forEach((name, value) -> {
            if (writable.contains(name) && value != null) {
                merged.put(name, value);
            }
        });
        if (this == ADMINISTRATOR && merged.get("administratorType") != null) {
            merged.put("administratorType", "ActiveDirectory"); // validated case-insensitively, stored canonically
        }
        return new SqlState.SqlSetting(merged);
    }

    private static Map<String, Object> ordered(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((String) pairs[i], pairs[i + 1]);
        }
        return Collections.unmodifiableMap(map);
    }
}
