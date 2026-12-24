package io.github.anatoliysolomichev.overyoutube

import io.github.anatoliysolomichev.overyoutube.data.Api
import io.github.anatoliysolomichev.overyoutube.data.SubscribeBody
import io.github.anatoliysolomichev.overyoutube.local.Links
import io.github.anatoliysolomichev.overyoutube.local.LocalHub
import io.github.anatoliysolomichev.overyoutube.youtube.YouTube
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException

/**
 * Подписка по ссылке на канал (Links.findChannel) — «Поделиться» из YouTube и
 * экран «Подписки». Возвращает, что показать; nameLimit — сколько букв названия:
 * во всплывающее сообщение Android влезает две строки. Ходит в сеть.
 */
suspend fun subscribeByLink(link: String, nameLimit: Int = 60): String {
    // /channel/UC… — id уже в ссылке, название придёт с RSS; /@имя — узнаём у YouTube.
    val (id, name) = Links.channelId(link)?.let { it to "" } ?: lookup(link)
    val added = Api.feed.subscribe(SubscribeBody(channelId = id, title = name)).added
    val who = if (name.length <= nameLimit) name else name.take(nameLimit - 1).trimEnd() + "…"
    return subscribedText(who.ifEmpty { "канал" }, added)
}

/** Подписался — где искать ролики: телефон берёт их сразу, сервер — с обходом. */
fun subscribedText(name: String, added: Boolean): String = when {
    !added -> "Уже подписан: $name"
    AppSettings.serverless.value -> "Подписка: $name. Ролики за неделю — в ленте"
    else -> "Подписка: $name — ролики появятся с обходом"
}

private suspend fun lookup(link: String): Pair<String, String> = withContext(Dispatchers.IO) {
    try {
        YouTube.channel(link)
    } catch (e: ContentNotAvailableException) {
        throw LocalHub.Failure("Такого канала на YouTube нет")
    } catch (e: ReCaptchaException) {
        throw LocalHub.Failure("YouTube временно просит доказать, что ты не робот, — попробуй через час-другой")
    } catch (e: IOException) {
        throw LocalHub.Failure("Нет связи с YouTube")
    }
}
