package pl.familylocator.shared

import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.EmailAuthProvider
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.GeoPoint
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Source
import com.google.firebase.functions.FirebaseFunctions
import android.util.Log
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Date

class FirebaseRepository(
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val firestore: FirebaseFirestore = FirebaseFirestore.getInstance(),
    private val functions: FirebaseFunctions = FirebaseFunctions.getInstance("europe-west1")
) {
    suspend fun ensureSignedIn(): String {
        restoredUser()?.uid?.let { return it }
        return auth.signInAnonymously().await().user?.uid
            ?: error("Nie udało się zalogować anonimowo.")
    }

    suspend fun currentFamilyIdWithoutCreatingSession(): String? {
        val user = restoredUser()
        val uid = user?.uid ?: run {
            Log.w(TAG, "PARENT_AUTH missing_user")
            return null
        }
        Log.i(TAG, "PARENT_AUTH restored uid=$uid anonymous=${user.isAnonymous}")
        val userRef = firestore.collection("users").document(uid)
        runCatching { userRef.get(Source.CACHE).await().getString("familyId") }
            .getOrNull()?.takeIf { it.isNotBlank() }?.let {
                Log.i(TAG, "PARENT_FAMILY source=user_cache familyId=$it")
                return it
            }
        runCatching {
            firestore.collection("families")
                .whereEqualTo("parentUid", uid)
                .limit(1)
                .get(Source.CACHE).await().documents.firstOrNull()?.id
        }.getOrNull()?.takeIf { it.isNotBlank() }?.let {
            Log.i(TAG, "PARENT_FAMILY source=family_cache familyId=$it")
            return it
        }
        return withTimeoutOrNull(3_000L) {
            runCatching { userRef.get().await().getString("familyId") }.getOrNull()
        }?.takeIf { it.isNotBlank() }?.also {
            Log.i(TAG, "PARENT_FAMILY source=network familyId=$it")
        }
    }

    suspend fun linkOrSignInParent(email: String, password: String): String {
        require(email.isNotBlank() && password.length >= 6) { "Podaj poprawny e-mail i hasło (min. 6 znaków)." }
        val credential = EmailAuthProvider.getCredential(email.trim(), password)
        val user = restoredUser()
        val resultUid = if (user?.isAnonymous == true) {
            runCatching { user.linkWithCredential(credential).await() }
                .getOrElse { auth.signInWithEmailAndPassword(email.trim(), password).await() }
                .user?.uid
        } else if (user != null) {
            user.uid
        } else {
            auth.signInWithEmailAndPassword(email.trim(), password).await().user?.uid
        }
        return resultUid ?: error("Nie udało się zalogować.")
    }

    suspend fun registerParent(email: String, password: String): String {
        require(email.isNotBlank() && password.length >= 6) { "Podaj poprawny e-mail i hasło (min. 6 znaków)." }
        val user = restoredUser()
        val result = if (user?.isAnonymous == true) {
            user.linkWithCredential(EmailAuthProvider.getCredential(email.trim(), password)).await()
        } else {
            auth.createUserWithEmailAndPassword(email.trim(), password).await()
        }
        return result.user?.uid ?: error("Nie udało się utworzyć konta.")
    }

    /**
     * Firebase odtwarza anonimową sesję asynchronicznie po restarcie procesu.
     * Nie wolno tworzyć nowego użytkownika zanim ten stan zostanie odczytany,
     * bo nowy UID wygląda jak rozparowanie telefonu.
     */
    private suspend fun restoredUser() = auth.currentUser ?: run {
        // MIUI/HyperOS may restore the encrypted Auth store after the first
        // activity frame. Never replace that session with a new anonymous UID
        // during this window, or the family pairing appears to disappear.
        repeat(40) {
            auth.currentUser?.let { return@run it }
            delay(250L)
        }
        null
    }

    suspend fun createFamily(parentPhone: String): String {
        ensureSignedIn()
        val result = functions.getHttpsCallable("createFamily")
            .call(mapOf("parentPhone" to parentPhone))
            .await()
            .data as Map<*, *>
        return result["pairingCode"] as String
    }

    suspend fun createPairingCode(): String {
        ensureSignedIn()
        val result = functions.getHttpsCallable("createPairingCode")
            .call()
            .await()
            .data as Map<*, *>
        return result["pairingCode"] as String
    }

    suspend fun pairChild(pairingCode: String, childName: String): String {
        ensureSignedIn()
        val result = functions.getHttpsCallable("pairChild")
            .call(mapOf("pairingCode" to pairingCode.trim().uppercase(), "childName" to childName))
            .await()
            .data as Map<*, *>
        return result["familyId"] as String
    }

    suspend fun currentFamilyId(): String? {
        val uid = ensureSignedIn()
        val userRef = firestore.collection("users").document(uid)
        val remoteFamilyId = runCatching {
            userRef.get().await().getString("familyId")
        }.getOrNull()
        if (!remoteFamilyId.isNullOrBlank()) return remoteFamilyId
        // Nie pokazuj formularza po restarcie tylko dlatego, że serwer zwrócił
        // chwilowo pusty dokument albo trwa odtwarzanie połączenia.
        runCatching { userRef.get(Source.CACHE).await().getString("familyId") }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        // Starsze wersje nie zapisywały osobno lokalnego familyId. Jeżeli
        // dokument użytkownika jest chwilowo niedostępny, odzyskaj rodzinę
        // wyłącznie z lokalnie zapisanej rodziny należącej do tego UID.
        val cachedFamily = runCatching {
            firestore.collection("families")
                .whereEqualTo("parentUid", uid)
                .limit(1)
                .get(Source.CACHE).await().documents
                .firstOrNull()
                ?.id
        }.getOrNull()
        return cachedFamily
    }

    private fun currentUid(): String = auth.currentUser?.uid ?: error("Brak zalogowanego uzytkownika.")

    private companion object {
        const val TAG = "FamilyLocatorAuth"
    }

    suspend fun registerFcmToken(token: String, role: String) {
        val uid = ensureSignedIn()
        firestore.collection("users").document(uid).set(
            mapOf(
                "fcmToken" to token,
                "role" to role,
                "updatedAt" to FieldValue.serverTimestamp()
            ),
            SetOptions.merge()
        ).await()
    }

    suspend fun sendCallRequest(childUid: String?) {
        ensureSignedIn()
        functions.getHttpsCallable("requestChildCall")
            .call(childUid?.let { mapOf("childUid" to it, "channel" to "PHONE") }
                ?: mapOf("channel" to "PHONE"))
            .await()
    }

    suspend fun requestLocationBurst(childUid: String?) {
        ensureSignedIn()
        functions.getHttpsCallable("requestLocationBurst")
            .call(childUid?.let { mapOf("childUid" to it) } ?: emptyMap<String, Any>())
            .await()
    }

    suspend fun requestCallVolume(childUid: String?, delta: Int) {
        ensureSignedIn()
        functions.getHttpsCallable("requestCallVolume")
            .call(buildMap {
                childUid?.let { put("childUid", it) }
                put("delta", delta.coerceIn(-7, 7))
            })
            .await()
    }

    suspend fun requestAudioMonitor(childUid: String?): String {
        ensureSignedIn()
        val result = functions.getHttpsCallable("requestAudioMonitor")
            .call(childUid?.let { mapOf("childUid" to it) } ?: emptyMap<String, Any>())
            .await().data as Map<*, *>
        return result["sessionId"] as String
    }

    suspend fun stopAudioMonitor(sessionId: String) {
        ensureSignedIn()
        functions.getHttpsCallable("stopAudioMonitor")
            .call(mapOf("sessionId" to sessionId))
            .await()
    }

    suspend fun sendSafetyEvent(type: String) {
        ensureSignedIn()
        functions.getHttpsCallable("sendSafetyEvent")
            .call(mapOf("type" to type))
            .await()
    }

    /**
     * Parent-only: writes the battery/accuracy slider choice to the family
     * document. Allowed directly by firestore.rules (isParent), no Cloud
     * Function needed. The child app picks this up via its own listener.
     */
    suspend fun setLocationProfile(familyId: String, profile: LocationProfile) {
        firestore.collection("families").document(familyId)
            .set(
                mapOf(
                    LocationProfile.FIELD to profile.name,
                    "updatedAt" to FieldValue.serverTimestamp()
                ),
                SetOptions.merge()
            )
            .await()
    }

    fun observeLocationProfile(familyId: String, onChange: (LocationProfile) -> Unit): ListenerRegistration =
        firestore.collection("families").document(familyId)
            .addSnapshotListener { snapshot, _ ->
                onChange(LocationProfile.fromFirestoreValue(snapshot?.getString(LocationProfile.FIELD)))
            }

    suspend fun parentPhone(): String? {
        val familyId = currentFamilyId() ?: return null
        return firestore.collection("families").document(familyId).get().await()
            .getString("parentPhone")
    }

    suspend fun writeLocation(familyId: String, point: Map<String, Any>) {
        val family = firestore.collection("families").document(familyId)
        val child = family.collection("children").document(currentUid())
        child.collection("locations").add(point).await()
        child.set(
            mapOf(
                "latestLocation" to point,
                "updatedAt" to FieldValue.serverTimestamp()
            ),
            SetOptions.merge()
        ).await()
        family.set(
            mapOf("latestLocation" to point, "updatedAt" to FieldValue.serverTimestamp()),
            SetOptions.merge()
        ).await()
    }

    suspend fun writeLocationsBatch(familyId: String, points: List<Map<String, Any>>) {
        if (points.isEmpty()) return
        val family = firestore.collection("families").document(familyId)
        val child = family.collection("children").document(currentUid())
        val batch = firestore.batch()
        points.forEach { point ->
            batch.set(child.collection("locations").document(), point)
        }
        val latest = points.last()
        batch.set(
            child,
            mapOf(
                "latestLocation" to latest,
                "updatedAt" to FieldValue.serverTimestamp()
            ),
            SetOptions.merge()
        )
        batch.set(
            family,
            mapOf(
                "latestLocation" to latest,
                "updatedAt" to FieldValue.serverTimestamp()
            ),
            SetOptions.merge()
        )
        batch.commit().await()
    }

    fun observeChildren(familyId: String, onChange: (List<ChildAccount>) -> Unit): ListenerRegistration =
        firestore.collection("families").document(familyId).collection("children")
            .orderBy("childName")
            .addSnapshotListener { snapshot, error ->
                if (error != null || snapshot == null) return@addSnapshotListener
                onChange(snapshot.documents.map(ChildAccount::from))
            }

    fun observeLatest(
        familyId: String,
        childUid: String?,
        onChange: (LocationPoint?) -> Unit
    ): ListenerRegistration =
        latestLocationSource(familyId, childUid)
            .addSnapshotListener { snapshot, error ->
                if (error != null || snapshot == null) return@addSnapshotListener
                val data = snapshot?.get("latestLocation") as? Map<*, *>
                val point = data?.let(::locationPointFromMap)
                val receivedAt = snapshot?.getTimestamp("updatedAt")
                onChange(
                    if (point != null && receivedAt != null && receivedAt > point.recordedAt) {
                        point.copy(recordedAt = receivedAt)
                    } else {
                        point
                    }
                )
            }

    fun observeHistory(
        familyId: String,
        childUid: String?,
        limit: Long = 1000,
        onChange: (List<LocationPoint>) -> Unit
    ): ListenerRegistration =
        historyLocationSource(familyId, childUid)
            .whereGreaterThanOrEqualTo(
                "recordedAt",
                com.google.firebase.Timestamp(Date(System.currentTimeMillis() - 30L * 24L * 60L * 60L * 1000L))
            )
            .orderBy("recordedAt", Query.Direction.DESCENDING)
            .limit(limit)
            .addSnapshotListener { snapshot, error ->
                if (error != null || snapshot == null) return@addSnapshotListener
                onChange(snapshot.documents.mapNotNull(LocationPoint::from))
            }

    fun observeSafetyEvents(familyId: String, onChange: (List<SafetyEvent>) -> Unit): ListenerRegistration =
        firestore.collection("families").document(familyId).collection("safetyEvents")
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .limit(50)
            .addSnapshotListener { snapshot, error ->
                if (error != null || snapshot == null) return@addSnapshotListener
                onChange(snapshot.documents.map(SafetyEvent::from))
            }

    fun observeFlags(familyId: String, onChange: (List<PlaceFlag>) -> Unit): ListenerRegistration =
        firestore.collection("families").document(familyId).collection("flags")
            .orderBy("name")
            .addSnapshotListener { snapshot, error ->
                if (error != null || snapshot == null) return@addSnapshotListener
                onChange(snapshot.documents.mapNotNull(PlaceFlag::from))
            }

    suspend fun addFlag(
        familyId: String,
        name: String,
        latitude: Double,
        longitude: Double,
        radiusMeters: Double
    ) {
        firestore.collection("families").document(familyId).collection("flags").add(
            mapOf(
                "name" to name.trim(),
                "position" to GeoPoint(latitude, longitude),
                "radiusMeters" to radiusMeters,
                "childInside" to false,
                "updatedAt" to FieldValue.serverTimestamp()
            )
        ).await()
    }

    suspend fun updateFlagState(familyId: String, flagId: String, inside: Boolean) {
        firestore.collection("families").document(familyId).collection("flags")
            .document(flagId)
            .update(
                mapOf(
                    "childInside" to inside,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
    }

    suspend fun updateFlag(
        familyId: String,
        flagId: String,
        name: String,
        latitude: Double,
        longitude: Double,
        radiusMeters: Double
    ) {
        firestore.collection("families").document(familyId).collection("flags")
            .document(flagId).update(
                mapOf(
                    "name" to name.trim(),
                    "position" to GeoPoint(latitude, longitude),
                    "radiusMeters" to radiusMeters,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
    }

    suspend fun deleteFlag(familyId: String, flagId: String) {
        firestore.collection("families").document(familyId).collection("flags")
            .document(flagId).delete().await()
    }

    suspend fun updateFlagLocation(familyId: String, flagId: String, latitude: Double, longitude: Double) {
        firestore.collection("families").document(familyId).collection("flags")
            .document(flagId).update(
                mapOf("position" to GeoPoint(latitude, longitude), "updatedAt" to FieldValue.serverTimestamp())
            ).await()
    }

    suspend fun getFlags(familyId: String): List<PlaceFlag> =
        firestore.collection("families").document(familyId).collection("flags")
            .get().await().documents.mapNotNull(PlaceFlag::from)

    private fun latestLocationSource(familyId: String, childUid: String?) =
        if (childUid.isNullOrBlank()) {
            firestore.collection("families").document(familyId)
        } else {
            firestore.collection("families").document(familyId)
                .collection("children").document(childUid)
        }

    private fun historyLocationSource(familyId: String, childUid: String?) =
        if (childUid.isNullOrBlank()) {
            firestore.collection("families").document(familyId).collection("locations")
        } else {
            firestore.collection("families").document(familyId)
                .collection("children").document(childUid)
                .collection("locations")
        }

    private fun locationPointFromMap(data: Map<*, *>): LocationPoint? {
        val position = data["position"] as? GeoPoint ?: return null
        return LocationPoint(
            latitude = position.latitude,
            longitude = position.longitude,
            accuracyMeters = (data["accuracyMeters"] as? Number)?.toDouble() ?: 0.0,
            speedMetersPerSecond = (data["speedMetersPerSecond"] as? Number)?.toDouble() ?: 0.0,
            batteryPercent = (data["batteryPercent"] as? Number)?.toInt() ?: 0,
            moving = data["moving"] as? Boolean ?: false,
            recordedAt = data["recordedAt"] as? com.google.firebase.Timestamp
                ?: com.google.firebase.Timestamp.now()
        )
    }
}
