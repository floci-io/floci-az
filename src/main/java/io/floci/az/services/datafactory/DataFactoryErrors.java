package io.floci.az.services.datafactory;

import io.floci.az.core.arm.ArmErrors;
import io.floci.az.core.arm.ArmResourceId;
import jakarta.ws.rs.core.Response;

import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The refusals of {@code Microsoft.DataFactory}, as recorded from Azure (api-version 2018-06-01). Three layers answer
 * in three shapes: ARM with a code and a message, Data Factory with a {@code target} and {@code details} beside them,
 * which are null when it has none to name, and its model binding with a problem document.
 */
final class DataFactoryErrors {

    private DataFactoryErrors() {
    }

    /** An error of Data Factory itself, with no target. */
    static Response error(int status, String code, String message) {
        return error(status, code, message, null);
    }

    /** An error of Data Factory itself, naming the resource {@code target}. */
    static Response error(int status, String code, String message, String target) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        error.put("target", target);
        error.put("details", null);
        return Response.status(status).entity(Map.of("error", error)).type("application/json").build();
    }

    /** ARM's own answer for a factory that does not exist. */
    static Response factoryNotFound(ArmResourceId id) {
        return ArmErrors.notFound("The Resource '" + DataFactoryModels.FACTORIES + "/" + id.name()
                + "' under resource group '" + id.resourceGroup()
                + "' was not found. For more details please go to https://aka.ms/ARMResourceNotFoundFix");
    }

    /** ARM's answer for a runtime of a factory that does not exist; {@code operation} is ARM's name for the request. */
    static Response parentNotFound(ArmResourceId factory, String operation) {
        return ArmErrors.error(404, "ParentResourceNotFound", "Failed to perform '" + operation
                + "' on resource(s) of type 'factories/integrationRuntimes', because the parent resource '"
                + factory.id() + "' could not be found.");
    }

    /** A runtime or managed virtual network its existing factory does not hold. */
    static Response childNotFound(String target) {
        return error(404, "NotFound", "The document could not be retrieved because it does not exist.", target);
    }

    static Response invalidName(String name) {
        return error(400, "InvalidName", "Name: '" + name + "' is not a valid name. For Data Factory naming "
                + "restrictions, please see http://msdn.microsoft.com/library/dn835027.aspx. ");
    }

    /** The conflict of a factory. */
    static Response etagConflict(String name) {
        return error(412, "EntityUpdateFailedOnPrecondition", etagConflictMessage(name));
    }

    /** The conflict of a managed virtual network, which has a code of its own and names the resource. */
    static Response childEtagConflict(String name, String target) {
        return error(412, "PreconditionFailed", etagConflictMessage(name), target);
    }

    private static String etagConflictMessage(String name) {
        return "The document '" + name + "' could not be updated because of etag conflict.";
    }

    /** ARM's refusal of a body it cannot read. Azure's own text names the .NET type it failed to read into. */
    static Response unreadable(String reason) {
        return ArmErrors.error(400, "InvalidRequestContent",
                "The request content was invalid and could not be deserialized: '" + reason + "'.");
    }

    static Response invalidPropertyValue(String name) {
        return error(400, "InvalidPropertyValue", "Invalid value for property '" + name + "'");
    }

    /** Azure's own text goes on with the .NET type it failed to read into. */
    static Response invalidEncryption(String path) {
        return error(400, "InvalidEncryptionProperty", "Invalid encryption request property. Path '" + path + "'.");
    }

    static Response encryptionRemoved() {
        return error(400, "RemovedCMKToExistingFactory",
                "Update factory failed. You cannot remove CMK settings to existing factory");
    }

    /**
     * The problem document of model binding, with the message of each property it could not read. Azure's messages end
     * with the line and position of the value in the body, which are not reproduced.
     */
    static Response validation(Map<String, String> messages) {
        Map<String, Object> errors = new TreeMap<>();
        messages.forEach((path, message) -> errors.put(path, List.of(message)));
        Map<String, Object> problem = new LinkedHashMap<>();
        problem.put("errors", errors);
        problem.put("type", "https://tools.ietf.org/html/rfc9110#section-15.5.1");
        problem.put("title", "One or more validation errors occurred.");
        problem.put("status", 400);
        problem.put("traceId", "00-" + randomHex(16) + "-" + randomHex(8) + "-00");
        return Response.status(400).entity(problem).type("application/problem+json").build();
    }

    private static String randomHex(int length) {
        byte[] bytes = new byte[length];
        ThreadLocalRandom.current().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
