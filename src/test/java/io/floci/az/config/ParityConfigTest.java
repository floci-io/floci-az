package io.floci.az.config;

import io.floci.az.core.BannerLogger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Answers.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code floci-az.parity} and {@code floci-az.parity-overrides}: every override resolves from the level as
 * documented, the levels nest, an explicit override wins either way, and {@code auth.mode} changes nothing.
 */
@DisplayName("Parity: levels, overrides and their resolvers")
class ParityConfigTest {

    /** Every override the config declares, with the lowest level that turns it on. */
    private static final Map<String, ParityLevel> ON_FROM = Map.ofEntries(
        Map.entry("subscription-listing", ParityLevel.AZURE),
        Map.entry("strict-subscriptions", ParityLevel.STRICT),
        Map.entry("resource-group-semantics", ParityLevel.AZURE),
        Map.entry("resource-group-delete", ParityLevel.AZURE),
        Map.entry("strict-resource-groups", ParityLevel.STRICT),
        Map.entry("strict-providers", ParityLevel.STRICT),
        Map.entry("location-normalize", ParityLevel.AZURE),
        Map.entry("strict-locations", ParityLevel.STRICT),
        Map.entry("strict-names", ParityLevel.STRICT),
        Map.entry("strict-tokens", ParityLevel.STRICT),
        Map.entry("tenant-scoping", ParityLevel.AZURE),
        Map.entry("strict-search-keys", ParityLevel.STRICT),
        Map.entry("strict-storage-keys", ParityLevel.STRICT),
        Map.entry("strict-diagnostic-settings", ParityLevel.STRICT),
        Map.entry("strict-storage-access", ParityLevel.STRICT),
        Map.entry("strict-keyvault-access", ParityLevel.STRICT));

    private record Override(String name, Predicate<EmulatorConfig> resolver) {
    }

    private static final List<Override> OVERRIDES = List.of(
        new Override("subscription-listing", EmulatorConfig::subscriptionListing),
        new Override("strict-subscriptions", EmulatorConfig::strictSubscriptions),
        new Override("resource-group-semantics", EmulatorConfig::resourceGroupSemantics),
        new Override("resource-group-delete", EmulatorConfig::resourceGroupDelete),
        new Override("strict-resource-groups", EmulatorConfig::strictResourceGroups),
        new Override("strict-providers", EmulatorConfig::strictProviders),
        new Override("location-normalize", EmulatorConfig::locationNormalize),
        new Override("strict-locations", EmulatorConfig::strictLocations),
        new Override("strict-names", EmulatorConfig::strictNames),
        new Override("strict-tokens", EmulatorConfig::strictTokens),
        new Override("tenant-scoping", EmulatorConfig::tenantScoping),
        new Override("strict-search-keys", EmulatorConfig::strictSearchKeys),
        new Override("strict-storage-keys", EmulatorConfig::strictStorageKeys),
        new Override("strict-diagnostic-settings", EmulatorConfig::strictDiagnosticSettings),
        new Override("strict-storage-access", EmulatorConfig::strictStorageAccess),
        new Override("strict-keyvault-access", EmulatorConfig::strictKeyVaultAccess));

    private static EmulatorConfig config(ParityLevel level, Map<String, Boolean> explicit, String authMode) {
        return config(level, explicit, authMode, false);
    }

    private static EmulatorConfig config(ParityLevel level, Map<String, Boolean> explicit, String authMode,
                                         boolean validateTokens) {
        EmulatorConfig config = mock(EmulatorConfig.class, CALLS_REAL_METHODS);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.EntraConfig entra = mock(EmulatorConfig.EntraConfig.class);
        when(config.services()).thenReturn(services);
        when(services.entra()).thenReturn(entra);
        when(entra.validateTokens()).thenReturn(validateTokens);
        EmulatorConfig.ParityOverridesConfig overrides = mock(EmulatorConfig.ParityOverridesConfig.class);
        EmulatorConfig.AuthConfig auth = mock(EmulatorConfig.AuthConfig.class);
        when(config.parity()).thenReturn(level);
        when(config.parityOverrides()).thenReturn(overrides);
        when(config.auth()).thenReturn(auth);
        when(auth.mode()).thenReturn(authMode);
        when(overrides.subscriptionListing()).thenReturn(Optional.ofNullable(explicit.get("subscription-listing")));
        when(overrides.strictSubscriptions()).thenReturn(Optional.ofNullable(explicit.get("strict-subscriptions")));
        when(overrides.resourceGroupSemantics())
            .thenReturn(Optional.ofNullable(explicit.get("resource-group-semantics")));
        when(overrides.resourceGroupDelete()).thenReturn(Optional.ofNullable(explicit.get("resource-group-delete")));
        when(overrides.strictResourceGroups())
            .thenReturn(Optional.ofNullable(explicit.get("strict-resource-groups")));
        when(overrides.strictProviders()).thenReturn(Optional.ofNullable(explicit.get("strict-providers")));
        when(overrides.locationNormalize()).thenReturn(Optional.ofNullable(explicit.get("location-normalize")));
        when(overrides.strictLocations()).thenReturn(Optional.ofNullable(explicit.get("strict-locations")));
        when(overrides.strictNames()).thenReturn(Optional.ofNullable(explicit.get("strict-names")));
        when(overrides.strictTokens()).thenReturn(Optional.ofNullable(explicit.get("strict-tokens")));
        when(overrides.tenantScoping()).thenReturn(Optional.ofNullable(explicit.get("tenant-scoping")));
        when(overrides.strictSearchKeys()).thenReturn(Optional.ofNullable(explicit.get("strict-search-keys")));
        when(overrides.strictStorageKeys()).thenReturn(Optional.ofNullable(explicit.get("strict-storage-keys")));
        when(overrides.strictDiagnosticSettings()).thenReturn(Optional.ofNullable(explicit.get("strict-diagnostic-settings")));
        when(overrides.strictStorageAccess()).thenReturn(Optional.ofNullable(explicit.get("strict-storage-access")));
        when(overrides.strictKeyVaultAccess()).thenReturn(Optional.ofNullable(explicit.get("strict-keyvault-access")));
        return config;
    }

    private static EmulatorConfig config(ParityLevel level) {
        return config(level, Map.of(), "dev");
    }

    @Test
    void validateTokensTurnsStrictTokensOnUnlessTheOverrideSaysOtherwise() {
        assertTrue(config(ParityLevel.COMPAT, Map.of(), "dev", true).strictTokens());
        assertFalse(config(ParityLevel.COMPAT, Map.of("strict-tokens", false), "dev", true).strictTokens());
        assertFalse(config(ParityLevel.COMPAT).strictTokens());
    }

    @Test
    void validateTokensDoesNotTurnStrictKeyVaultAccessOn() {
        assertFalse(config(ParityLevel.COMPAT, Map.of(), "dev", true).strictKeyVaultAccess());
    }

    @Test
    void everyOverrideIsListedWithTheLevelThatTurnsItOn() {
        assertEquals(ON_FROM.keySet(), Set.copyOf(OVERRIDES.stream().map(Override::name).toList()));
    }

    @Test
    void anUnsetOverrideIsOnExactlyFromItsLevel() {
        for (Override override : OVERRIDES) {
            for (ParityLevel level : ParityLevel.values()) {
                assertEquals(level.includes(ON_FROM.get(override.name())), override.resolver().test(config(level)),
                    override.name() + " under parity " + level);
            }
        }
    }

    @Test
    void compatTurnsEveryOverrideOff() {
        for (Override override : OVERRIDES) {
            assertFalse(override.resolver().test(config(ParityLevel.COMPAT)), override.name());
        }
    }

    @Test
    void strictTurnsEveryOverrideOn() {
        for (Override override : OVERRIDES) {
            assertTrue(override.resolver().test(config(ParityLevel.STRICT)), override.name());
        }
    }

    @Test
    void theLevelsNest() {
        assertTrue(ParityLevel.STRICT.includes(ParityLevel.AZURE));
        assertTrue(ParityLevel.AZURE.includes(ParityLevel.COMPAT));
        assertFalse(ParityLevel.AZURE.includes(ParityLevel.STRICT));
        assertFalse(ParityLevel.COMPAT.includes(ParityLevel.AZURE));
        for (Override override : OVERRIDES) {
            for (ParityLevel lower : ParityLevel.values()) {
                for (ParityLevel higher : ParityLevel.values()) {
                    if (higher.includes(lower) && override.resolver().test(config(lower))) {
                        assertTrue(override.resolver().test(config(higher)),
                            override.name() + " on under " + lower + " but off under " + higher);
                    }
                }
            }
        }
    }

    @Test
    void anExplicitOverrideWinsEitherWay() {
        for (Override override : OVERRIDES) {
            for (ParityLevel level : ParityLevel.values()) {
                assertTrue(override.resolver().test(config(level, Map.of(override.name(), true), "dev")),
                    override.name() + "=true under " + level);
                assertFalse(override.resolver().test(config(level, Map.of(override.name(), false), "dev")),
                    override.name() + "=false under " + level);
            }
        }
    }

    @Test
    void authModeChangesNothing() {
        for (ParityLevel level : ParityLevel.values()) {
            for (Override override : OVERRIDES) {
                EmulatorConfig dev = config(level, Map.of(), "dev");
                EmulatorConfig strict = config(level, Map.of(), "strict");
                assertEquals(override.resolver().test(dev), override.resolver().test(strict),
                    override.name() + " under " + level);
                verify(strict, never()).auth();
            }
        }
    }

    @Test
    void theBannerShowsTheLevelAndOnlyTheOverridesThatDifferFromIt() {
        assertEquals("parity: compat", BannerLogger.parityLine(config(ParityLevel.COMPAT)));
        assertEquals("  (set FLOCI_AZ_PARITY=azure for Azure's ARM answers, strict to add its refusals)",
            BannerLogger.parityHint(config(ParityLevel.COMPAT)));
        assertEquals("", BannerLogger.parityHint(config(ParityLevel.AZURE)));
        assertEquals("", BannerLogger.parityHint(config(ParityLevel.STRICT)));
        assertEquals("parity: strict", BannerLogger.parityLine(config(ParityLevel.STRICT)));
        assertEquals("parity: compat  subscription-listing:true",
            BannerLogger.parityLine(config(ParityLevel.COMPAT, Map.of("subscription-listing", true), "dev")));
        assertEquals("parity: azure",
            BannerLogger.parityLine(config(ParityLevel.AZURE, Map.of("subscription-listing", true), "dev")));
        assertEquals("parity: strict  strict-subscriptions:false",
            BannerLogger.parityLine(config(ParityLevel.STRICT, Map.of("strict-subscriptions", false), "dev")));
        assertEquals("parity: compat  resource-group-delete:true",
            BannerLogger.parityLine(config(ParityLevel.COMPAT, Map.of("resource-group-delete", true), "dev")));
        assertEquals("parity: azure  resource-group-semantics:false",
            BannerLogger.parityLine(config(ParityLevel.AZURE, Map.of("resource-group-semantics", false), "dev")));
        assertEquals("parity: azure  strict-resource-groups:true",
            BannerLogger.parityLine(config(ParityLevel.AZURE, Map.of("strict-resource-groups", true), "dev")));
        assertEquals("parity: compat  strict-names:true",
            BannerLogger.parityLine(config(ParityLevel.COMPAT, Map.of("strict-names", true), "dev")));
        assertEquals("parity: strict  strict-names:false",
            BannerLogger.parityLine(config(ParityLevel.STRICT, Map.of("strict-names", false), "dev")));
    }
}
