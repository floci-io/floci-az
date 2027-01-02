package io.floci.az.services.recoveryservices;

import io.floci.az.core.arm.ArmErrors;
import io.floci.az.core.arm.ArmResourceId;
import jakarta.ws.rs.core.Response;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The refusals of {@code Microsoft.RecoveryServices}, as recorded from Azure. The vault API answers with a
 * {@code target} and {@code details} that are null, the backup API with a code and a message only.
 */
final class RecoveryServicesErrors {

    static final String STORAGE_MODEL_CODE = "StorageModelModifyError";
    static final String STORAGE_MODEL_MESSAGE = "Storage Redundancy option is locked when the first machine is "
            + "registered with the vault, and cannot be modified thereafter. ";

    private RecoveryServicesErrors() {
    }

    /** ARM's own answer for a vault that does not exist, whatever was asked of it. */
    static Response vaultNotFound(ArmResourceId id) {
        return ArmErrors.notFound("The Resource '" + RecoveryServicesModels.VAULTS + "/" + id.name()
                + "' under resource group '" + id.resourceGroup()
                + "' was not found. For more details please go to https://aka.ms/ARMResourceNotFoundFix");
    }

    static Response vaultError(int status, String code, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        error.put("target", null);
        error.put("details", null);
        return Response.status(status).entity(Map.of("error", error)).type("application/json").build();
    }

    /** The vault API names the setting it refuses, not always by its name in the body. */
    static Response invalidParameter(String parameter) {
        return vaultError(400, "InvalidRestApiParameter",
                parameter + " parameter is invalid. Please provide a valid " + parameter);
    }

    static Response identityMissing() {
        return vaultError(400, "ManagedIdentityDetailsNotPresent",
                "Managed Identity details once set needs to present in subsequent PUT Request for the vault");
    }

    /** ARM's refusal of a body it cannot read. Azure's own text names the .NET type it failed to read into. */
    static Response unreadable(String reason) {
        return ArmErrors.error(400, "InvalidRequestContent",
                "The request content was invalid and could not be deserialized: '" + reason + "'.");
    }

    /** What Azure answers to an operation it does not know and to settings it cannot read. */
    static Response internalError() {
        return vaultError(500, "CloudInternalError", "Microsoft Azure Backup encountered an internal error. Wait for a "
                + "few minutes and then try the operation again. If the issue persists, please contact Microsoft "
                + "support.");
    }

    static Response invalidRequestParameter() {
        return ArmErrors.error(400, "UserErrorInvalidRequestParameter", "Parameter NO_PARAM in request is invalid. "
                + "Please provide correct value for parameter NO_PARAM");
    }

    static Response invalidPolicyInput() {
        return ArmErrors.error(400, "BMSUserErrorInvalidPolicyInput", "Input for create or update policy is not in "
                + "proper format. Please check format of parameters like schedule time, schedule days, retention time "
                + "and retention days ");
    }

    static Response invalidPolicyName() {
        return ArmErrors.error(400, "UserErrorInvalidPolicyName", "Invalid policy name. Non-ascii and special "
                + "characters are not allowed or policy name length is too short or long. Please create policy with "
                + "valid policy name and characters in range 3-150.");
    }

    static Response instantRestoreTooLong() {
        return ArmErrors.error(400, "BMSUserErrorInstantRPRetentionExceedsVaultedRetention", "Vaulted RP retention "
                + "duration for daily and weekly schedule must be more than Instant RP retention duration. Please set "
                + "the instant RP duration explicitly to a value less than vaulted retentions.");
    }

    static Response policyTypeChanged() {
        return ArmErrors.error(400, "UserErrorBMSUpdatePolicyNotSupported",
                "Update of existing policy is not supported. Please create a new policy.");
    }

    static Response retentionReduced() {
        return ArmErrors.error(400, "UserErrorModifyPolicyOrProtectionWithReducedRetentionNotSupported",
                "Reduction in retention during Policy/Protection modification is not allowed since the selected vault "
                        + "is immutable. Kindly ensure that the policy/protection modification involves only same "
                        + "retention or retention increase for an immutable vault.");
    }

    /** The {@code NO_PARAM} in these messages is Azure's. */
    static Response invalidWorkloadType() {
        return ArmErrors.error(400, "UserErrorWorkloadTypeIsInvalid", "WorkloadType is either invalid or missing in "
                + "request object. Please add correct workloadType and retry to execute operation again.");
    }

    static Response unsupportedBackupType() {
        return ArmErrors.error(400, "UserErrorUnSupportedBackupTypeFoundInPolicy", "Backuptype NO_PARAM not supported "
                + "in policy for datasourcetype NO_PARAM. Please select backuptype in policy that is supported in "
                + "dstype.");
    }

    static Response partRetentionUnsupported() {
        return ArmErrors.error(400, "BMSUserErrorPolicyRetentionInvalid", "The retention duration provided in the "
                + "backup policy is not supported. Verify the supported retention durations for different backup types "
                + "at https://aka.ms/policysupport ");
    }

    static Response logRetentionOutOfRange() {
        return ArmErrors.error(400, "UserErrorLogRetentionNotInValidRangeInPolicy", "Policy input parameter error. Log "
                + "retention not present in allowed range (minRange NO_PARAM and maxRange NO_PARAM). Please add log "
                + "retention days in between  minRange NO_PARAM and maxRange NO_PARAM and retry to create new policy.");
    }

    static Response logLongerThanFull() {
        return ArmErrors.error(400, "UserErrorLogRetentionMoreThanFullRetentionInPolicy", "Policy input parameter "
                + "error. Retention duration of Log backup is more than Full backup. Please add log retention duration "
                + "less than full retention duration value and try creating new policy.");
    }

    static Response logLongerThanDifferential() {
        return ArmErrors.error(400, "UserErrorLogRetentionMoreThanDiffRetentionInPolicy", "Policy input parameter "
                + "error. Retention duration of Log backup is more than Differential backup. Please add log retention "
                + "duration less than differential retention duration value and retry to create new policy.");
    }

    static Response policyOfAnotherWorkload() {
        return ArmErrors.error(409, "BMSUserErrorPolicyWithSameNameAlreadyExist", "Policy with the same name already "
                + "exist. Please choose a different name for the policy.");
    }

    static Response policyInUse() {
        return ArmErrors.error(400, "BMSUserErrorPolicyObjectInUse", "Unable to delete the policy because atleast one "
                + "backup item or auto protection intent has been configured with this backup policy. Ensure that none "
                + "of the backup items or auto protection intents are configured using this backup policy and then "
                + "delete the policy. Refer to https://aka.ms/policyinuse for further troubleshooting.");
    }

    /** What Azure answers for a job it does not know, although the text is about a machine. */
    static Response jobNotFound() {
        return ArmErrors.error(404, "ResourceNotFound", "Could not perform the operation as VM no longer exists. Stop "
                + "protecting virtual machine without deleting backup data. More details at "
                + "http://go.microsoft.com/fwlink/?LinkId=808124 ");
    }

    static Response invalidInput() {
        return ArmErrors.error(400, "BMSUserErrorInvalidInput",
                "Input provided for the call is invalid. Please check the required inputs");
    }

    static Response invalidProtectionRequest() {
        return ArmErrors.error(400, "BMSUserErrorInvalidConfigureProtectionRequest", "Input for configure protection "
                + "is not in proper format. Please ensure that container exists and other parameters are in valid "
                + "format");
    }

    static Response itemNotFound() {
        return ArmErrors.error(404, "BMSUserErrorDataSourceObjectNotFound", "Item not found. Selected item might have "
                + "been deleted. Please check if item is registered to the vault.");
    }

    static Response itemNameIncorrect() {
        return ArmErrors.error(400, "BMSUserErrorProtectedItemNameIncorrectFormat",
                "Protected Item name is not in the correct format.");
    }

    static Response sourceNotAnId(String sent) {
        return ArmErrors.error(400, "LinkedInvalidPropertyId", "Property id '" + sent + "' at path "
                + "'properties.sourceResourceId' is invalid. Expect fully qualified resource Id that start with "
                + "'/subscriptions/{subscriptionId}' or '/providers/{resourceProviderNamespace}/'.");
    }

    static Response policyForAnotherProvider() {
        return ArmErrors.error(400, "BMSUserErrorInvalidPolicyForGivenProvider", "Policy is not valid for given "
                + "provider type. Please choose valid policy for given provider.");
    }

    /** The backslash is Azure's. */
    static Response registeredWithAnotherVault() {
        return ArmErrors.error(409, "BMSUserErrorContainerIsAlreadyRegisteredWithAnotherVault", "Virtual machine is "
                + "already registered\\registering with another recovery services vault. Please select a different "
                + "virtual machine for registration.");
    }

    static Response itemDeleted() {
        return ArmErrors.error(400, "BMSUserErrorDataSourceInDeferredDeleteState", "This operation on a soft deleted "
                + "backup item is not allowed. Undelete the soft deleted backup item and try again.");
    }

    static Response itemNotDeleted() {
        return ArmErrors.error(400, "BMSUserErrorDeferredDeletedDataSourceObjectNotFound", "Soft deleted backup item "
                + "not found. Either the soft deleted item is permanently deleted or undeleted and recovered back as "
                + "active backup item. Please check in the list of backup items.");
    }

    /** The spelling is Azure's. */
    static Response deniedOnImmutableItem() {
        return ArmErrors.error(400, "UserErrorOperationDeniedOnImmutableItem", "The Vault and Bakcup Item is in "
                + "Immutable state where destructive operations are not supported. The Vault and Backup Item is "
                + "immutable, hence operation is denied. Refer to the documentation to learn more: "
                + "https://aka.ms/AB-ImmutableVaults-States ");
    }

    static Response notSupportedByProvider() {
        return ArmErrors.error(400, "UserErrorOperationNotSupportedByProvider", "Operation not supported by provider. "
                + "This operation is not supported by the provider, please recheck the operation and try again.");
    }

    static Response policyToDeleteNotFound() {
        return ArmErrors.error(400, "BMSUserErrorPolicyObjectNotFound",
                "Policy not found. Make sure the policy exists.");
    }

    static Response invalidManagementType() {
        return ArmErrors.error(400, "UserErrorBackupManagementTypeIsInvalid", "BackupManagementType is either invalid "
                + "or missing in request object. Please add correct backupManagementType and retry to execute "
                + "operation again.");
    }

    static Response softDeleteThroughVault() {
        return ArmErrors.error(400, "BMSUserErrorSoftDeleteUseVaultApi", "Soft delete state for this vault cannot be "
                + "modified using this API. Since the Vault API was previously used to update the soft delete property "
                + "for this vault, you must again use the Vault API to make any further changes to this property.");
    }
}
