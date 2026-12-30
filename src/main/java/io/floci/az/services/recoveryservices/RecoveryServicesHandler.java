package io.floci.az.services.recoveryservices;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.AzureServiceHandler;
import io.floci.az.core.ServiceRoutes;
import io.floci.az.core.arm.ArmScope;
import io.floci.az.core.arm.StoreIndexSource;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;

import java.util.List;
import java.util.Map;

/**
 * HTTP handler for Azure Backup: {@code Microsoft.RecoveryServices} on ARM, served by
 * {@link RecoveryServicesArmService}. Nothing backs up a machine.
 */
@ApplicationScoped
public class RecoveryServicesHandler implements AzureServiceHandler, Resettable, StoreIndexSource {

    static final String SERVICE_TYPE = "recoveryservices";

    private final EmulatorConfig config;
    private final RecoveryServicesArmService arm;

    @Inject
    public RecoveryServicesHandler(EmulatorConfig config, RecoveryServicesArmService arm) {
        this.config = config;
        this.arm = arm;
    }

    @Override
    public String getServiceType() {
        return SERVICE_TYPE;
    }

    @Override
    public boolean enabled(String serviceType) {
        return config.services().recoveryServices().enabled();
    }

    @Override
    public ServiceRoutes routes() {
        return ServiceRoutes.builder().provider(RecoveryServicesArmSurface.NAMESPACE).build();
    }

    @Override
    public Response handle(AzureRequest req) {
        return arm.handle(req);
    }

    @Override
    public boolean indexEnabled() {
        return config.services().recoveryServices().enabled();
    }

    @Override
    public List<Map<String, Object>> indexEntries(ArmScope scope) {
        return arm.indexEntries(scope);
    }

    /** Wipes every vault and its policies: {@code POST /_floci/state/reset}. */
    @Override
    public void clear() {
        arm.clear();
    }
}
