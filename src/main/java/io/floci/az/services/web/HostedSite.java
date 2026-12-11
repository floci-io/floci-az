package io.floci.az.services.web;

import io.floci.az.core.arm.ArmResourceId;

import java.util.Map;

/**
 * What hosting a site needs from its ARM state: the site's identity and scope, whether it is running, whether it
 * accepts HTTPS only, whether it is a Function App, its {@code siteConfig.linuxFxVersion} and {@code appCommandLine},
 * its {@code config/appsettings} and {@code config/connectionstrings} as stored, and the deployment its content comes
 * from.
 *
 * @param functionApp       whether the site's {@code kind} names a Function App, which the Functions data plane runs
 * @param appSettings       setting name to value
 * @param connectionStrings connection string name to its {@code value} and {@code type}
 * @param activeDeployment  the id of the site's latest successful Kudu deployment, null when it has none
 */
record HostedSite(ArmResourceId id, String name, String location, boolean running, boolean httpsOnly,
                  boolean functionApp, String linuxFxVersion, String appCommandLine, Map<String, String> appSettings,
                  Map<String, ConnectionString> connectionStrings, String activeDeployment) {

    HostedSite {
        appSettings = Map.copyOf(appSettings);
        connectionStrings = Map.copyOf(connectionStrings);
    }

    /** One {@code config/connectionstrings} entry: its value and its {@code ConnectionStringType}. */
    record ConnectionString(String value, String type) {
    }
}
