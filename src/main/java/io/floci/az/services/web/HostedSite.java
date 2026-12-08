package io.floci.az.services.web;

import io.floci.az.core.arm.ArmResourceId;

import java.util.Map;

/**
 * What hosting a site needs from its ARM state: the site's identity and scope, whether it is running, whether it
 * accepts HTTPS only, its {@code siteConfig.linuxFxVersion} and {@code appCommandLine}, and its
 * {@code config/appsettings} and {@code config/connectionstrings} as stored.
 *
 * @param appSettings       setting name to value
 * @param connectionStrings connection string name to its {@code value} and {@code type}
 */
record HostedSite(ArmResourceId id, String name, String location, boolean running, boolean httpsOnly,
                  String linuxFxVersion, String appCommandLine, Map<String, String> appSettings,
                  Map<String, ConnectionString> connectionStrings) {

    HostedSite {
        appSettings = Map.copyOf(appSettings);
        connectionStrings = Map.copyOf(connectionStrings);
    }

    /** One {@code config/connectionstrings} entry: its value and its {@code ConnectionStringType}. */
    record ConnectionString(String value, String type) {
    }
}
