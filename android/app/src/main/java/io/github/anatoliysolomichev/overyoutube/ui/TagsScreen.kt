package io.github.anatoliysolomichev.overyoutube.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.anatoliysolomichev.overyoutube.data.TagInfo
import io.github.anatoliysolomichev.overyoutube.data.TagPair
import kotlinx.coroutines.launch

/**
 * Теги: смотреть, сливать похожие, переименовывать и чистить неиспользуемые.
 * Слитый тег не пропадает бесследно: набранный по старой памяти, он сам
 * превратится в новый.
 */
@Composable
fun TagsScreen(vm: FeedViewModel, onBack: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var filter by rememberSaveable { mutableStateOf("") }
    var actionFor by remember { mutableStateOf<TagInfo?>(null) }

    BackHandler(onBack = onBack)
    LaunchedEffect(Unit) { vm.loadTags() }
    LaunchedEffect(Unit) {
        vm.events.collect { event ->
            if (event is FeedViewModel.Event.Message) {
                snackbar.currentSnackbarData?.dismiss()
                launch { snackbar.showSnackbar(event.text) }
            }
        }
    }

    val tags = state.tags
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.Back, contentDescription = "Назад") }
                },
                title = {
                    Column {
                        Text("Теги")
                        if (tags != null) {
                            Text(
                                "${tags.size} · у роликов: ${tags.count { it.uses > 0 }}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                actions = {
                    IconButton(onClick = { vm.loadTags() }) {
                        Icon(Icons.Refresh, contentDescription = "Обновить")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            if (tags == null) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
                return@Box
            }
            val query = filter.trim().removePrefix("#").lowercase()
            val shown = if (query.isEmpty()) tags else tags.filter { query in it.tag }
            LazyColumn(Modifier.fillMaxSize()) {
                item(key = "filter") {
                    OutlinedTextField(
                        value = filter,
                        onValueChange = { filter = it },
                        label = { Text("Найти тег") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
                if (query.isEmpty() && state.similarTags.isNotEmpty()) {
                    item(key = "similar-header") { Header("Похожи — может, слить?") }
                    items(state.similarTags, key = { "pair-${it.a}-${it.b}" }) { pair ->
                        SimilarRow(pair) { from, into -> vm.mergeTag(from, into) }
                    }
                    item(key = "all-header") { Header("Все теги") }
                }
                items(shown, key = { it.tag }) { tag ->
                    Row(
                        Modifier.fillMaxWidth().clickable { actionFor = tag }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("#${tag.tag}", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                        Text(
                            if (tag.uses > 0) "${tag.uses}" else "без роликов",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }

    actionFor?.let { tag ->
        TagDialog(
            tag = tag,
            known = tags.orEmpty(),
            onDismiss = { actionFor = null },
            onMerge = { into -> vm.mergeTag(tag.tag, into); actionFor = null },
            onDelete = { vm.deleteTag(tag.tag, force = tag.uses > 0); actionFor = null },
        )
    }
}

@Composable
private fun Header(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
    )
}

/** «#антисоветизм · #антисоветчик» и две кнопки: какой оставить. */
@Composable
private fun SimilarRow(pair: TagPair, onMerge: (from: String, into: String) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Text("#${pair.a} · #${pair.b}", style = MaterialTheme.typography.bodyLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = { onMerge(pair.b, pair.a) }) { Text("оставить #${pair.a}") }
            TextButton(onClick = { onMerge(pair.a, pair.b) }) { Text("оставить #${pair.b}") }
        }
        HorizontalDivider()
    }
}

/** Что сделать с тегом: переименовать, слить с другим, удалить. Тег, который
 *  стоит у роликов, удаляется после второго нажатия: он снимется у всех, и из
 *  текста заметок тоже. */
@Composable
private fun TagDialog(
    tag: TagInfo,
    known: List<TagInfo>,
    onDismiss: () -> Unit,
    onMerge: (String) -> Unit,
    onDelete: () -> Unit,
) {
    var target by rememberSaveable { mutableStateOf("") }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    val name = target.trim().removePrefix("#").lowercase().replace(Regex("""[\s\-]+"""), "_")
    val existing = known.any { it.tag == name }
    val matches = if (name.isEmpty()) emptyList() else
        known.filter { it.tag != tag.tag && name in it.tag }.take(10)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("#${tag.tag}") },
        text = {
            Column {
                Text(
                    if (tag.uses > 0) "Стоит у роликов: ${tag.uses}" else "Ни у одного ролика",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = target,
                    onValueChange = { target = it },
                    label = { Text("Новое имя или тег, с которым слить") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (matches.isNotEmpty()) {
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (m in matches) AssistChip(onClick = { target = m.tag }, label = { Text("#${m.tag}") })
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "Старое имя запомнится: набранное по привычке само станет новым.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (confirmDelete) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "#${tag.tag} снимется у роликов: ${tag.uses} — и из текста их заметок. " +
                            "Нажми «Удалить» ещё раз.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onMerge(name) }, enabled = name.isNotEmpty() && name != tag.tag) {
                Text(if (existing) "Слить в #$name" else "Переименовать")
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = {
                    if (tag.uses == 0 || confirmDelete) onDelete() else confirmDelete = true
                }) { Text("Удалить") }
                TextButton(onClick = onDismiss) { Text("Отмена") }
            }
        },
    )
}
