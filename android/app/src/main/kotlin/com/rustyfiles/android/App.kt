package com.rustyfiles.android

import android.app.Application
import android.util.JsonReader
import com.rustyfiles.core.setCoreTexts
import java.io.File
import kotlin.concurrent.thread

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Jobs.init(this)
        FerryHost.init(this)
        thread(name = "start") {
            // what was opened from archives the last time
            File(cacheDir, OPENED).deleteRecursively()
            setCoreTexts(coreTexts())
        }
    }

    /** The English of the shared crates' texts, which are written in Turkish; the file has the other languages too. */
    private fun coreTexts(): Map<String, String> {
        val texts = HashMap<String, String>()
        JsonReader(assets.open("core-texts.json").reader()).use { json ->
            json.beginObject()
            while (json.hasNext()) {
                if (json.nextName() != "en") {
                    json.skipValue()
                    continue
                }
                json.beginObject()
                while (json.hasNext()) texts[json.nextName()] = json.nextString()
                json.endObject()
            }
            json.endObject()
        }
        return texts
    }

    companion object {
        /** In the cache: members of archives, written out to be opened by another app. */
        const val OPENED = "opened"
    }
}
