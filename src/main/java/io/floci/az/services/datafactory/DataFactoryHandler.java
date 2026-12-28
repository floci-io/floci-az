package io.floci.az.services.datafactory;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.AzureServiceHandler;
import io.floci.az.core.ServiceRoutes;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.ArmScope;
import io.floci.az.core.arm.GlobalNameSource;
import io.floci.az.core.arm.StoreIndexSource;
import io.floci.az.core.cloud.CloudSuffix;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;

import java.util.List;
import java.util.Map;

/**
 * HTTP handler for Azure Data Factory: {@code Microsoft.DataFactory} on ARM, served by {@link DataFactoryArmService}.
 * There is no data plane, and nothing runs a pipeline.
 */
@ApplicationScoped
public class DataFactoryHandler implements AzureServiceHandler, Resettable, StoreIndexSource, GlobalNameSource {

    static final String SERVICE_TYPE = "datafactory";

    private final EmulatorConfig config;
    private final DataFactoryArmService arm;

    @Inject
    public DataFactoryHandler(EmulatorConfig config, DataFactoryArmService arm) {
        this.config = config;
        this.arm = arm;
    }

    @Override
    public String getServiceType() {
        return SERVICE_TYPE;
    }

    @Override
    public boolean enabled(String serviceType) {
        return config.services().dataFactory().enabled();
    }

    @Override
    public ServiceRoutes routes() {
        return ServiceRoutes.builder().provider(DataFactoryArmSurface.NAMESPACE).build();
    }

    @Override
    public Response handle(AzureRequest req) {
        return arm.handle(req);
    }

    @Override
    public boolean indexEnabled() {
        return config.services().dataFactory().enabled();
    }

    @Override
    public List<Map<String, Object>> indexEntries(ArmScope scope) {
        return arm.indexEntries(scope);
    }

    @Override
    public List<Claim> globalNames() {
        return arm.globalNames();
    }

    @Override
    public boolean holds(CloudSuffix suffix, String name, ArmResourceId owner) {
        return suffix == CloudSuffix.DATAFACTORY && arm.holds(name, owner);
    }

    /** Wipes every factory and what it holds: {@code POST /_floci/state/reset}. */
    @Override
    public void clear() {
        arm.clear();
    }
}
