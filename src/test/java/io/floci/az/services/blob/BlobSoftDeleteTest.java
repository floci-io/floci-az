package io.floci.az.services.blob;

import io.floci.az.core.StoredObject;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.xml.stream.XMLStreamException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BlobSoftDeleteTest {

    private static final String ACCOUNT = "softsa";
    private static final String CONTAINER = ACCOUNT + "/docs/";
    private static final String BLOB = CONTAINER + "a";

    private static final class MovingClock extends Clock {
        private Instant now = Instant.parse("2026-12-30T10:00:00Z");

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    private final MovingClock clock = new MovingClock();
    private final InMemoryStorage<String, StoredObject> store = new InMemoryStorage<>();
    private final BlobSoftDelete softDelete = new BlobSoftDelete(store, account -> false, clock);
    private final BlobVersions versions = new BlobVersions(store, softDelete);

    @BeforeEach
    void keepForSevenDays() {
        retain(7);
    }

    private void retain(int days) {
        softDelete.set(ACCOUNT, new BlobDeleteRetention(days > 0, days, false));
    }

    private void write(String name, String content, String type) {
        String key = CONTAINER + name;
        versions.write(ACCOUNT, key, store.get(key), new StoredObject(name, content.getBytes(),
                Map.of("Name", name, "BlobType", type), clock.instant(), content), Set.of());
    }

    private void delete(String key) {
        versions.deleteCurrent(ACCOUNT, key, store.get(key).orElseThrow());
    }

    private List<String> deleted() {
        return softDelete.in(CONTAINER).stream().map(deleted -> deleted.blob().etag()).sorted().toList();
    }

    @Test
    void aDeletedBlobGoesWhenItsRetentionEnds() {
        write("a", "one", "BlockBlob");
        delete(BLOB);

        assertEquals(7, softDelete.in(CONTAINER).getFirst().remainingDays());
        clock.now = clock.now.plus(Duration.ofDays(7).minusSeconds(1));
        assertEquals(0, softDelete.in(CONTAINER).getFirst().remainingDays());
        clock.now = clock.now.plusSeconds(1);
        softDelete.restore(BLOB, Optional.empty());
        assertTrue(store.get(BLOB).isEmpty());
        assertEquals(List.of(), deleted());
        assertTrue(softDelete.holds(BLOB));
        softDelete.dropExpired();
        assertFalse(softDelete.holds(BLOB));
    }

    @Test
    void aLaterPolicyDoesNotChangeWhatIsAlreadyDeleted() {
        write("a", "one", "BlockBlob");
        delete(BLOB);
        retain(1);
        write("b", "two", "BlockBlob");
        delete(CONTAINER + "b");
        retain(0);
        write("c", "three", "BlockBlob");
        delete(CONTAINER + "c");

        clock.now = clock.now.plus(Duration.ofDays(2));
        assertEquals(List.of("one"), deleted());
        softDelete.restore(BLOB, Optional.empty());
        assertEquals("one", store.get(BLOB).orElseThrow().etag());
        assertEquals(Map.of("Name", "a", "BlobType", "BlockBlob"), store.get(BLOB).orElseThrow().metadata());
    }

    @Test
    void aBlobWrittenOverADeletedOneOfItsTypeLeavesASnapshotWithTheSameEnd() {
        write("a", "one", "BlockBlob");
        delete(BLOB);
        clock.now = clock.now.plus(Duration.ofDays(3));
        write("a", "two", "BlockBlob");

        BlobSoftDelete.Deleted snapshot = softDelete.in(CONTAINER).getFirst();
        assertEquals(clock.now.toString(), snapshot.snapshot());
        assertEquals(4, snapshot.remainingDays());
        softDelete.restore(BLOB, Optional.empty());
        assertEquals("two", store.get(BLOB).orElseThrow().etag());
        assertEquals("one", store.get(snapshot.key()).orElseThrow().etag());
    }

    @Test
    void aBlobOfAnotherTypeRemovesWhatWasDeletedOfThatBlobOnly() {
        write("a", "one", "BlockBlob");
        write("a", "two", "BlockBlob");
        delete(BLOB);
        write("a:b", "other", "BlockBlob");
        delete(CONTAINER + "a:b");
        assertEquals(List.of("one", "other", "two"), deleted());

        write("a", "three", "AppendBlob");
        assertEquals(List.of("other"), deleted());
    }

    @Test
    void twoSnapshotsOfOneInstantAreBothKept() {
        write("a", "one", "BlockBlob");
        write("a", "two", "BlockBlob");
        write("a", "three", "BlockBlob");

        assertEquals(List.of("one", "two"), deleted());
    }

    @Test
    void restoringABlobLeavesOneWithALongerNameDeleted() {
        for (String name : List.of("a", "a:b")) {
            write(name, name + "1", "BlockBlob");
            write(name, name + "2", "BlockBlob");
            delete(CONTAINER + name);
        }
        softDelete.restore(BLOB, Optional.empty());

        assertEquals("a2", store.get(BLOB).orElseThrow().etag());
        assertEquals(List.of("a:b1", "a:b2"), deleted());
    }

    @Test
    void whatAStoreAlreadyHoldsIsFoundAfterARestart() {
        write("a", "one", "BlockBlob");
        delete(BLOB);

        BlobSoftDelete restarted = new BlobSoftDelete(store, account -> false, clock);
        assertEquals("one", restarted.in(CONTAINER).getFirst().blob().etag());
        clock.now = clock.now.plus(Duration.ofDays(7));
        restarted.dropExpired();
        assertFalse(restarted.holds(BLOB));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "<DeleteRetentionPolicy/>",
        "<DeleteRetentionPolicy><Days>7</Days></DeleteRetentionPolicy>",
        "<DeleteRetentionPolicy><Enabled>true</Enabled><Days>7</Days><Days>8</Days></DeleteRetentionPolicy>",
        "<DeleteRetentionPolicy><Enabled>true</Enabled><Weeks>1</Weeks></DeleteRetentionPolicy>",
        "<DeleteRetentionPolicy><Enabled><Days>7</Days></Enabled></DeleteRetentionPolicy>",
        "<DeleteRetentionPolicy><Enabled>false</Enabled></DeleteRetentionPolicy>"
                + "<DeleteRetentionPolicy><Enabled>false</Enabled></DeleteRetentionPolicy>",
        "<Logging><DeleteRetentionPolicy><Enabled>false</Enabled></DeleteRetentionPolicy></Logging>"})
    void aMalformedPolicyIsRefused(String groups) {
        assertThrows(XMLStreamException.class, () -> BlobDeleteRetention.fromXml(
                "<StorageServiceProperties>" + groups + "</StorageServiceProperties>"));
    }

    @Test
    void theDaysOfAPolicyThatIsOnAreFrom1To365() throws XMLStreamException {
        assertThrows(IllegalArgumentException.class, () -> new BlobDeleteRetention(true, 0, false));
        assertThrows(IllegalArgumentException.class, () -> new BlobDeleteRetention(true, 366, false));
        assertEquals(Optional.of(new BlobDeleteRetention(true, 365, false)), BlobDeleteRetention.fromXml(
                "<StorageServiceProperties><DeleteRetentionPolicy><Enabled>True</Enabled><Days>365</Days>"
                        + "</DeleteRetentionPolicy></StorageServiceProperties>"));
    }
}
