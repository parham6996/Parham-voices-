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

const [emulatorHost, emulatorPortStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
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

test("Unauthenticated users are denied across all collections", async () => {
  const db = testEnv.unauthenticatedContext().firestore();
  const ts = new Date(Date.now() - 1000);

  await assertFails(db.collection("users").doc(ALICE_UID).get());
  await assertFails(db.collection("users").doc(ALICE_UID).collection("voiceProfiles").get());
  await assertFails(
    db.collection("users").doc(ALICE_UID).collection("voiceProfiles").doc("vp_1").set({
      userId: ALICE_UID,
      elevenLabsVoiceId: "voice_abc",
      name: "صدای تست",
      description: "",
      accentId: "tehrani",
      sampleCount: 1,
      createdAt: ts,
      updatedAt: ts,
    })
  );
  await assertFails(db.collection("users").doc(ALICE_UID).collection("speechRecords").get());
  await assertFails(db.collection("users").doc(ALICE_UID).collection("chatMessages").get());
  await assertFails(db.collection("users").doc(ALICE_UID).collection("podcastScripts").get());
});

test("User profile create, partial update, immutable guards, and cross-user denial", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const created = new Date(Date.now() - 10000);
  const updated = new Date(Date.now() - 1000);

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).set({
      userId: ALICE_UID,
      displayName: "ParHam",
      preferredAccentId: "tehrani",
      preferredLanguageId: "fa",
      preferredEmotionId: "neutral",
      preferredDubModeId: "both",
      preferredDubEngineId: "auto_failover",
      createdAt: created,
      updatedAt: created,
    })
  );

  // Partial update allowed fields
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).update({
      preferredAccentId: "shirazi",
      updatedAt: updated,
    })
  );

  // Cross-user read/write denied
  await assertFails(bobDb.collection("users").doc(ALICE_UID).get());
  await assertFails(bobDb.collection("users").doc(ALICE_UID).update({ displayName: "Hijack", updatedAt: updated }));

  // Ghost field & createdAt mutation denied
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).update({
      isAdmin: true,
      updatedAt: updated,
    })
  );
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).update({
      createdAt: updated,
      updatedAt: updated,
    })
  );
  // Future timestamp denied
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).update({
      preferredAccentId: "esfahani",
      updatedAt: new Date(Date.now() + 60000),
    })
  );
  // Listing /users root denied
  await assertFails(aliceDb.collection("users").get());
});

test("Voice profiles subcollection enforces owner isolation, bounds, and no @DocumentId field", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const ts = new Date(Date.now() - 5000);

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("voiceProfiles").doc("voice_1").set({
      userId: ALICE_UID,
      elevenLabsVoiceId: "el_voice_123",
      name: "پرهام تهرانی",
      description: "نمونه کلون‌شده فارسی",
      accentId: "tehrani",
      sampleCount: 3,
      createdAt: ts,
      updatedAt: ts,
    })
  );

  // Empty/filtered list succeeds for owner
  await assertSucceeds(aliceDb.collection("users").doc(ALICE_UID).collection("voiceProfiles").get());
  await assertFails(bobDb.collection("users").doc(ALICE_UID).collection("voiceProfiles").get());

  // Reject extra `id` field
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("voiceProfiles").doc("voice_2").set({
      id: "voice_2",
      userId: ALICE_UID,
      elevenLabsVoiceId: "el_voice_456",
      name: "Extra Id",
      description: "",
      accentId: "tehrani",
      sampleCount: 1,
      createdAt: ts,
      updatedAt: ts,
    })
  );

  // Reject out-of-range sampleCount
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("voiceProfiles").doc("voice_3").set({
      userId: ALICE_UID,
      elevenLabsVoiceId: "el_voice_789",
      name: "Too Many",
      description: "",
      accentId: "tehrani",
      sampleCount: 999,
      createdAt: ts,
      updatedAt: ts,
    })
  );

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("voiceProfiles").doc("voice_1").delete()
  );
});

test("Speech records, chat messages, and podcast scripts enforce schema and immutability", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const ts = new Date(Date.now() - 4000);

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("speechRecords").doc("sp_1").set({
      userId: ALICE_UID,
      voiceName: "پرهام",
      originalText: "سلام دنیا",
      adaptedText: "سلام دنیا!",
      accentId: "tehrani",
      emotionId: "happy",
      pitch: 1.0,
      speed: 1.05,
      stability: 0.55,
      similarityBoost: 0.8,
      createdAt: ts,
      updatedAt: ts,
    })
  );
  await assertFails(bobDb.collection("users").doc(ALICE_UID).collection("speechRecords").doc("sp_1").get());

  // Chat messages are append-only (no update)
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("chatMessages").doc("msg_1").set({
      userId: ALICE_UID,
      role: "user",
      text: "سلام همیار",
      createdAt: ts,
    })
  );
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("chatMessages").doc("msg_1").update({
      text: "ویرایش غیرمجاز",
    })
  );
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("chatMessages").doc("msg_2").set({
      userId: ALICE_UID,
      role: "admin",
      text: "role spoof",
      createdAt: ts,
    })
  );

  // Podcast script summary
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("podcastScripts").doc("pod_1").set({
      userId: ALICE_UID,
      title: "داستان کوتاه فارسی",
      episodeMode: "PODCAST_TALK",
      accentId: "tehrani",
      turnsCount: 6,
      createdAt: ts,
      updatedAt: ts,
    })
  );
  await assertFails(bobDb.collection("users").doc(ALICE_UID).collection("podcastScripts").get());
});
