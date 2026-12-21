package io.github.anatoliysolomichev.overyoutube

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import io.github.anatoliysolomichev.overyoutube.data.AddBody
import io.github.anatoliysolomichev.overyoutube.data.Api
import io.github.anatoliysolomichev.overyoutube.data.SubscribeBody
import io.github.anatoliysolomichev.overyoutube.local.Links
import io.github.anatoliysolomichev.overyoutube.youtube.YouTube
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import retrofit2.HttpException

/**
 * «Поделиться» из YouTube → over_youtube: ролик встаёт в ленту наверх, то есть
 * смотрится после всего, что в ней уже есть; канал — подписка на него. Своего
 * экрана нет — только сообщение.
 */
class ShareActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = intent?.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        val url = Regex("""https?://\S+""").find(text)?.value
        if (url == null) {
            done("Ссылки на ролик здесь нет")
            return
        }
        lifecycleScope.launch {
            val message = try {
                if (Links.videoId(url) == null && isChannel(url)) {
                    // /channel/UC… — id уже в ссылке, название придёт с RSS; /@имя —
                    // узнаём у YouTube.
                    val (id, name) = Links.channelId(url)?.let { it to "" }
                        ?: withContext(Dispatchers.IO) { YouTube.channel(url) }
                    val added = Api.feed.subscribe(SubscribeBody(channelId = id, title = name)).added
                    val who = name.ifEmpty { "канал" }
                    if (added) "Подписка: $who — ролики появятся с обходом" else "Уже подписан: $who"
                } else {
                    val item = Api.feed.add(AddBody(url = url))
                    if (item.title.isNullOrBlank()) "Ролик в ленте наверху"
                    else "В ленте наверху: ${item.title}"
                }
            } catch (e: HttpException) {
                if (e.code() == 400) "Это не ссылка на ролик или канал YouTube" else Api.describe(e)
            } catch (e: Exception) {
                Api.describe(e)
            }
            done(message)
        }
    }

    private fun isChannel(url: String): Boolean =
        "youtube.com/" in url && listOf("/@", "/channel/", "/c/", "/user/").any { it in url }

    private fun done(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
        finish()
    }
}
