package com.kakario.comicviewer.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kakario.comicviewer.data.BrokenStore
import com.kakario.comicviewer.data.ServerStore
import com.kakario.comicviewer.model.FileEntry
import com.kakario.comicviewer.thumb.ThumbOrigin
import com.kakario.comicviewer.transfer.FileTransfer
import kotlinx.coroutines.launch

/** 설정 > 깨진 자료: 숨김 폴더로 옮겨 둔 깨진 파일 목록 + 지우기 (두 번 확인). */
@Composable
fun BrokenItemsDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    val store = remember { BrokenStore.get(context) }
    val items by store.items.collectAsState()
    val servers = remember { ServerStore(context).load().associateBy { it.id } }
    val scope = rememberCoroutineScope()
    // 지울 대상 + 확인 단계(1, 2)
    var confirm by remember { mutableStateOf<Pair<List<BrokenStore.Item>, Int>?>(null) }
    var working by remember { mutableStateOf<String?>(null) }

    fun deleteNow(list: List<BrokenStore.Item>) {
        scope.launch {
            val transfer = FileTransfer.get(context)
            val done = mutableSetOf<Long>()
            var failed = 0
            for ((i, it) in list.withIndex()) {
                working = "지우는 중 ${i + 1}/${list.size}"
                val ok = runCatching {
                    val server = it.serverId?.let { id -> servers[id] }
                    if (it.serverId != null && server == null) return@runCatching true // 서버가 지워짐 → 기록만 삭제
                    transfer.deleteTree(ThumbOrigin(server), FileEntry(it.name, it.path, false, it.size, 0))
                    true
                }.getOrDefault(false)
                if (ok) done += it.id else failed++
            }
            store.remove(done)
            working = if (failed > 0) "${failed}개는 지우지 못했어요 (서버 연결 확인)" else null
        }
    }

    confirm?.let { (list, step) ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(if (step == 1) "깨진 자료 ${list.size}개를 지울까요?" else "정말 지울까요?") },
            text = { Text(if (step == 1) "서버·폰에서 파일을 완전히 지워요." else "지운 파일은 되돌릴 수 없어요.") },
            confirmButton = {
                TextButton(onClick = {
                    if (step == 1) confirm = list to 2 else { confirm = null; deleteNow(list) }
                }) {
                    Text(
                        if (step == 1) "다음" else "네, 지울게요",
                        color = if (step == 2) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    )
                }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("취소") } },
        )
        return
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("깨진 자료 (${items.size}개)") },
        text = {
            Column {
                Text(
                    "압축이 깨진 파일은 책장에서 안 보이게 숨김 폴더로 옮겨 둬요. 필요 없으면 여기서 지우세요.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                working?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
                Spacer(Modifier.height(8.dp))
                if (items.isEmpty()) {
                    Text("깨진 자료가 없어요.")
                } else {
                    LazyColumn(Modifier.heightIn(max = 380.dp)) {
                        items(items, key = { it.id }) { it ->
                            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(it.name, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        it.reason,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val where = it.serverId?.let { id -> servers[id]?.name ?: "지워진 서버" } ?: "내 폰"
                                    Text(
                                        "$where · ${it.folder} · ${sizeText(it.size)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                TextButton(onClick = { confirm = listOf(it) to 1 }) {
                                    Text("지우기", color = MaterialTheme.colorScheme.error)
                                }
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("닫기") } },
        dismissButton = {
            if (items.isNotEmpty()) TextButton(onClick = { confirm = items to 1 }) {
                Text("모두 지우기", color = MaterialTheme.colorScheme.error)
            }
        },
    )
}
