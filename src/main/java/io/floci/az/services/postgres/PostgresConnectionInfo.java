package io.floci.az.services.postgres;

import io.floci.az.core.docker.HostLiterals;

/**
 * Aggregates connection string formats for a PostgreSQL flexible-server container.
 *
 * <p>Returned by the convenience endpoint
 * {@code GET /{account}-postgres/flexibleServers/{server}/connect} and embedded inside
 * server GET responses for developer convenience.
 *
 * <p>The real Azure REST API does <em>not</em> expose a connection-string endpoint —
 * clients assemble the string from {@code fullyQualifiedDomainName} and credentials.
 * This endpoint is a floci-az addition.
 *
 * <p>Connection strings use {@code sslmode=disable}, or {@code sslmode=require} when
 * {@code floci-az.services.postgres.tls-enabled} is on. Azure enforces TLS in the cloud
 * ({@code require_secure_transport=ON}); the default is a deliberate local-only divergence
 * documented in {@code docs/services/postgresql.md}.
 */
public record PostgresConnectionInfo(
        String host,
        int port,
        String jdbcUrl,
        String uri,
        String psql,
        String dotNet
) {
    /** Npgsql 6 and 7 refuse {@code Require} without the second parameter, which later versions accept and ignore. */
    private static final String NPGSQL_REQUIRE = "Require;Trust Server Certificate=true";

    /**
     * Builds connection strings for the given host/port and credentials.
     *
     * @param host      hostname — always {@code localhost} in single-node dev mode
     * @param port      the host port the PostgreSQL container is bound to
     * @param login     PostgreSQL admin login
     * @param password  PostgreSQL admin password
     * @param database  database name, or {@code null} / empty for the default {@code postgres} db
     * @param tls       whether the server accepts TLS connections
     */
    public static PostgresConnectionInfo of(String host, int port,
                                            String login, String password,
                                            String database, boolean tls) {
        // URL forms need an IPv6 literal in brackets; keyword forms (psql, CLI, .NET) take it bare
        String urlHost = HostLiterals.forUrl(host);
        String sslMode = tls ? "require" : "disable";
        String db = (database != null && !database.isBlank()) ? database : "postgres";

        String jdbc = String.format(
            "jdbc:postgresql://%s:%d/%s?user=%s&password=%s&sslmode=%s",
            urlHost, port, db, login, password, sslMode);

        String uri = String.format(
            "postgresql://%s:%s@%s:%d/%s?sslmode=%s",
            login, password, urlHost, port, db, sslMode);

        String psql = String.format(
            "psql \"host=%s port=%d dbname=%s user=%s password=%s sslmode=%s\"",
            host, port, db, login, password, sslMode);

        String dotNet = String.format(
            "Host=%s;Port=%d;Database=%s;Username=%s;Password=%s;SSL Mode=%s;",
            host, port, db, login, password, tls ? NPGSQL_REQUIRE : "Disable");

        return new PostgresConnectionInfo(host, port, jdbc, uri, psql, dotNet);
    }
}
