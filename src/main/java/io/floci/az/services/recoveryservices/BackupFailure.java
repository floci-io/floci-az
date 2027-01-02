package io.floci.az.services.recoveryservices;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Why a write of a protected item failed after Azure accepted it, as its operation and its job were recorded. */
enum BackupFailure {

    VM_NOT_FOUND(400056, "AzureVMNotFound", "Azure Virtual Machine Not Found.", List.of()),
    /** The job of this one is not recorded, and so neither is its number. */
    OTHER_REGION(0, "UserErrorRegionOfChoiceNotEnabledForCrossRegionProtection", "Cross-region scenario could not "
            + "proceed: Region of Choice is disabled on the vault, or the subscription is not enrolled in the Region "
            + "of Choice.", List.of()),
    DISKS(400354, "UserErrorInvalidDiskExSettings", "Provided disk exclusion setting is invalid. Possibly there is no "
            + "disk attached to one or more of the LUN numbers mentioned in the disk inclusion/exclusion list, or no "
            + "list is provided.", List.of("Please make sure there are disks attached to all the LUN numbers added to "
            + "the list. For more information, refer https://aka.ms/ExcludeDiskFeature ")),
    TO_STANDARD_POLICY(400398, "UserErrorMigrationToStandardPolicyNotAllowed",
            "Migration from Enhanced to Standard policy is not allowed",
            List.of("For more information, refer https://aka.ms/EnhancedAzureVMPolicy."));

    private final int number;
    private final String code;
    private final String message;
    private final List<String> recommendations;

    BackupFailure(int number, String code, String message, List<String> recommendations) {
        this.number = number;
        this.code = code;
        this.message = message;
        this.recommendations = recommendations;
    }

    static BackupFailure of(String code) {
        return Arrays.stream(values()).filter(failure -> failure.code.equals(code)).findFirst().orElseThrow();
    }

    String code() {
        return code;
    }

    /** The error of the operation. */
    Map<String, Object> error() {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        return error;
    }

    /** The error of the operation's result, which has the recommendations in its message. */
    Map<String, Object> resultError() {
        Map<String, Object> error = error();
        recommendations.forEach(text -> error.merge("message", text, (all, next) -> all + " " + next));
        return error;
    }

    /** The error of the job. */
    Map<String, Object> details() {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("errorCode", number);
        details.put("errorTitle", code);
        details.put("errorString", message);
        details.put("recommendations", recommendations);
        return details;
    }
}
