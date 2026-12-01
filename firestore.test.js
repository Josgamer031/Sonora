const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_123";
const BOB_UID = "bob_456";

const [emulatorHost, emulatorPortStr] = (
  process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085"
).split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

test("Unauthenticated user cannot read or write playlists, tracks, favorites, or history", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  const now = new Date(Date.now() - 1000);

  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("playlists").get()
  );
  await assertFails(
    unauthDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("playlists")
      .doc("pl_1")
      .set({
        userId: ALICE_UID,
        name: "Roadtrip",
        trackCount: 0,
        createdAt: now,
        updatedAt: now,
      })
  );
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("favorites").get()
  );
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("history").get()
  );
});

test("Owner can create, update, list, and delete playlists with Kotlin-aligned payloads", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const created = new Date(Date.now() - 10000);
  const plRef = aliceDb
    .collection("users")
    .doc(ALICE_UID)
    .collection("playlists")
    .doc("pl_gym_01");

  await assertSucceeds(
    plRef.set({
      userId: ALICE_UID,
      name: "Entreno Nocturno",
      description: "Electrónica y synthwave sin anuncios",
      trackCount: 0,
      createdAt: created,
      updatedAt: created,
    })
  );

  // List subcollection (empty or populated) succeeds without existing() errors
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("playlists").get()
  );

  // Partial update preserving createdAt and userId
  await assertSucceeds(
    plRef.update({
      name: "Entreno Intenso",
      trackCount: 1,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Reject immutable createdAt mutation
  await assertFails(
    plRef.update({
      createdAt: new Date(Date.now() - 500),
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Reject ghost field or @DocumentId 'id' injection
  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("playlists")
      .doc("pl_bad")
      .set({
        id: "pl_bad",
        userId: ALICE_UID,
        name: "Bad",
        trackCount: 0,
        createdAt: created,
        updatedAt: created,
      })
  );

  // Reject future tampered timestamp
  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("playlists")
      .doc("pl_future")
      .set({
        userId: ALICE_UID,
        name: "Future",
        trackCount: 0,
        createdAt: new Date(Date.now() + 60000),
        updatedAt: new Date(Date.now() + 60000),
      })
  );

  await assertSucceeds(plRef.delete());
});

test("Playlist tracks enforce parent playlist existence and owner isolation", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const now = new Date(Date.now() - 5000);

  // Adding track to non-existent playlist fails
  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("playlists")
      .doc("missing_pl")
      .collection("tracks")
      .doc("dQw4w9WgXcQ")
      .set({
        userId: ALICE_UID,
        videoId: "dQw4w9WgXcQ",
        title: "Track One",
        artist: "Artist One",
        durationSeconds: 213,
        createdAt: now,
        updatedAt: now,
      })
  );

  // Create parent playlist first
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("playlists")
      .doc("pl_chill")
      .set({
        userId: ALICE_UID,
        name: "Chill Mix",
        trackCount: 0,
        createdAt: now,
        updatedAt: now,
      })
  );

  // Now adding track succeeds
  await assertSucceeds(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("playlists")
      .doc("pl_chill")
      .collection("tracks")
      .doc("dQw4w9WgXcQ")
      .set({
        userId: ALICE_UID,
        videoId: "dQw4w9WgXcQ",
        title: "Track One",
        artist: "Artist One",
        thumbnailUrl: "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg",
        durationSeconds: 213,
        createdAt: now,
        updatedAt: now,
      })
  );

  // Cross-user read/write denied
  await assertFails(
    bobDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("playlists")
      .doc("pl_chill")
      .get()
  );
  await assertFails(
    bobDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("playlists")
      .doc("pl_chill")
      .collection("tracks")
      .doc("dQw4w9WgXcQ")
      .get()
  );
});

test("Favorites and History collections validate fields and isolate users", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const created = new Date(Date.now() - 8000);

  const favRef = aliceDb
    .collection("users")
    .doc(ALICE_UID)
    .collection("favorites")
    .doc("jfKfPfyJRdk");

  await assertSucceeds(
    favRef.set({
      userId: ALICE_UID,
      videoId: "jfKfPfyJRdk",
      title: "lofi hip hop radio",
      artist: "Lofi Girl",
      durationSeconds: 0,
      createdAt: created,
      updatedAt: created,
    })
  );

  const histRef = aliceDb
    .collection("users")
    .doc(ALICE_UID)
    .collection("history")
    .doc("jfKfPfyJRdk");

  await assertSucceeds(
    histRef.set({
      userId: ALICE_UID,
      videoId: "jfKfPfyJRdk",
      title: "lofi hip hop radio",
      artist: "Lofi Girl",
      durationSeconds: 0,
      playCount: 1,
      createdAt: created,
      updatedAt: created,
    })
  );

  await assertSucceeds(
    histRef.update({
      playCount: 2,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Invalid playCount (0) rejected
  await assertFails(
    histRef.update({
      playCount: 0,
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Bob cannot access Alice's favorites or history
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("favorites").get()
  );
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("history").get()
  );
});
