package io.floci.az.core.auth;

import io.floci.az.core.AzureErrorResponse;
import io.floci.az.core.StoredObject;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Whether the data plane still takes writes for a storage account name. An ARM delete closes the name before it sweeps
 * the account's data and an ARM create opens it again, so nothing written during or after the delete turns up in an
 * account recreated under the name. Every other name is open, one no ARM account was ever created under included.
 *
 * <p>A write asks {@link #admits} inside the lock its service's sweep takes. One that got the lock before the sweep is
 * swept with the rest, and one that gets it later finds the name closed. The {@link Admission} is taken when the
 * request arrives, before its body is read, so a write that a delete and a recreate both overtook is refused too: it
 * was sent to the old account. Requests that only remove data are not asked: a slow Blob Batch that outlives both still
 * deletes the blobs it names from the new account. {@code admits} takes no lock, so asking it under a service's lock cannot deadlock.
 *
 * <p>Names are matched exactly, as the data plane keys its data by the name the request gives. Closed names are kept
 * in the {@value #STORE} backend, which follows the global storage mode: after a completed delete no ARM record is left
 * to tell a restarted emulator that the name is closed.
 */
@ApplicationScoped
public class StorageAccountGate implements Resettable {

    static final String STORE = "storage-account-gate";

    private static final State OPEN = new State(0, false);

    /** The account a request addressed, as it was when the request arrived. */
    public record Admission(String account, long epoch) {
    }

    /** {@code epoch} counts the changes of {@code closed}, so an admission from before a delete never matches again. */
    private record State(long epoch, boolean closed) {
        private State change(boolean toClosed) {
            return new State(epoch + 1, toClosed);
        }
    }

    private final StorageBackend<String, StoredObject> store;
    private final Map<String, State> states = new ConcurrentHashMap<>();

    @Inject
    public StorageAccountGate(StorageFactory storageFactory) {
        this.store = storageFactory.create(STORE);
        for (String account : store.keys()) {
            states.put(account, OPEN.change(true));
        }
    }

    /** Records which life of the account a request belongs to; a closed account gets one too, which is not admitted. */
    public Admission admit(String account) {
        return new Admission(account, state(account).epoch());
    }

    /**
     * Whether a write may go ahead: the account is open and was not deleted since {@code admission}. Ask it inside the
     * lock that the write shares with the account's sweep.
     */
    public boolean admits(Admission admission) {
        Objects.requireNonNull(admission, "a storage write needs the admission its request was given");
        State state = state(admission.account());
        return !state.closed() && state.epoch() == admission.epoch();
    }

    /** Refuses every write to the account from here on. Call it before the account's data is swept. */
    public synchronized void close(String account) {
        State state = state(account);
        if (state.closed()) {
            return;
        }
        store.put(account, new StoredObject(account, new byte[0], Map.of(), Instant.now(), null));
        states.put(account, state.change(true));
    }

    /** Takes writes to a closed account again. An open one is left alone, so its writes in flight still go through. */
    public synchronized void reopen(String account) {
        State state = state(account);
        if (!state.closed()) {
            return;
        }
        store.delete(account);
        states.put(account, state.change(false));
    }

    /** Opens every account. The epochs stay, so a write from before the account was closed is still refused. */
    @Override
    public synchronized void clear() {
        store.clear();
        states.replaceAll((account, state) -> state.closed() ? state.change(false) : state);
    }

    /**
     * The answer to a refused write, a 404. Azure has none to copy: a deleted account's host name no longer resolves,
     * so no request reaches the service.
     */
    public static AzureErrorResponse refusal() {
        return new AzureErrorResponse("ResourceNotFound", "The specified resource does not exist.");
    }

    private State state(String account) {
        return states.getOrDefault(account, OPEN);
    }
}
