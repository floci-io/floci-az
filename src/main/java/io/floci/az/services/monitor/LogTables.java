package io.floci.az.services.monitor;

import io.floci.az.core.StoredObject;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.kql.KqlTable;
import io.floci.az.core.kql.KqlTable.Column;
import io.floci.az.core.kql.KqlType;
import io.floci.az.core.kql.TypedKql;
import io.floci.az.core.kql.TypedValues;
import io.floci.az.services.monitor.MonitorModels.MonitorResource;
import io.floci.core.json.CoreJackson;
import io.floci.core.storage.StorageBackend;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The tables of one Log Analytics workspace as a query reads them: the ingested records within the query's time range,
 * newest first, under typed columns.
 *
 * <p>A table's columns come from the {@code streamDeclarations} of the data collection rules that send to the
 * workspace, or from its fixed schema for {@code AzureActivity}. Without either, they are read from the records, and a
 * name no record has is then a column without values: the emulator cannot tell it from a column of the real table.
 */
final class LogTables implements TypedKql.Tables {

    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();
    private static final String TIME_GENERATED = "TimeGenerated";

    /** The standard columns the workspace fills in every record. */
    private static final List<Column> WORKSPACE_COLUMNS =
        List.of(new Column("TenantId", KqlType.STRING), new Column("Type", KqlType.STRING));

    /** The standard columns that "don't show in query results unless you explicitly specify the column". */
    private static final List<Column> HIDDEN_COLUMNS = List.of(
        new Column("_TimeReceived", KqlType.DATETIME, true, false),
        new Column("_ItemId", KqlType.STRING, true, false),
        new Column("_ResourceId", KqlType.STRING, true, false),
        new Column("_SubscriptionId", KqlType.STRING, true, false),
        new Column("_IsBillable", KqlType.BOOL, true, false),
        new Column("_BilledSize", KqlType.REAL, true, false));

    private final StorageBackend<String, StoredObject> store;
    private final List<MonitorResource> rules;
    private final String customerId;
    private final QueryTimespan timespan;

    /** @param rules the data collection rules whose Log Analytics destination is this workspace */
    LogTables(StorageBackend<String, StoredObject> store, List<MonitorResource> rules, String customerId,
              QueryTimespan timespan) {
        this.store = store;
        this.rules = rules;
        this.customerId = customerId;
        this.timespan = timespan;
    }

    /** Whether {@code rule} sends to the workspace {@code id}, the first destination as the ingestion reads it. */
    static boolean sendsTo(MonitorResource rule, ArmResourceId id) {
        return maps(at(rule.properties(), "destinations", "logAnalytics")).stream().findFirst()
            .flatMap(destination -> ArmResourceId.parse(String.valueOf(destination.get("workspaceResourceId"))))
            .filter(workspace -> workspace.canonicalKey().equals(id.canonicalKey())).isPresent();
    }

    /** The table a stream or a query names: {@code Custom-MyTable_CL} is the table {@code MyTable_CL}. */
    private static String tableOf(String stream) {
        return stream.startsWith("Custom-") ? stream.substring("Custom-".length())
            : stream.startsWith("Microsoft-") ? stream.substring("Microsoft-".length()) : stream;
    }

    @Override
    public KqlTable table(String name) {
        String table = tableOf(name);
        List<Map<String, Object>> records = records(table);
        List<Column> columns = new ArrayList<>();
        columns.add(new Column(TIME_GENERATED, KqlType.DATETIME));
        boolean open;
        if (ActivityLogExport.TABLE.equalsIgnoreCase(table)) {
            ActivityLogExport.columns().forEach(column -> addAbsent(columns, column));
            open = false;
        } else {
            open = !addDeclared(columns, table);
        }
        Map<String, List<Object>> values = new LinkedHashMap<>();
        for (Map<String, Object> record : records) {
            record.forEach((column, value) -> values.computeIfAbsent(column, key -> new ArrayList<>()).add(value));
        }
        WORKSPACE_COLUMNS.forEach(column -> values.remove(column.name()));
        if (open) {
            values.forEach((column, held) ->
                addAbsent(columns, new Column(column, TypedValues.typeOf(held), false, true)));
        }
        WORKSPACE_COLUMNS.forEach(column -> addAbsent(columns, column));
        HIDDEN_COLUMNS.forEach(column -> addAbsent(columns, column));

        List<Map<String, Object>> rows = new ArrayList<>(records.size());
        for (Map<String, Object> record : records) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (Column column : columns) {
                row.put(column.name(), TypedValues.convert(record.get(column.name()), column.type()));
            }
            rows.add(row);
        }
        return new KqlTable(columns, rows, open);
    }

    private static void addAbsent(List<Column> columns, Column column) {
        if (columns.stream().noneMatch(present -> present.name().equals(column.name()))) {
            boolean hidden = HIDDEN_COLUMNS.stream().anyMatch(standard -> standard.name().equals(column.name()));
            columns.add(new Column(column.name(), column.type(), hidden, column.inferred()));
        }
    }

    /**
     * Adds the columns the rules declare for the stream of {@code table}. Returns whether those are all it has: a
     * transformation, or an output stream of another name, leaves the table a schema the declaration does not show.
     */
    private boolean addDeclared(List<Column> columns, String table) {
        boolean declared = false;
        boolean complete = true;
        for (MonitorResource rule : rules) {
            Object declarations = at(rule.properties(), "streamDeclarations");
            if (!(declarations instanceof Map<?, ?> streams)) {
                continue;
            }
            for (Map.Entry<?, ?> stream : streams.entrySet()) {
                String name = String.valueOf(stream.getKey());
                if (!tableOf(name).equalsIgnoreCase(table)) {
                    continue;
                }
                declared = true;
                complete &= reachesTableUnchanged(rule, name);
                for (Map<?, ?> column : maps(at(stream.getValue(), "columns"))) {
                    if (column.get("name") instanceof String columnName
                            && !columnName.equalsIgnoreCase(TIME_GENERATED)) {
                        addAbsent(columns, new Column(columnName, KqlType.named(String.valueOf(column.get("type")))));
                    }
                }
            }
        }
        return declared && complete;
    }

    private static boolean reachesTableUnchanged(MonitorResource rule, String stream) {
        for (Map<?, ?> flow : maps(at(rule.properties(), "dataFlows"))) {
            if (!(flow.get("streams") instanceof List<?> streams) || !streams.contains(stream)) {
                continue;
            }
            boolean sameTable = !(flow.get("outputStream") instanceof String output)
                || tableOf(output).equalsIgnoreCase(tableOf(stream));
            boolean asReceived = flow.get("transform") == null
                && (!(flow.get("transformKql") instanceof String kql) || kql.strip().equals("source"));
            if (!sameTable || !asReceived) {
                return false;
            }
        }
        return true;
    }

    /** The records of {@code table}, whose name matches whatever its case, as the ingestion stored them. */
    private List<Map<String, Object>> records(String table) {
        List<StoredObject> stored = store.scan(key -> {
            String[] parts = key.split("/");
            return parts.length >= 4 && parts[0].equalsIgnoreCase(customerId)
                && tableOf(parts[1]).equalsIgnoreCase(table);
        });
        List<Map<String, Object>> records = new ArrayList<>();
        for (StoredObject object : stored) {
            Map<String, Object> record = record(object);
            Object time = null;
            for (String column : List.copyOf(record.keySet())) {
                if (column.equalsIgnoreCase(TIME_GENERATED)) {
                    Object given = record.remove(column);
                    time = time == null ? TypedValues.convert(given, KqlType.DATETIME) : time;
                }
            }
            Instant generated = time instanceof Instant instant ? instant : object.lastModified();
            if (timespan.contains(generated)) {
                record.put(TIME_GENERATED, generated);
                record.putIfAbsent("TenantId", customerId);
                record.putIfAbsent("Type", tableOf(object.key().split("/")[1]));
                records.add(record);
            }
        }
        records.sort(Comparator.comparing((Map<String, Object> record) -> (Instant) record.get(TIME_GENERATED))
            .reversed());
        return records;
    }

    private static Map<String, Object> record(StoredObject object) {
        try {
            return MAPPER.readValue(object.data(), new TypeReference<LinkedHashMap<String, Object>>() {});
        } catch (JacksonException e) {
            return new LinkedHashMap<>();
        }
    }

    private static Object at(Object document, String... path) {
        Object value = document;
        for (String name : path) {
            value = value instanceof Map<?, ?> map ? map.get(name) : null;
        }
        return value;
    }

    private static List<Map<?, ?>> maps(Object value) {
        List<Map<?, ?>> maps = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object member : list) {
                if (member instanceof Map<?, ?> map) {
                    maps.add(map);
                }
            }
        }
        return maps;
    }
}
