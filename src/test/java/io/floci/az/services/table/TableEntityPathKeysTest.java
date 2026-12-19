package io.floci.az.services.table;

import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TableEntityPathKeysTest {

    @Test
    void aPathNamesBothKeys() {
        TableServiceHandler.BatchKeys keys = TableServiceHandler.pathKeys("PartitionKey='p',RowKey='r'");

        assertEquals("p", keys.partitionKey());
        assertEquals("r", keys.rowKey());
    }

    @Test
    void anAssignmentInsideTheOtherKeysLiteralBelongsToThatLiteral() {
        TableServiceHandler.BatchKeys keys =
                TableServiceHandler.pathKeys("PartitionKey='a,RowKey=''x''',RowKey='r'");

        assertEquals("a,RowKey='x'", keys.partitionKey());
        assertEquals("r", keys.rowKey());
    }

    @Test
    void aRowKeyLiteralCanHoldPartitionKeyText() {
        TableServiceHandler.BatchKeys keys =
                TableServiceHandler.pathKeys("PartitionKey='p',RowKey='PartitionKey=''q'''");

        assertEquals("p", keys.partitionKey());
        assertEquals("PartitionKey='q'", keys.rowKey());
    }

    @Test
    void theKeysMayComeInEitherOrder() {
        TableServiceHandler.BatchKeys keys = TableServiceHandler.pathKeys("RowKey='r', PartitionKey='p'");

        assertEquals("p", keys.partitionKey());
        assertEquals("r", keys.rowKey());
    }

    @Test
    void anEmptyLiteralIsTheEmptyKeyAndNotAMissingOne() {
        TableServiceHandler.BatchKeys keys = TableServiceHandler.pathKeys("PartitionKey='',RowKey=''");

        assertEquals("", keys.partitionKey());
        assertEquals("", keys.rowKey());
        assertTrue(keys.complete());
    }

    @Test
    void aKeyThePathDoesNotNameIsMissing() {
        TableServiceHandler.BatchKeys keys = TableServiceHandler.pathKeys("PartitionKey='p'");

        assertEquals("p", keys.partitionKey());
        assertNull(keys.rowKey());
        assertFalse(keys.complete());
    }

    @Test
    void anEmptyPathNamesNoKeys() {
        TableServiceHandler.BatchKeys keys = TableServiceHandler.pathKeys("");

        assertNull(keys.partitionKey());
        assertNull(keys.rowKey());
    }

    @ParameterizedTest
    @ValueSource(strings = {"PartitionKey='p',RowKey='r", "PartitionKey=p,RowKey='r'", "PartitionKey='p' RowKey='r'",
            "PartitionKey='p',RowKey='r',", "PartitionKey='p',PartitionKey='q',RowKey='r'", "'p','r'"})
    void aTupleThatDoesNotParseNamesNoKeys(String part) {
        TableServiceHandler.BatchKeys keys = TableServiceHandler.pathKeys(part);

        assertNull(keys.partitionKey());
        assertNull(keys.rowKey());
    }

    @Test
    void aBatchUpdateTakesThePathKeysEvenWhenTheBodyNamesOthers() {
        TableServiceHandler.BatchKeys keys = TableServiceHandler.batchOperationKeys("MERGE",
                "PartitionKey='a,RowKey=''x''',RowKey='r'", Map.of("PartitionKey", "x", "RowKey", "x"));

        assertEquals("a,RowKey='x'", keys.partitionKey());
        assertEquals("r", keys.rowKey());
    }

    @Test
    void aBatchMergeWithoutPathKeysDoesNotTakeTheBodyKeys() {
        TableServiceHandler.BatchKeys keys = TableServiceHandler.batchOperationKeys("MERGE", "",
                Map.of("PartitionKey", "p", "RowKey", "r"));

        assertFalse(keys.complete());
    }

    @ParameterizedTest
    @ValueSource(strings = {"PUT", "MERGE", "PATCH", "DELETE"})
    void aBatchWriteWithNoKeyTupleIsMethodNotAllowed(String method) {
        Optional<Response> refusal = TableServiceHandler.batchTargetRefusal("acct", "probe", method, "");

        assertTrue(refusal.isPresent());
        assertEquals(405, refusal.get().getStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {"PUT", "MERGE", "PATCH", "DELETE"})
    void aBatchWriteWhoseTupleNamesOneKeyIsInvalidInput(String method) {
        Optional<Response> refusal =
                TableServiceHandler.batchTargetRefusal("acct", "probe", method, "PartitionKey='p'");

        assertTrue(refusal.isPresent());
        assertEquals(400, refusal.get().getStatus());
    }

    @Test
    void aBatchWriteWhoseTupleNamesBothKeysIsNotRefused() {
        assertTrue(TableServiceHandler.batchTargetRefusal("acct", "probe", "MERGE", "PartitionKey='p',RowKey='r'")
                .isEmpty());
        assertTrue(TableServiceHandler.batchTargetRefusal("acct", "probe", "POST", "").isEmpty());
    }

    @Test
    void onlyAPostIsABatchInsert() {
        assertTrue(TableServiceHandler.isBatchInsert("POST", ""));
        assertFalse(TableServiceHandler.isBatchInsert("PUT", ""));
    }

    @Test
    void aBatchTargetIsPercentDecodedOnceWithPathSemantics() {
        assertEquals("T(PartitionKey='a b',RowKey='100%')",
                TableServiceHandler.batchTargetPath("T(PartitionKey='a%20b',RowKey='100%25')"));
        assertEquals("T(PartitionKey='a+b',RowKey='%25')",
                TableServiceHandler.batchTargetPath("T(PartitionKey='a+b',RowKey='%2525')"));
        assertEquals("T(PartitionKey='O''Brien',RowKey='r')",
                TableServiceHandler.batchTargetPath("T(PartitionKey='O%27%27Brien',RowKey='r')"));
    }

    @Test
    void aBatchTargetLosesItsQueryBeforeItIsDecoded() {
        assertEquals("T(PartitionKey='a?b',RowKey='r')",
                TableServiceHandler.batchTargetPath("T(PartitionKey='a%3Fb',RowKey='r')?$format=json"));
    }

    @Test
    void aBatchTargetWithAMalformedEscapeIsKeptAsSent() {
        assertEquals("T(PartitionKey='100%',RowKey='r')",
                TableServiceHandler.batchTargetPath("T(PartitionKey='100%',RowKey='r')"));
    }
}
