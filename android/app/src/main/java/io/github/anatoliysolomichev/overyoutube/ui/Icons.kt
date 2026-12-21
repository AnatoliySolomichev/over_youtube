package io.github.anatoliysolomichev.overyoutube.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Несколько простых иконок линиями. Библиотека material-icons весит мегабайты ради
 * пяти значков, а цвет всё равно задаёт tint у Icon.
 */
object Icons {
    private fun icon(name: String, block: PathBuilder.() -> Unit): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
                pathBuilder = block,
            )
        }.build()

    val Check = icon("check") {
        moveTo(4.5f, 12.5f); lineTo(9.5f, 17.5f); lineTo(19.5f, 6.5f)
    }

    val Close = icon("close") {
        moveTo(6f, 6f); lineTo(18f, 18f)
        moveTo(18f, 6f); lineTo(6f, 18f)
    }

    val ArrowUp = icon("arrow-up") {
        moveTo(12f, 19f); lineTo(12f, 5f)
        moveTo(5.5f, 11.5f); lineTo(12f, 5f); lineTo(18.5f, 11.5f)
    }

    val Refresh = icon("refresh") {
        moveTo(19.5f, 12f)
        arcToRelative(7.5f, 7.5f, 0f, true, true, -2.2f, -5.3f)
        moveTo(19.5f, 4f); lineTo(19.5f, 8.5f); lineTo(15f, 8.5f)
    }

    val Play = icon("play") {
        moveTo(8f, 5.5f); lineTo(18.5f, 12f); lineTo(8f, 18.5f); close()
    }

    val Pause = icon("pause") {
        moveTo(8.5f, 5.5f); lineTo(8.5f, 18.5f)
        moveTo(15.5f, 5.5f); lineTo(15.5f, 18.5f)
    }

    val Next = icon("next") {
        moveTo(6f, 6f); lineTo(14f, 12f); lineTo(6f, 18f); close()
        moveTo(18f, 6f); lineTo(18f, 18f)
    }

    /** Две стрелки влево — назад на 10 секунд. */
    val Rewind = icon("rewind") {
        moveTo(11f, 6f); lineTo(4f, 12f); lineTo(11f, 18f); close()
        moveTo(20f, 6f); lineTo(13f, 12f); lineTo(20f, 18f); close()
    }

    /** Уголки наружу — во весь экран. */
    val Fullscreen = icon("fullscreen") {
        moveTo(4f, 9f); lineTo(4f, 4f); lineTo(9f, 4f)
        moveTo(15f, 4f); lineTo(20f, 4f); lineTo(20f, 9f)
        moveTo(20f, 15f); lineTo(20f, 20f); lineTo(15f, 20f)
        moveTo(9f, 20f); lineTo(4f, 20f); lineTo(4f, 15f)
    }

    /** Уголки внутрь — выйти из полного экрана. */
    val FullscreenExit = icon("fullscreen-exit") {
        moveTo(4f, 9f); lineTo(9f, 9f); lineTo(9f, 4f)
        moveTo(15f, 4f); lineTo(15f, 9f); lineTo(20f, 9f)
        moveTo(20f, 15f); lineTo(15f, 15f); lineTo(15f, 20f)
        moveTo(9f, 20f); lineTo(9f, 15f); lineTo(4f, 15f)
    }

    val Moon = icon("moon") {
        moveTo(19f, 14.5f)
        arcToRelative(7.5f, 7.5f, 0f, true, true, -9.5f, -9.5f)
        arcToRelative(6f, 6f, 0f, false, false, 9.5f, 9.5f)
        close()
    }

    val Archive = icon("archive") {
        moveTo(4f, 5f); lineTo(20f, 5f); lineTo(20f, 9f); lineTo(4f, 9f); close()
        moveTo(5.5f, 9f); lineTo(5.5f, 19f); lineTo(18.5f, 19f); lineTo(18.5f, 9f)
        moveTo(10f, 13f); lineTo(14f, 13f)
    }

    val Trash = icon("trash") {
        moveTo(4.5f, 7f); lineTo(19.5f, 7f)
        moveTo(9.5f, 7f); lineTo(9.5f, 4.5f); lineTo(14.5f, 4.5f); lineTo(14.5f, 7f)
        moveTo(6.5f, 7f); lineTo(7.5f, 19.5f); lineTo(16.5f, 19.5f); lineTo(17.5f, 7f)
    }

    val Back = icon("back") {
        moveTo(19f, 12f); lineTo(5f, 12f)
        moveTo(11.5f, 5.5f); lineTo(5f, 12f); lineTo(11.5f, 18.5f)
    }

    /** Циферблат со стрелкой назад — история просмотров. */
    val History = icon("history") {
        moveTo(4.5f, 12f)
        arcToRelative(7.5f, 7.5f, 0f, true, false, 2.2f, -5.3f)
        moveTo(4.5f, 4f); lineTo(4.5f, 8.5f); lineTo(9f, 8.5f)
        moveTo(12f, 8f); lineTo(12f, 12f); lineTo(14.5f, 13.5f)
    }

    /** Стрелка вниз в лоток — «Загрузки», скачанное на телефон. */
    val Download = icon("download") {
        moveTo(12f, 4f); lineTo(12f, 15f)
        moveTo(7.5f, 10.5f); lineTo(12f, 15f); lineTo(16.5f, 10.5f)
        moveTo(5f, 19.5f); lineTo(19f, 19.5f)
    }

    /** Лупа — поиск. */
    val Search = icon("search") {
        moveTo(15.2f, 15.2f); lineTo(20f, 20f)
        moveTo(17f, 10.5f)
        arcToRelative(6.5f, 6.5f, 0f, true, true, -13f, 0f)
        arcToRelative(6.5f, 6.5f, 0f, true, true, 13f, 0f)
    }

    /** Ползунки — настройки. */
    val Settings = icon("settings") {
        moveTo(4f, 7f); lineTo(20f, 7f)
        moveTo(4f, 12f); lineTo(20f, 12f)
        moveTo(4f, 17f); lineTo(20f, 17f)
        moveTo(9f, 4.5f); lineTo(9f, 9.5f)
        moveTo(15f, 9.5f); lineTo(15f, 14.5f)
        moveTo(7f, 14.5f); lineTo(7f, 19.5f)
    }

    /** Три точки — меню. */
    val More = icon("more") {
        moveTo(12f, 5.5f); lineTo(12f, 5.51f)
        moveTo(12f, 12f); lineTo(12f, 12.01f)
        moveTo(12f, 18.5f); lineTo(12f, 18.51f)
    }

    /** Решётка — теги. */
    val Tag = icon("tag") {
        moveTo(9.5f, 4.5f); lineTo(7.5f, 19.5f)
        moveTo(16.5f, 4.5f); lineTo(14.5f, 19.5f)
        moveTo(4.5f, 9f); lineTo(19.5f, 9f)
        moveTo(4f, 15f); lineTo(19f, 15f)
    }

    val Share = icon("share") {
        moveTo(12f, 15f); lineTo(12f, 4f)
        moveTo(8f, 8f); lineTo(12f, 4f); lineTo(16f, 8f)
        moveTo(5f, 13f); lineTo(5f, 19f); lineTo(19f, 19f); lineTo(19f, 13f)
    }
}
