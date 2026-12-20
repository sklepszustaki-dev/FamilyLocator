import { initializeApp } from "firebase-admin/app";
import { FieldValue, getFirestore } from "firebase-admin/firestore";
import { getMessaging } from "firebase-admin/messaging";
import { HttpsError, onCall } from "firebase-functions/v2/https";
import { onDocumentCreated, onDocumentUpdated } from "firebase-functions/v2/firestore";

initializeApp();
const db = getFirestore();
const region = "europe-west1";

function requireUid(auth: { uid: string } | undefined): string {
  if (!auth) throw new HttpsError("unauthenticated", "Wymagane logowanie.");
  return auth.uid;
}

function randomCode(): string {
  const alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
  return Array.from({ length: 6 }, () =>
    alphabet[Math.floor(Math.random() * alphabet.length)]
  ).join("");
}

async function createPairingCodeForFamily(familyId: string, parentUid: string): Promise<string> {
  let pairingCode = randomCode();
  while ((await db.collection("pairingCodes").doc(pairingCode).get()).exists) {
    pairingCode = randomCode();
  }

  await db.collection("pairingCodes").doc(pairingCode).set({
    familyId,
    parentUid,
    expiresAt: new Date(Date.now() + 24 * 60 * 60 * 1000),
    createdAt: FieldValue.serverTimestamp()
  });
  return pairingCode;
}

export const createFamily = onCall({ region }, async (request) => {
  const uid = requireUid(request.auth);
  const parentPhone = String(request.data?.parentPhone ?? "").trim();
  if (!/^\+?[0-9 ()-]{7,20}$/.test(parentPhone)) {
    throw new HttpsError("invalid-argument", "Nieprawidłowy numer telefonu.");
  }

  const familyRef = db.collection("families").doc();
  const batch = db.batch();
  batch.set(familyRef, {
    parentUid: uid,
    parentPhone,
    createdAt: FieldValue.serverTimestamp(),
    updatedAt: FieldValue.serverTimestamp()
  });
  batch.set(db.collection("users").doc(uid), {
    familyId: familyRef.id,
    role: "parent",
    updatedAt: FieldValue.serverTimestamp()
  }, { merge: true });
  await batch.commit();
  const pairingCode = await createPairingCodeForFamily(familyRef.id, uid);
  return { familyId: familyRef.id, pairingCode };
});

export const createPairingCode = onCall({ region }, async (request) => {
  const uid = requireUid(request.auth);
  const userDoc = await db.collection("users").doc(uid).get();
  const user = userDoc.data();
  const familyId = String(user?.familyId ?? "");
  if (user?.role !== "parent" || !familyId) {
    throw new HttpsError("permission-denied", "Brak uprawnien rodzica.");
  }

  const familyDoc = await db.collection("families").doc(familyId).get();
  if (!familyDoc.exists || familyDoc.data()?.parentUid !== uid) {
    throw new HttpsError("permission-denied", "Brak dostepu do rodziny.");
  }

  const pairingCode = await createPairingCodeForFamily(familyId, uid);
  return { familyId, pairingCode };
});

export const pairChild = onCall({ region }, async (request) => {
  const uid = requireUid(request.auth);
  const code = String(request.data?.pairingCode ?? "").trim().toUpperCase();
  const childName = String(request.data?.childName ?? "").trim();
  if (!childName || code.length !== 6) {
    throw new HttpsError("invalid-argument", "Nieprawidłowe dane parowania.");
  }

  const codeRef = db.collection("pairingCodes").doc(code);
  const codeDoc = await codeRef.get();
  if (!codeDoc.exists) throw new HttpsError("not-found", "Kod nie istnieje.");
  const data = codeDoc.data()!;
  if (data.expiresAt.toDate().getTime() < Date.now()) {
    throw new HttpsError("deadline-exceeded", "Kod wygasł.");
  }

  const familyId = String(data.familyId);
  const familyRef = db.collection("families").doc(familyId);
  const batch = db.batch();
  batch.set(db.collection("users").doc(uid), {
    familyId,
    role: "child",
    childName,
    updatedAt: FieldValue.serverTimestamp()
  }, { merge: true });
  batch.set(familyRef.collection("children").doc(uid), {
    childUid: uid,
    childName,
    createdAt: FieldValue.serverTimestamp(),
    updatedAt: FieldValue.serverTimestamp()
  }, { merge: true });
  batch.update(familyRef, {
    childUid: uid,
    childName,
    updatedAt: FieldValue.serverTimestamp()
  });
  batch.delete(codeRef);
  await batch.commit();
  return { familyId };
});

export const requestChildCall = onCall({ region }, async (request) => {
  const uid = requireUid(request.auth);
  const requestedChildUid = String(request.data?.childUid ?? "").trim();
  const userDoc = await db.collection("users").doc(uid).get();
  const user = userDoc.data();
  if (user?.role !== "parent" || !user.familyId) {
    throw new HttpsError("permission-denied", "Brak uprawnień rodzica.");
  }

  const family = (await db.collection("families").doc(user.familyId).get()).data();
  const childUid = requestedChildUid || String(family?.childUid ?? "");
  if (!childUid) throw new HttpsError("failed-precondition", "Brak telefonu dziecka.");
  if (requestedChildUid) {
    const childDoc = await db.collection("families")
      .doc(user.familyId)
      .collection("children")
      .doc(requestedChildUid)
      .get();
    if (!childDoc.exists) {
      throw new HttpsError("permission-denied", "Dziecko nie nalezy do tej rodziny.");
    }
  }
  const child = (await db.collection("users").doc(childUid).get()).data();

  // Keep a Firestore command as a fallback when Google Play services delays
  // or rejects FCM token delivery on the child phone.
  await db.collection("users").doc(childUid).set({
    phoneCallRequestId: `${Date.now()}-${randomCode()}`,
    phoneCallRequestIdAt: FieldValue.serverTimestamp(),
  }, { merge: true });

  if (child?.fcmToken) {
    await getMessaging().send({
      token: child.fcmToken,
      data: { command: "CALL_PARENT" },
      android: { priority: "high" }
    });
  }
  return { accepted: true };
});

export const requestLocationBurst = onCall({ region }, async (request) => {
  const uid = requireUid(request.auth);
  const requestedChildUid = String(request.data?.childUid ?? "").trim();
  const userDoc = await db.collection("users").doc(uid).get();
  const user = userDoc.data();
  if (user?.role !== "parent" || !user.familyId) {
    throw new HttpsError("permission-denied", "Brak uprawnień rodzica.");
  }

  const family = (await db.collection("families").doc(user.familyId).get()).data();
  const childUid = requestedChildUid || String(family?.childUid ?? "");
  if (!childUid) throw new HttpsError("failed-precondition", "Brak telefonu dziecka.");
  const childDoc = await db.collection("families")
    .doc(user.familyId)
    .collection("children")
    .doc(childUid)
    .get();
  if (!childDoc.exists) {
    throw new HttpsError("permission-denied", "Dziecko nie nalezy do tej rodziny.");
  }

  const childRef = db.collection("users").doc(childUid);
  const child = (await childRef.get()).data();
  await childRef.set({
    locationBurstRequestedAt: FieldValue.serverTimestamp(),
  }, { merge: true });

  if (child?.fcmToken) {
    await getMessaging().send({
      token: child.fcmToken,
      data: { command: "LOCATION_BURST", durationSeconds: "40" },
      android: { priority: "high" }
    });
  }
  return { accepted: true };
});

export const requestCallVolume = onCall({ region }, async (request) => {
  const uid = requireUid(request.auth);
  const requestedChildUid = String(request.data?.childUid ?? "").trim();
  const delta = Number(request.data?.delta ?? 0);
  if (!Number.isInteger(delta) || delta < -7 || delta > 7 || delta === 0) {
    throw new HttpsError("invalid-argument", "Nieprawidłowa zmiana głośności.");
  }
  const user = (await db.collection("users").doc(uid).get()).data();
  if (user?.role !== "parent" || !user.familyId) {
    throw new HttpsError("permission-denied", "Brak uprawnień rodzica.");
  }
  const family = (await db.collection("families").doc(user.familyId).get()).data();
  const childUid = requestedChildUid || String(family?.childUid ?? "");
  if (!childUid) throw new HttpsError("failed-precondition", "Brak telefonu dziecka.");
  const childDoc = await db.collection("families")
    .doc(user.familyId).collection("children").doc(childUid).get();
  if (!childDoc.exists) {
    throw new HttpsError("permission-denied", "Dziecko nie należy do tej rodziny.");
  }
  const child = (await db.collection("users").doc(childUid).get()).data();
  if (child?.fcmToken) {
    await getMessaging().send({
      token: child.fcmToken,
      data: { command: "CALL_VOLUME", delta: String(delta) },
      android: { priority: "high" }
    });
  }
  return { accepted: true };
});

export const requestAudioMonitor = onCall({ region }, async (request) => {
  const uid = requireUid(request.auth);
  const requestedChildUid = String(request.data?.childUid ?? "").trim();
  const user = (await db.collection("users").doc(uid).get()).data();
  if (user?.role !== "parent" || !user.familyId) {
    throw new HttpsError("permission-denied", "Brak uprawnień rodzica.");
  }
  const familyRef = db.collection("families").doc(user.familyId);
  const family = (await familyRef.get()).data();
  const childUid = requestedChildUid || String(family?.childUid ?? "");
  if (!childUid) throw new HttpsError("failed-precondition", "Brak telefonu dziecka.");
  const childDoc = await familyRef.collection("children").doc(childUid).get();
  if (!childDoc.exists) {
    throw new HttpsError("permission-denied", "Dziecko nie należy do tej rodziny.");
  }
  const childRef = db.collection("users").doc(childUid);
  const child = (await childRef.get()).data();
  const sessionId = `${Date.now()}-${randomCode()}`;
  await familyRef.collection("audioSessions").doc(sessionId).set({
    parentUid: uid,
    childUid,
    status: "REQUESTED",
    createdAt: FieldValue.serverTimestamp(),
    updatedAt: FieldValue.serverTimestamp()
  });
  if (child?.fcmToken) {
    await getMessaging().send({
      token: child.fcmToken,
      data: { command: "AUDIO_MONITOR_REQUEST", familyId: user.familyId, sessionId },
      android: { priority: "high" }
    });
  }
  return { accepted: true, sessionId };
});

export const stopAudioMonitor = onCall({ region }, async (request) => {
  const uid = requireUid(request.auth);
  const sessionId = String(request.data?.sessionId ?? "").trim();
  const user = (await db.collection("users").doc(uid).get()).data();
  if (user?.role !== "parent" || !user.familyId || !sessionId) {
    throw new HttpsError("permission-denied", "Brak uprawnień rodzica.");
  }
  const familyRef = db.collection("families").doc(user.familyId);
  const sessionRef = familyRef.collection("audioSessions").doc(sessionId);
  const session = (await sessionRef.get()).data();
  if (!session || session.parentUid !== uid) {
    throw new HttpsError("permission-denied", "Nieprawidłowa sesja nasłuchu.");
  }
  await sessionRef.set({ status: "STOPPED", updatedAt: FieldValue.serverTimestamp() }, { merge: true });
  const childUid = String(session.childUid ?? "");
  const child = childUid ? (await db.collection("users").doc(childUid).get()).data() : undefined;
  if (child?.fcmToken) {
    await getMessaging().send({
      token: child.fcmToken,
      data: { command: "AUDIO_MONITOR_STOP", familyId: user.familyId, sessionId },
      android: { priority: "high" }
    });
  }
  return { accepted: true };
});

export const sendSafetyEvent = onCall({ region }, async (request) => {
  const uid = requireUid(request.auth);
  const type = String(request.data?.type ?? "").trim().toUpperCase();
  if (type !== "CHECK_IN") {
    throw new HttpsError("invalid-argument", "Nieznany typ meldunku.");
  }
  const child = (await db.collection("users").doc(uid).get()).data();
  if (child?.role !== "child" || !child.familyId) {
    throw new HttpsError("permission-denied", "Meldunek jest dostępny tylko dla telefonu dziecka.");
  }
  const familyRef = db.collection("families").doc(String(child.familyId));
  const childRef = familyRef.collection("children").doc(uid);
  const childDoc = await childRef.get();
  if (!childDoc.exists) throw new HttpsError("permission-denied", "Telefon nie należy do tej rodziny.");
  const childData = childDoc.data() ?? {};
  const latest = childData.latestLocation as Record<string, unknown> | undefined;
  const position = latest?.position as { latitude?: number; longitude?: number } | undefined;
  const event = {
    type,
    childUid: uid,
    childName: String(childData.childName ?? child.childName ?? "Dziecko"),
    latitude: typeof position?.latitude === "number" ? position.latitude : null,
    longitude: typeof position?.longitude === "number" ? position.longitude : null,
    createdAt: FieldValue.serverTimestamp()
  };
  await familyRef.collection("safetyEvents").add(event);
  const family = (await familyRef.get()).data();
  const parentUid = String(family?.parentUid ?? "");
  const parent = parentUid ? (await db.collection("users").doc(parentUid).get()).data() : undefined;
  if (parent?.fcmToken) {
    await getMessaging().send({
      token: parent.fcmToken,
      data: {
        command: "SAFETY_EVENT",
        type,
        childName: String(event.childName),
        latitude: String(event.latitude ?? ""),
        longitude: String(event.longitude ?? "")
      },
      android: { priority: "high" }
    });
  }
  return { accepted: true };
});

export const notifyGeofenceChange = onDocumentUpdated(
  { document: "families/{familyId}/flags/{flagId}", region },
  async (event) => {
    const before = event.data?.before.data();
    const after = event.data?.after.data();
    if (!before || !after || before.childInside === after.childInside) return;
    const family = (await db.collection("families").doc(event.params.familyId).get()).data();
    const parentUid = String(family?.parentUid ?? "");
    const parent = parentUid ? (await db.collection("users").doc(parentUid).get()).data() : undefined;
    const token = String(parent?.fcmToken ?? "");
    if (!token) return;
    await getMessaging().send({
      token,
      data: {
        command: "GEOFENCE_CHANGED",
        name: String(after.name ?? "Strefa"),
        inside: String(Boolean(after.childInside))
      },
      android: { priority: "high" }
    });
  }
);

export const notifyMovement = onDocumentCreated(
  { document: "families/{familyId}/children/{childUid}/locations/{locationId}", region },
  async (event) => {
    const location = event.data?.data();
    const family = (await db.collection("families").doc(event.params.familyId).get()).data();
    const parentUid = String(family?.parentUid ?? "");
    const parentRef = parentUid ? db.collection("users").doc(parentUid) : undefined;
    if (!parentRef || !location) return;

    // Keep the movement state per child and change it atomically. A simple
    // read-then-write on the parent document allowed concurrent location
    // events to send the same notification more than once.
    const stateRef = db
      .collection("families").doc(event.params.familyId)
      .collection("children").doc(event.params.childUid)
      .collection("state").doc("movement");
    const position = location.position as { latitude?: unknown; longitude?: unknown } | undefined;
    const latitude = Number(position?.latitude);
    const longitude = Number(position?.longitude);
    const accuracyMeters = Number(location.accuracyMeters ?? 0);
    const now = Date.now();
    let shouldNotify = false;

    await db.runTransaction(async (transaction) => {
      const stateSnapshot = await transaction.get(stateRef);
      const state = stateSnapshot.data() ?? {};
      const active = state.movementActive === true;
      const stationarySinceMillis = Number(state.stationarySinceMillis ?? 0);
      const previousLatitude = Number(state.lastLatitude);
      const previousLongitude = Number(state.lastLongitude);
      const previousAccuracyMeters = Number(state.lastAccuracyMeters ?? 0);
      const hasPreviousPosition = Number.isFinite(previousLatitude) &&
        Number.isFinite(previousLongitude);
      const hasPosition = Number.isFinite(latitude) && Number.isFinite(longitude);
      const displacementMeters = hasPosition && hasPreviousPosition
        ? geoDistanceMeters(previousLatitude, previousLongitude, latitude, longitude)
        : Number.POSITIVE_INFINITY;
      const thresholdMeters = Math.max(
        MOVEMENT_MIN_DISTANCE_METERS,
        Math.min(MOVEMENT_MAX_ACCURACY_THRESHOLD_METERS, accuracyMeters + previousAccuracyMeters)
      );
      const locationChanged = !hasPreviousPosition || displacementMeters >= thresholdMeters;
      const meaningfulMovement = location.moving === true && locationChanged;

      transaction.set(stateRef, {
        lastLocationId: event.params.locationId,
        lastLatitude: hasPosition ? latitude : null,
        lastLongitude: hasPosition ? longitude : null,
        lastAccuracyMeters: hasPosition && Number.isFinite(accuracyMeters) ? accuracyMeters : 0,
        updatedAt: FieldValue.serverTimestamp()
      }, { merge: true });

      if (meaningfulMovement) {
        const stoppedLongEnough = active && stationarySinceMillis > 0 &&
          now - stationarySinceMillis >= MOVEMENT_IDLE_RESET_MILLIS;
        shouldNotify = !active || stoppedLongEnough;
        transaction.set(stateRef, {
          movementActive: true,
          stationarySinceMillis: 0,
          lastMovingAtMillis: now,
          updatedAt: FieldValue.serverTimestamp()
        }, { merge: true });
        return;
      }

      if (!active) return;
      if (stationarySinceMillis === 0) {
        // Do not end a trip on one noisy stationary sample. We only close it
        // after the child has remained stationary for the full idle window.
        transaction.set(stateRef, {
          stationarySinceMillis: now,
          updatedAt: FieldValue.serverTimestamp()
        }, { merge: true });
        return;
      }

      if (now - stationarySinceMillis >= MOVEMENT_IDLE_RESET_MILLIS) {
        transaction.set(stateRef, {
          movementActive: false,
          stationarySinceMillis: 0,
          lastStoppedAtMillis: now,
          updatedAt: FieldValue.serverTimestamp()
        }, { merge: true });
      }
    });

    if (!shouldNotify) return;
    const parentSnapshot = await parentRef.get();
    const token = String(parentSnapshot.data()?.fcmToken ?? "");
    if (!token) return;
    await parentRef.set({
      movementActive: true,
      lastMovementNotificationAt: FieldValue.serverTimestamp()
    }, { merge: true });
    await getMessaging().send({
      token,
      data: {
        command: "MOVEMENT_DETECTED",
        eventId: event.params.locationId,
        childUid: event.params.childUid
      },
      android: { priority: "high" }
    });
  }
);

const MOVEMENT_IDLE_RESET_MILLIS = 10 * 60 * 1000;
const MOVEMENT_MIN_DISTANCE_METERS = 25;
const MOVEMENT_MAX_ACCURACY_THRESHOLD_METERS = 150;

function geoDistanceMeters(
  fromLatitude: number,
  fromLongitude: number,
  toLatitude: number,
  toLongitude: number
): number {
  const earthRadiusMeters = 6_371_000;
  const lat1 = fromLatitude * Math.PI / 180;
  const lat2 = toLatitude * Math.PI / 180;
  const dLat = (toLatitude - fromLatitude) * Math.PI / 180;
  const dLon = (toLongitude - fromLongitude) * Math.PI / 180;
  const a = Math.sin(dLat / 2) ** 2 +
    Math.cos(lat1) * Math.cos(lat2) * Math.sin(dLon / 2) ** 2;
  return earthRadiusMeters * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
}

export const notifyLowBattery = onDocumentCreated(
  { document: "families/{familyId}/children/{childUid}/locations/{locationId}", region },
  async (event) => {
    const location = event.data?.data();
    const battery = Number(location?.batteryPercent ?? 100);
    if (!Number.isFinite(battery) || battery > 20) return;
    const family = (await db.collection("families").doc(event.params.familyId).get()).data();
    const parentUid = String(family?.parentUid ?? "");
    const parentRef = parentUid ? db.collection("users").doc(parentUid) : undefined;
    const parent = parentRef ? (await parentRef.get()).data() : undefined;
    const token = String(parent?.fcmToken ?? "");
    if (!token) return;
    const lastSent = parent?.lastLowBatteryNotificationAt?.toMillis?.() ?? 0;
    if (Date.now() - lastSent < 6 * 60 * 60 * 1000) return;
    await parentRef!.set({ lastLowBatteryNotificationAt: FieldValue.serverTimestamp() }, { merge: true });
    await getMessaging().send({
      token,
      data: { command: "LOW_BATTERY", battery: String(Math.round(battery)) },
      android: { priority: "high" }
    });
  }
);
