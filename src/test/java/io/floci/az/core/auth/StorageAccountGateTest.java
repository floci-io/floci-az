package io.floci.az.core.auth;

import io.floci.az.core.StoredObject;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

class StorageAccountGateTest {

    private static final String ACCOUNT = "gateacct";

    private final StorageBackend<String, StoredObject> store = new InMemoryStorage<>();
    private final StorageAccountGate gate = StorageAccountGates.over(store);

    @Test
    void anAccountNothingWasSaidAboutTakesWrites() {
        assertTrue(gate.admits(gate.admit(ACCOUNT)));
    }

    @Test
    void aClosedAccountRefusesRequestsFromBeforeAndAfterTheClose() {
        StorageAccountGate.Admission before = gate.admit(ACCOUNT);

        gate.close(ACCOUNT);

        assertFalse(gate.admits(before));
        assertFalse(gate.admits(gate.admit(ACCOUNT)));
    }

    @Test
    void aReopenedAccountTakesNewRequestsButNoneFromBeforeTheReopen() {
        StorageAccountGate.Admission beforeClose = gate.admit(ACCOUNT);
        gate.close(ACCOUNT);
        StorageAccountGate.Admission whileClosed = gate.admit(ACCOUNT);

        gate.reopen(ACCOUNT);

        assertTrue(gate.admits(gate.admit(ACCOUNT)));
        assertFalse(gate.admits(beforeClose));
        assertFalse(gate.admits(whileClosed));
    }

    @Test
    void reopeningAnOpenAccountKeepsItsWritesInFlight() {
        StorageAccountGate.Admission inFlight = gate.admit(ACCOUNT);

        gate.reopen(ACCOUNT);

        assertTrue(gate.admits(inFlight));
    }

    @Test
    void closingTwiceNeedsOneReopen() {
        gate.close(ACCOUNT);
        gate.close(ACCOUNT);

        gate.reopen(ACCOUNT);

        assertTrue(gate.admits(gate.admit(ACCOUNT)));
    }

    @Test
    void anotherAccountOrCasingStaysOpen() {
        gate.close(ACCOUNT);

        assertTrue(gate.admits(gate.admit("gateacct2")));
        assertTrue(gate.admits(gate.admit("GateAcct")));
    }

    @Test
    void aClosedAccountIsStillClosedAfterARestartAndAReopenedOneIsNot() {
        gate.close(ACCOUNT);
        gate.close("reopenedacct");
        gate.reopen("reopenedacct");

        StorageAccountGate restarted = StorageAccountGates.over(store);

        assertFalse(restarted.admits(restarted.admit(ACCOUNT)));
        assertTrue(restarted.admits(restarted.admit("reopenedacct")));
        restarted.reopen(ACCOUNT);
        assertTrue(restarted.admits(restarted.admit(ACCOUNT)));
    }

    @Test
    void aResetOpensTheAccountButStillRefusesWritesFromBeforeTheClose() {
        StorageAccountGate.Admission beforeClose = gate.admit(ACCOUNT);
        StorageAccountGate.Admission untouched = gate.admit("untouchedacct");
        gate.close(ACCOUNT);

        gate.clear();

        assertTrue(gate.admits(gate.admit(ACCOUNT)));
        assertFalse(gate.admits(beforeClose));
        assertTrue(gate.admits(untouched));
        assertEquals(0, store.keys().size());
    }

    @Test
    void aCloseThatCannotBeStoredThrowsAndLeavesTheAccountOpen() {
        StorageBackend<String, StoredObject> failing = spy(new InMemoryStorage<String, StoredObject>());
        doThrow(new IllegalStateException("store put failed")).when(failing).put(eq(ACCOUNT), any());
        StorageAccountGate unstored = StorageAccountGates.over(failing);

        assertThrows(IllegalStateException.class, () -> unstored.close(ACCOUNT));

        assertTrue(unstored.admits(unstored.admit(ACCOUNT)));
    }

    @Test
    void aWriteWithoutAnAdmissionFailsLoudly() {
        assertThrows(NullPointerException.class, () -> gate.admits(null));
    }
}
