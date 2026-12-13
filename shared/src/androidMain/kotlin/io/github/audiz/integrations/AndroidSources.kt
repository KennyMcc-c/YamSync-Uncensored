package io.github.audiz.integrations

import android.content.Context
import io.github.audiz.fckcensor.YoutubeEngines
import io.github.audiz.loadAppConfig
import io.github.audiz.torrent.Trackers

fun installAndroidSources(context: Context) {
    if (YoutubeEngines.installed != null) return
    YoutubeEngines.installed = YoutubeBackend(context.applicationContext)
    YoutubeEngines.useBuiltinAudio = loadAppConfig("yamsync_youtube_engine") == "builtin"
    Trackers.direct = RutrackerClient(context.applicationContext)
}
