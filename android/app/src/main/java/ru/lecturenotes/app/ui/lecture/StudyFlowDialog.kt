package ru.lecturenotes.app.ui.lecture

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ru.lecturenotes.app.data.BlockEntity
import ru.lecturenotes.app.data.BlockStatus
import ru.lecturenotes.app.data.BlockType
import ru.lecturenotes.app.network.StudyFlow

/** Открытое окно «Задание в StudyFlow»: расшифровка вокруг выбранного блока и сам блок в ней. */
data class StudyFlowUi(
    val text: String,
    val selected: IntRange,
    val address: String,
    val busy: Boolean = false,
    val error: String? = null,
) {
    companion object {
        /**
         * Выбранный блок вместе с соседними: запись режется на фрагменты по 15–25 секунд,
         * и задание может начаться в одном, а закончиться в другом.
         */
        fun of(blocks: List<BlockEntity>, blockId: Long, address: String): StudyFlowUi? {
            val ready = blocks.filter {
                it.type == BlockType.TEXT && it.status == BlockStatus.READY && it.text.isNotBlank()
            }
            val index = ready.indexOfFirst { it.id == blockId }
            if (index < 0) return null
            val before = ready.getOrNull(index - 1)?.let { plainText(it.text) + SEPARATOR }.orEmpty()
            val current = plainText(ready[index].text)
            val after = ready.getOrNull(index + 1)?.let { SEPARATOR + plainText(it.text) }.orEmpty()
            return StudyFlowUi(before + current + after, before.length until before.length + current.length, address)
        }

        private const val SEPARATOR = "\n\n"
    }
}

private val WHITESPACE = Regex("\\s+")

@Composable
fun StudyFlowDialog(
    state: StudyFlowUi,
    onSend: (address: String, fragment: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var field by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(state.text, TextRange(state.selected.first, state.selected.last + 1)))
    }
    var address by rememberSaveable { mutableStateOf(state.address) }
    val fragment = field.text.substring(field.selection.min, field.selection.max).trim()
    val tooLong = fragment.length > StudyFlow.MAX_FRAGMENT

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Задание в StudyFlow") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = field,
                    onValueChange = { field = it },
                    readOnly = true,
                    label = { Text("Выделите текст задания") },
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    when {
                        fragment.isEmpty() -> "Ничего не выделено"
                        tooLong -> "Выделено слишком много: ${fragment.length} из ${StudyFlow.MAX_FRAGMENT} символов"
                        else -> "Будет отправлено: «${fragment.replace(WHITESPACE, " ")}»"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (tooLong) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 5,
                    overflow = TextOverflow.Ellipsis,
                )
                OutlinedTextField(
                    value = address,
                    onValueChange = { address = it },
                    label = { Text("Адрес StudyFlow") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Text(
                    "Откроется черновик в StudyFlow: там вы выберете предмет и сохраните задание.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSend(address, fragment) },
                enabled = !state.busy && fragment.isNotEmpty() && !tooLong,
            ) { Text(if (state.busy) "Отправляю…" else "Отправить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}
