package io.github.anatoliysolomichev.overyoutube.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.net.toUri
import io.github.anatoliysolomichev.overyoutube.data.FeedItem

private const val YOUTUBE_PACKAGE = "com.google.android.youtube"

/**
 * Открывает ролик в официальном приложении YouTube с того места, где остановился.
 * Нет приложения — в браузере. Пока своего плеера нет, это основной способ смотреть;
 * потом останется запасным выходом.
 */
fun openInYouTube(context: Context, item: FeedItem) {
    val start = item.position.toInt()
    val url = "https://www.youtube.com/watch?v=${item.videoId}" +
        if (start > 5) "&t=${start}s" else ""
    val view = Intent(Intent.ACTION_VIEW, url.toUri())
    try {
        context.startActivity(Intent(view).setPackage(YOUTUBE_PACKAGE))
    } catch (_: ActivityNotFoundException) {
        context.startActivity(view)
    }
}

/** Страница в браузере. */
fun openWeb(context: Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "Браузера на телефоне нет. Адрес: $url", Toast.LENGTH_LONG).show()
    }
}

fun shareVideo(context: Context, item: FeedItem) {
    val send = Intent(Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_TEXT, "https://youtu.be/${item.videoId}")
        .putExtra(Intent.EXTRA_SUBJECT, item.title.orEmpty())
    context.startActivity(Intent.createChooser(send, null))
}
