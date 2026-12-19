package io.floci.az.services.apim;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.AzureServiceHandler;
import io.floci.az.core.ServiceRoutes;
import io.floci.az.core.arm.ArmProviderService;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;

import java.util.List;
import java.util.Map;
import java.util.Set;

@ApplicationScoped
public class ApiManagementHandler implements AzureServiceHandler, Resettable, ArmProviderService {

    private final ApiManagementGateway gateway;
    private final ApiManagementService service;

    private final EmulatorConfig config;


    @Inject
    public ApiManagementHandler(ApiManagementGateway gateway, ApiManagementService service, EmulatorConfig config) {
        this.config = config;
        this.gateway = gateway;
        this.service = service;
    }

    @Override
    public String getServiceType() {
        return "apim";
    }

    @Override
    public boolean enabled(String serviceType) {
        return config.services().apim().enabled();
    }


    @Override

    public ServiceRoutes routes() {
        return ServiceRoutes.builder()
                .account("-apim", "apim")
                .build();

    }

    @Override
    public Set<String> providerNamespaces() {
        return Set.of("Microsoft.ApiManagement");
    }

    @Override
    public Response handle(AzureRequest request) {
        return gateway.handle(request);
    }

    /** Its subscription-wide service list and {@code checkNameAvailability}. */
    @Override
    public boolean servesSubscriptionPaths() {
        return true;
    }

    @Override
    public Response handleArm(AzureRequest request, String path, String method, String sub) {
        return service.handleArm(request, path, method, sub);
    }

    public List<Map<String, Object>> listServices(String sub, String rg) {
        return service.listServices(sub, rg);
    }

    public List<Map<String, Object>> listSubscriptionServices(String sub) {
        return service.listSubscriptionServices(sub);
    }

    @Override
    public void clear() {
        service.clear();
    }
}
