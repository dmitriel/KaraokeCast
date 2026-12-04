package com.karaokecast

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import com.karaokecast.audio.AudioDevices
import com.karaokecast.data.Prefs
import com.karaokecast.download.Downloads
import com.karaokecast.player.Karaoke
import com.karaokecast.server.MediaServer
import com.karaokecast.yt.Http
import com.karaokecast.yt.OkHttpDownloader
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import java.util.Locale

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        Prefs.init(this)
        val locale = Locale.getDefault()
        NewPipe.init(
            OkHttpDownloader(Http.client),
            Localization.fromLocale(locale),
            ContentCountry(locale.country.ifEmpty { "US" }),
        )
        createChannels()
        MediaServer.start()
        Downloads.init(this)
        AudioDevices.init(this)
        Karaoke.init(this)
    }

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_PLAYBACK, "Karaoke session", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_DOWNLOADS, "Downloads", NotificationManager.IMPORTANCE_LOW)
        )
    }

    companion object {
        const val CH_PLAYBACK = "playback"
        const val CH_DOWNLOADS = "downloads"
        lateinit var instance: App
            private set
    }
}
