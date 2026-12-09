package io.floci.az.services.search;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.JacksonConfig;
import io.floci.az.core.auth.StorageAccountKeys;
import io.floci.az.core.auth.StorageSasToken;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudSuffix;
import io.floci.az.services.blob.BlobServiceHandler;
import io.floci.az.services.blob.BlobServiceHandler.ListedBlob;
import io.floci.az.services.cosmos.CosmosHandler;
import io.floci.az.services.search.SearchDataSources.DataSource;
import io.floci.az.services.table.TableServiceHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Reads the items of a data source for an indexer run, from floci-az's own Blob, Data Lake, Table and Cosmos DB
 * services, in-process. The fields each source gives, its change detection and the blob parsing modes follow Learn
 * ("Index data from Azure Blob Storage", "... Azure Table Storage", "... Azure Cosmos DB for NoSQL").
 *
 * <ul>
 *   <li>{@code azureblob} and {@code adlsgen2}: each blob under the {@code container.query} folder, with its
 *       {@code metadata_storage_*} fields and its user metadata, and its content parsed as
 *       {@code parsingMode} says. Only text is extracted: a PDF, Office document or image is skipped with a
 *       warning, or fails when {@code failOnUnsupportedContentType} is set. Changes are found by Last-Modified.</li>
 *   <li>{@code azuretable}: each entity the {@code container.query} filter keeps, with a {@code Key} of
 *       PartitionKey and RowKey. Changes are found by Timestamp.</li>
 *   <li>{@code cosmosdb}: the documents of the {@code container.query} query, {@code SELECT * FROM c} by default.
 *       With a high water mark policy on {@code _ts}, {@code @HighWaterMark} is the last run's highest
 *       {@code _ts}.</li>
 * </ul>
 */
@ApplicationScoped
public class SearchIndexerSources {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    static final String CONTENT = "content";
    static final String STORAGE_PATH = "metadata_storage_path";
    /** The key of one of several documents a blob gives, as Learn names it. */
    static final String DOCUMENT_KEY = "AzureSearch_DocumentKey";
    /**
     * On a soft-deleted blob read one-to-many: the start its documents' keys share ({@code base64(path)_}), as the
     * blob gives no document of its own to delete.
     */
    static final String DOCUMENT_KEY_PREFIX = "AzureSearch_DocumentKeyPrefix";
    static final String TABLE_KEY = "Key";
    private static final String TIMESTAMP = "Timestamp";
    private static final String COSMOS_TS = "_ts";
    /** The error name of an item whose content cannot be parsed, which {@code failOnUnprocessableDocument} acts on. */
    static final String UNPARSABLE = "DocumentParsing";
    /** Learn's blob metadata that leaves a blob out, and that indexes its metadata only; List Blobs lowercases. */
    private static final String SKIP = "azuresearch_skip";
    private static final String SKIP_CONTENT = "azuresearch_skipcontent";
    /** The query a Cosmos DB data source runs without one of its own, ordered so a run can keep its progress. */
    private static final String DEFAULT_COSMOS_QUERY = "SELECT * FROM c ORDER BY c._ts";
    private static final Pattern ORDERED_BY_TS = Pattern.compile("(?is).*\\border\\s+by\\s+\\w+\\._ts(\\s+asc)?\\s*$");
    private static final String ODATA_TYPE_SUFFIX = "@odata.type";
    private static final Set<String> TEXT_TYPES = Set.of("application/json", "application/xml",
            "application/javascript", "application/x-yaml", "application/yaml", "application/x-ndjson",
            "application/jsonl", "application/csv", "application/x-sh");
    private static final Set<String> TEXT_EXTENSIONS = Set.of(".txt", ".md", ".markdown", ".csv", ".tsv", ".json",
            ".jsonl", ".xml", ".html", ".htm", ".log", ".yaml", ".yml", ".ini", ".rtf", ".eml");
    private static final Pattern HTML_TAG = Pattern.compile("(?s)<(script|style)[^>]*>.*?</\\1>|<[^>]+>");
    private static final Pattern BLANKS = Pattern.compile("[ \\t\\x0B\\f\\r]+");
    private static final Pattern BLANK_LINES = Pattern.compile("\\n\\s*\\n+");
    private static final Pattern MARKDOWN_HEADER = Pattern.compile("^(#{1,6})\\s+(.*?)\\s*#*\\s*$");
    private static final Map<String, String> ENTITIES = Map.of("&amp;", "&", "&lt;", "<", "&gt;", ">",
            "&quot;", "\"", "&#39;", "'", "&nbsp;", " ");

    /**
     * One item of a source.
     *
     * @param name     what an error about it names: the blob's path, the entity's or document's key
     * @param document its fields, as the enrichment tree's {@code /document} holds them
     * @param deleted  whether the soft delete column marks it deleted
     * @param error    why the item could not be read, with no document, or null
     * @param warning  why the item was read only in part, or null
     * @param position its place in an ordered source ({@code _ts} of a Cosmos DB document), or null: a run that
     *                 stops keeps the progress of the batches before it
     */
    record Item(String name, Map<String, Object> document, boolean deleted, Problem error, Problem warning,
                Long position) {

        Item(String name, Map<String, Object> document, boolean deleted) {
            this(name, document, deleted, null, null, null);
        }

        static Item failed(Problem error) {
            return new Item(error.key(), null, false, error, null, null);
        }
    }

    /** An error or warning about one item, or about the run. */
    record Problem(String key, String name, String message) {
    }

    /**
     * What a source gave.
     *
     * @param items           the new and changed items, read as the run takes them: a blob's content is read
     *                        when its batch comes
     * @param mark            the high water mark to start from next time, or null for none
     * @param defaultKeyField the source field that fills the index key when no mapping does
     * @param encodeKey       whether that field is base 64 encoded on its way, as Learn says for blob paths
     */
    record Read(Iterator<Item> items, String mark, String defaultKeyField, boolean encodeKey) {
    }

    /** A source that cannot be read at all: the run fails with this message. */
    static final class Unavailable extends RuntimeException {

        Unavailable(String message) {
            super(message, null, false, false);
        }
    }

    private final BlobServiceHandler blobs;
    private final TableServiceHandler tables;
    private final CosmosHandler cosmos;
    private final StorageAccountKeys keys;
    private final EmulatorConfig config;

    @Inject
    public SearchIndexerSources(BlobServiceHandler blobs, TableServiceHandler tables, CosmosHandler cosmos,
                                StorageAccountKeys keys, EmulatorConfig config) {
        this.blobs = blobs;
        this.tables = tables;
        this.cosmos = cosmos;
        this.keys = keys;
        this.config = config;
    }

    /**
     * The items changed since {@code mark}, or every item when it is null.
     *
     * @param configuration the indexer's {@code parameters.configuration}
     * @throws Unavailable when the source cannot be read
     */
    Read read(String cloud, DataSource source, Map<String, Object> configuration, String mark) {
        return switch (source.type()) {
            case SearchDataSources.AZURE_BLOB, SearchDataSources.ADLS_GEN2 ->
                    readBlobs(cloud, source, configuration, mark);
            case SearchDataSources.AZURE_TABLE -> readTable(source, mark);
            case SearchDataSources.COSMOS_DB -> readCosmos(source, configuration, mark);
            default -> throw new Unavailable("floci-az does not read data sources of type '" + source.type()
                    + "'. Its indexers read azureblob, adlsgen2, azuretable and cosmosdb.");
        };
    }

    // ── Storage credentials ─────────────────────────────────────────────────

    /**
     * With {@code parity-overrides.strict-storage-keys}, the connection string's credential must read the account as
     * a request with it would: an {@code AccountKey} one of the account's current keys
     * ({@code UseDevelopmentStorage=true} the development key), a {@code SharedAccessSignature} within its time
     * window and, for an account SAS, signed by a current key. A connection string with no credential, or only a
     * {@code ResourceId} (a managed identity, whose roles floci-az does not check), is refused. Without the setting
     * every credential reads the account it names.
     */
    private void checkCredentials(DataSource source, String account) {
        if (!config.strictStorageKeys()) {
            return;
        }
        Map<String, String> parts = SearchConnectionStrings.parts(source.connectionString());
        String key = parts.get("accountkey");
        if (key == null && "true".equalsIgnoreCase(parts.get("usedevelopmentstorage"))) {
            key = StorageAccountKeys.DEVELOPMENT_KEY;
        }
        if (key != null) {
            String sent = key;
            if (keys.keys(account).stream().noneMatch(current -> current.value().equals(sent))) {
                throw new Unavailable("The data source's account key is not a current key of storage account '"
                        + account + "'.");
            }
            return;
        }
        String signature = parts.get("sharedaccesssignature");
        if (signature == null) {
            throw new Unavailable("The data source's connection string has no account key or shared access"
                    + " signature for storage account '" + account + "'.");
        }
        Map<String, String> query = new LinkedHashMap<>();
        for (String pair : signature.replaceFirst("^\\?", "").split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0) {
                query.put(pair.substring(0, equals), URLDecoder.decode(pair.substring(equals + 1),
                        StandardCharsets.UTF_8));
            }
        }
        StorageSasToken sas = StorageSasToken.from(query).orElseThrow(() -> new Unavailable(
                "The data source's shared access signature is not valid."));
        if (!sas.isValidAt(Instant.now())) {
            throw new Unavailable("The data source's shared access signature is not valid at this time.");
        }
        if (sas.isAccountSas() && keys.signer(account, sas.accountStringToSign(account), sas.signature()).isEmpty()) {
            throw new Unavailable("The data source's shared access signature is not signed by a current key of"
                    + " storage account '" + account + "'.");
        }
    }

    // ── Blobs ────────────────────────────────────────────────────────────────

    private Read readBlobs(String cloud, DataSource source, Map<String, Object> configuration, String mark) {
        String account = SearchConnectionStrings.storageAccount(source.connectionString())
                .orElseThrow(() -> new Unavailable("The data source's connection string names no storage account."));
        if (!blobs.containerExists(account, source.container())) {
            throw new Unavailable("The container '" + source.container() + "' does not exist in storage account '"
                    + account + "'.");
        }
        checkCredentials(source, account);
        String folder = source.query() == null || source.query().isBlank() ? null
                : source.query().replaceAll("^/+", "").replaceAll("/+$", "") + "/";
        Instant since = instant(mark);
        String parsingMode = string(configuration, "parsingMode", "default");
        String dataToExtract = string(configuration, "dataToExtract", "contentAndMetadata");
        Set<String> included = extensions(configuration.get("indexedFileNameExtensions"));
        Set<String> excluded = extensions(configuration.get("excludedFileNameExtensions"));
        boolean failOnUnsupported = Boolean.TRUE.equals(configuration.get("failOnUnsupportedContentType"));
        String base = CloudCatalog.forNameOrPublic(cloud).suffix(SearchDataSources.ADLS_GEN2.equals(source.type())
                ? CloudSuffix.DFS : CloudSuffix.BLOB).map(suffix -> "https://" + account + "." + suffix)
                .orElse("https://" + account);
        boolean oneToMany = Set.of("jsonArray", "jsonLines", "delimitedText").contains(parsingMode)
                || "markdown".equals(parsingMode)
                && !"oneToOne".equals(string(configuration, "markdownParsingSubmode", "oneToMany"));

        // The listing holds no content, so it is read whole; each blob's content is read when the run comes to it.
        List<ListedBlob> chosen = new ArrayList<>();
        Instant newest = since;
        for (ListedBlob blob : blobs.listBlobs(account, source.container(), folder)) {
            if (blob.directory() || since != null && !blob.lastModified().isAfter(since)) {
                continue;
            }
            String extension = extension(blob.name());
            if (!included.isEmpty() && !included.contains(extension) || excluded.contains(extension)) {
                continue;
            }
            newest = newest == null || blob.lastModified().isAfter(newest) ? blob.lastModified() : newest;
            // Learn's AzureSearch_Skip: the blob is left out altogether.
            if ("true".equalsIgnoreCase(blob.metadata().get(SKIP))) {
                continue;
            }
            chosen.add(blob);
        }
        Blobs reader = new Blobs(account, source, configuration, base, parsingMode, dataToExtract,
                failOnUnsupported, oneToMany);
        Iterator<Item> items = new Iterator<>() {
            private final Iterator<ListedBlob> pending = chosen.iterator();
            private Iterator<Item> current = Collections.emptyIterator();

            @Override
            public boolean hasNext() {
                while (!current.hasNext() && pending.hasNext()) {
                    current = reader.items(pending.next()).iterator();
                }
                return current.hasNext();
            }

            @Override
            public Item next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                return current.next();
            }
        };
        return new Read(items, newest == null ? null : newest.toString(), oneToMany ? DOCUMENT_KEY : STORAGE_PATH,
                !oneToMany);
    }

    /** How the blobs of one run become items. */
    private final class Blobs {
        private final String account;
        private final DataSource source;
        private final Map<String, Object> configuration;
        private final String base;
        private final String parsingMode;
        private final String dataToExtract;
        private final boolean failOnUnsupported;
        private final boolean oneToMany;

        Blobs(String account, DataSource source, Map<String, Object> configuration, String base, String parsingMode,
              String dataToExtract, boolean failOnUnsupported, boolean oneToMany) {
            this.account = account;
            this.source = source;
            this.configuration = configuration;
            this.base = base;
            this.parsingMode = parsingMode;
            this.dataToExtract = dataToExtract;
            this.failOnUnsupported = failOnUnsupported;
            this.oneToMany = oneToMany;
        }

        /** One blob's items: its documents, its metadata alone, or an error; none for a blob gone meanwhile. */
        List<Item> items(ListedBlob blob) {
            String extension = extension(blob.name());
            String path = base + "/" + source.container() + "/" + blob.name();
            Map<String, Object> metadata = metadata(blob, path, extension);
            boolean deleted = softDeleted(source, metadata);
            if (deleted && oneToMany) {
                metadata.put(DOCUMENT_KEY_PREFIX, SearchIndexerMappings.base64Encode(path, true) + "_");
            }
            if (deleted || "storageMetadata".equals(dataToExtract)) {
                return List.of(new Item(path, metadata, deleted));
            }
            metadata.put("metadata_content_type", blob.contentType());
            // Learn's AzureSearch_SkipContent: the metadata is indexed, the content is not read.
            if ("allMetadata".equals(dataToExtract) || "true".equalsIgnoreCase(blob.metadata().get(SKIP_CONTENT))) {
                return List.of(new Item(path, metadata, false));
            }
            Optional<byte[]> bytes = blobs.readBlob(account, source.container(), blob.name());
            if (bytes.isEmpty()) {
                return List.of();
            }
            try {
                List<Map<String, Object>> parsed = parse(parsingMode, configuration, blob, extension, bytes.get());
                if (parsed == null) {
                    Problem problem = new Problem(path, "DocumentExtraction.azureblob", "The content type '"
                            + blob.contentType() + "' of this blob is not supported: floci-az extracts text only.");
                    return List.of(failOnUnsupported ? Item.failed(problem)
                            : new Item(path, metadata, false, null, problem, null));
                }
                List<Item> items = new ArrayList<>();
                for (int i = 0; i < parsed.size(); i++) {
                    Map<String, Object> document = new LinkedHashMap<>(metadata);
                    document.putAll(parsed.get(i));
                    if (oneToMany) {
                        document.put(DOCUMENT_KEY, SearchIndexerMappings.base64Encode(path, true) + "_" + (i + 1));
                    }
                    items.add(new Item(oneToMany ? path + "#" + (i + 1) : path, document, false));
                }
                return items;
            } catch (Unparsable e) {
                return List.of(Item.failed(new Problem(path, UNPARSABLE, e.getMessage())));
            }
        }
    }

    private static Map<String, Object> metadata(ListedBlob blob, String path, String extension) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        // User metadata first, so a blob's own metadata cannot take a metadata_storage_ name.
        metadata.putAll(blob.metadata());
        String name = blob.name().contains("/") ? blob.name().substring(blob.name().lastIndexOf('/') + 1)
                : blob.name();
        metadata.put("metadata_storage_name", name);
        metadata.put(STORAGE_PATH, path);
        metadata.put("metadata_storage_content_type", blob.contentType());
        metadata.put("metadata_storage_size", blob.size());
        metadata.put("metadata_storage_last_modified", blob.lastModified().toString());
        metadata.put("metadata_storage_content_md5", blob.contentMd5());
        metadata.put("metadata_storage_file_extension", extension);
        return metadata;
    }

    /** A blob's content as documents, or null for content floci-az extracts nothing from. */
    private static List<Map<String, Object>> parse(String mode, Map<String, Object> configuration, ListedBlob blob,
                                                   String extension, byte[] bytes) {
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (text.startsWith("﻿")) {
            text = text.substring(1);
        }
        return switch (mode) {
            case "text" -> List.of(Map.of(CONTENT, text));
            case "json" -> List.of(object(json(text)));
            case "jsonArray" -> jsonArray(json(text), string(configuration, "documentRoot", null));
            case "jsonLines" -> jsonLines(text);
            case "delimitedText" -> delimited(text, configuration);
            case "markdown" -> markdown(text, configuration);
            default -> {
                if (!textual(blob.contentType(), extension)) {
                    yield null;
                }
                boolean html = extension.startsWith(".htm") || String.valueOf(blob.contentType()).contains("html");
                yield List.of(Map.of(CONTENT, html ? stripHtml(text) : text));
            }
        };
    }

    private static boolean textual(String contentType, String extension) {
        String type = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        int semicolon = type.indexOf(';');
        String bare = semicolon < 0 ? type.trim() : type.substring(0, semicolon).trim();
        if (bare.startsWith("text/") || TEXT_TYPES.contains(bare) || bare.endsWith("+json")
                || bare.endsWith("+xml")) {
            return true;
        }
        return (bare.isEmpty() || "application/octet-stream".equals(bare)) && TEXT_EXTENSIONS.contains(extension);
    }

    /** HTML as its text: scripts, styles and tags dropped, the common entities decoded, blank runs collapsed. */
    static String stripHtml(String html) {
        String text = HTML_TAG.matcher(html).replaceAll(" ");
        for (Map.Entry<String, String> entity : ENTITIES.entrySet()) {
            text = text.replace(entity.getKey(), entity.getValue());
        }
        text = BLANKS.matcher(text).replaceAll(" ");
        return BLANK_LINES.matcher(text).replaceAll("\n").trim();
    }

    private static Object json(String text) {
        try {
            return MAPPER.readValue(text, Object.class);
        } catch (JacksonException e) {
            throw new Unparsable("The blob is not valid JSON.");
        }
    }

    private static Map<String, Object> object(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            throw new Unparsable("The blob's JSON is not an object.");
        }
        return SearchVectors.cast(map);
    }

    /** The objects of a JSON array, at {@code documentRoot} when one is set, such as {@code /level1/level2}. */
    private static List<Map<String, Object>> jsonArray(Object parsed, String documentRoot) {
        Object at = parsed;
        if (documentRoot != null && !documentRoot.isBlank()) {
            for (String part : documentRoot.split("/")) {
                if (part.isEmpty()) {
                    continue;
                }
                at = at instanceof Map<?, ?> map ? map.get(part) : null;
            }
        }
        if (!(at instanceof List<?> list)) {
            throw new Unparsable("The blob's JSON has no array" + (documentRoot == null ? "" : " at '"
                    + documentRoot + "'") + ".");
        }
        List<Map<String, Object>> documents = new ArrayList<>();
        for (Object element : list) {
            documents.add(object(element));
        }
        return documents;
    }

    private static List<Map<String, Object>> jsonLines(String text) {
        List<Map<String, Object>> documents = new ArrayList<>();
        for (String line : text.split("\\r?\\n")) {
            if (!line.isBlank()) {
                documents.add(object(json(line)));
            }
        }
        return documents;
    }

    /**
     * Rows of delimited text, each a document of string values: the headers are the first line, unless
     * {@code firstLineContainsHeaders} is false and {@code delimitedTextHeaders} names them.
     */
    private static List<Map<String, Object>> delimited(String text, Map<String, Object> configuration) {
        String delimiter = string(configuration, "delimitedTextDelimiter", ",");
        char separator = delimiter.isEmpty() ? ',' : delimiter.charAt(0);
        List<List<String>> rows = rows(text, separator);
        List<String> headers;
        if (Boolean.FALSE.equals(configuration.get("firstLineContainsHeaders"))) {
            String named = string(configuration, "delimitedTextHeaders", null);
            if (named == null) {
                throw new Unparsable("'delimitedTextHeaders' must name the columns when the first line has no"
                        + " headers.");
            }
            headers = Arrays.stream(named.split(",")).map(String::trim).toList();
        } else {
            if (rows.isEmpty()) {
                return List.of();
            }
            headers = rows.removeFirst();
        }
        List<Map<String, Object>> documents = new ArrayList<>();
        for (List<String> row : rows) {
            Map<String, Object> document = new LinkedHashMap<>();
            for (int i = 0; i < headers.size(); i++) {
                document.put(headers.get(i), i < row.size() ? row.get(i) : null);
            }
            documents.add(document);
        }
        return documents;
    }

    /**
     * The records of delimited text, read in one pass: a double-quoted value may hold the separator, line breaks and
     * doubled quotes, a record ends at a line break outside quotes, and a blank line is no record.
     *
     * @throws Unparsable when the text ends inside a quoted value
     */
    private static List<List<String>> rows(String text, char separator) {
        List<List<String>> rows = new ArrayList<>();
        List<String> values = new ArrayList<>();
        StringBuilder value = new StringBuilder();
        boolean quoted = false;
        boolean wasQuoted = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted) {
                if (c == '"' && i + 1 < text.length() && text.charAt(i + 1) == '"') {
                    value.append('"');
                    i++;
                } else if (c == '"') {
                    quoted = false;
                } else {
                    value.append(c);
                }
            } else if (c == '"' && value.isEmpty()) {
                quoted = true;
                wasQuoted = true;
            } else if (c == separator) {
                values.add(value.toString());
                value.setLength(0);
            } else if (c == '\r' || c == '\n') {
                if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                    i++;
                }
                endRow(rows, values, value, wasQuoted);
                values = new ArrayList<>();
                wasQuoted = false;
            } else {
                value.append(c);
            }
        }
        if (quoted) {
            throw new Unparsable("The delimited text ends inside a quoted value.");
        }
        endRow(rows, values, value, wasQuoted);
        return rows;
    }

    private static void endRow(List<List<String>> rows, List<String> values, StringBuilder value, boolean quoted) {
        values.add(value.toString());
        value.setLength(0);
        if (quoted || values.size() > 1 || !values.getFirst().isBlank()) {
            rows.add(values);
        }
    }

    /**
     * Markdown, as Learn describes the {@code markdown} parsing mode. {@code oneToMany} (the default): one document
     * per section up to {@code markdownHeaderDepth} ({@code h6} by default), with its {@code content}, the
     * {@code sections} it is under ({@code h1} to {@code h6}) and its {@code ordinal_position}. {@code oneToOne}: one
     * document with the text before the first header as {@code document_content} and the {@code sections} nested,
     * each with {@code header_level}, {@code header_name}, {@code content} and {@code sections}.
     */
    private static List<Map<String, Object>> markdown(String text, Map<String, Object> configuration) {
        int depth = headerDepth(string(configuration, "markdownHeaderDepth", "h6"));
        boolean oneToOne = "oneToOne".equals(string(configuration, "markdownParsingSubmode", "oneToMany"));
        List<Section> sections = new ArrayList<>();
        Section current = new Section(0, null, new StringBuilder());
        sections.add(current);
        for (String line : text.split("\\r?\\n", -1)) {
            Matcher header = MARKDOWN_HEADER.matcher(line);
            if (header.matches() && header.group(1).length() <= depth) {
                current = new Section(header.group(1).length(), header.group(2), new StringBuilder());
                sections.add(current);
            } else {
                current.content().append(line).append('\n');
            }
        }
        return oneToOne ? List.of(nested(sections)) : flat(sections);
    }

    private record Section(int level, String name, StringBuilder content) {
    }

    private static int headerDepth(String depth) {
        try {
            return Math.max(1, Math.min(6, Integer.parseInt(depth.toLowerCase(Locale.ROOT).replace("h", ""))));
        } catch (NumberFormatException e) {
            return 6;
        }
    }

    private static List<Map<String, Object>> flat(List<Section> sections) {
        List<Map<String, Object>> documents = new ArrayList<>();
        String[] path = new String[7];
        int position = 0;
        for (Section section : sections) {
            if (section.level() > 0) {
                path[section.level()] = section.name();
                Arrays.fill(path, section.level() + 1, path.length, null);
            }
            String content = section.content().toString().trim();
            if (content.isEmpty() && section.level() == 0) {
                continue;
            }
            Map<String, Object> headers = new LinkedHashMap<>();
            for (int level = 1; level <= 6; level++) {
                if (path[level] != null) {
                    headers.put("h" + level, path[level]);
                }
            }
            Map<String, Object> document = new LinkedHashMap<>();
            document.put(CONTENT, content);
            document.put("sections", headers);
            document.put("ordinal_position", ++position);
            documents.add(document);
        }
        return documents;
    }

    private static Map<String, Object> nested(List<Section> sections) {
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("document_content", sections.getFirst().content().toString().trim());
        List<Map<String, Object>> top = new ArrayList<>();
        List<Map<String, Object>> stack = new ArrayList<>();
        for (Section section : sections.subList(1, sections.size())) {
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("header_level", "h" + section.level());
            node.put("header_name", section.name());
            node.put(CONTENT, section.content().toString().trim());
            node.put("sections", new ArrayList<Map<String, Object>>());
            while (!stack.isEmpty() && levelOf(stack.getLast()) >= section.level()) {
                stack.removeLast();
            }
            if (stack.isEmpty()) {
                top.add(node);
            } else {
                children(stack.getLast()).add(node);
            }
            stack.add(node);
        }
        document.put("sections", top);
        return document;
    }

    private static int levelOf(Map<String, Object> node) {
        return Integer.parseInt(String.valueOf(node.get("header_level")).substring(1));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> children(Map<String, Object> node) {
        return (List<Map<String, Object>>) node.get("sections");
    }

    /** A blob whose content does not parse as its parsing mode says. */
    private static final class Unparsable extends RuntimeException {

        Unparsable(String message) {
            super(message, null, false, false);
        }
    }

    // ── Tables ───────────────────────────────────────────────────────────────

    private Read readTable(DataSource source, String mark) {
        String account = SearchConnectionStrings.storageAccount(source.connectionString())
                .orElseThrow(() -> new Unavailable("The data source's connection string names no storage account."));
        if (!tables.tableExists(account, source.container())) {
            throw new Unavailable("The table '" + source.container() + "' does not exist in storage account '"
                    + account + "'.");
        }
        checkCredentials(source, account);
        String filter = source.query() == null || source.query().isBlank() ? null : source.query();
        Instant since = instant(mark);
        Instant newest = since;
        List<Item> items = new ArrayList<>();
        for (Map<String, Object> entity : tables.entities(account, source.container(), filter)) {
            Instant changed = instant(entity.get(TIMESTAMP) instanceof String text ? text : null);
            if (since != null && changed != null && !changed.isAfter(since)) {
                continue;
            }
            if (changed != null && (newest == null || changed.isAfter(newest))) {
                newest = changed;
            }
            Map<String, Object> document = typed(entity);
            document.put(TABLE_KEY, String.valueOf(entity.get("PartitionKey")) + entity.get("RowKey"));
            items.add(new Item(String.valueOf(document.get(TABLE_KEY)), document, softDeleted(source, document)));
        }
        return new Read(items.iterator(), newest == null ? null : newest.toString(), TABLE_KEY, true);
    }

    /** An entity's values with their OData annotations applied: an {@code Edm.Int64} string as a number. */
    private static Map<String, Object> typed(Map<String, Object> entity) {
        Map<String, Object> document = new LinkedHashMap<>();
        for (Map.Entry<String, Object> property : entity.entrySet()) {
            String name = property.getKey();
            if (name.contains("@odata.")) {
                continue;
            }
            Object value = property.getValue();
            if ("Edm.Int64".equals(entity.get(name + ODATA_TYPE_SUFFIX)) && value instanceof String text) {
                try {
                    value = Long.parseLong(text);
                } catch (NumberFormatException e) {
                    // Kept as the string it was.
                }
            }
            document.put(name, value);
        }
        return document;
    }

    // ── Cosmos DB ────────────────────────────────────────────────────────────

    /**
     * A Cosmos DB container's documents. With a high water mark policy on {@code _ts}, a later run reads the
     * documents changed since the last: a query of the data source's own that takes {@code @HighWaterMark} filters
     * them itself, any other is filtered here, and a document without {@code _ts} is always read. A query ordered by
     * {@code _ts} (the default one is, and {@code assumeOrderByHighWaterMarkColumn} says so for any) lets a run that
     * stops keep the progress of its batches before, as Learn describes.
     */
    private Read readCosmos(DataSource source, Map<String, Object> configuration, String mark) {
        SearchConnectionStrings.Cosmos named = SearchConnectionStrings.cosmos(source.connectionString())
                .orElseThrow(() -> new Unavailable("The data source's connection string names no Cosmos DB"
                        + " account."));
        if (named.database() == null || named.database().isBlank()) {
            throw new Unavailable("The data source's connection string names no database: add 'Database=...'.");
        }
        boolean own = source.query() != null && !source.query().isBlank();
        String query = own ? source.query() : DEFAULT_COSMOS_QUERY;
        boolean byTimestamp = SearchDataSources.HIGH_WATER_MARK_POLICY.equals(source.changePolicy().get("@odata.type"))
                && COSMOS_TS.equals(source.changePolicy().get("highWaterMarkColumnName"));
        boolean ordered = byTimestamp && (!own || ORDERED_BY_TS.matcher(query).matches()
                || Boolean.TRUE.equals(configuration.get("assumeOrderByHighWaterMarkColumn")));
        long since = mark == null || !byTimestamp ? Long.MIN_VALUE : parseLong(mark);
        boolean filtersItself = query.contains("@HighWaterMark");
        List<Map<String, Object>> parameters = new ArrayList<>();
        if (filtersItself) {
            parameters.add(Map.of("name", "@HighWaterMark", "value", since == Long.MIN_VALUE ? 0 : since));
        }
        List<Object> documents;
        try {
            documents = cosmos.query(named.account(), named.database(), source.container(), query,
                    List.copyOf(parameters)).orElseThrow(() -> new Unavailable("The container '"
                    + source.container() + "' does not exist in database '" + named.database() + "' of Cosmos DB"
                    + " account '" + named.account() + "'."));
        } catch (IllegalArgumentException e) {
            throw new Unavailable("The data source's query cannot run: " + e.getMessage());
        }
        long newest = since;
        List<Item> items = new ArrayList<>();
        for (Object result : documents) {
            if (!(result instanceof Map<?, ?> map)) {
                continue;
            }
            Map<String, Object> document = new LinkedHashMap<>(SearchVectors.cast(map));
            Long ts = document.get(COSMOS_TS) instanceof Number number ? number.longValue() : null;
            // _ts counts whole seconds, so the second of the mark is read again (Learn's _ts >= @HighWaterMark): a
            // document written in that second after the last run is not missed, and one read again merges.
            if (byTimestamp && !filtersItself && mark != null && ts != null && ts < since) {
                continue;
            }
            if (ts != null) {
                newest = Math.max(newest, ts);
            }
            items.add(new Item(String.valueOf(document.get("id")), document, softDeleted(source, document), null,
                    null, ordered ? ts : null));
        }
        return new Read(items.iterator(), byTimestamp && newest != Long.MIN_VALUE ? Long.toString(newest) : null,
                "id", false);
    }

    private static long parseLong(String text) {
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return Long.MIN_VALUE;
        }
    }

    // ── Shared ───────────────────────────────────────────────────────────────

    /** Whether the data source's soft delete column marks an item deleted. */
    private static boolean softDeleted(DataSource source, Map<String, Object> document) {
        Map<String, Object> policy = source.deletionPolicy();
        if (!SearchDataSources.SOFT_DELETE_POLICY.equals(policy.get("@odata.type"))
                || !(policy.get("softDeleteColumnName") instanceof String column)) {
            return false;
        }
        Object value = document.get(column);
        return value != null && String.valueOf(value).equalsIgnoreCase(String.valueOf(
                policy.get("softDeleteMarkerValue")));
    }

    private static Instant instant(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static String extension(String name) {
        String last = name.contains("/") ? name.substring(name.lastIndexOf('/') + 1) : name;
        int dot = last.lastIndexOf('.');
        return dot < 0 ? "" : last.substring(dot).toLowerCase(Locale.ROOT);
    }

    /** A comma-separated list of extensions, each lower-cased with its leading dot. */
    private static Set<String> extensions(Object sent) {
        if (!(sent instanceof String text) || text.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(text.split(",")).map(String::trim).filter(part -> !part.isEmpty())
                .map(part -> (part.startsWith(".") ? part : "." + part).toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());
    }

    static String string(Map<String, Object> configuration, String name, String fallback) {
        return configuration.get(name) instanceof String text && !text.isBlank() ? text : fallback;
    }
}
