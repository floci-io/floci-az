package io.floci.az.services.blob;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

@RegisterForReflection
public record DataLakePathListResponse(
        List<PathEntry> paths
) {
    @RegisterForReflection
    public record PathEntry(
            String name,
            @JsonProperty("isDirectory") boolean directory,
            String lastModified,
            long contentLength,
            String owner,
            String group,
            String permissions,
            String etag,
            // A Windows file time in a string, as Azure sends it; absent for implicit directories
            @JsonInclude(JsonInclude.Include.NON_NULL) String creationTime
    ) {
    }
}
