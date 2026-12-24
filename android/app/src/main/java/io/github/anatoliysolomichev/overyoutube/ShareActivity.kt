package io.github.anatoliysolomichev.overyoutube

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import io.github.anatoliysolomichev.overyoutube.data.AddBody
import io.github.anatoliysolomichev.overyoutube.data.Api
import io.github.anatoliysolomichev.overyoutube.local.Links
import kotlinx.coroutines.launch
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
                val channel = Links.findChannel(url)
                if (channel != null) {
                    subscribeByLink(channel, nameLimit = 20)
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

    private fun done(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
        finish()
    }
}
