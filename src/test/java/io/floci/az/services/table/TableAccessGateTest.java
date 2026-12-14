package io.floci.az.services.table;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TableAccessGateTest {

    @ParameterizedTest
    @ValueSource(strings = {"Tables", "Tables/", "Tables()", "Tables('name')"})
    void theTablesCollectionPathsAreTheTablesCollection(String path) {
        assertTrue(TableAccessGate.isTablesCollection(path));
    }

    @ParameterizedTest
    @ValueSource(strings = {"TablesArchive", "TablesArchive()", "TablesArchive(PartitionKey='p',RowKey='r')",
            "tables", "Table", "", "/", "$batch"})
    void otherPathsAreNotTheTablesCollection(String path) {
        assertFalse(TableAccessGate.isTablesCollection(path));
    }
}
