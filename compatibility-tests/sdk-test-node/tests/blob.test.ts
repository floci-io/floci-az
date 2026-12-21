import { BlobServiceClient, StorageSharedKeyCredential } from "@azure/storage-blob";
import { BLOB_CONN, randomSuffix } from "./config";

const client = BlobServiceClient.fromConnectionString(BLOB_CONN);

function containerName(): string {
  return `test-${randomSuffix()}`;
}

// --- Golden path ---

test("container lifecycle: create → list → delete", async () => {
  const name = containerName();

  await client.createContainer(name);

  const containers: string[] = [];
  for await (const c of client.listContainers()) containers.push(c.name);
  expect(containers).toContain(name);

  await client.deleteContainer(name);

  const after: string[] = [];
  for await (const c of client.listContainers()) after.push(c.name);
  expect(after).not.toContain(name);
});

test("blob lifecycle: upload → download → list → delete", async () => {
  const name = containerName();
  const { containerClient } = await client.createContainer(name);
  const blob = containerClient.getBlockBlobClient("hello.txt");

  const content = Buffer.from("Hello from Azure SDK Node!");
  await blob.upload(content, content.length);

  const downloaded = await blob.downloadToBuffer();
  expect(downloaded).toEqual(content);

  const blobs: string[] = [];
  for await (const b of containerClient.listBlobsFlat()) blobs.push(b.name);
  expect(blobs).toEqual(["hello.txt"]);

  await blob.delete();

  const after: string[] = [];
  for await (const b of containerClient.listBlobsFlat()) after.push(b.name);
  expect(after).toHaveLength(0);

  await client.deleteContainer(name);
});

test("multiple blobs: upload 5 → list → count matches", async () => {
  const name = containerName();
  const { containerClient } = await client.createContainer(name);

  for (let i = 0; i < 5; i++) {
    const data = Buffer.from(`content-${i}`);
    await containerClient.getBlockBlobClient(`file-${i}.txt`).upload(data, data.length);
  }

  let count = 0;
  for await (const _ of containerClient.listBlobsFlat()) count++;
  expect(count).toBe(5);

  await client.deleteContainer(name);
});

test("blob overwrite: second upload replaces content", async () => {
  const name = containerName();
  const { containerClient } = await client.createContainer(name);
  const blob = containerClient.getBlockBlobClient("overwrite.txt");

  await blob.upload(Buffer.from("original"), 8);
  await blob.upload(Buffer.from("updated"), 7);

  const downloaded = await blob.downloadToBuffer();
  expect(downloaded.toString()).toBe("updated");

  await client.deleteContainer(name);
});

test("blob metadata: upload, update, get properties, and list with metadata", async () => {
  const name = containerName();
  const { containerClient } = await client.createContainer(name);
  const blob = containerClient.getBlockBlobClient("metadata.txt");

  await blob.upload(Buffer.from("metadata"), 8, { metadata: { owner: "compat" } });
  let props = await blob.getProperties();
  expect(props.metadata).toMatchObject({ owner: "compat" });

  await blob.setMetadata({ owner: "updated", purpose: "blob-parity" });
  props = await blob.getProperties();
  expect(props.metadata).toMatchObject({ owner: "updated", purpose: "blob-parity" });

  const listed = [];
  for await (const item of containerClient.listBlobsFlat({ includeMetadata: true })) listed.push(item);
  expect(listed).toHaveLength(1);
  expect(listed[0].metadata).toMatchObject({ owner: "updated", purpose: "blob-parity" });

  await client.deleteContainer(name);
});

test("container metadata: create with metadata, set, get properties, and list with metadata", async () => {
  const name = containerName();
  const { containerClient } = await client.createContainer(name, { metadata: { owner: "compat" } });
  try {
    let props = await containerClient.getProperties();
    expect(props.metadata).toEqual({ owner: "compat" });

    await containerClient.setMetadata({ owner: "updated", purpose: "container-parity" });
    props = await containerClient.getProperties();
    expect(props.metadata).toEqual({ owner: "updated", purpose: "container-parity" });

    const listed = [];
    for await (const item of client.listContainers({ prefix: name, includeMetadata: true })) listed.push(item);
    expect(listed).toHaveLength(1);
    expect(listed[0].metadata).toEqual({ owner: "updated", purpose: "container-parity" });

    await containerClient.setMetadata({});
    props = await containerClient.getProperties();
    expect(props.metadata).toEqual({});
  } finally {
    await client.deleteContainer(name);
  }
});

test("blob range download: returns requested byte slice", async () => {
  const name = containerName();
  const { containerClient } = await client.createContainer(name);
  const blob = containerClient.getBlockBlobClient("range.txt");

  await blob.upload(Buffer.from("0123456789"), 10);

  const downloaded = await blob.downloadToBuffer(2, 4);
  expect(downloaded.toString()).toBe("2345");

  await client.deleteContainer(name);
});

test("blob conditional download: rejects wrong etag", async () => {
  const name = containerName();
  const { containerClient } = await client.createContainer(name);
  const blob = containerClient.getBlockBlobClient("conditional.txt");

  await blob.upload(Buffer.from("condition"), 9);
  const props = await blob.getProperties();

  const ok = await blob.downloadToBuffer(0, undefined, { conditions: { ifMatch: props.etag } });
  expect(ok.toString()).toBe("condition");

  await expect(blob.downloadToBuffer(0, undefined, { conditions: { ifMatch: "wrong-etag" } }))
    .rejects.toMatchObject({ statusCode: 412 });

  await client.deleteContainer(name);
});

test("list blobs with includeSnapshots and includeMetadata returns snapshots oldest to newest before base blob", async () => {
  const name = containerName();
  const { containerClient } = await client.createContainer(name);
  const blob = containerClient.getBlockBlobClient("legal/terms.html");

  await blob.upload(Buffer.from("v1"), 2, { metadata: { version: "1.0" } });
  const snap1 = (await blob.createSnapshot()).snapshot!;

  await blob.upload(Buffer.from("v2-updated"), 10, { metadata: { version: "2.0" } });
  const snap2 = (await blob.createSnapshot()).snapshot!;

  await blob.upload(Buffer.from("v3-live"), 7, { metadata: { version: "3.0" } });

  const items = [];
  for await (const item of containerClient.listBlobsFlat({
    prefix: "legal/terms.html",
    includeSnapshots: true,
    includeMetadata: true,
  })) {
    items.push(item);
  }

  expect(items).toHaveLength(3);
  expect(items[0].name).toBe("legal/terms.html");
  expect(items[0].snapshot).toBe(snap1);
  expect(items[0].metadata).toMatchObject({ version: "1.0" });
  expect(items[1].snapshot).toBe(snap2);
  expect(items[1].metadata).toMatchObject({ version: "2.0" });
  expect(items[2].snapshot).toBeUndefined();
  expect(items[2].metadata).toMatchObject({ version: "3.0" });

  await client.deleteContainer(name);
});

// --- Error cases ---

test("download missing blob → 404 BlobNotFound", async () => {
  const name = containerName();
  await client.createContainer(name);
  const blob = client.getContainerClient(name).getBlockBlobClient("no-such.txt");

  await expect(blob.downloadToBuffer()).rejects.toMatchObject({
    statusCode: 404,
  });

  await client.deleteContainer(name);
});

test("create duplicate container → 409 ContainerAlreadyExists", async () => {
  const name = containerName();
  await client.createContainer(name);

  await expect(client.createContainer(name)).rejects.toMatchObject({
    statusCode: 409,
    code: "ContainerAlreadyExists",
  });

  await client.deleteContainer(name);
});
