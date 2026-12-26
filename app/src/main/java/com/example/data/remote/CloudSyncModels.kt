package com.example.data.remote

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

@Keep
@IgnoreExtraProperties
data class CloudUserProfile(
    @DocumentId val id: String = "",
    val userId: String = "",
    val displayName: String = "",
    val photoUrl: String? = null,
    val preferredAccentId: String = "tehrani",
    val preferredLanguageId: String = "fa",
    val preferredEmotionId: String = "neutral",
    val preferredDubModeId: String = "both",
    val preferredDubEngineId: String = "auto_failover",
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class CloudVoiceProfile(
    @DocumentId val id: String = "",
    val userId: String = "",
    val elevenLabsVoiceId: String = "",
    val name: String = "",
    val description: String = "",
    val accentId: String = "tehrani",
    val sampleCount: Long = 0L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class CloudSpeechRecord(
    @DocumentId val id: String = "",
    val userId: String = "",
    val voiceName: String = "",
    val originalText: String = "",
    val adaptedText: String = "",
    val accentId: String = "tehrani",
    val emotionId: String = "neutral",
    val pitch: Double = 1.0,
    val speed: Double = 1.0,
    val stability: Double = 0.55,
    val similarityBoost: Double = 0.8,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class CloudChatMessage(
    @DocumentId val id: String = "",
    val userId: String = "",
    val role: String = "user",
    val text: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class CloudPodcastScript(
    @DocumentId val id: String = "",
    val userId: String = "",
    val title: String = "",
    val episodeMode: String = "PODCAST_TALK",
    val accentId: String = "tehrani",
    val turnsCount: Long = 1L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)
