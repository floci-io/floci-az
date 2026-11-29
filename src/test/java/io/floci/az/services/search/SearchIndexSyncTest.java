package io.floci.az.services.search;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * How queries of indexes share the Solr collections, with Solr mocked: a query of an index waits for another of the
 * same index, never for one of another; a deleted index's collection is deleted by the delete itself, in a running
 * container only; the failed delete of a deleted index's collection is tried again without failing a query; an index deleted and created again is rebuilt; and an engine lost midway fails no other query.
 */
@DisplayName("Azure AI Search: catching up the Solr collections")
class SearchIndexSyncTest {

    private static final URI BASE = URI.create("http://localhost:41000");
    private static final Map<String, Object> DEFINITION = Map.of("name", "idx",
            "fields", List.of(Map.of("name", "id", "type", "Edm.String", "key", true, "searchable", false)));

    private SearchSolrClient client;
    private SearchChanges changes;
    private SearchIndexSync sync;
    private SearchSolrManager.Engine engine;
    private SearchSolrManager manager;

    @BeforeEach
    void mockSolr() {
        engine = new SearchSolrManager.Engine("c1", BASE, 1);
        manager = mock(SearchSolrManager.class);
        when(manager.await()).thenReturn(Optional.of(engine));
        when(manager.running()).thenReturn(Optional.of(engine));
        client = mock(SearchSolrClient.class);
        changes = new SearchChanges();
        sync = new SearchIndexSync(manager, client, changes, mock(SearchDocuments.class),
                mock(SearchSynonymMaps.class));
    }

    private String query(String index) {
        return sync.locked("c", "svc", index, () -> sync.current("c", "svc", index, DEFINITION).collection());
    }

    @Test
    void aQueryWaitsForAnotherOfTheSameIndexButNotOfAnother() throws Exception {
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> first = CompletableFuture.runAsync(() -> sync.locked("c", "svc", "a", () -> {
            inside.countDown();
            await(release);
            return null;
        }));
        await(inside);

        assertThat(query("b"), equalTo(SearchSolrSchema.collection("c", "svc", "b")));
        CompletableFuture<String> second = CompletableFuture.supplyAsync(() -> query("a"));
        Thread.sleep(200);
        assertThat(second.isDone(), is(false));

        release.countDown();
        first.get(5, TimeUnit.SECONDS);
        assertThat(second.get(5, TimeUnit.SECONDS), equalTo(SearchSolrSchema.collection("c", "svc", "a")));
    }

    @Test
    void aFailedDeleteOfADroppedCollectionIsRetriedWithoutFailingTheQuery() {
        String dropped = SearchSolrSchema.collection("c", "svc", "a");
        query("a");
        changes.indexesDropped(List.of(SearchChanges.indexId("c", "svc", "a")));
        doThrow(new SearchSolrClient.SolrError(500, "busy")).doNothing()
                .when(client).deleteCollection(BASE, dropped);

        // Once by its own build, then in the background: once failed, once retried after the next query.
        query("b");
        verify(client, timeout(5000).times(2)).deleteCollection(BASE, dropped);
        query("b");
        verify(client, timeout(5000).times(3)).deleteCollection(BASE, dropped);
        query("b");
        verify(client, after(300).times(3)).deleteCollection(BASE, dropped);
        verify(client, times(1)).createCollection(eq(BASE), eq(SearchSolrSchema.collection("c", "svc", "b")), any(),
                any());
    }

    @Test
    void aDeletedIndexsCollectionGoesWithoutAnotherQueryButADeleteNeverStartsSolr() {
        String a = SearchSolrSchema.collection("c", "svc", "a");
        String b = SearchSolrSchema.collection("c", "svc", "b");
        query("a");
        query("b");
        sync.listenForDrops();

        changes.indexesDropped(List.of(SearchChanges.indexId("c", "svc", "a")));
        // Once by its own build, once by the delete.
        verify(client, timeout(5000).times(2)).deleteCollection(BASE, a);

        when(manager.running()).thenReturn(Optional.empty());
        changes.indexesDropped(List.of(SearchChanges.indexId("c", "svc", "b")));
        verify(client, after(300).times(1)).deleteCollection(BASE, b);
        verify(manager, times(2)).await();
    }

    @Test
    void anIndexDeletedAndCreatedAgainWithTheSameDefinitionIsRebuilt() {
        String collection = SearchSolrSchema.collection("c", "svc", "a");
        query("a");

        changes.indexesDropped(List.of(SearchChanges.indexId("c", "svc", "a")));

        assertThat(query("a"), equalTo(collection));
        verify(client, times(2)).createCollection(eq(BASE), eq(collection), any(), any());
    }

    @Test
    void anEngineLostByAnotherQueryMidwayStillAnswersThisOne() {
        String collection = SearchSolrSchema.collection("c", "svc", "a");
        query("a");
        changes.documentsChanged(SearchChanges.indexId("c", "svc", "a"), List.of("gone"));
        doAnswer(invocation -> {
            sync.lost(engine);
            return null;
        }).when(client).update(eq(BASE), eq(collection), any(), any());

        assertThat(query("a"), equalTo(collection));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS), is(true));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aBuildSolrRefusedIsNotTriedAgainUntilTheIndexChanges() {
        String collection = SearchSolrSchema.collection("c", "svc", "a");
        doThrow(new SearchSolrClient.SolrError(400, "bad option")).doNothing()
                .when(client).createCollection(eq(BASE), eq(collection), any(), any());

        for (int i = 0; i < 3; i++) {
            assertThat(unavailable(() -> query("a")), is(true));
        }
        // Built once; the next two queries answered at once, without deleting and reindexing the collection.
        verify(client, times(1)).createCollection(eq(BASE), eq(collection), any(), any());

        // Another definition is built again, and this time Solr takes it.
        Map<String, Object> changed = Map.of("name", "idx", "description", "fixed",
                "fields", List.of(Map.of("name", "id", "type", "Edm.String", "key", true, "searchable", false)));
        assertThat(sync.locked("c", "svc", "a", () -> sync.current("c", "svc", "a", changed).collection()),
                equalTo(collection));
        verify(client, times(2)).createCollection(eq(BASE), eq(collection), any(), any());
    }

    @Test
    void aBuildThatFailedForAnotherReasonIsTriedAgainByTheNextQuery() {
        String collection = SearchSolrSchema.collection("c", "svc", "a");
        doThrow(new SearchSolrClient.SolrError(500, "busy")).doNothing()
                .when(client).createCollection(eq(BASE), eq(collection), any(), any());
        assertThat(unavailable(() -> query("a")), is(true));
        assertThat(query("a"), equalTo(collection));
        verify(client, times(2)).createCollection(eq(BASE), eq(collection), any(), any());
    }

    @Test
    void aSynonymMapUpdateReloadsTheCollectionWithoutSendingADocumentAgain() {
        SearchSynonymMaps maps = mock(SearchSynonymMaps.class);
        sync = new SearchIndexSync(manager, client, changes, mock(SearchDocuments.class), maps);
        Map<String, Object> definition = Map.of("name", "idx", "fields", List.of(
                Map.of("name", "id", "type", "Edm.String", "key", true, "searchable", false),
                Map.of("name", "title", "type", "Edm.String", "searchable", true, "synonymMaps", List.of("m"))));
        when(maps.etag("c", "svc", "m")).thenReturn(Optional.of("e1"), Optional.of("e2"), Optional.of("e3"));
        when(maps.find("c", "svc", "m")).thenReturn(Optional.of(new SearchSynonymMaps.Rules("a, b", "e1")),
                Optional.of(new SearchSynonymMaps.Rules("a, b, c", "e2")),
                Optional.of(new SearchSynonymMaps.Rules("a, b, c", "e3")));
        String collection = SearchSolrSchema.collection("c", "svc", "a");
        sync.locked("c", "svc", "a", () -> sync.current("c", "svc", "a", definition).collection());
        verify(client, times(1)).createCollection(eq(BASE), eq(collection), any(), any());
        clearInvocations(client);
        for (int i = 0; i < 2; i++) {
            sync.locked("c", "svc", "a", () -> sync.current("c", "svc", "a", definition).collection());
        }
        // The new rules written over their file and reloaded; the same rules again change nothing.
        verify(client, times(0)).createCollection(any(), any(), any(), any());
        verify(client, times(1)).uploadFile(eq(BASE), eq(collection), any(), eq("a, b, c\n"));
        verify(client, times(1)).reloadCollection(BASE, collection);
        verify(client, times(0)).update(any(), any(), any(), any());
        verify(client, times(0)).deleteCollection(BASE, collection);
    }

    @Test
    void aDocumentSolrRefusesIsNotRememberedSoTheNextQueryBuildsAgain() {
        String collection = SearchSolrSchema.collection("c", "svc", "a");
        doThrow(new SearchSolrClient.SolrError(400, "immense term")).doNothing()
                .when(client).update(eq(BASE), eq(collection), any(), any());
        assertThat(unavailable(() -> query("a")), is(true));
        // Unlike a refused schema: once the document is fixed or deleted, the index builds.
        assertThat(query("a"), equalTo(collection));
        verify(client, times(2)).createCollection(eq(BASE), eq(collection), any(), any());
    }

    private static boolean unavailable(Runnable query) {
        try {
            query.run();
            return false;
        } catch (SearchIndexSync.Unavailable e) {
            return true;
        }
    }
}

