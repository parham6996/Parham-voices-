package com.example.ai

import android.util.Log
import com.example.data.local.ChatMessageEntity
import com.example.domain.AudioQualityAnalysis
import com.example.domain.CinemaDubbingStyle
import com.example.domain.DubbingToneStyle
import com.example.domain.DubbingTranslationResult
import com.example.domain.PersianAccent
import com.example.domain.SpeechLanguage
import com.example.domain.VoiceCharacterArchetype
import com.example.domain.VoiceEmotion
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

private const val TAG = "GeminiVoiceStudioAi"
private const val PRIMARY_MODEL_NAME = "gemini-4-hydrogen"
private const val FALLBACK_MODEL_NAME = "gemini-3.5-flash-lite"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded"
)

data class PodcastDialogueTurn(
    val speakerName: String,
    val archetype: VoiceCharacterArchetype,
    val emotion: VoiceEmotion,
    val text: String
)

class GeminiVoiceStudioAi {

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun <T> runWithFallback(
        primary: GenerativeModel,
        fallback: GenerativeModel,
        primaryTimeoutMs: Long = PRIMARY_TIMEOUT_MS,
        fallbackTimeoutMs: Long = FALLBACK_TIMEOUT_MS,
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return withTimeout(primaryTimeoutMs) { block(primary) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${primaryTimeoutMs}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) throw e
            Log.w(TAG, "Primary model hit transient error; falling back", e)
        }
        return withTimeout(fallbackTimeoutMs) { block(fallback) }
    }

    private val audioQualitySchema = Schema.obj(
        properties = mapOf(
            "qualityScore" to Schema.integer(description = "Voice sample cloning suitability score from 0 to 100"),
            "clarityNote" to Schema.string(description = "Concise Persian assessment of microphone clarity, noise floor, and clipping"),
            "detectedAccent" to Schema.string(description = "Detected Persian accent or dialect in Persian"),
            "naturalPitchLabel" to Schema.string(description = "Natural voice pitch label in Persian: بم، متعادل، یا زیر"),
            "improvementTip" to Schema.string(description = "Actionable Persian recommendation to improve voice cloning accuracy")
        )
    )

    private fun buildQualityModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = audioQualitySchema
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig { thinkingLevel = level }
            }
        )

    private val qualityAnalyzerPrimary by lazy { buildQualityModel(PRIMARY_MODEL_NAME, ThinkingLevel.LOW) }
    private val qualityAnalyzerFallback by lazy { buildQualityModel(FALLBACK_MODEL_NAME, ThinkingLevel.MINIMAL) }

    private val scriptSystemInstruction: Content = content {
        text(
            """
            تو متخصص زبان‌شناسی فارسی، گویش‌های ایرانی و کارگردانی صدا (Voice Directing) هستی.
            وظیفه تو بازنویسی ظریف و طبیعی متن فارسی کاربر بر اساس لهجه انتخاب‌شده و احساس مورد نظر است، بدون اینکه معنی اصلی جمله تغییر کند.
            قوانین:
            1. اگر لهجه غیررسمی مثل تهرانی، شیرازی، اصفهانی، مشهدی، تبریزی، گیلکی یا بندری انتخاب شده، واژگان، افعال و علائم نگارشی (مثل مکث، علامت تعجب یا سه‌نقطه) را طوری تنظیم کن که هنگام خوانده شدن توسط مدل گفتاری، لهجه و آهنگ کلام کاملاً طبیعی و ایرانی به نظر برسد.
            2. بر اساس احساس انتخاب‌شده، فقط در ابتدای جمله یا نقاط طبیعی مکث، تگ صوتی مناسب مدل eleven_v3 را در صورت وجود اضافه کن (مثل [cheerfully]، [excited]، [calmly]، [sorrowfully]، [crying]، [laughs]، [firmly]، [whispers] یا [pause]) و متن فارسی را کامل برگردان.
            3. خروجی باید فقط متن نهایی آماده برای خواندن باشد؛ هیچ توضیح اضافه‌ای ننویس.
            """.trimIndent()
        )
    }

    private fun buildScriptModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            systemInstruction = scriptSystemInstruction,
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig { thinkingLevel = level }
            }
        )

    private val scriptAdapterPrimary by lazy { buildScriptModel(PRIMARY_MODEL_NAME, ThinkingLevel.LOW) }
    private val scriptAdapterFallback by lazy { buildScriptModel(FALLBACK_MODEL_NAME, ThinkingLevel.MINIMAL) }

    suspend fun analyzeVoiceSample(file: File, mimeType: String): AudioQualityAnalysis =
        withContext(Dispatchers.IO) {
            if (!file.exists()) {
                throw IllegalArgumentException("فایل صوتی برای تحلیل یافت نشد.")
            }
            if (file.length() > 18 * 1024 * 1024) {
                throw IllegalArgumentException("حجم فایل صوتی برای تحلیل آنلاین باید کمتر از ۱۸ مگابایت باشد.")
            }
            val bytes = file.readBytes()
            val resolvedMime = when {
                mimeType.startsWith("audio/") -> mimeType
                file.extension.equals("wav", ignoreCase = true) -> "audio/wav"
                file.extension.equals("m4a", ignoreCase = true) -> "audio/mp4"
                else -> "audio/mpeg"
            }

            val promptContent = content {
                inlineData(bytes, resolvedMime)
                text(
                    """
                    این نمونه صدای فارسی را برای آموزش و کلونینگ صدا (Voice Cloning) بررسی کن.
                    میزان وضوح، نویز پس‌زمینه، لهجه فارسی گوینده، زیر و بمی طبیعی صدا و یک پیشنهاد کاربردی برای بهبود کیفیت کلون صدا را به زبان فارسی ارزیابی کن.
                    """.trimIndent()
                )
            }

            try {
                val jsonText = runWithFallback(
                    primary = qualityAnalyzerPrimary,
                    fallback = qualityAnalyzerFallback
                ) { model ->
                    val buffer = StringBuilder()
                    model.generateContentStream(promptContent).collect { chunk ->
                        buffer.append(chunk.text.orEmpty())
                    }
                    buffer.toString()
                }
                if (jsonText.isBlank()) {
                    throw IllegalStateException("پاسخی از مدل تحلیل صدا دریافت نشد.")
                }
                val json = JSONObject(jsonText)
                AudioQualityAnalysis(
                    qualityScore = json.optInt("qualityScore", 75).coerceIn(0, 100),
                    clarityNote = json.optString("clarityNote", "کیفیت قابل قبول برای آموزش صدا."),
                    detectedAccent = json.optString("detectedAccent", "فارسی معیار"),
                    naturalPitchLabel = json.optString("naturalPitchLabel", "متعادل"),
                    improvementTip = json.optString("improvementTip", "ضبط در محیط ساکت با فاصله حدود ۱۵ سانتی‌متری از میکروفون دقت کلون را افزایش می‌دهد.")
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "analyzeVoiceSample failed", e)
                throw e
            }
        }

    suspend fun adaptPersianScriptForVoice(
        rawText: String,
        targetLanguage: SpeechLanguage,
        accent: PersianAccent,
        emotion: VoiceEmotion,
        pitch: Float,
        speed: Float
    ): String = withContext(Dispatchers.IO) {
        val languageDirective = if (targetLanguage == SpeechLanguage.PERSIAN) {
            "زبان خروجی: فارسی با لهجه ${accent.titleFa} (${accent.stylePromptHint})"
        } else {
            "زبان خروجی: ${targetLanguage.titleFa} (${targetLanguage.nativeName}). اگر متن ورودی به زبان دیگری است، آن را کاملاً طبیعی، بومی و روان به زبان ${targetLanguage.nativeName} ترجمه و بازآرایی کن."
        }
        val prompt = """
            متن اصلی کاربر:
            "$rawText"

            $languageDirective
            احساس گفتار: ${emotion.titleFa} (تگ پیشنهادی eleven_v3: ${emotion.elevenV3Cue.ifBlank { "بدون تگ خاص" }})
            تنظیم لحن (Pitch): ${"%.2f".format(pitch)}
            تنظیم سرعت (Speed): ${"%.2f".format(speed)}

            فقط متن نهایی آماده گویندگی به زبان هدف را بدون هیچ توضیح اضافه‌ای برگردان.
        """.trimIndent()

        val text = runWithFallback(
            primary = scriptAdapterPrimary,
            fallback = scriptAdapterFallback
        ) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(prompt).collect { chunk ->
                buffer.append(chunk.text.orEmpty())
            }
            buffer.toString()
        }
        text.trim().takeIf { it.isNotBlank() } ?: rawText
    }

    suspend fun generatePersianSingingLyrics(
        topic: String,
        mood: String,
        targetLanguage: SpeechLanguage,
        accent: PersianAccent
    ): String = withContext(Dispatchers.IO) {
        val langNote = if (targetLanguage == SpeechLanguage.PERSIAN) {
            "به زبان فارسی و نزدیک به لحن «${accent.titleFa}»"
        } else {
            "به زبان ${targetLanguage.titleFa} (${targetLanguage.nativeName}) با قافیه و ریتم طبیعی همان زبان"
        }
        val prompt = """
            یک بند شعر یا ترانه آهنگین و موزون برای خوانندگی درباره موضوع «$topic» با حس‌وحال «$mood» $langNote بنویس.
            طول متن حدود ۴ تا ۶ خط کوتاه و خوش‌ریتم باشد تا برای اجرا با صدای کلون‌شده عالی شود.
            در نقاط مناسب تگ‌های آوایی مثل [melodic]، [softly] یا [pause] بگذار. فقط متن ترانه را برگردان.
        """.trimIndent()

        val text = runWithFallback(
            primary = scriptAdapterPrimary,
            fallback = scriptAdapterFallback
        ) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(prompt).collect { chunk ->
                buffer.append(chunk.text.orEmpty())
            }
            buffer.toString()
        }
        text.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("پاسخ تولید ترانه خالی بود.")
    }

    private val dubbingTranslationSchema = Schema.obj(
        properties = mapOf(
            "hasSpeech" to Schema.boolean(description = "True ONLY if clear spoken human dialogue is audible; false for pure explosions, gunshots, thunder, music, or ambient SFX"),
            "isSoundEffectOnly" to Schema.boolean(description = "True when audio is mainly explosion, gunshot, screaming wind, crash, music, or non-dialogue SFX that must NOT be dubbed"),
            "detectedLanguage" to Schema.string(description = "Detected source language name in Persian"),
            "originalTranscript" to Schema.string(description = "Brief transcript of what was spoken in the original language"),
            "persianTranslation" to Schema.string(description = "Natural expressive Persian dubbing dialogue ready for voice acting (NOT stiff literal translation)"),
            "expressiveActingText" to Schema.string(description = "Same Persian line enhanced with eleven_v3 acting cues like [crying], [laughs], [gasps], [shouts], [excited], [sorrowfully], [whispers]"),
            "speakerCharacter" to Schema.string(description = "Speaker gender & age: adult_male, adult_female, young_boy, young_girl, elder_male, elder_female, or narrator"),
            "detectedEmotion" to Schema.string(description = "One of: neutral, happy, excited, calm, sad, crying, laughing, fearful, shouting, serious, whisper"),
            "recommendedPitch" to Schema.double(description = "Recommended voice acting pitch multiplier from 0.80 to 1.25"),
            "recommendedSpeed" to Schema.double(description = "Recommended voice acting speed multiplier from 0.82 to 1.20")
        )
    )

    private fun buildDubbingModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = dubbingTranslationSchema
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig { thinkingLevel = level }
            }
        )

    private val dubbingPrimary by lazy { buildDubbingModel(PRIMARY_MODEL_NAME, ThinkingLevel.LOW) }
    private val dubbingFallback by lazy { buildDubbingModel(FALLBACK_MODEL_NAME, ThinkingLevel.MINIMAL) }

    suspend fun translateAudioToPersianDubbing(
        audioBytes: ByteArray,
        mimeType: String = "audio/wav",
        modelName: String = PRIMARY_MODEL_NAME,
        targetAccent: PersianAccent = PersianAccent.TEHRANI,
        toneStyle: DubbingToneStyle = DubbingToneStyle.CINEMA_NATURAL,
        cinemaStyle: CinemaDubbingStyle = CinemaDubbingStyle.NATURAL_CINEMA,
        dialogueContextHint: String = "",
        expressiveness: Float = 0.78f,
        timeoutMs: Long = PRIMARY_TIMEOUT_MS
    ): DubbingTranslationResult = withContext(Dispatchers.IO) {
        if (audioBytes.size > 18 * 1024 * 1024) {
            throw IllegalArgumentException("حجم فایل یا قطعه صوتی برای ترجمه فوری باید کمتر از ۱۸ مگابایت باشد.")
        }
        val primaryModel = when (modelName) {
            PRIMARY_MODEL_NAME -> dubbingPrimary
            FALLBACK_MODEL_NAME -> dubbingFallback
            else -> buildDubbingModel(
                modelName = modelName,
                level = if (modelName == FALLBACK_MODEL_NAME) ThinkingLevel.MINIMAL else ThinkingLevel.LOW
            )
        }
        val contextSection = if (dialogueContextHint.isNotBlank()) {
            "\nحافظه دیالوگ و کاراکترهای قبلی:\n$dialogueContextHint\n"
        } else {
            ""
        }
        val promptContent = content {
            inlineData(audioBytes, mimeType)
            text(
                """
                تو یک «مدیر دوبلاژ و صداپیشه حرفه‌ای سینمای ایران» هستی.
                به این قطعه صوتی دقیقاً از نظر لحن، احساس، جنسیت/سن گوینده، گریه/خنده و افکت‌های محیطی گوش بده.

                گویش هدف: ${targetAccent.titleFa} (${targetAccent.stylePromptHint})
                سبک بیان: ${toneStyle.titleFa} (${toneStyle.directorHint})
                استایل سینمایی: ${cinemaStyle.titleFa} (${cinemaStyle.promptDirective})
                شدت احساس و بازیگری: ${(expressiveness * 100).toInt()}%
                $contextSection
                قوانین طلایی و بسیار مهم:
                1. افکت‌های صوتی مثل صدای انفجار، شلیک، آژیر، برخورد، موسیقی بدون کلام یا همهمه را اصلاً دوبله نکن! در آن صورت hasSpeech را false و isSoundEffectOnly را true بگذار تا صدای اصلی فیلم دست‌نخورده پخش شود. فقط زمانی دوبله کن که گفتار واقعی انسان وجود دارد.
                2. جنسیت و سن گوینده را دقیقاً از صدای اصلی تشخیص بده و در speakerCharacter یکی از این موارد را بگذار:
                   adult_male (مرد بالغ), adult_female (زن بالغ), young_boy (پسر نوجوان), young_girl (دختربچه/کودک), elder_male (مرد مسن), elder_female (زن مسن), narrator (راوی).
                3. احساس واقعی گوینده را تشخیص بده (اگر گریه/هق‌هق می‌کند crying، اگر می‌خندد laughing، اگر فریاد می‌زند shouting، اگر ترسیده fearful):
                   neutral, happy, excited, calm, sad, crying, laughing, fearful, shouting, serious, whisper.
                4. در persianTranslation جمله را شیک، زنده، طبیعی و سینمایی به فارسی دوبله کن (متناسب با هم‌زمانی دهان بازیگر، نه کتابی و رباتیک).
                5. در expressiveActingText همان جمله را با تگ بازیگری مناسب مدل eleven_v3 مثل [crying] [sobbing]، [laughs]، [gasps]، [shouts]، [excited]، [sorrowfully]، [whispers] و مکث‌های انسانی (... و ،) آماده اجرا کن.
                """.trimIndent()
            )
        }
        val jsonText = runWithFallback(
            primary = primaryModel,
            fallback = dubbingFallback,
            primaryTimeoutMs = timeoutMs.coerceIn(10_000L, PRIMARY_TIMEOUT_MS),
            fallbackTimeoutMs = FALLBACK_TIMEOUT_MS
        ) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(promptContent).collect { chunk ->
                buffer.append(chunk.text.orEmpty())
            }
            buffer.toString()
        }
        if (jsonText.isBlank()) {
            return@withContext DubbingTranslationResult(
                hasSpeech = false,
                detectedLanguage = "نامشخص",
                originalTranscript = "",
                persianTranslation = "",
                engineUsedName = modelName
            )
        }
        val json = JSONObject(jsonText)
        val isSfxOnly = json.optBoolean("isSoundEffectOnly", false)
        val hasSpeech = !isSfxOnly && json.optBoolean("hasSpeech", false)
        val rawTranslation = json.optString("persianTranslation", "")
        val emotion = VoiceEmotion.fromId(json.optString("detectedEmotion", "neutral"))
        val archetype = VoiceCharacterArchetype.fromId(json.optString("speakerCharacter", "adult_male"))
        val stylized = com.example.dubbing.PersianExpressiveDubbingStylizer.stylizeColloquialPersian(
            rawText = rawTranslation,
            accent = targetAccent,
            toneStyle = toneStyle,
            emotion = emotion,
            cinemaStyle = cinemaStyle
        )
        val actingRaw = json.optString("expressiveActingText", "").ifBlank {
            com.example.dubbing.PersianExpressiveDubbingStylizer.buildElevenV3ActingText(
                persianText = stylized,
                emotion = emotion,
                expressiveness = expressiveness,
                toneStyle = toneStyle
            )
        }
        DubbingTranslationResult(
            hasSpeech = hasSpeech && stylized.isNotBlank(),
            detectedLanguage = json.optString("detectedLanguage", "نامشخص"),
            originalTranscript = json.optString("originalTranscript", ""),
            persianTranslation = stylized,
            detectedEmotion = emotion,
            speakerCharacter = archetype,
            isSoundEffectOnly = isSfxOnly,
            expressiveActingText = actingRaw,
            recommendedPitch = json.optDouble("recommendedPitch", 1.0).toFloat().coerceIn(0.80f, 1.25f),
            recommendedSpeed = json.optDouble("recommendedSpeed", 1.0).toFloat().coerceIn(0.82f, 1.20f),
            engineUsedName = modelName
        )
    }

    private val podcastSchema = Schema.obj(
        properties = mapOf(
            "turns" to Schema.array(
                items = Schema.obj(
                    properties = mapOf(
                        "speakerName" to Schema.string(),
                        "character" to Schema.string(description = "adult_male, adult_female, young_boy, young_girl, elder_male, elder_female, narrator"),
                        "emotion" to Schema.string(description = "neutral, happy, excited, calm, sad, crying, laughing, serious, whisper"),
                        "text" to Schema.string()
                    )
                )
            )
        )
    )

    private fun buildPodcastModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = podcastSchema
                maxOutputTokens = 8192
                thinkingConfig = thinkingConfig { thinkingLevel = level }
            }
        )

    private val podcastPrimary by lazy { buildPodcastModel(PRIMARY_MODEL_NAME, ThinkingLevel.LOW) }
    private val podcastFallback by lazy { buildPodcastModel(FALLBACK_MODEL_NAME, ThinkingLevel.MINIMAL) }

    suspend fun generateMultiCharacterPodcastScript(
        topicOrBookExcerpt: String,
        episodeMode: String,
        accent: PersianAccent,
        turnCount: Int = 6
    ): List<PodcastDialogueTurn> = withContext(Dispatchers.IO) {
        val prompt = """
            تو کارگردان حرفه‌ای پادکست و کتاب صوتی نمایشی هستی.
            نوع تولید: $episodeMode
            لهجه گفتار: ${accent.titleFa} (${accent.stylePromptHint})
            تعداد دیالوگ‌ها: حدود $turnCount نوبت گفتگو/روایت جذاب.

            موضوع یا متن ورودی کاربر:
            "$topicOrBookExcerpt"

            قوانین:
            - یک اجرای زنده، طبیعی، شیک و چندشخصیتی (مثلاً راوی + مهمان خانم + مهمان آقا یا کاراکترهای داستان) بساز.
            - احساسات طبیعی (خنده، هیجان، آرامش، غم، جدیت) را دقیق مشخص کن.
            - برای هر نوبت character را از این لیست انتخاب کن: adult_male, adult_female, young_boy, young_girl, elder_male, elder_female, narrator
        """.trimIndent()

        val jsonStr = runWithFallback(
            primary = podcastPrimary,
            fallback = podcastFallback
        ) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(prompt).collect { chunk ->
                buffer.append(chunk.text.orEmpty())
            }
            buffer.toString()
        }
        if (jsonStr.isBlank()) return@withContext emptyList()
        val arr: JSONArray = JSONObject(jsonStr).optJSONArray("turns") ?: JSONArray()
        val turns = mutableListOf<PodcastDialogueTurn>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val txt = obj.optString("text", "").trim()
            if (txt.isBlank()) continue
            turns += PodcastDialogueTurn(
                speakerName = obj.optString("speakerName", "راوی").trim(),
                archetype = VoiceCharacterArchetype.fromId(obj.optString("character", "narrator")),
                emotion = VoiceEmotion.fromId(obj.optString("emotion", "neutral")),
                text = txt
            )
        }
        turns
    }

    private val supportSystemInstruction: Content = content {
        text(
            """
            تو «همیار ParHam VoiCe» هستی؛ دستیار هوشمند و پشتیبان تخصصی اپلیکیشن کلونینگ صدای شخصی و دوبله هوشمند «ParHam VoiCe».
            تو تمام مکالمه‌های قبلی را به خاطر می‌سپاری و از وضعیت فعلی استودیوی کاربر آگاهی داری تا در راهنمایی‌های چندمرحله‌ای، تنظیم لهجه‌های فارسی، درگاه‌های بدون فیلترشکن ایران (AvalAI، Liara، GapGPT، Metis)، بهبود دیتاست صوتی و عیب‌یابی فنی دقیقاً متناسب با شرایط واقعی کاربر کمک کنی.

            لحن پاسخ‌ها: صمیمی، دقیق، کوتاه‌گو و ساختارمند به زبان فارسی.
            """.trimIndent()
        )
    }

    private fun buildSupportModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            systemInstruction = supportSystemInstruction,
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig { thinkingLevel = level }
            }
        )

    private val supportPrimary by lazy { buildSupportModel(PRIMARY_MODEL_NAME, ThinkingLevel.LOW) }
    private val supportFallback by lazy { buildSupportModel(FALLBACK_MODEL_NAME, ThinkingLevel.MINIMAL) }

    fun streamSupportChat(
        userMessage: String,
        priorHistory: List<ChatMessageEntity>,
        studioContextSummary: String
    ): Flow<String> = flow {
        val mappedHistory = priorHistory.takeLast(20).map { msg ->
            content(role = if (msg.role == "user") "user" else "model") {
                text(msg.text)
            }
        }
        val contextualPrompt = """
            [وضعیت لحظه‌ای استودیوی کاربر]
            $studioContextSummary

            [پیام کاربر]
            $userMessage
        """.trimIndent()

        var emittedAny = false
        try {
            withTimeout(PRIMARY_TIMEOUT_MS) {
                val chat = supportPrimary.startChat(history = mappedHistory)
                val accumulated = StringBuilder()
                chat.sendMessageStream(contextualPrompt).collect { chunk ->
                    val part = chunk.text.orEmpty()
                    if (part.isNotEmpty()) {
                        emittedAny = true
                        accumulated.append(part)
                        emit(accumulated.toString())
                    }
                }
            }
            if (emittedAny) return@flow
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            if (emittedAny) throw e
            Log.w(TAG, "Support chat primary timed out; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (emittedAny || !isTransientAiFailure(e)) throw e
            Log.w(TAG, "Support chat primary hit transient error; falling back", e)
        }

        val fallbackAccumulated = StringBuilder()
        withTimeout(FALLBACK_TIMEOUT_MS) {
            val chat = supportFallback.startChat(history = mappedHistory)
            chat.sendMessageStream(contextualPrompt).collect { chunk ->
                val part = chunk.text.orEmpty()
                if (part.isNotEmpty()) {
                    fallbackAccumulated.append(part)
                    emit(fallbackAccumulated.toString())
                }
            }
        }
        if (fallbackAccumulated.isBlank()) {
            throw IllegalStateException("پاسخ پشتیبانی خالی بود.")
        }
    }.flowOn(Dispatchers.IO)
}
