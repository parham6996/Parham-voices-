package com.example.data.remote

import android.content.Context
import com.example.R
import com.example.firebase.OperationType
import com.example.firebase.handleFirestoreError
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

sealed interface CloudSyncUiState<out T> {
    data object Loading : CloudSyncUiState<Nothing>
    data class Success<T>(val data: T) : CloudSyncUiState<T>
    data class Error(val message: String) : CloudSyncUiState<Nothing>
}

class CloudSyncRepository(
    private val db: FirebaseFirestore
) {
    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        )
    )

    private val auth = Firebase.auth

    private fun requireUserId(): String {
        return auth.currentUser?.uid?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("لطفاً ابتدا با حساب گوگل وارد شوید.")
    }

    private fun safeDocId(raw: String): String {
        val cleaned = raw.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").trim('_')
        return cleaned.ifBlank { "doc_${System.currentTimeMillis()}" }.take(128)
    }

    private fun userDocRef(uid: String) = db.collection("users").document(uid)

    fun observeUserProfile(): Flow<CloudUserProfile?> = flow {
        val uid = requireUserId()
        val path = "users/$uid"
        emitAll(
            userDocRef(uid).snapshots()
                .map { snapshot ->
                    snapshot.toObject(
                        CloudUserProfile::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val ex = firestoreError ?: (error as? Exception)
                    if (ex != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(ex, OperationType.GET, path)
                    }
                    throw error
                }
        )
    }

    fun observeVoiceProfiles(): Flow<List<CloudVoiceProfile>> = flow {
        val uid = requireUserId()
        val path = "users/$uid/voiceProfiles"
        emitAll(
            userDocRef(uid).collection("voiceProfiles")
                .orderBy("updatedAt", Query.Direction.DESCENDING)
                .snapshots()
                .map { snap ->
                    snap.toObjects(
                        CloudVoiceProfile::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val ex = firestoreError ?: (error as? Exception)
                    if (ex != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(ex, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    fun observeSpeechRecords(): Flow<List<CloudSpeechRecord>> = flow {
        val uid = requireUserId()
        val path = "users/$uid/speechRecords"
        emitAll(
            userDocRef(uid).collection("speechRecords")
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .limit(50)
                .snapshots()
                .map { snap ->
                    snap.toObjects(
                        CloudSpeechRecord::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val ex = firestoreError ?: (error as? Exception)
                    if (ex != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(ex, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    suspend fun ensureUserProfile(
        displayName: String,
        photoUrl: String?,
        preferredAccentId: String = "tehrani",
        preferredLanguageId: String = "fa",
        preferredEmotionId: String = "neutral",
        preferredDubModeId: String = "both",
        preferredDubEngineId: String = "auto_failover"
    ): Result<Unit> {
        var path = "users/unauthenticated"
        return try {
            val uid = requireUserId()
            val ref = userDocRef(uid)
            path = ref.path
            val safeName = displayName.trim().ifBlank { "کاربر ParHam" }.take(100)
            val safePhoto = photoUrl?.trim()?.takeIf { it.isNotBlank() && it.length <= 500 }

            val existing = ref.get().await()
            if (!existing.exists()) {
                val payload = mapOf<String, Any?>(
                    "userId" to uid,
                    "displayName" to safeName,
                    "photoUrl" to safePhoto,
                    "preferredAccentId" to preferredAccentId.take(40).ifBlank { "tehrani" },
                    "preferredLanguageId" to preferredLanguageId.take(40).ifBlank { "fa" },
                    "preferredEmotionId" to preferredEmotionId.take(40).ifBlank { "neutral" },
                    "preferredDubModeId" to preferredDubModeId.take(40).ifBlank { "both" },
                    "preferredDubEngineId" to preferredDubEngineId.take(40).ifBlank { "auto_failover" },
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                ).filterValues { it != null }
                ref.set(payload).await()
            } else {
                val updates = mapOf<String, Any?>(
                    "displayName" to safeName,
                    "photoUrl" to safePhoto,
                    "updatedAt" to FieldValue.serverTimestamp()
                ).filterValues { it != null }
                ref.update(updates).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    suspend fun updatePreferences(
        preferredAccentId: String? = null,
        preferredLanguageId: String? = null,
        preferredEmotionId: String? = null,
        preferredDubModeId: String? = null,
        preferredDubEngineId: String? = null
    ): Result<Unit> {
        var path = "users/unauthenticated"
        return try {
            val uid = requireUserId()
            val ref = userDocRef(uid)
            path = ref.path
            val updates = buildMap<String, Any> {
                preferredAccentId?.takeIf { it.isNotBlank() }?.let { put("preferredAccentId", it.take(40)) }
                preferredLanguageId?.takeIf { it.isNotBlank() }?.let { put("preferredLanguageId", it.take(40)) }
                preferredEmotionId?.takeIf { it.isNotBlank() }?.let { put("preferredEmotionId", it.take(40)) }
                preferredDubModeId?.takeIf { it.isNotBlank() }?.let { put("preferredDubModeId", it.take(40)) }
                preferredDubEngineId?.takeIf { it.isNotBlank() }?.let { put("preferredDubEngineId", it.take(40)) }
                put("updatedAt", FieldValue.serverTimestamp())
            }
            if (updates.size > 1) {
                ref.update(updates).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun upsertVoiceProfile(
        elevenLabsVoiceId: String,
        name: String,
        description: String,
        accentId: String,
        sampleCount: Int
    ): Result<Unit> {
        var path = "users/unauthenticated/voiceProfiles"
        return try {
            val uid = requireUserId()
            val docId = safeDocId(elevenLabsVoiceId)
            val ref = userDocRef(uid).collection("voiceProfiles").document(docId)
            path = ref.path
            val safeVoiceId = elevenLabsVoiceId.trim().take(128).ifBlank { docId }
            val safeName = name.trim().take(100).ifBlank { "صدای من" }
            val safeDesc = description.trim().take(500)
            val safeAccent = accentId.trim().take(40).ifBlank { "tehrani" }
            val safeSamples = sampleCount.coerceIn(0, 500)

            val snap = ref.get().await()
            if (!snap.exists()) {
                val payload = mapOf(
                    "userId" to uid,
                    "elevenLabsVoiceId" to safeVoiceId,
                    "name" to safeName,
                    "description" to safeDesc,
                    "accentId" to safeAccent,
                    "sampleCount" to safeSamples,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                ref.set(payload).await()
            } else {
                val updates = mapOf(
                    "elevenLabsVoiceId" to safeVoiceId,
                    "name" to safeName,
                    "description" to safeDesc,
                    "accentId" to safeAccent,
                    "sampleCount" to safeSamples,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                ref.update(updates).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    suspend fun deleteVoiceProfile(elevenLabsVoiceId: String): Result<Unit> {
        var path = "users/unauthenticated/voiceProfiles"
        return try {
            val uid = requireUserId()
            val docId = safeDocId(elevenLabsVoiceId)
            val ref = userDocRef(uid).collection("voiceProfiles").document(docId)
            path = ref.path
            ref.delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    suspend fun saveSpeechRecord(
        voiceName: String,
        originalText: String,
        adaptedText: String,
        accentId: String,
        emotionId: String,
        pitch: Float,
        speed: Float,
        stability: Float,
        similarityBoost: Float
    ): Result<Unit> {
        var path = "users/unauthenticated/speechRecords"
        return try {
            val uid = requireUserId()
            val ref = userDocRef(uid).collection("speechRecords").document()
            path = ref.path
            val payload = mapOf(
                "userId" to uid,
                "voiceName" to voiceName.trim().take(100).ifBlank { "گوینده" },
                "originalText" to originalText.take(4000),
                "adaptedText" to adaptedText.take(5000),
                "accentId" to accentId.trim().take(40).ifBlank { "tehrani" },
                "emotionId" to emotionId.trim().take(40).ifBlank { "neutral" },
                "pitch" to (if (pitch.isFinite()) pitch.coerceIn(0.5f, 2.0f) else 1.0f).toDouble(),
                "speed" to (if (speed.isFinite()) speed.coerceIn(0.5f, 2.0f) else 1.0f).toDouble(),
                "stability" to (if (stability.isFinite()) stability.coerceIn(0.0f, 1.0f) else 0.55f).toDouble(),
                "similarityBoost" to (if (similarityBoost.isFinite()) similarityBoost.coerceIn(0.0f, 1.0f) else 0.8f).toDouble(),
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            ref.set(payload).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    suspend fun saveChatMessage(role: String, text: String): Result<Unit> {
        var path = "users/unauthenticated/chatMessages"
        return try {
            val uid = requireUserId()
            val safeText = text.trim().take(8000)
            if (safeText.isBlank()) return Result.success(Unit)
            val safeRole = if (role == "user") "user" else "model"
            val ref = userDocRef(uid).collection("chatMessages").document()
            path = ref.path
            val payload = mapOf(
                "userId" to uid,
                "role" to safeRole,
                "text" to safeText,
                "createdAt" to FieldValue.serverTimestamp()
            )
            ref.set(payload).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    suspend fun savePodcastScriptSummary(
        title: String,
        episodeMode: String,
        accentId: String,
        turnsCount: Int
    ): Result<Unit> {
        var path = "users/unauthenticated/podcastScripts"
        return try {
            val uid = requireUserId()
            val ref = userDocRef(uid).collection("podcastScripts").document()
            path = ref.path
            val payload = mapOf(
                "userId" to uid,
                "title" to title.trim().take(160).ifBlank { "اپیزود جدید" },
                "episodeMode" to episodeMode.trim().take(60).ifBlank { "PODCAST_TALK" },
                "accentId" to accentId.trim().take(40).ifBlank { "tehrani" },
                "turnsCount" to turnsCount.coerceIn(1, 50),
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            ref.set(payload).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }
}
