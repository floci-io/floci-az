// Azure AI Search compatibility test: index management, documents, queries, synonyms, analysis and indexers.
//
// Creates a search service through the ARM management plane, reads its admin key,
// manages indexes on the service's data plane with SearchIndexClient, and searches them
// with SearchClient; the emulator's Solr sidecar runs the queries.

import {
  AzureKeyCredential,
  SearchIndex,
  SearchIndexClient,
  SearchIndexerClient,
  SearchIndexerStatus,
} from "@azure/search-documents";

const BASE = process.env.FLOCI_AZ_ENDPOINT ?? "http://localhost:4577";
const SUB = process.env.FLOCI_AZ_SUBSCRIPTION ?? "00000000-0000-0000-0000-000000000001";
const SERVICE = "sdk-test-search-node";
const ARM_API = "2025-05-01";
const ARM_SERVICE =
  `${BASE}/subscriptions/${SUB}/resourceGroups/sdk-test-rg-search-node` +
  `/providers/Microsoft.Search/searchServices/${SERVICE}`;
const HEADERS = { Authorization: "Bearer fake", "Content-Type": "application/json" };

let client: SearchIndexClient;
let indexers: SearchIndexerClient;

function hotels(name: string): SearchIndex {
  return {
    name,
    fields: [
      { name: "hotelId", type: "Edm.String", key: true },
      { name: "hotelName", type: "Edm.String", searchable: true, sortable: true },
      { name: "rating", type: "Edm.Double", searchable: false, filterable: true, facetable: true },
      { name: "tags", type: "Collection(Edm.String)", searchable: true, filterable: true },
      {
        name: "address",
        type: "Edm.ComplexType",
        fields: [
          { name: "street", type: "Edm.String", searchable: true },
          { name: "city", type: "Edm.String", filterable: true },
        ],
      },
      {
        name: "embedding",
        type: "Collection(Edm.Single)",
        searchable: true,
        vectorSearchDimensions: 4,
        vectorSearchProfileName: "vector-profile",
      },
    ],
    corsOptions: { allowedOrigins: ["*"], maxAgeInSeconds: 60 },
    suggesters: [{ name: "sg", searchMode: "analyzingInfixMatching", sourceFields: ["hotelName"] }],
    vectorSearch: {
      profiles: [{ name: "vector-profile", algorithmConfigurationName: "hnsw" }],
      algorithms: [{ name: "hnsw", kind: "hnsw" }],
    },
  };
}

async function statusOf(call: Promise<unknown>): Promise<number | undefined> {
  try {
    await call;
  } catch (error) {
    return (error as { statusCode?: number }).statusCode;
  }
  return undefined;
}

async function indexNames(): Promise<string[]> {
  const names: string[] = [];
  for await (const name of client.listIndexesNames()) names.push(name);
  return names;
}

beforeAll(async () => {
  const created = await fetch(`${ARM_SERVICE}?api-version=${ARM_API}`, {
    method: "PUT",
    headers: HEADERS,
    body: JSON.stringify({ location: "eastus", sku: { name: "basic" } }),
  });
  expect([200, 201]).toContain(created.status);
  const keys = await fetch(`${ARM_SERVICE}/listAdminKeys?api-version=${ARM_API}`, {
    method: "POST",
    headers: HEADERS,
  });
  expect(keys.status).toBe(200);
  const { primaryKey } = (await keys.json()) as { primaryKey: string };

  client = new SearchIndexClient(`${BASE}/${SERVICE}-search`, new AzureKeyCredential(primaryKey), {
    allowInsecureConnection: true,
  });
  indexers = new SearchIndexerClient(`${BASE}/${SERVICE}-search`, new AzureKeyCredential(primaryKey), {
    allowInsecureConnection: true,
  });
  for (const name of await indexNames()) await client.deleteIndex(name);
});

afterAll(async () => {
  // A failed delete would leave the service behind for the next run, so it fails the suite.
  const deleted = await fetch(`${ARM_SERVICE}?api-version=${ARM_API}`, { method: "DELETE", headers: HEADERS });
  expect([200, 204]).toContain(deleted.status);
});

test("an index is created, read back with its fields and sections, listed and deleted", async () => {
  const created = await client.createIndex(hotels("hotels-create"));
  expect(created.name).toBe("hotels-create");
  expect(created.etag).toBeTruthy();

  const fetched = await client.getIndex("hotels-create");
  const fields = fetched.fields as Array<Record<string, any>>;
  expect(fields.map((field) => field.name)).toEqual([
    "hotelId", "hotelName", "rating", "tags", "address", "embedding",
  ]);
  expect(fields[0].key).toBe(true);
  expect(fields[1].searchable).toBe(true);
  expect(fields[1].sortable).toBe(true);
  expect(fields[2].searchable).toBe(false);
  expect(fields[3].type).toBe("Collection(Edm.String)");
  expect(fields[4].fields.map((sub: { name: string }) => sub.name)).toEqual(["street", "city"]);
  expect(fields[5].vectorSearchDimensions).toBe(4);
  expect(fields[5].vectorSearchProfileName).toBe("vector-profile");
  expect(fetched.corsOptions?.allowedOrigins).toEqual(["*"]);
  expect(fetched.suggesters?.[0].sourceFields).toEqual(["hotelName"]);
  expect(fetched.vectorSearch?.profiles?.[0].algorithmConfigurationName).toBe("hnsw");
  expect(fetched.etag).toBe(created.etag);

  await client.createIndex(hotels("hotels-another"));
  const names = await indexNames();
  expect(names).toEqual(expect.arrayContaining(["hotels-another", "hotels-create"]));
  expect(names.indexOf("hotels-another")).toBeLessThan(names.indexOf("hotels-create"));
  const listed: SearchIndex[] = [];
  for await (const index of client.listIndexes()) listed.push(index);
  expect(listed.find((index) => index.name === "hotels-another")?.fields).toHaveLength(6);

  await client.deleteIndex("hotels-another");
  expect(await indexNames()).not.toContain("hotels-another");
  expect(await statusOf(client.getIndex("hotels-another"))).toBe(404);
});

test("creating a name that is taken is a 400", async () => {
  await client.createIndex(hotels("hotels-twice"));

  // Azure answers 400 ResourceNameAlreadyInUse here, not 409.
  expect(await statusOf(client.createIndex(hotels("hotels-twice")))).toBe(400);
});

test("createOrUpdate adds a field under onlyIfUnchanged, refuses to change one, and the ETag guards a delete", async () => {
  const first = await client.createIndex(hotels("hotels-etag"));
  // An update that changes nothing keeps the ETag, as on Azure, so this one adds a field.
  first.fields.push({ name: "stars", type: "Edm.Int32", filterable: true });
  const second = await client.createOrUpdateIndex(first, { onlyIfUnchanged: true });
  expect(second.fields).toHaveLength(7);
  expect(second.etag).not.toBe(first.etag);

  // The first copy is stale now.
  expect(await statusOf(client.createOrUpdateIndex(first, { onlyIfUnchanged: true }))).toBe(412);
  expect(await statusOf(client.deleteIndex(first, { onlyIfUnchanged: true }))).toBe(412);

  // An existing field cannot change its type.
  const retyped = { ...second, fields: [...second.fields] };
  retyped.fields[2] = { name: "rating", type: "Edm.Int32" };
  expect(await statusOf(client.createOrUpdateIndex(retyped))).toBe(400);

  await client.deleteIndex(second, { onlyIfUnchanged: true });
  expect(await statusOf(client.getIndex("hotels-etag"))).toBe(404);
});

test("index and service statistics deserialize", async () => {
  await client.createIndex(hotels("hotels-stats"));

  const stats = await client.getIndexStatistics("hotels-stats");
  expect(stats.documentCount).toBe(0);
  expect(stats.storageSize).toBe(0);

  const service = await client.getServiceStatistics();
  expect(service.counters.indexCounter.usage).toBeGreaterThanOrEqual(1);
  // The index quota of the basic SKU the service was created with.
  expect(service.counters.indexCounter.quota).toBe(15);
  expect(service.limits.maxFieldsPerIndex).toBe(1000);
});

interface Hotel {
  hotelId: string;
  hotelName?: string | null;
  rating?: number | null;
  tags?: string[];
  address?: { street?: string | null; city?: string | null } | null;
  embedding?: number[];
  opened?: string | Date | null;
  location?: { type: string; coordinates: number[] } | null;
  description?: string;
  textVector?: number[];
}

test("documents are uploaded, read back, selected and counted", async () => {
  await client.createIndex(hotels("hotels-docs"));
  const docs = client.getSearchClient<Hotel>("hotels-docs");

  const uploaded = await docs.uploadDocuments([
    { hotelId: "1", hotelName: "Fancy", rating: 4.5, tags: ["pool"], address: { street: "Main", city: "Helsinki" },
      embedding: [0.1, 0.2, 0.3, 0.4] },
    { hotelId: "2", hotelName: "Plain", rating: 2.0 },
  ]);
  expect(uploaded.results.map((r) => [r.key, r.succeeded, r.statusCode])).toEqual([["1", true, 201], ["2", true, 201]]);

  const fetched = await docs.getDocument("1");
  expect(fetched.hotelName).toBe("Fancy");
  expect(fetched.address).toEqual({ street: "Main", city: "Helsinki" });
  // A vector field is not retrievable unless the index says so.
  expect(fetched.embedding).toBeUndefined();
  expect((await docs.getDocument("2")).tags).toEqual([]);
  const selected = await docs.getDocument("1", { selectedFields: ["hotelName"] });
  expect(selected.hotelName).toBe("Fancy");
  expect(Object.keys(selected)).not.toContain("rating");
  expect(await docs.getDocumentsCount()).toBe(2);
  expect(await statusOf(docs.getDocument("missing"))).toBe(404);
});

test("a merge keeps what it does not send, and a missing key fails alone with 207", async () => {
  await client.createIndex(hotels("hotels-merge"));
  const docs = client.getSearchClient<Hotel>("hotels-merge");
  await docs.uploadDocuments([{ hotelId: "1", hotelName: "Fancy", rating: 4.5, address: { street: "Main", city: "Helsinki" } }]);

  await docs.mergeDocuments([{ hotelId: "1", rating: 5.0, address: { city: "Turku" } }]);
  const fetched = await docs.getDocument("1");
  expect(fetched.hotelName).toBe("Fancy");
  expect(fetched.address).toEqual({ street: "Main", city: "Turku" });

  const upserted = await docs.mergeOrUploadDocuments([{ hotelId: "1", hotelName: "Fancier" }, { hotelId: "3", hotelName: "New" }]);
  expect(upserted.results.map((r) => r.statusCode)).toEqual([200, 201]);

  const mixed = await docs.mergeDocuments([{ hotelId: "3", rating: 1.0 }, { hotelId: "missing", rating: 1.0 }]);
  expect(mixed.results.map((r) => [r.key, r.succeeded, r.statusCode])).toEqual([["3", true, 200], ["missing", false, 404]]);
  expect(mixed.results[1].errorMessage).toBe("Document not found.");

  const deleted = await docs.deleteDocuments("hotelId", ["1", "never"]);
  expect(deleted.results.map((r) => r.statusCode)).toEqual([200, 200]);
  expect(await docs.getDocumentsCount()).toBe(1);
});

describe("queries", () => {
  // One index for every query test, loaded once.
  beforeAll(async () => {
    const index = hotels("hotels-query");
    index.fields.push(
      { name: "opened", type: "Edm.DateTimeOffset", filterable: true, sortable: true, facetable: true },
      { name: "location", type: "Edm.GeographyPoint", filterable: true, sortable: true },
      { name: "description", type: "Edm.String", searchable: true },
      { name: "textVector", type: "Collection(Edm.Single)", searchable: true, vectorSearchDimensions: 8,
        vectorSearchProfileName: "vectorized" },
    );
    index.vectorSearch = {
      profiles: [
        { name: "vector-profile", algorithmConfigurationName: "hnsw" },
        { name: "vectorized", algorithmConfigurationName: "hnsw", vectorizerName: "openai" },
      ],
      algorithms: [{ name: "hnsw", kind: "hnsw" }],
      vectorizers: [{ vectorizerName: "openai", kind: "azureOpenAI", parameters: {
        resourceUrl: "https://example.openai.azure.com", deploymentId: "embed", modelName: "text-embedding-3-small" } }],
    };
    index.semanticSearch = {
      configurations: [{ name: "sem", prioritizedFields: {
        titleField: { name: "hotelName" }, contentFields: [{ name: "description" }] } }],
    };
    await client.createIndex(index);
    const docs = client.getSearchClient<Hotel>("hotels-query");
    const paged: Hotel[] = Array.from({ length: 60 }, (_, i) => ({ hotelId: `p${i}`, hotelName: "Paged inn" }));
    await docs.uploadDocuments([
      { hotelId: "1", hotelName: "Fancy seaside hotel", rating: 4.5, tags: ["pool", "wifi"],
        address: { street: "Harbour road", city: "Helsinki" }, opened: "2020-05-01T00:00:00Z",
        location: { type: "Point", coordinates: [24.94, 60.17] },
        description: "A quiet hotel by the harbour. Every room looks over the sea.", embedding: [1, 0, 0, 0],
        textVector: [1, 0, 0, 0, 0, 0, 0, 0] },
      { hotelId: "2", hotelName: "Plain hotel", rating: 2.0, tags: ["wifi"], opened: "2021-06-01T00:00:00Z",
        description: "Cheap beds in the city centre.", embedding: [0.6, 0.8, 0, 0],
        textVector: [0, 1, 0, 0, 0, 0, 0, 0] },
      { hotelId: "3", hotelName: "Fancy resort", rating: 5.0, tags: ["spa"], opened: "2022-07-01T00:00:00Z",
        location: { type: "Point", coordinates: [2.35, 48.85] },
        description: "A resort on the hill, far from the harbour.", embedding: [0, 1, 0, 0],
        textVector: [0, 0, 1, 0, 0, 0, 0, 0] },
      ...paged,
    ]);
    // The first query waits for the Solr sidecar, which a cold Docker may still be pulling.
    for await (const result of (await docs.search("*", { top: 1 })).results) expect(result).toBeTruthy();
  }, 180_000);

  async function ids(results: AsyncIterable<{ document: Hotel }>): Promise<string[]> {
    const found: string[] = [];
    for await (const result of results) found.push(result.document.hotelId);
    return found;
  }

  test("a search ranks, counts, selects, highlights and pages", async () => {
    const docs = client.getSearchClient<Hotel>("hotels-query");
    const answer = await docs.search("fancy", { includeTotalCount: true, select: ["hotelId", "hotelName"] });
    const hits: Array<{ score: number; document: Record<string, unknown> }> = [];
    for await (const result of answer.results) hits.push(result);
    expect(answer.count).toBe(2);
    expect(hits.map((hit) => hit.document.hotelId).sort()).toEqual(["1", "3"]);
    expect(hits.every((hit) => hit.score > 0)).toBe(true);
    expect(Object.keys(hits[0].document)).not.toContain("rating");
    const street = await docs.search("harbour", { searchFields: ["address/street"] });
    expect(await ids(street.results)).toEqual(["1"]);

    expect(await ids((await docs.search("fancy hotel", { searchMode: "all" })).results)).toEqual(["1"]);
    const fuzzy = await docs.search("hotelName:fanci~1", { queryType: "full" });
    expect((await ids(fuzzy.results)).sort()).toEqual(["1", "3"]);
    const highlighted = await docs.search("seaside", { highlightFields: "hotelName" });
    for await (const result of highlighted.results) {
      expect(result.highlights?.hotelName).toEqual(["Fancy <em>seaside</em> hotel"]);
    }

    // Sixty results take two pages: the SDK follows the next page parameters.
    const paged = await docs.search("paged", { includeTotalCount: true });
    expect(paged.count).toBe(60);
    expect(await ids(paged.results)).toHaveLength(60);
  });

  test("a search filters, sorts and facets", async () => {
    const docs = client.getSearchClient<Hotel>("hotels-query");
    const pool = await docs.search("*", { filter: "rating ge 4 and tags/any(t: t eq 'pool')" });
    expect(await ids(pool.results)).toEqual(["1"]);
    const ordered = await docs.search("*", { filter: "opened ne null", orderBy: ["opened desc"] });
    expect(await ids(ordered.results)).toEqual(["3", "2", "1"]);
    const near = await docs.search("*", { filter: "geo.distance(location, geography'POINT(24.9 60.2)') lt 10" });
    expect(await ids(near.results)).toEqual(["1"]);

    const faceted = await docs.search("*", { facets: ["rating,values:3", "opened,interval:year"], top: 0 });
    expect(faceted.facets?.rating.map((b) => [b.from, b.to, b.count])).toEqual([[undefined, 3, 1], [3, undefined, 2]]);
    expect(faceted.facets?.opened.map((b) => b.count)).toEqual([1, 1, 1]);
  });

  test("suggest and autocomplete use the index's suggester", async () => {
    const docs = client.getSearchClient<Hotel>("hotels-query");
    const suggested = await docs.suggest("fancy se", "sg", { highlightPreTag: "<b>", highlightPostTag: "</b>" });
    expect(suggested.results.map((r) => [r.text, r.document.hotelId])).toEqual([
      ["<b>Fancy</b> <b>seaside</b> hotel", "1"]]);
    const filtered = await docs.suggest("fancy", "sg", { filter: "rating ge 5" });
    expect(filtered.results.map((r) => r.document.hotelId)).toEqual(["3"]);

    const completed = await docs.autocomplete("fa", "sg");
    expect(completed.results.map((r) => [r.text, r.queryPlusText])).toEqual([["fancy", "fancy"]]);
    const pairs = await docs.autocomplete("fancy", "sg", { autocompleteMode: "twoTerms" });
    expect(pairs.results.map((r) => r.text)).toEqual(["fancy resort", "fancy seaside"]);
  });

  test("vector and semantic queries rank as Azure's do", async () => {
    const docs = client.getSearchClient<Hotel>("hotels-query");
    // A cosine match scores 1 / (2 - cosine), as Azure's recordings show.
    const nearest: Array<{ id: string; score: number }> = [];
    const vector = await docs.search(undefined, { select: ["hotelId"], vectorSearchOptions: { queries: [
      { kind: "vector", vector: [1, 0, 0, 0], kNearestNeighborsCount: 2, fields: ["embedding"] }] } });
    for await (const result of vector.results) nearest.push({ id: result.document.hotelId, score: result.score });
    expect(nearest.map((hit) => hit.id)).toEqual(["1", "2"]);
    expect(nearest[0].score).toBeCloseTo(1.0, 6);
    expect(nearest[1].score).toBeCloseTo(1 / 1.4, 6);
    // Text is vectorized by the field's vectorizer (the emulator's mock).
    expect(await ids((await docs.search(undefined, { vectorSearchOptions: { queries: [
      { kind: "text", text: "sea view", kNearestNeighborsCount: 3, fields: ["textVector"] }] } })).results))
      .toHaveLength(3);

    const semantic = await docs.search("Is there a quiet hotel by the harbour?", {
      queryType: "semantic",
      select: ["hotelId"],
      semanticSearchOptions: { configurationName: "sem", answers: { answerType: "extractive" },
        captions: { captionType: "extractive" } },
    });
    const ranked = [];
    for await (const result of semantic.results) ranked.push(result);
    expect(ranked[0].document.hotelId).toBe("1");
    expect(ranked[0].rerankerScore).toBeGreaterThan(0);
    expect(ranked[0].rerankerScore).toBeLessThanOrEqual(4);
    expect(ranked[0].captions?.[0].text?.startsWith("A quiet hotel by the harbour.")).toBe(true);
    expect(semantic.answers?.map((answer) => [answer.key, answer.text]))
      .toEqual([["1", "A quiet hotel by the harbour."]]);
  });
});

test("a synonym map expands searches, and analysis breaks a text into tokens", async () => {
  const created = await client.createSynonymMap({ name: "amenities", synonyms: ["wifi, internet"] });
  expect(created.etag).toBeTruthy();
  expect(await client.listSynonymMapsNames()).toContain("amenities");

  await client.createIndex({
    name: "hotels-synonyms",
    fields: [
      { name: "hotelId", type: "Edm.String", key: true },
      { name: "hotelName", type: "Edm.String", searchable: true, synonymMapNames: ["amenities"] },
    ],
  });
  const docs = client.getSearchClient<{ hotelId: string; hotelName: string }>("hotels-synonyms");
  await docs.uploadDocuments([
    { hotelId: "1", hotelName: "Free wifi" },
    { hotelId: "2", hotelName: "Quiet inn" },
  ]);
  const found = async (text: string): Promise<string[]> => {
    const ids: string[] = [];
    for await (const result of (await docs.search(text)).results) ids.push(result.document.hotelId);
    return ids;
  };
  expect(await found("internet")).toEqual(["1"]);

  // An update applies to the next search.
  await client.createOrUpdateSynonymMap({ ...created, synonyms: ["wifi, internet", "inn, lodge"] });
  expect(await found("lodge")).toEqual(["2"]);

  const analyzed = await client.analyzeText("hotels-synonyms", { text: "One two", analyzerName: "whitespace" });
  expect(analyzed.tokens.map((t) => [t.token, t.startOffset, t.endOffset, t.position])).toEqual([
    ["One", 0, 3, 0],
    ["two", 4, 7, 1],
  ]);
  const normalized = await client.analyzeText("hotels-synonyms", { text: "One two", normalizerName: "lowercase" });
  expect(normalized.tokens.map((t) => t.token)).toEqual(["one two"]);

  await client.deleteIndex("hotels-synonyms");
  await client.deleteSynonymMap("amenities");
  expect(await statusOf(client.getSynonymMap("amenities"))).toBe(404);
});

async function finished(name: string): Promise<SearchIndexerStatus> {
  for (let i = 0; i < 100; i++) {
    const status = await indexers.getIndexerStatus(name);
    if (status.lastResult && status.lastResult.status !== "inProgress") return status;
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
  throw new Error(`The indexer ${name} did not finish a run`);
}

test("a Cosmos DB indexer runs on create and reads newer documents after", async () => {
  const cosmos = `${BASE}/searchnode-cosmos`;
  const json = { "Content-Type": "application/json" };
  await fetch(`${cosmos}/dbs`, { method: "POST", headers: json, body: JSON.stringify({ id: "library" }) });
  await fetch(`${cosmos}/dbs/library/colls`, {
    method: "POST",
    headers: json,
    body: JSON.stringify({ id: "books", partitionKey: { paths: ["/id"], kind: "Hash" } }),
  });
  for (const id of ["b1", "b2"]) {
    const put = await fetch(`${cosmos}/dbs/library/colls/books/docs`, {
      method: "POST",
      headers: { ...json, "x-ms-documentdb-partitionkey": JSON.stringify([id]), "x-ms-documentdb-is-upsert": "true" },
      body: JSON.stringify({ id, title: `book ${id}` }),
    });
    expect([200, 201]).toContain(put.status);
  }
  await client.createOrUpdateIndex({
    name: "books",
    fields: [
      { name: "id", type: "Edm.String", key: true },
      { name: "title", type: "Edm.String", searchable: true },
    ],
  });

  const source = await indexers.createOrUpdateDataSourceConnection({
    name: "books-ds",
    type: "cosmosdb",
    connectionString: `AccountEndpoint=${cosmos}/;AccountKey=a2V5;Database=library`,
    container: { name: "books" },
    dataChangeDetectionPolicy: {
      odatatype: "#Microsoft.Azure.Search.HighWaterMarkChangeDetectionPolicy",
      highWaterMarkColumnName: "_ts",
    },
  });
  // The connection string is never answered, as Azure's recordings show.
  expect(source.connectionString).toBeNull();
  await indexers.createOrUpdateIndexer({ name: "books-indexer", dataSourceName: "books-ds", targetIndexName: "books" });
  try {
    const status = await finished("books-indexer");
    expect(status.status).toBe("running");
    expect(status.lastResult?.status).toBe("success");
    expect(status.lastResult?.itemCount).toBe(2);
    expect(await client.getSearchClient("books").getDocumentsCount()).toBe(2);

    // A document written after the run, even in the same second, is read by the next.
    const put = await fetch(`${cosmos}/dbs/library/colls/books/docs`, {
      method: "POST",
      headers: { ...json, "x-ms-documentdb-partitionkey": JSON.stringify(["b3"]) },
      body: JSON.stringify({ id: "b3", title: "book b3" }),
    });
    expect([200, 201]).toContain(put.status);
    await indexers.runIndexer("books-indexer");
    expect((await finished("books-indexer")).lastResult?.itemCount).toBeGreaterThanOrEqual(1);
    expect(await client.getSearchClient("books").getDocumentsCount()).toBe(3);
  } finally {
    await indexers.deleteIndexer("books-indexer");
    await indexers.deleteDataSourceConnection("books-ds");
    await client.deleteIndex("books");
  }
});
