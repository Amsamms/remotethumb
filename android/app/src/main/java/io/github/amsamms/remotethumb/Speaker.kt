package io.github.amsamms.remotethumb

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Reads text aloud with Android's own text-to-speech, also when the phone is locked
 * (the app's bridge service keeps the process alive). Used by `rthumb speak`, so an
 * agent can call for attention when it needs a decision.
 * Stream "alarm" (default) still sounds when the ringer is silent; "media" follows media volume.
 */
object Speaker {
    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var ready = false

    private fun engine(c: Context): TextToSpeech? {
        tts?.let { if (ready) return it }
        val l = CountDownLatch(1)
        val t = TextToSpeech(c.applicationContext) { status -> ready = status == TextToSpeech.SUCCESS; l.countDown() }
        l.await(8, TimeUnit.SECONDS)
        tts = t
        return if (ready) t else null
    }

    /** Speaks [text]; waits until it finished (max ~60 s). Returns a short status line. */
    fun say(c: Context, text: String, stream: String = "alarm", times: Int = 1, lang: String = ""): String {
        val t = engine(c) ?: throw IllegalStateException("text-to-speech engine not ready on this phone")
        val loc = if (lang.isNotBlank()) Locale.forLanguageTag(lang) else Locale.getDefault()
        val langOk = t.setLanguage(loc) >= TextToSpeech.LANG_AVAILABLE
        val usage = if (stream == "media") AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_ALARM
        t.setAudioAttributes(AudioAttributes.Builder().setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        val n = times.coerceIn(1, 3)
        val done = CountDownLatch(n)
        val ids = (1..n).map { UUID.randomUUID().toString() }.toSet()
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { if (id in ids) done.countDown() }
            @Deprecated("old API") override fun onError(id: String?) { if (id in ids) done.countDown() }
            override fun onError(id: String?, code: Int) { if (id in ids) done.countDown() }
        })
        ids.forEachIndexed { i, id ->
            t.speak(text, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, Bundle(), id)
            if (i < n - 1) t.playSilentUtterance(1200, TextToSpeech.QUEUE_ADD, UUID.randomUUID().toString())
        }
        done.await(60L * n, TimeUnit.SECONDS)
        return "spoke ${text.length} chars x$n (${loc.language}${if (langOk) "" else ", language missing on phone"}, $stream)"
    }
}
