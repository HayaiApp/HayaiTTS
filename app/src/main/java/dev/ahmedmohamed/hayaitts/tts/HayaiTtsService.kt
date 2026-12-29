package dev.ahmedmohamed.hayaitts.tts

import android.media.AudioFormat
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import co.touchlab.kermit.Logger
import dev.ahmedmohamed.hayaitts.data.playground.PitchResampler
import dev.ahmedmohamed.hayaitts.data.playground.VoiceTuning
import dev.ahmedmohamed.hayaitts.data.playground.VoiceTuningRepository
import dev.ahmedmohamed.hayaitts.data.voices.parseLocale
import dev.ahmedmohamed.hayaitts.domain.model.InstalledVoice
import dev.ahmedmohamed.hayaitts.domain.repo.SettingsRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.koin.core.context.GlobalContext
import java.util.Locale

/**
 * System-wide TTS engine. Iterates every voice the user has installed
 * (Room), exposing each one to the TTS framework via [onGetVoices].
 *
 * Locale resolution: when the framework picks a [language/country] the
 * framework calls [onIsLanguageAvailable]; we return `LANG_AVAILABLE` if any
 * installed voice tags it (BCP-47 prefix match). The actual voice picked is
 * decided by [SynthesisRequest.voiceName].
 */
class HayaiTtsService : TextToSpeechService() {

    private val log = Logger.withTag("HayaiTtsService")

    @Volatile private var stopRequested: Boolean = false
    @Volatile private var lastSelectedVoiceId: String = ""

    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?): Int {
        val voices = runtimeOrNull()?.listAvailableVoices().orEmpty()
        val requested = buildBcp47(lang, country, variant)
        return when {
            requested.isEmpty() -> TextToSpeech.LANG_NOT_SUPPORTED
            voices.any { it.matchesLocale(requested) } -> TextToSpeech.LANG_AVAILABLE
            voices.any { it.matchesLanguage(lang) } -> TextToSpeech.LANG_AVAILABLE
            else -> TextToSpeech.LANG_NOT_SUPPORTED
        }
    }

    override fun onLoadLanguage(lang: String?, country: String?, variant: String?): Int =
        onIsLanguageAvailable(lang, country, variant)

    override fun onGetLanguage(): Array<String> {
        // The framework expects ISO-639 alpha-3 + ISO-3166 alpha-3 + variant.
        // For the currently selected voice, derive these from its first
        // language tag. Defaults to eng/USA so the framework treats the engine
        // as English-capable when no synthesis has run yet.
        val voice = runtimeOrNull()?.listAvailableVoices()?.firstOrNull { it.voiceId == lastSelectedVoiceId }
        val tag = voice?.languages?.firstOrNull() ?: "en-US"
        val locale = parseLocale(tag)
        return arrayOf(locale.isO3Language.ifEmpty { "eng" }, runCatching { locale.isO3Country }.getOrDefault("USA"), "")
    }

    override fun onGetVoices(): List<Voice> {
        val voices = runtimeOrNull()?.listAvailableVoices().orEmpty()
        return voices.flatMap { voice ->
            if (voice.speakers.size > 1) {
                voice.speakers.map { speaker ->
                    val voiceName = "${voice.voiceId}#${speaker.id}#${speaker.name}"
                    val locale = parseLocale(voice.languages.firstOrNull() ?: "en-US")
                    Voice(
                        voiceName,
                        locale,
                        Voice.QUALITY_NORMAL,
                        Voice.LATENCY_NORMAL,
                        /* requiresNetworkConnection = */ false,
                        /* features = */ emptySet(),
                    )
                }
            } else {
                listOf(voice.toFrameworkVoice())
            }
        }
    }

    override fun onIsValidVoiceName(name: String?): Int =
        if (resolveVoiceName(name) != null) TextToSpeech.SUCCESS else TextToSpeech.ERROR

    override fun onLoadVoice(name: String?): Int {
        if (resolveVoiceName(name) == null) return TextToSpeech.ERROR
        lastSelectedVoiceId = name!!
        return TextToSpeech.SUCCESS
    }

    /**
     * Parse a framework voice name and validate it against the installed
     * catalog. Returns the resolved [InstalledVoice] (and optionally the
     * speaker id parsed from a `voiceId#speakerId#name` form) on success, or
     * null if the name is malformed or unknown.
     */
    private fun resolveVoiceName(name: String?): InstalledVoice? {
        if (name.isNullOrEmpty()) return null
        val (voiceId, speakerId) = parseVoiceName(name)
        val voice = runtimeOrNull()?.listAvailableVoices().orEmpty()
            .firstOrNull { it.voiceId == voiceId } ?: return null
        if (speakerId != null && voice.speakers.none { it.id == speakerId }) return null
        return voice
    }

    /**
     * Voice names exposed via [onGetVoices] use the form
     * `voiceId#speakerId#speakerName` for multi-speaker models and plain
     * `voiceId` otherwise. This helper recovers both parts.
     */
    private fun parseVoiceName(name: String): Pair<String, Int?> {
        if (name.isEmpty()) return "" to null
        val parts = name.split("#", limit = 3)
        val voiceId = parts[0]
        val speakerId = parts.getOrNull(1)?.toIntOrNull()
        return voiceId to speakerId
    }

    override fun onStop() {
        stopRequested = true
    }

    override fun onSynthesizeText(request: SynthesisRequest, callback: SynthesisCallback) {
        stopRequested = false

        val rawText = request.charSequenceText?.toString().orEmpty()
        val text = if (rawText.length > MAX_TEXT_LENGTH) {
            rawText.substring(0, MAX_TEXT_LENGTH)
        } else rawText

        val runtime = try {
            SherpaTtsRuntime.get(applicationContext)
        } catch (t: Throwable) {
            log.e(t) { "Failed to initialise SherpaTtsRuntime" }
            callback.error()
            return
        }

        val requestVoiceName = request.voiceName ?: lastSelectedVoiceId
        val requestLanguageHint = buildBcp47(
            request.language,
            request.country,
            request.variant,
        ).ifBlank { null }
        val (selectedVoiceId, selectedSpeakerId) = parseVoiceName(requestVoiceName)
        val (fallbackVoiceId, _) = parseVoiceName(lastSelectedVoiceId)

        val candidates = runtime.listAvailableVoices()
        val voice = candidates.firstOrNull { it.voiceId == selectedVoiceId }
            ?: candidates.firstOrNull { it.voiceId == fallbackVoiceId }
            ?: candidates.firstOrNull { it.bundled }
            ?: candidates.firstOrNull()
            ?: run {
                log.e { "No voices available" }
                callback.error()
                return
            }

        if (text.isEmpty()) {
            if (callback.start(voice.sampleRateHz, AudioFormat.ENCODING_PCM_16BIT, 1) ==
                TextToSpeech.SUCCESS
            ) callback.done()
            return
        }

        val tuningRepo = runCatching { GlobalContext.get().get<VoiceTuningRepository>() }.getOrNull()
        val tuning = tuningRepo?.let { repo ->
            runCatching { runBlocking { repo.tuningFor(voice.voiceId).first() } }.getOrNull()
        } ?: VoiceTuning.Default

        val requestSpeed = (request.speechRate.toFloat() / 100f).coerceIn(0.5f, 2.0f)
        val speed = (requestSpeed * tuning.speed).coerceIn(0.5f, 2.0f)

        val settingsRepo = runCatching { GlobalContext.get().get<SettingsRepository>() }.getOrNull()
        val defaultSpeaker = settingsRepo?.let { repo ->
            runCatching { runBlocking { repo.defaultSpeakerByVoice.first()[voice.voiceId] } }.getOrNull()
        }

        val sid = selectedSpeakerId
            ?: request.params?.getString("speakerId")?.toIntOrNull()
            ?: defaultSpeaker
            ?: voice.speakers.firstOrNull()?.id
            ?: 0

        val sampleRate = try {
            runtime.sampleRateOf(voice.voiceId, languageHint = requestLanguageHint)
        } catch (t: Throwable) {
            log.e(t) { "Could not load voice ${voice.voiceId}" }
            callback.error()
            return
        }

        // Prefer true streaming: sherpa-onnx hands over audio chunks as they
        // are generated, so the first sample reaches the framework after the
        // first chunk instead of after the whole utterance. If the native call
        // fails before producing audio, fall back to sentence pipelining.
        val started =
            streamNatively(
                runtime = runtime,
                voiceId = voice.voiceId,
                text = text,
                sid = sid,
                speed = speed,
                tuning = tuning,
                languageHint = requestLanguageHint,
                sampleRate = sampleRate,
                callback = callback,
            ) ||
            streamBySentence(
                runtime = runtime,
                voiceId = voice.voiceId,
                text = text,
                sid = sid,
                speed = speed,
                tuning = tuning,
                languageHint = requestLanguageHint,
                sampleRate = sampleRate,
                callback = callback,
            )

        if (!started) {
            // Nothing synthesised: close the utterance so clients do not wait
            // for audio that will never come.
            if (callback.start(
                    sampleRate,
                    AudioFormat.ENCODING_PCM_16BIT,
                    /* channelCount = */ 1,
                ) == TextToSpeech.SUCCESS
            ) {
                callback.done()
            }
            return
        }
        callback.done()
    }

    /**
     * Native streaming: sherpa-onnx invokes [ChunkSink] on its own worker
     * thread, which only enqueues chunks. A dedicated writer thread performs
     * every [SynthesisCallback] call, because those must not be made from the
     * native thread.
     *
     * @return true when at least one chunk reached the framework.
     */
    private fun streamNatively(
        runtime: SherpaTtsRuntime,
        voiceId: String,
        text: String,
        sid: Int,
        speed: Float,
        tuning: VoiceTuning,
        languageHint: String?,
        sampleRate: Int,
        callback: SynthesisCallback,
    ): Boolean {
        val queue = java.util.concurrent.LinkedBlockingQueue<FloatArray>(16)
        val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
        val writerDone = java.util.concurrent.CountDownLatch(1)
        var started = false

        val writer = Thread {
            try {
                while (true) {
                    val chunk = queue.take()
                    if (chunk.isEmpty() || stopRequested) break
                    if (!started) {
                        if (callback.start(
                                sampleRate,
                                AudioFormat.ENCODING_PCM_16BIT,
                                /* channelCount = */ 1,
                            ) != TextToSpeech.SUCCESS
                        ) {
                            return@Thread
                        }
                        started = true
                    }
                    val samples = if (kotlin.math.abs(tuning.pitch - 1f) < 0.001f) {
                        chunk
                    } else {
                        PitchResampler.resample(chunk, tuning.pitch)
                    }
                    streamPcm(callback, samples)
                }
            } catch (t: Throwable) {
                log.e(t) { "writer thread failed" }
            } finally {
                writerDone.countDown()
            }
        }
        writer.start()

        val sink = ChunkSink(queue, stopped)
        try {
            runtime.synthesizeStreamingNative(
                voiceId = voiceId,
                text = text,
                sid = sid,
                speed = speed,
                lengthScale = tuning.lengthScale,
                noiseScale = tuning.noiseScale,
                noiseScaleW = tuning.noiseScaleW,
                languageHint = languageHint,
                sink = sink,
            )
        } catch (t: Throwable) {
            log.e(t) { "native streaming failed: ${t.message}" }
            stopped.set(true)
        } finally {
            queue.put(FloatArray(0))
            writerDone.await(3, java.util.concurrent.TimeUnit.SECONDS)
        }
        log.i { "native streaming finished: ${sink.chunkCount} chunks, started=$started" }
        return started
    }

    /**
     * Sentence pipelining: synthesise sentence by sentence and stream each one
     * as soon as it exists. Used when native streaming is unavailable.
     *
     * @return true when at least one sentence reached the framework.
     */
    private fun streamBySentence(
        runtime: SherpaTtsRuntime,
        voiceId: String,
        text: String,
        sid: Int,
        speed: Float,
        tuning: VoiceTuning,
        languageHint: String?,
        sampleRate: Int,
        callback: SynthesisCallback,
    ): Boolean {
        var started = false
        try {
            for ((index, piece) in splitForStreaming(text).withIndex()) {
                if (stopRequested) break
                val t0 = System.currentTimeMillis()
                val output = runtime.synthesize(
                    voiceId = voiceId,
                    text = piece,
                    sid = sid,
                    speed = speed,
                    pitch = tuning.pitch,
                    lengthScale = tuning.lengthScale,
                    noiseScale = tuning.noiseScale,
                    noiseScaleW = tuning.noiseScaleW,
                    languageHint = languageHint,
                )
                if (stopRequested) break
                log.i {
                    "streamed sentence ${index + 1}: " +
                        "${output.samples.size * 1000L / output.sampleRate}ms audio in " +
                        "${System.currentTimeMillis() - t0}ms (${piece.length} chars)"
                }
                if (!started) {
                    if (callback.start(
                            output.sampleRate,
                            AudioFormat.ENCODING_PCM_16BIT,
                            /* channelCount = */ 1,
                        ) != TextToSpeech.SUCCESS
                    ) {
                        return false
                    }
                    started = true
                }
                streamPcm(callback, output.samples)
            }
        } catch (t: Throwable) {
            log.e(t) { "sentence pipelining failed: ${t.message}" }
        }
        return started
    }

    private fun runtimeOrNull(): SherpaTtsRuntime? = runCatching {
        SherpaTtsRuntime.get(applicationContext)
    }.getOrNull()

    private fun InstalledVoice.toFrameworkVoice(): Voice {
        val locale = parseLocale(languages.firstOrNull() ?: "en-US")
        return Voice(
            voiceId,
            locale,
            Voice.QUALITY_NORMAL,
            Voice.LATENCY_NORMAL,
            /* requiresNetworkConnection = */ false,
            /* features = */ emptySet(),
        )
    }

    private fun InstalledVoice.matchesLocale(bcp47: String): Boolean = languages.any {
        it.equals(bcp47, ignoreCase = true)
    }

    private fun InstalledVoice.matchesLanguage(lang: String?): Boolean {
        if (lang.isNullOrEmpty()) return false
        val target = parseLocale(lang).language
        if (target.isEmpty()) return false
        return languages.any { parseLocale(it).language.equals(target, ignoreCase = true) }
    }

    /**
     * Best-effort BCP-47 builder for the (lang, country, variant) triple the
     * framework hands us. The framework uses ISO-639 alpha-3 for lang and
     * ISO-3166 alpha-3 for country; we convert via [Locale] so the comparison
     * with the catalog's BCP-47 tags (alpha-2) works.
     */
    private fun buildBcp47(lang: String?, country: String?, variant: String?): String {
        if (lang.isNullOrEmpty()) return ""
        // Locale(String) does not accept ISO-639 alpha-3 reliably; build via Builder.
        val locale = runCatching {
            val builder = Locale.Builder()
            // Try alpha-2 first; if the input is alpha-3, Locale.forLanguageTag handles it.
            val candidate = Locale.forLanguageTag(lang)
            if (candidate.language.isEmpty()) {
                builder.setLanguage(lang.lowercase()).build()
            } else {
                candidate
            }
        }.getOrNull() ?: return ""
        val final = if (!country.isNullOrEmpty()) {
            runCatching {
                Locale.Builder()
                    .setLanguage(locale.language)
                    .setRegion(country)
                    .build()
            }.getOrDefault(locale)
        } else locale
        return final.toLanguageTag()
    }

    /**
     * Splits an utterance into sentence-sized pieces for pipelined synthesis.
     * Conservative on purpose: initials ("Robert J. Green"), common
     * abbreviations and decimals do not end a sentence, and over-long
     * sentences are cut at commas so no single piece blocks playback for long.
     */
    private fun splitForStreaming(text: String): List<String> {
        val maxPiece = 220
        val abbreviations = setOf(
            "mr", "mrs", "ms", "dr", "prof", "rev", "sen", "rep", "gov", "gen",
            "lt", "col", "capt", "sgt", "jr", "sr", "st", "vs", "etc", "approx",
            "fig", "no", "inc", "ltd", "co", "dept", "univ", "ave", "blvd", "rd",
            "jan", "feb", "mar", "apr", "jun", "jul", "aug", "sep", "sept", "oct",
            "nov", "dec", "am", "pm",
        )

        val pieces = mutableListOf<String>()
        val current = StringBuilder()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            current.append(c)
            if (c != '.' && c != '!' && c != '?' && c != '…') {
                i++
                continue
            }
            var j = i + 1
            while (j < text.length && text[j] in ".!?…\"”’)]") {
                current.append(text[j])
                j++
            }
            val nextIsSpaceOrEnd = j >= text.length || text[j].isWhitespace()
            val wordBefore = current.toString()
                .dropLastWhile { it in ".!?…\"”’)]" }
                .split(' ', '\n', '\t', '\u00a0', '(', '“', '"', '\'')
                .lastOrNull()
                ?.lowercase()
                ?.trim() ?: ""
            val singleInitial = wordBefore.length == 1 && wordBefore[0].isLetter()
            val decimal = i > 0 && i + 1 < text.length &&
                text[i - 1].isDigit() && text[i + 1].isDigit()
            val realEnd = nextIsSpaceOrEnd && !singleInitial && !decimal &&
                wordBefore !in abbreviations
            if (realEnd || current.length >= maxPiece) {
                pieces.add(current.toString().trim())
                current.clear()
            }
            i = j
        }
        if (current.isNotBlank()) pieces.add(current.toString().trim())

        val bounded = mutableListOf<String>()
        for (piece in pieces) {
            var rest = piece
            while (rest.length > maxPiece) {
                val window = rest.substring(0, maxPiece)
                val cut = window.lastIndexOfAny(charArrayOf(',', ';', ':', '—'))
                if (cut < 40) {
                    bounded.add(rest.substring(0, maxPiece).trim())
                    rest = rest.substring(maxPiece).trim()
                } else {
                    bounded.add(rest.substring(0, cut + 1).trim())
                    rest = rest.substring(cut + 1).trim()
                }
            }
            if (rest.isNotBlank()) bounded.add(rest)
        }
        return bounded.filter { it.isNotBlank() }
    }

    /**
     * Convert sherpa-onnx's float samples (-1..1) to little-endian 16-bit PCM
     * and stream them through [SynthesisCallback.audioAvailable] in chunks no
     * larger than [SynthesisCallback.maxBufferSize].
     */
    private fun streamPcm(callback: SynthesisCallback, samples: FloatArray) {
        val maxBufferBytes = callback.maxBufferSize.coerceAtLeast(BYTES_PER_SAMPLE * 64)
        val chunkBytes = (maxBufferBytes and 0x7FFFFFFE)
        val samplesPerChunk = chunkBytes / BYTES_PER_SAMPLE
        val buffer = ByteArray(chunkBytes)

        var sampleCursor = 0
        while (sampleCursor < samples.size && !stopRequested) {
            val remaining = samples.size - sampleCursor
            val take = minOf(samplesPerChunk, remaining)
            var writeIdx = 0
            for (i in 0 until take) {
                val f = samples[sampleCursor + i]
                val clamped = when {
                    f >= 1.0f -> Short.MAX_VALUE.toInt()
                    f <= -1.0f -> Short.MIN_VALUE.toInt()
                    else -> (f * Short.MAX_VALUE).toInt()
                }
                buffer[writeIdx] = (clamped and 0xFF).toByte()
                buffer[writeIdx + 1] = ((clamped shr 8) and 0xFF).toByte()
                writeIdx += 2
            }
            if (callback.audioAvailable(buffer, 0, writeIdx) != TextToSpeech.SUCCESS) return
            sampleCursor += take
        }
    }

    private companion object {
        const val BYTES_PER_SAMPLE = 2
        const val MAX_TEXT_LENGTH = 2000
    }
}
