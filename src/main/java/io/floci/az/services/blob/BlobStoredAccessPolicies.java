package io.floci.az.services.blob;

import io.floci.az.core.SignedIdentifiers;
import io.floci.az.core.StoredObject;
import io.floci.az.core.auth.StoredAccessPolicies;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import javax.xml.stream.XMLStreamException;
import java.util.Optional;

/** The stored access policies Set Container ACL keeps on a container's record. */
@ApplicationScoped
public class BlobStoredAccessPolicies implements StoredAccessPolicies {

    private static final Logger LOG = Logger.getLogger(BlobStoredAccessPolicies.class);

    private final StorageBackend<String, StoredObject> store;

    @Inject
    public BlobStoredAccessPolicies(StorageFactory storageFactory) {
        this.store = storageFactory.create("blob");
    }

    @Override
    public Optional<SignedIdentifiers.SignedIdentifier> find(String account, String container, String id) {
        if (account == null || container == null || container.isBlank()) {
            return Optional.empty();
        }
        Optional<String> xml = store.get(BlobServiceHandler.nsKey(account, container))
                .map(record -> record.metadata().get(BlobServiceHandler.SIGNED_IDENTIFIERS_KEY));
        if (xml.isEmpty()) {
            return Optional.empty();
        }
        try {
            return SignedIdentifiers.parse(xml.get()).stream()
                    .filter(identifier -> id.equals(identifier.id()))
                    .findFirst();
        } catch (XMLStreamException e) {
            LOG.debugv("Ignoring unreadable stored access policies on {0}/{1}: {2}",
                    account, container, e.getMessage());
            return Optional.empty();
        }
    }
}
