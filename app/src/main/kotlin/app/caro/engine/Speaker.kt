package app.caro.engine

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import java.util.Locale

/** Spoken alerts. Urgent alerts interrupt; normal ones queue. */
class Speaker(ctx: Context) {
    private var ready = false
    private val tts: TextToSpeech = TextToSpeech(ctx.applicationContext) { status ->
        if (status == TextToSpeech.SUCCESS) {
            ready = true
            val my = Locale("en", "MY")
            if (tts.isLanguageAvailable(my) >= TextToSpeech.LANG_AVAILABLE) tts.language = my else tts.language = Locale.UK
            tts.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        }
    }

    fun say(text: String, urgent: Boolean) {
        if (!ready) return
        tts.speak(text, if (urgent) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, text.hashCode().toString())
    }

    fun stop() { if (ready) tts.stop() }
}
