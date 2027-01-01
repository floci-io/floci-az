package io.floci.az.services.blob;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.dataformat.xml.annotation.JacksonXmlElementWrapper;
import tools.jackson.dataformat.xml.annotation.JacksonXmlProperty;
import tools.jackson.dataformat.xml.annotation.JacksonXmlRootElement;

import java.util.List;
import java.util.Map;

public class BlobModels {

    @RegisterForReflection
    @JacksonXmlRootElement(localName = "EnumerationResults")
    public record ContainerListResponse(
        @JacksonXmlProperty(localName = "ServiceEndpoint", isAttribute = true) String ServiceEndpoint,
        @JacksonXmlProperty(localName = "Prefix") String Prefix,
        @JacksonXmlProperty(localName = "Marker") String Marker,
        @JacksonXmlProperty(localName = "MaxResults") Integer MaxResults,
        @JacksonXmlElementWrapper(localName = "Containers")
        @JacksonXmlProperty(localName = "Container")
        List<ContainerItem> Containers,
        @JacksonXmlProperty(localName = "NextMarker") String NextMarker
    ) {}

    /** A listed container; {@code Metadata} is left out unless the request asked for it with {@code include=metadata}. */
    @RegisterForReflection
    public record ContainerItem(
        @JacksonXmlProperty(localName = "Name") String Name,
        @JacksonXmlProperty(localName = "Properties") ContainerProperties Properties,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JacksonXmlProperty(localName = "Metadata") Map<String, String> Metadata
    ) {}

    /**
     * A listed container's properties; {@code LeaseDuration} is left out unless the container is leased and
     * {@code PublicAccess} when it is private.
     */
    @RegisterForReflection
    public record ContainerProperties(
        @JacksonXmlProperty(localName = "Last-Modified") String LastModified,
        @JacksonXmlProperty(localName = "Etag") String Etag,
        @JacksonXmlProperty(localName = "LeaseStatus") String LeaseStatus,
        @JacksonXmlProperty(localName = "LeaseState") String LeaseState,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JacksonXmlProperty(localName = "LeaseDuration") String LeaseDuration,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JacksonXmlProperty(localName = "PublicAccess") String PublicAccess
    ) {}

    @RegisterForReflection
    public record BlobPrefix(
        @JacksonXmlProperty(localName = "Name") String Name
    ) {}

    @RegisterForReflection
    public record BlobItem(
        @JacksonXmlProperty(localName = "Name") String Name,
        @JacksonXmlProperty(localName = "Snapshot") String Snapshot,
        @JacksonXmlProperty(localName = "VersionId") String VersionId,
        @JacksonXmlProperty(localName = "IsCurrentVersion") Boolean IsCurrentVersion,
        @JacksonXmlProperty(localName = "Deleted") Boolean Deleted,
        @JacksonXmlProperty(localName = "Properties") BlobProperties Properties,
        @JacksonXmlProperty(localName = "Metadata") Map<String, String> Metadata
    ) {}

    @RegisterForReflection
    public record BlobProperties(
        @JacksonXmlProperty(localName = "Last-Modified") String LastModified,
        @JacksonXmlProperty(localName = "Etag") String Etag,
        @JacksonXmlProperty(localName = "Content-Length") Long ContentLength,
        @JacksonXmlProperty(localName = "Content-Type") String ContentType,
        @JacksonXmlProperty(localName = "BlobType") String BlobType,
        @JacksonXmlProperty(localName = "AccessTier") String AccessTier,
        @JacksonXmlProperty(localName = "AccessTierInferred") Boolean AccessTierInferred,
        @JacksonXmlProperty(localName = "AccessTierChangeTime") String AccessTierChangeTime,
        @JacksonXmlProperty(localName = "DeletedTime") String DeletedTime,
        @JacksonXmlProperty(localName = "RemainingRetentionDays") Long RemainingRetentionDays
    ) {}

    /** One entry in a GetBlockList response. */
    @RegisterForReflection
    public record BlockItem(
        @JacksonXmlProperty(localName = "Name") String Name,
        @JacksonXmlProperty(localName = "Size") Long Size
    ) {}

    /** Response body for GET ?comp=blocklist. */
    @RegisterForReflection
    @JacksonXmlRootElement(localName = "BlockList")
    public record BlockListResponse(
        @JacksonXmlElementWrapper(localName = "CommittedBlocks")
        @JacksonXmlProperty(localName = "Block")
        List<BlockItem> CommittedBlocks,
        @JacksonXmlElementWrapper(localName = "UncommittedBlocks")
        @JacksonXmlProperty(localName = "Block")
        List<BlockItem> UncommittedBlocks
    ) {}
}
