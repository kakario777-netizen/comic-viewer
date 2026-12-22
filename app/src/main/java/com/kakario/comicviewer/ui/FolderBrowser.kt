package com.kakario.comicviewer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.produceState
import androidx.compose.material3.TextButton
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import com.kakario.comicviewer.dup.DupScanner
import com.kakario.comicviewer.fix.ArchiveDoctor
import com.kakario.comicviewer.dup.FolderDiff
import com.kakario.comicviewer.dup.DupGroup
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kakario.comicviewer.data.ProgressStore
import com.kakario.comicviewer.data.SettingsStore
import com.kakario.comicviewer.data.SortKey
import com.kakario.comicviewer.model.NaturalOrder
import com.kakario.comicviewer.model.Series
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import com.kakario.comicviewer.model.sortedForShelf
import com.kakario.comicviewer.model.FileEntry
import com.kakario.comicviewer.model.UserFacingException
import com.kakario.comicviewer.model.folderName
import com.kakario.comicviewer.thumb.ThumbOrigin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import com.kakario.comicviewer.transfer.FileTransfer
import com.kakario.comicviewer.privacy.PrivateMode
import androidx.compose.ui.draw.alpha
import androidx.compose.material3.OutlinedButton
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.border

private sealed interface LoadState {
    data object Loading : LoadState
    data class Loaded(val entries: List<FileEntry>) : LoadState
    data class Failed(val message: String) : LoadState
}

/**
 * FTP와 내 폰이 함께 쓰는 책장(폴더 탐색) 화면.
 * 지금 보고 있는 폴더(path)는 바깥에서 관리해서, 탭을 옮겨 다녀도 위치가 유지된다.
 */
@Composable
fun FolderBrowser(
    title: String,
    path: String,
    origin: ThumbOrigin,
    load: suspend (String) -> List<FileEntry>,
    onUp: () -> Unit,
    onOpenDir: (String) -> Unit,
    /** ZIP을 열 때: 누른 책과, 같은 폴더의 책 목록(다음 권 찾기용). */
    onOpenArchive: (entry: FileEntry, siblings: List<FileEntry>) -> Unit,
    isFavorite: (String) -> Boolean,
    onToggleFavorite: (path: String) -> Unit,
    /** 파일 삭제 (길게 누르기 메뉴). */
    delete: suspend (FileEntry) -> Unit,
) {
    var state by remember { mutableStateOf<LoadState>(LoadState.Loading) }
    var reloadKey by remember { mutableIntStateOf(0) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val context = LocalContext.current
    val progressStore = remember { ProgressStore.get(context) }
    // 길게 누르기 메뉴 / 두 번 확인
    var menuFor by remember { mutableStateOf<FileEntry?>(null) }
    var confirm by remember { mutableStateOf<Confirm?>(null) }

    val currentLoad by rememberUpdatedState(load)
    val currentDelete by rememberUpdatedState(delete)
    LaunchedEffect(path, reloadKey) {
        state = LoadState.Loading
        state = try {
            LoadState.Loaded(currentLoad(path))
        } catch (e: CancellationException) {
            throw e
        } catch (e: UserFacingException) {
            LoadState.Failed(e.message ?: "알 수 없는 오류")
        } catch (e: Exception) {
            LoadState.Failed("예상치 못한 오류: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    // ── 지금 보는 폴더만 자동으로 없는 표지를 채운다 (나가면 멈춤)
    val thumbs = LocalThumbnails.current
    val loaded = (state as? LoadState.Loaded)?.entries
    // ── 서버 읽기 기록(.cvsync/progress.json)을 진행률·다 읽음 표시에 반영 (FTP만)
    val sync = remember { com.kakario.comicviewer.sync.SyncManager.get(context) }
    LaunchedEffect(origin, path, loaded) {
        if (loaded != null && origin.server != null) sync.pullFolder(origin, path, loaded)
    }
    DisposableEffect(thumbs, origin, path, loaded != null) {
        if (thumbs != null && loaded != null && loaded.any { it.isComicArchive }) {
            thumbs.watchFolder(origin, path, folderName(path), loaded)
        }
        onDispose { thumbs?.unwatchFolder(origin, path) }
    }

    // ── 정렬 (설정에 저장 — FTP·내 폰 모두 같은 방식)
    val settings = remember { SettingsStore(context) }
    var sortKey by remember { mutableStateOf(settings.sortKey) }
    var sortAsc by remember { mutableStateOf(settings.sortAscending) }
    var foldersFirst by remember { mutableStateOf(settings.foldersFirst) }
    var sortOpen by remember { mutableStateOf(false) }

    // ── 중복 검사
    val dup = remember { DupScanner.get(context) }
    val dupState by dup.state.collectAsState()
    val dupKey = dup.keyOf(origin, path)
    var watched by remember(dupKey) { mutableStateOf(dup.isWatched(origin, path)) }
    var dupMenu by remember { mutableStateOf(false) }
    var updateDiff by remember { mutableStateOf<FolderDiff?>(null) }
    var progressHidden by remember { mutableStateOf(false) }
    // 처리 안 한 중복 묶음 (null = 아직 검사한 적 없음)
    var pending by remember(dupKey) { mutableStateOf<List<DupGroup>?>(null) }
    var pendingLoading by remember { mutableStateOf(false) }
    var pendingRefresh by remember { mutableIntStateOf(0) }
    var savedNote by remember { mutableStateOf<String?>(null) }
    var comparing by remember { mutableStateOf<DupGroup?>(null) }
    val presentZips = loaded?.filter { it.isComicArchive }?.associateBy { it.name }

    // 중복 검사 폴더에 들어오면 기록과 비교 → 새 자료가 있으면 물어본다
    LaunchedEffect(dupKey, loaded, watched) {
        updateDiff = null
        if (!watched || loaded == null) return@LaunchedEffect
        if (dup.isMuted(origin, path, loaded)) return@LaunchedEffect // '보지 않음' — 다음 갱신 전까지
        val running = dupState
        if (running is DupScanner.State.Running && running.key == dupKey) return@LaunchedEffect
        val d = try {
            dup.checkChanges(origin, path, loaded)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (d != null && d.hasNew) updateDiff = d
    }
    // 처리 안 한 중복 수 (버튼 옆 숫자) — 검사 폴더이거나 창을 열었을 때만 읽음
    val dupChanges by dup.changes.collectAsState() // 자동(조용한) 중복 확인이 끝나면 숫자 다시 읽기
    LaunchedEffect(dupKey, loaded, watched, dupMenu, pendingRefresh, dupChanges) {
        if (loaded == null || (!watched && !dupMenu)) return@LaunchedEffect
        pendingLoading = pending == null
        pending = try {
            dup.pending(origin, path, presentZips?.keys)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        pendingLoading = false
    }
    // 검사가 끝나면 결과(처리할 목록) 창을 띄운다
    LaunchedEffect(dupState) {
        val ds = dupState
        if (ds is DupScanner.State.Done && ds.key == dupKey) {
            savedNote = if (ds.savedInFolder) "ZIP ${ds.checked}개 확인 · 기록은 폴더 안 숨김 파일에 저장"
            else "ZIP ${ds.checked}개 확인 · 폴더에 쓸 권한이 없어 기록은 폰에 저장"
            dup.dismissResult()
            pendingRefresh++
            dupMenu = true
        }
    }
    // 중복 목록 스크롤 위치 — 비교 화면에 다녀와도 보던 자리 그대로
    val pendingListState = rememberLazyListState()

    /** 지운 파일을 목록·중복 묶음에서 바로 뺀다 (폴더를 다시 읽지 않아서 스크롤이 안 튐). */
    fun removeLocally(name: String) {
        (state as? LoadState.Loaded)?.let { st -> state = LoadState.Loaded(st.entries.filter { it.name != name }) }
        pending = pending
            ?.map { g -> g.copy(items = g.items.filter { it.name != name }) }
            ?.filter { it.items.size >= 2 }
    }

    // ── 압축 오류 검사
    val doctor = remember { ArchiveDoctor.get(context) }
    val doctorReports by doctor.reports.collectAsState()
    val doctorState by doctor.state.collectAsState()
    var doctorKey by remember { mutableStateOf<String?>(null) } // 길게 눌러 검사한 폴더(하위 폴더일 수 있음)
    val hereKey = doctor.keyOf(origin, path)
    fun startDupScan() {
        val list = loaded ?: return
        progressHidden = false
        dup.scan(origin, path, folderName(path), list)
    }

    // ── 복사·이동·이름 바꾸기
    val transfer = remember { FileTransfer.get(context) }
    val clip by transfer.clip.collectAsState()
    val transferState by transfer.state.collectAsState()
    var selected by remember(path) { mutableStateOf<Set<String>?>(null) } // null = 선택 모드 아님
    var renaming by remember { mutableStateOf<FileEntry?>(null) }
    var censorEdit by remember { mutableStateOf<FileEntry?>(null) }
    // ── 개인모드: 숨긴 항목은 개인모드를 켰을 때만 보임
    val privateMode = remember { PrivateMode.get(context) }
    val privateOn by privateMode.unlocked.collectAsState()
    val hiddenSet by privateMode.hidden.collectAsState()

    BackHandler(onBack = { if (selected != null) selected = null else onUp() })

    fun toast(msg: String) {
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(msg)
        }
    }

    @Composable
    fun HideMenuItem(target: FileEntry, close: () -> Unit) {
        val exact = hiddenSet.contains(privateMode.key(origin.tag, target.path))
        MenuItem(if (exact) "숨김 풀기 (개인모드)" else "숨기기 (개인모드)", icon = if (exact) AppIcons.Visible else AppIcons.Hidden) {
            close()
            if (exact) {
                privateMode.unhide(origin.tag, target.path)
                toast("숨김을 풀었어요")
            } else {
                privateMode.hide(origin.tag, target.path)
                toast(
                    if (!privateMode.hasPin) "숨겼어요 — 위쪽 자물쇠에서 개인모드 비밀번호를 정하면 그때 다시 볼 수 있어요"
                    else "숨겼어요 — 개인모드를 켰을 때만 보여요"
                )
            }
        }
    }

    fun checkArchives(folderPath: String, label: String, targets: List<FileEntry>?) {
        doctorKey = doctor.keyOf(origin, folderPath)
        if (targets != null) {
            doctor.checkNow(origin, folderPath, label, targets)
        } else {
            scope.launch {
                try {
                    val list = thumbs?.list(origin, folderPath).orEmpty()
                    doctor.checkNow(origin, folderPath, label, list)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    toast("폴더를 읽지 못했어요: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }
    }


    fun putClip(items: List<FileEntry>, move: Boolean) {
        if (items.isEmpty()) return
        transfer.setClip(FileTransfer.Clip(origin, path, items, move))
        selected = null
        toast("${items.size}개 ${if (move) "이동" else "복사"} 준비 — 옮길 폴더로 가서 아래 '여기에 붙여넣기'를 누르세요")
    }

    fun toggle(p: String) {
        val wasOn = isFavorite(p)
        onToggleFavorite(p)
        toast(if (wasOn) "즐겨찾기에서 뺐어요" else "즐겨찾기에 추가했어요 — 첫 탭에서 바로 열 수 있어요")
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            val sel = selected
            if (sel != null) {
                val all = loaded?.filter { it.isDirectory || it.isComicArchive }.orEmpty()
                SelectionBar(
                    count = sel.size,
                    allSelected = all.isNotEmpty() && sel.size == all.size,
                    onAll = { selected = if (sel.size == all.size) emptySet() else all.map { it.path }.toSet() },
                    onCopy = { putClip(all.filter { it.path in sel }, move = false) },
                    onMove = { putClip(all.filter { it.path in sel }, move = true) },
                    onDelete = {
                        val items = all.filter { it.path in sel }
                        if (items.isNotEmpty()) confirm = Confirm(items, ConfirmAction.DELETE, 1)
                    },
                    onCancel = { selected = null },
                )
            } else BrowserHeader(
                title = title,
                // 파일·폴더 개수를 앞에, 경로는 뒤에 (길면 뒤가 잘림)
                subtitle = loaded?.let { list ->
                    val files = list.count { it.isComicArchive }
                    val dirs = list.count { it.isDirectory }
                    buildString {
                        append("파일 ${files}개")
                        if (dirs > 0) append(" · 폴더 ${dirs}개")
                        append("  ·  ")
                        append(path)
                    }
                } ?: path,
                onBack = onUp,
                actions = {
                    TextButton(onClick = { dupMenu = true }) {
                        Text(
                            when {
                                (pending?.size ?: 0) > 0 -> "중복 ${pending!!.size}"
                                watched -> "중복"
                                else -> "중복"
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = if (watched) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = { sortOpen = true }) {
                        Text("정렬", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    StarButton(on = isFavorite(path), onClick = { toggle(path) })
                    IconButton(onClick = { reloadKey++ }) {
                        Icon(Icons.Filled.Refresh, contentDescription = "새로고침")
                    }
                },
            )

            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (val s = state) {
                    LoadState.Loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))

                    is LoadState.Failed -> ErrorView(
                        message = s.message,
                        onRetry = { reloadKey++ },
                        modifier = Modifier.align(Alignment.Center),
                    )

                    is LoadState.Loaded -> {
                        val visible = s.entries.filter {
                            (it.isDirectory || it.isComicArchive) &&
                                !(!privateOn && hiddenSet.isNotEmpty() && privateMode.isHidden(origin.tag, it.path))
                        }
                            .sortedForShelf(sortKey, sortAsc, foldersFirst)
                        // '다음 권'은 정렬과 상관없이 이름순(1권 → 2권)으로
                        val bookOrder = s.entries.filter { it.isComicArchive }.sortedWith { a, b -> NaturalOrder.compare(a.name, b.name) }
                        if (visible.isEmpty()) {
                            Text(
                                "이 폴더에는 하위 폴더나 ZIP 파일이 없어요",
                                modifier = Modifier.align(Alignment.Center).padding(24.dp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        } else {
                            val columns = LocalGridColumns.current
                            val series = remember(visible) { Series.group(visible) }
                            LazyVerticalGrid(
                                columns = GridCells.Fixed(columns),
                                contentPadding = PaddingValues(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                itemsIndexed(visible, key = { _, it -> it.path }) { index, entry ->
                                    val sel2 = selected
                                    val mark = series[entry.path]
                                    ShelfTile(
                                        modifier = if (privateOn && privateMode.isHidden(origin.tag, entry.path))
                                            Modifier.alpha(0.55f) else Modifier,
                                        origin = origin,
                                        entry = entry,
                                        favorite = entry.isDirectory && isFavorite(entry.path),
                                        onToggleFavorite = { toggle(entry.path) },
                                        selected = sel2?.contains(entry.path),
                                        series = mark?.let {
                                            val col = index % columns
                                            SeriesStrip(
                                                label = it.label,
                                                showLabel = it.start || col == 0,
                                                roundStart = it.start,
                                                roundEnd = it.end,
                                                extendStart = !it.start && col != 0,
                                                extendEnd = !it.end && col != columns - 1,
                                            )
                                        },
                                        onClick = {
                                            when {
                                                sel2 != null -> selected =
                                                    if (entry.path in sel2) sel2 - entry.path else sel2 + entry.path
                                                entry.isDirectory -> onOpenDir(entry.path)
                                                else -> onOpenArchive(entry, bookOrder)
                                            }
                                        },
                                        onLongClick = {
                                            if (sel2 != null) selected = sel2 + entry.path else menuFor = entry
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
            clip?.let { c ->
                PasteBar(
                    clip = c,
                    onCancel = { transfer.setClip(null) },
                    onPaste = { transfer.paste(origin, path) },
                )
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(bottom = if (clip != null) 72.dp else 0.dp))
    }

    // ── 복사·이동 진행 / 완료
    when (val ts = transferState) {
        is FileTransfer.State.Working -> TransferDialog(ts, onStop = { transfer.cancel() })
        is FileTransfer.State.Done -> AlertDialog(
            onDismissRequest = { transfer.clearDone(); reloadKey++ },
            title = { Text("완료") },
            text = { Text(ts.message) },
            confirmButton = {
                TextButton(onClick = { transfer.clearDone(); reloadKey++ }) { Text("확인") }
            },
        )
        FileTransfer.State.Idle -> Unit
    }

    // ── 모자이크·띠 직접 표시
    censorEdit?.let { target ->
        CensorEditDialog(origin, target, onClose = { censorEdit = null })
    }

    // ── 이름 바꾸기
    renaming?.let { target ->
        RenameDialog(
            entry = target,
            onDismiss = { renaming = null },
            onConfirm = { newName ->
                renaming = null
                scope.launch {
                    try {
                        val newPath = transfer.rename(origin, target, newName)
                        if (!target.isDirectory) {
                            progressStore.move(
                                progressStore.keyFor(origin, target),
                                progressStore.keyFor(origin, target.copy(path = newPath)),
                            )
                        }
                        toast("이름을 바꿨어요")
                        reloadKey++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        toast(e.message ?: "이름을 바꾸지 못했어요")
                    }
                }
            },
        )
    }

    // ── 정렬 창
    if (sortOpen) {
        SortDialog(
            key = sortKey,
            ascending = sortAsc,
            foldersFirst = foldersFirst,
            onChange = { k, asc, ff ->
                sortKey = k; sortAsc = asc; foldersFirst = ff
                settings.sortKey = k; settings.sortAscending = asc; settings.foldersFirst = ff
            },
            onClose = { sortOpen = false },
        )
    }

    // ── 중복 검사 창들
    if (dupMenu && comparing == null) {
        DupPendingDialog(
            folderLabel = folderName(path),
            pending = pending,
            loading = pendingLoading,
            savedNote = savedNote,
            watched = watched,
            onWatchChange = {
                watched = it
                dup.setWatched(origin, path, it)
            },
            onScanNow = {
                dupMenu = false
                startDupScan()
            },
            onCompare = { comparing = it },
            onIgnore = { g ->
                pending = pending?.filter { it.signature != g.signature } // 목록에서 바로 빼기
                scope.launch {
                    dup.ignore(origin, path, g)
                    toast("무시했어요 — 이 묶음에 새 파일이 생기면 다시 보여요")
                }
            },
            onClose = {
                dupMenu = false
                savedNote = null
            },
            listState = pendingListState,
        )
    }
    // 비교 화면은 앱 화면 맨 위(탭까지 덮는 자리)에 그린다
    val overlay = LocalOverlayHost.current
    val compareContent: (@Composable () -> Unit)? = comparing?.let { g ->
        {
            DupCompareScreen(
                origin = origin,
                group = g,
                files = presentZips.orEmpty(),
                onDelete = { b ->
                    val target = presentZips?.get(b.name)
                    if (target != null) {
                        currentDelete(target)
                        progressStore.clear(progressStore.keyFor(origin, target))
                    }
                    dup.forget(origin, path, b.name)
                    removeLocally(b.name)
                },
                onIgnore = {
                    comparing = null
                    pending = pending?.filter { it.signature != g.signature }
                    scope.launch {
                        dup.ignore(origin, path, g)
                        toast("무시했어요")
                    }
                },
                onClose = { comparing = null },
            )
        }
    }
    val latestCompare by rememberUpdatedState(compareContent)
    if (overlay == null) {
        compareContent?.invoke()
    } else {
        DisposableEffect(overlay, comparing != null) {
            overlay.content = if (comparing != null) ({ latestCompare?.invoke() }) else null
            onDispose { overlay.content = null }
        }
    }
    updateDiff?.let { d ->
        DupUpdateDialog(
            diff = d,
            onCheck = {
                updateDiff = null
                startDupScan()
            },
            onLater = { updateDiff = null }, // 다음에 들어오면 다시 물어봄
            onMute = {
                updateDiff = null
                loaded?.let { dup.mute(origin, path, it) }
                toast("다음 자료 갱신 전까지 묻지 않을게요")
            },
        )
    }
    when (val ds = dupState) {
        is DupScanner.State.Running -> if (ds.key == dupKey && !progressHidden) {
            DupProgressDialog(
                state = ds,
                onHide = {
                    progressHidden = true
                    toast("중복 검사는 계속 진행돼요 — 끝나면 결과가 떠요")
                },
                onCancel = { dup.cancel() },
            )
        }
        is DupScanner.State.Failed -> if (ds.key == dupKey) {
            AlertDialog(
                onDismissRequest = { dup.dismissResult() },
                title = { Text("중복 검사") },
                text = { Text(ds.message) },
                confirmButton = { TextButton(onClick = { dup.dismissResult() }) { Text("확인") } },
            )
        }
        else -> Unit
    }

    // ── 압축 오류 검사 창들 (이 폴더 것, 또는 길게 눌러 검사한 폴더 것)
    run {
        val mine = { k: String -> k == hereKey || k == doctorKey }
        when (val ds = doctorState) {
            is ArchiveDoctor.State.Working -> if (mine(ds.key)) ArchiveWorkingDialog(ds)
            is ArchiveDoctor.State.Done -> if (mine(ds.key)) {
                AlertDialog(
                    onDismissRequest = { doctor.clearDone() },
                    title = { Text("완료") },
                    text = { Text(ds.message) },
                    confirmButton = {
                        TextButton(onClick = {
                            doctor.clearDone()
                            reloadKey++ // 바뀐 파일 목록 다시 읽기 (새 파일 표지도 자동으로 만들어짐)
                        }) { Text("확인") }
                    },
                )
            }
            ArchiveDoctor.State.Idle -> {
                val report = doctorReports.values.firstOrNull { mine(it.key) }
                if (report != null && comparing == null && !dupMenu) {
                    ArchiveReportDialog(
                        report = report,
                        doctor = doctor,
                        onUnnest = { only -> doctor.fixNested(report, only) },
                        onMoveBroken = { doctor.moveBroken(report) },
                        onClose = {
                            doctor.dismiss(report.key)
                            if (report.key == doctorKey) doctorKey = null
                        },
                    )
                }
            }
        }
    }

    // ── 길게 누르기 메뉴
    menuFor?.let { target ->
        val started = remember(target, progressStore.version) {
            progressStore.get(progressStore.keyFor(origin, target)).started
        }
        val close = { menuFor = null }
        val hiddenNow = hiddenSet.contains(privateMode.key(origin.tag, target.path))
        fun toggleHide() {
            close()
            if (hiddenNow) {
                privateMode.unhide(origin.tag, target.path)
                toast("숨김을 풀었어요")
            } else {
                privateMode.hide(origin.tag, target.path)
                toast(
                    if (!privateMode.hasPin) "숨겼어요 — 위쪽 자물쇠에서 개인모드 비밀번호를 정하면 그때 다시 볼 수 있어요"
                    else "숨겼어요 — 개인모드를 켰을 때만 보여요"
                )
            }
        }
        val organize = listOf(
            MenuAction("이름 바꾸기", AppIcons.Rename) { close(); renaming = target },
            MenuAction("복사", AppIcons.Copy) { close(); putClip(listOf(target), move = false) },
            MenuAction("이동", AppIcons.Move) { close(); putClip(listOf(target), move = true) },
            MenuAction("여러 개 선택", AppIcons.Select) { close(); selected = setOf(target.path) },
        )
        AlertDialog(
            onDismissRequest = close,
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    MenuIconBubble(if (target.isDirectory) AppIcons.Folder else AppIcons.Image, MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(10.dp))
                    Text(target.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (target.isComicArchive) {
                        // ── 파일 정보 카드
                        val count by produceState<String>("세는 중…", target) {
                            value = try {
                                thumbs?.pageCount(origin, target)?.let { "${it}장" } ?: "알 수 없음"
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                "알 수 없음"
                            }
                        }
                        val p = remember(target, progressStore.version) {
                            progressStore.get(progressStore.keyFor(origin, target))
                        }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .padding(vertical = 10.dp),
                        ) {
                            InfoCell("용량", formatBytes(target.size), Modifier.weight(1f))
                            InfoCell("이미지", count, Modifier.weight(1f))
                            InfoCell("읽은 곳", if (p.started) "${p.percent}%" else "안 읽음", Modifier.weight(1f))
                        }
                        MenuSection("정리")
                        MenuGrid(organize)
                        MenuSection("표지 · 표시")
                        MenuGrid(listOf(
                            MenuAction("모자이크·띠 표시", AppIcons.Warning) { close(); censorEdit = target },
                            MenuAction("표지 다시 만들기", AppIcons.Image) {
                                close()
                                thumbs?.invalidate(origin, listOf(target))
                                toast("표지를 다시 만들어요")
                            },
                            MenuAction("진행률 초기화", AppIcons.Reset, enabled = started) {
                                close(); confirm = Confirm(target, ConfirmAction.RESET, 1)
                            },
                            MenuAction(if (hiddenNow) "숨김 풀기" else "숨기기", if (hiddenNow) AppIcons.Visible else AppIcons.Hidden) { toggleHide() },
                        ))
                        MenuSection("검사")
                        MenuGrid(listOf(
                            MenuAction("압축 오류 검사", AppIcons.Warning) {
                                close(); checkArchives(path, folderName(path), listOf(target))
                            },
                        ))
                    } else {
                        val fav = isFavorite(target.path)
                        MenuSection("폴더")
                        MenuGrid(listOf(
                            MenuAction(if (fav) "즐겨찾기 빼기" else "즐겨찾기", if (fav) AppIcons.FavoriteOn else AppIcons.Favorite) {
                                close(); toggle(target.path)
                            },
                            MenuAction(if (hiddenNow) "숨김 풀기" else "숨기기", if (hiddenNow) AppIcons.Visible else AppIcons.Hidden) { toggleHide() },
                        ))
                        MenuSection("정리")
                        MenuGrid(organize)
                        MenuSection("갱신 · 검사")
                        MenuGrid(listOf(
                            MenuAction("썸네일 갱신", AppIcons.Image) {
                                close()
                                val added = thumbs?.requestFolder(origin, target.path, target.name) ?: false
                                toast(
                                    if (added) "'${target.name}' 썸네일 갱신을 줄에 올렸어요 — 위쪽에 진행 표시가 떠요"
                                    else "'${target.name}'은 이미 갱신 중이거나 대기 중이에요"
                                )
                            },
                            MenuAction("압축 오류 검사", AppIcons.Warning) {
                                close(); checkArchives(target.path, target.name, null)
                            },
                        ))
                    }
                    // ── 삭제는 맨 아래 따로 (실수 방지)
                    Spacer(Modifier.height(14.dp))
                    OutlinedButton(
                        onClick = { close(); confirm = Confirm(target, ConfirmAction.DELETE, 1) },
                        modifier = Modifier.fillMaxWidth(),
                        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f)),
                    ) {
                        AppIcon(AppIcons.Delete, size = 18.dp, tint = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.width(6.dp))
                        Text(if (target.isDirectory) "폴더 삭제" else "파일 삭제", color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = close) { Text("닫기") } },
        )
    }

    // ── 두 번 확인
    confirm?.let { c ->
        val isDelete = c.action == ConfirmAction.DELETE
        val many = c.entries.size > 1
        val hasDir = c.entries.any { it.isDirectory }
        val what = when { many -> "${c.entries.size}개 항목"; hasDir -> "폴더"; else -> "파일" }
        val title = when {
            isDelete && c.step == 1 -> "${what}을 삭제할까요?"
            isDelete -> "정말 삭제할까요?"
            c.step == 1 -> "진행률을 초기화할까요?"
            else -> "정말 초기화할까요?"
        }
        val body = when {
            isDelete && c.step == 1 -> (if (many) c.entries.take(5).joinToString("\n") { "'${it.name}'" } +
                (if (c.entries.size > 5) "\n외 ${c.entries.size - 5}개" else "") else "'${c.entry.name}'") +
                "\n${if (origin.server != null) "서버" else "폰"}에서 지워요." +
                (if (hasDir) "\n폴더는 안에 든 파일까지 모두 지워져요." else "")
            isDelete -> "삭제한 ${if (hasDir) "폴더·파일" else "파일"}은 되돌릴 수 없어요."
            c.step == 1 -> "'${c.entry.name}'\n읽은 위치 기록을 지우고 처음부터 보게 돼요."
            else -> "읽던 페이지 기록이 사라져요."
        }
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(title) },
            text = { Text(body) },
            confirmButton = {
                TextButton(onClick = {
                    if (c.step == 1) {
                        confirm = c.copy(step = 2)
                        return@TextButton
                    }
                    confirm = null
                    val key = progressStore.keyFor(origin, c.entry)
                    if (isDelete) {
                        selected = null
                        scope.launch {
                            var done = 0
                            var lastError: String? = null
                            for (e in c.entries) {
                                try {
                                    if (e.isDirectory) transfer.deleteTree(origin, e) else currentDelete(e)
                                    if (!e.isDirectory) progressStore.clear(progressStore.keyFor(origin, e))
                                    removeLocally(e.name)
                                    done++
                                    if (!e.isDirectory) scope.launch { runCatching { dup.forget(origin, path, e.name) } }
                                } catch (ex: CancellationException) {
                                    throw ex
                                } catch (ex: UserFacingException) {
                                    lastError = ex.message
                                } catch (ex: Exception) {
                                    lastError = ex.message ?: ex.javaClass.simpleName
                                }
                            }
                            toast(
                                if (lastError == null) "삭제했어요" + if (many) " (${done}개)" else ""
                                else "${done}개 삭제, ${c.entries.size - done}개 실패: $lastError"
                            )
                        }
                    } else {
                        progressStore.clear(key)
                        sync.flush(origin, c.entry) // 다른 기기에도 초기화 반영
                        toast("진행률을 초기화했어요")
                    }
                }) {
                    Text(
                        when {
                            c.step == 1 -> "다음"
                            isDelete -> "네, 삭제할게요"
                            else -> "네, 초기화할게요"
                        },
                        color = if (c.step == 2) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    )
                }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("취소") } },
        )
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(80.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1L shl 30 -> String.format("%.2f GB", bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> String.format("%.1f MB", bytes / (1L shl 20).toDouble())
    bytes >= 1L shl 10 -> String.format("%.0f KB", bytes / (1L shl 10).toDouble())
    else -> "$bytes B"
}

private enum class ConfirmAction { DELETE, RESET }
private data class Confirm(val entries: List<FileEntry>, val action: ConfirmAction, val step: Int) {
    constructor(entry: FileEntry, action: ConfirmAction, step: Int) : this(listOf(entry), action, step)
    val entry: FileEntry get() = entries.first()
}

@Composable
private fun MenuItem(
    text: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    enabled: Boolean = true,
    color: Color = MaterialTheme.colorScheme.onSurface,
    onClick: () -> Unit,
) {
    val c = if (enabled) color else color.copy(alpha = 0.35f)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(icon, size = 22.dp, tint = c)
        Spacer(Modifier.width(14.dp))
        Text(text, color = c, style = MaterialTheme.typography.bodyLarge)
    }
}

@OptIn(ExperimentalFoundationApi::class)
/** 책장의 한 칸: 표지 + 이름. 폴더는 폴더 아이콘과 오른쪽 위 즐겨찾기 별. */
@Composable
private fun ShelfTile(
    modifier: Modifier = Modifier,
    origin: ThumbOrigin,
    entry: FileEntry,
    favorite: Boolean,
    onToggleFavorite: () -> Unit,
    /** null = 선택 모드 아님 */
    selected: Boolean? = null,
    series: SeriesStrip? = null,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    Column(
        // 시리즈 띠가 옆 칸까지 이어져야 해서 여기서는 자르지 않음
        modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        Box {
            val tileModifier = Modifier
                .fillMaxWidth()
                .aspectRatio(0.7f)
                .clip(RoundedCornerShape(8.dp))
            if (entry.isDirectory) {
                // 하위 폴더는 썸네일 없이 폴더 아이콘만
                Box(
                    tileModifier.background(MaterialTheme.colorScheme.surface),
                    contentAlignment = Alignment.Center,
                ) {
                    AppIcon(AppIcons.Folder, size = 40.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                CoverImage(origin = origin, entry = entry, modifier = tileModifier)
            }
            if (series != null) SeriesBand(series, Modifier.align(Alignment.BottomStart))
            if (entry.isComicArchive) {
                ReadBadge(
                    origin, entry,
                    Modifier.align(Alignment.BottomCenter).padding(bottom = if (series != null) SERIES_H else 0.dp),
                )
                val censorCtx = LocalContext.current
                val corner by remember { com.kakario.comicviewer.censor.CensorScanner.get(censorCtx).badgeCorner }.collectAsState()
                // 빨간 새 책 점은 딱지와 겹치지 않는 쪽 위 모서리에
                NewDot(origin, entry, Modifier.align(if (corner == 1) Alignment.TopEnd else Alignment.TopStart))
                CensorBadges(
                    origin, entry, corner,
                    Modifier.align(
                        when (corner) {
                            1 -> Alignment.TopStart
                            2 -> Alignment.BottomStart
                            else -> Alignment.TopEnd
                        }
                    ).padding(bottom = if (corner == 2) (if (series != null) SERIES_H else 0.dp) + 6.dp else 0.dp),
                )
            }
            if (selected != null) {
                Box(
                    Modifier
                        .matchParentSize()
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.28f) else Color.Transparent)
                        .then(
                            if (selected) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(8.dp))
                            else Modifier
                        )
                )
                Box(
                    Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp)
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(if (selected) MaterialTheme.colorScheme.primary else Badge)
                        .border(2.dp, Color.White, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (selected) AppIcon(AppIcons.Checked, size = 22.dp, tint = Color.White)
                }
            }
            if (entry.isDirectory && selected == null) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(4.dp)
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(Badge)
                        .clickable(onClick = onToggleFavorite),
                    contentAlignment = Alignment.Center,
                ) {
                    AppIcon(
                        if (favorite) AppIcons.FavoriteOn else AppIcons.Favorite,
                        size = 20.dp,
                        tint = if (favorite) StarColor else Color.White,
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            entry.name,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 2.dp),
        )
    }
}

/** 모자이크·띠 검사 결과: 표지 오른쪽 위 모서리에 반투명 딱지 (유모 / 검은띠 / 하얀띠, 아무것도 없으면 노모). */
@Composable
private fun CensorBadges(origin: ThumbOrigin, entry: FileEntry, corner: Int, modifier: Modifier) {
    val ctx = LocalContext.current
    val scanner = remember { com.kakario.comicviewer.censor.CensorScanner.get(ctx) }
    val version by scanner.version.collectAsState()
    val f = remember(version, entry.path, entry.size, entry.modified) { scanner.flags(origin, entry) } ?: return
    val chips = buildList {
        if (f and com.kakario.comicviewer.censor.CensorScanner.MOSAIC != 0) add(Triple("유모", Color(0x99E65100), Color.White))
        if (f and com.kakario.comicviewer.censor.CensorScanner.BAR != 0) add(Triple("검은띠", Color(0x99000000), Color.White))
        if (f and com.kakario.comicviewer.censor.CensorScanner.WHITE != 0) add(Triple("하얀띠", Color(0xB3FFFFFF), Color.Black))
        if (f and com.kakario.comicviewer.censor.CensorScanner.ERASE != 0) add(Triple("지움", Color(0x99616161), Color.White))
        if (f == com.kakario.comicviewer.censor.CensorScanner.UNSURE) add(Triple("?", Color(0x99616161), Color.White))
        if (isEmpty()) add(Triple("노모", Color(0x992E7D32), Color.White))
    }
    // 표지 모서리에 딱 붙게: 바깥 여백 없이, 위·오른쪽 모서리는 표지 둥근 모서리에 맞춤
    Row(
        modifier.clip(
            when (corner) {
                1 -> RoundedCornerShape(topStart = 8.dp, bottomEnd = 6.dp)
                2 -> RoundedCornerShape(topEnd = 6.dp, bottomEnd = 6.dp)
                else -> RoundedCornerShape(topEnd = 8.dp, bottomStart = 6.dp)
            }
        ),
        horizontalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        for ((text, bg, fg) in chips) {
            Text(
                text,
                color = fg,
                fontSize = 10.sp,
                lineHeight = 12.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.background(bg).padding(horizontal = 4.dp, vertical = 1.dp),
            )
        }
    }
}

/** 새 만화 표시: 올라온 지 한 달이 안 됐고 아직 안 본 책이면 표지 오른쪽 위에 빨간 점. */
@Composable
private fun NewDot(origin: ThumbOrigin, entry: FileEntry, modifier: Modifier) {
    if (entry.modified <= 0L) return
    val age = System.currentTimeMillis() - entry.modified
    if (age > 30L * 24 * 60 * 60 * 1000) return
    val ctx = LocalContext.current
    val store = remember { ProgressStore.get(ctx) }
    val version = store.version
    val seen = remember(version, entry.path, entry.size) { store.get(store.keyFor(origin, entry)).started }
    if (seen) return
    Box(
        modifier
            .padding(6.dp)
            .size(12.dp)
            .clip(CircleShape)
            .background(Color.White)
            .padding(2.dp)
            .clip(CircleShape)
            .background(Color(0xFFE53935))
    )
}

/** 표지 아래쪽: 읽은 만큼 빨간 막대, 다 읽었으면 '다 읽음' 표시. */
@Composable
private fun ReadBadge(origin: ThumbOrigin, entry: FileEntry, modifier: Modifier) {
    val ctx = LocalContext.current
    val store = remember { ProgressStore.get(ctx) }
    val version = store.version // 뷰어를 닫으면 바뀌어서 다시 그린다
    val p = remember(version, entry.path, entry.size) { store.get(store.keyFor(origin, entry)) }
    if (!p.started) return
    Box(modifier.fillMaxWidth()) {
        if (p.finished) {
            Row(
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(6.dp)
                    .background(Color(0xCC2E7D32), RoundedCornerShape(6.dp))
                    .padding(horizontal = 5.dp, vertical = 1.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AppIcon(AppIcons.Done, size = 12.dp, tint = Color.White)
                Spacer(Modifier.width(3.dp))
                Text("다 읽음", color = Color.White, style = MaterialTheme.typography.labelSmall)
            }
        } else {
            Text(
                "${p.percent}%",
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 6.dp, bottom = 10.dp)
                    .background(Badge, RoundedCornerShape(6.dp))
                    .padding(horizontal = 5.dp, vertical = 1.dp),
            )
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(4.dp)
                    .background(Color(0x66000000))
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(p.fraction)
                        .height(4.dp)
                        .background(MaterialTheme.colorScheme.primary)
                )
            }
        }
    }
}

/** 탭 아래에 들어가는 얇은 제목줄 (뒤로 · 제목/경로 · 버튼들). */
@Composable
fun BrowserHeader(
    title: String,
    subtitle: String?,
    onBack: (() -> Unit)?,
    actions: @Composable () -> Unit = {},
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "뒤로",
                    tint = MaterialTheme.colorScheme.onBackground,
                )
            }
        } else {
            Spacer(Modifier.width(12.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        actions()
    }
}

@Composable
fun StarButton(on: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        AppIcon(
            if (on) AppIcons.FavoriteOn else AppIcons.Favorite,
            tint = if (on) StarColor else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

val StarColor = Color(0xFFFFC94D)

/** 책장에서 한 줄에 보여줄 표지 개수 (설정에서 바꿈). */
val LocalGridColumns = compositionLocalOf { 3 }
private val Badge = Color(0x99000000)

@Composable
fun ErrorView(message: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier.padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AppIcon(AppIcons.Warning, size = 48.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(12.dp))
        Text(message, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onBackground)
        Spacer(Modifier.height(16.dp))
        Button(onClick = onRetry) { Text("다시 시도") }
    }
}

/** 정렬 창: 폴더 위치 · 기준 · 순서 — 누르는 즉시 적용. */
@Composable
private fun SortDialog(
    key: SortKey,
    ascending: Boolean,
    foldersFirst: Boolean,
    onChange: (SortKey, Boolean, Boolean) -> Unit,
    onClose: () -> Unit,
) {
    @Composable
    fun Choice(label: String, selected: Boolean, onClick: () -> Unit) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onClick)
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            androidx.compose.material3.RadioButton(selected = selected, onClick = onClick)
            Text(label, style = MaterialTheme.typography.bodyLarge)
        }
    }
    @Composable
    fun Section(title: String) {
        Text(
            title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(top = 10.dp, bottom = 2.dp),
        )
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("정렬") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Section("폴더 위치")
                Choice("폴더를 위로", foldersFirst) { onChange(key, ascending, true) }
                Choice("폴더를 아래로", !foldersFirst) { onChange(key, ascending, false) }
                Section("정렬 기준")
                SortKey.entries.forEach { k ->
                    Choice(k.label, k == key) { onChange(k, ascending, foldersFirst) }
                }
                Section("순서")
                Choice("${key.ascLabel} ↑", ascending) { onChange(key, true, foldersFirst) }
                Choice("${key.descLabel} ↓", !ascending) { onChange(key, false, foldersFirst) }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("닫기") } },
    )
}


/** 길게 누르기 메뉴 공통: 이름 바꾸기·복사·이동·여러 개 선택. */
@Composable
private fun FileOpsMenu(onRename: () -> Unit, onCopy: () -> Unit, onMove: () -> Unit, onSelect: () -> Unit) {
    MenuItem("이름 바꾸기", icon = AppIcons.Rename, onClick = onRename)
    MenuItem("복사하기", icon = AppIcons.Copy, onClick = onCopy)
    MenuItem("이동하기", icon = AppIcons.Move, onClick = onMove)
    MenuItem("여러 개 선택하기 (복사·이동)", icon = AppIcons.Select, onClick = onSelect)
}

/** 선택 모드 상단 줄. */
@Composable
private fun SelectionBar(
    count: Int,
    allSelected: Boolean,
    onAll: () -> Unit,
    onCopy: () -> Unit,
    onMove: () -> Unit,
    onDelete: () -> Unit,
    onCancel: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.primaryContainer) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onCancel) { Text("취소") }
            Text(
                "${count}개 선택",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onAll) { Text(if (allSelected) "선택 해제" else "전체") }
            TextButton(onClick = onCopy, enabled = count > 0) { Text("복사") }
            TextButton(onClick = onMove, enabled = count > 0) { Text("이동") }
            TextButton(onClick = onDelete, enabled = count > 0) { Text("삭제", color = MaterialTheme.colorScheme.error) }
        }
    }
}

/** 화면 아래 '여기에 붙여넣기' 창. */
@Composable
private fun PasteBar(clip: FileTransfer.Clip, onCancel: () -> Unit, onPaste: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, tonalElevation = 4.dp, shadowElevation = 6.dp) {
        Row(
            Modifier.fillMaxWidth().padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                val first = clip.items.first().name
                Text(
                    if (clip.items.size == 1) first else "$first 외 ${clip.items.size - 1}개",
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Text(
                    (if (clip.move) "이동" else "복사") + " 대기 · " +
                        (if (clip.origin.server != null) "서버 '${clip.origin.server.name}'" else "내 폰") + "에서",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.75f),
                )
            }
            TextButton(onClick = onCancel) { Text("취소") }
            Button(onClick = onPaste) { Text("여기에 붙여넣기") }
        }
    }
}

/** 복사·이동 진행 창. */
@Composable
private fun TransferDialog(st: FileTransfer.State.Working, onStop: () -> Unit) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text(st.title) },
        text = {
            Column {
                val frac = if (st.bytesTotal > 0) (st.bytesDone.toFloat() / st.bytesTotal).coerceIn(0f, 1f)
                else if (st.fileCount > 0) st.fileIndex.toFloat() / st.fileCount else 0f
                LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                Text(
                    "${st.fileIndex} / ${st.fileCount}개 · ${formatBytes(st.bytesDone)} / ${formatBytes(st.bytesTotal)} (${(frac * 100).toInt()}%)",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    st.name,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "화면이 꺼져도 계속돼요. 앱을 완전히 닫으면 멈춰요.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onStop) { Text("중지", color = MaterialTheme.colorScheme.error) }
        },
    )
}

/** 이름 바꾸기 창 (파일은 확장자 앞부분만 선택된 채로 열림). */
@Composable
private fun RenameDialog(entry: FileEntry, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    val dot = entry.name.lastIndexOf('.')
    val end = if (!entry.isDirectory && dot > 0) dot else entry.name.length
    var value by remember(entry.path) { mutableStateOf(TextFieldValue(entry.name, TextRange(0, end))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(entry.path) { runCatching { focus.requestFocus() } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("이름 바꾸기") },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it.copy(text = it.text.replace("\n", "")) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(value.text) },
                enabled = value.text.isNotBlank() && value.text != entry.name,
            ) { Text("바꾸기") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("취소") } },
    )
}


/** 시리즈 띠 한 칸의 모양 (옆 칸과 이어지는지, 글자를 보일지). */
data class SeriesStrip(
    val label: String,
    val showLabel: Boolean,
    val roundStart: Boolean,
    val roundEnd: Boolean,
    val extendStart: Boolean,
    val extendEnd: Boolean,
)

private val SERIES_H: Dp = 20.dp
private val SERIES_BLUE = Color(0xB31E88E5)

/** 표지 아래쪽 반투명 파란 띠 — 같은 시리즈끼리 칸 사이까지 이어져 보인다. */
@Composable
private fun SeriesBand(s: SeriesStrip, modifier: Modifier) {
    val gap = 5.dp // 칸 사이 간격(10dp)의 절반만큼 양옆으로 늘림
    val r = 6.dp
    Box(
        modifier
            .layout { m, c ->
                val l = if (s.extendStart) gap.roundToPx() else 0
                val rr = if (s.extendEnd) gap.roundToPx() else 0
                val w = c.maxWidth + l + rr
                val p = m.measure(c.copy(minWidth = w, maxWidth = w))
                layout(c.maxWidth, p.height) { p.place(-l, 0) }
            }
            .fillMaxWidth()
            .height(SERIES_H)
            .background(
                SERIES_BLUE,
                RoundedCornerShape(
                    topStart = if (s.roundStart) r else 0.dp,
                    bottomStart = if (s.roundStart) r else 0.dp,
                    topEnd = if (s.roundEnd) r else 0.dp,
                    bottomEnd = if (s.roundEnd) r else 0.dp,
                ),
            ),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (s.showLabel) {
            Text(
                s.label,
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 6.dp),
            )
        }
    }
}


/** 길게 누르기 → 모자이크·띠 표시 직접 고르기 (직접 넣은 게 가장 우선, 자동 검사는 건너뜀). */
@Composable
private fun CensorEditDialog(origin: ThumbOrigin, entry: FileEntry, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scanner = remember { com.kakario.comicviewer.censor.CensorScanner.get(ctx) }
    val start = remember { (scanner.flags(origin, entry) ?: 0) and com.kakario.comicviewer.censor.CensorScanner.UNSURE.inv() }
    var f by remember { mutableIntStateOf(start) }
    val auto = remember { scanner.autoFlags(origin, entry) }
    val wasManual = remember { scanner.isManual(origin, entry) }
    fun toggle(bit: Int) { f = f xor bit }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("모자이크·띠 표시") },
        text = {
            Column {
                Text(entry.name, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(8.dp))
                for ((bit, label) in listOf(
                    com.kakario.comicviewer.censor.CensorScanner.MOSAIC to "유모 (모자이크)",
                    com.kakario.comicviewer.censor.CensorScanner.BAR to "검은띠",
                    com.kakario.comicviewer.censor.CensorScanner.WHITE to "하얀띠",
                    com.kakario.comicviewer.censor.CensorScanner.ERASE to "지움 (검게·하얗게 완전히 칠함)",
                )) {
                    Row(
                        Modifier.fillMaxWidth().clickable { toggle(bit) }.padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        androidx.compose.material3.Checkbox(checked = f and bit != 0, onCheckedChange = { toggle(bit) })
                        Text(label)
                    }
                }
                Text(
                    "아무것도 체크하지 않고 저장하면 '노모'로 표시돼요.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    when {
                        wasManual -> "직접 넣은 표시예요. 자동 검사는 이 책을 건너뛰어요."
                        auto != null -> (if (auto == com.kakario.comicviewer.censor.CensorScanner.UNSURE) "의심되는 쪽이 있는데 확실하지 않아요." else "지금은 자동 검사 결과예요.") +
                            scanner.evidence(origin, entry).let { if (it.isEmpty()) "" else "\n찾은 쪽: $it" } +
                            "\n저장하면 직접 넣은 표시가 우선이 돼요."
                        else -> "아직 검사 전이에요. 저장하면 자동 검사는 이 책을 건너뛰어요."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { scanner.setManual(origin, entry, f); onClose() }) { Text("저장") }
        },
        dismissButton = {
            Row {
                if (wasManual) TextButton(onClick = { scanner.setManual(origin, entry, null); onClose() }) { Text("자동으로 되돌리기") }
                TextButton(onClick = onClose) { Text("취소") }
            }
        },
    )
}


/** 길게 누르기 메뉴의 버튼 하나. */
private class MenuAction(
    val label: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

/** 메뉴 묶음 제목 (작은 글씨 + 가는 줄). */
@Composable
private fun MenuSection(title: String) {
    Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            title,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.width(8.dp))
        HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant)
    }
}

/** 동그란 아이콘 배경. */
@Composable
private fun MenuIconBubble(icon: androidx.compose.ui.graphics.vector.ImageVector, tint: Color, enabled: Boolean = true) {
    Box(
        Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(tint.copy(alpha = if (enabled) 0.14f else 0.06f)),
        contentAlignment = Alignment.Center,
    ) {
        AppIcon(icon, size = 22.dp, tint = if (enabled) tint else tint.copy(alpha = 0.35f))
    }
}

/** 아이콘 + 글자 타일을 한 줄에 4개씩. */
@Composable
private fun MenuGrid(actions: List<MenuAction>) {
    val tint = MaterialTheme.colorScheme.primary
    for (row in actions.chunked(4)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (a in row) {
                Column(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(enabled = a.enabled, onClick = a.onClick)
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    MenuIconBubble(a.icon, tint, a.enabled)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        a.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (a.enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f),
                        maxLines = 2,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                }
            }
            repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

/** 파일 정보 칸 (작은 제목 + 값). */
@Composable
private fun InfoCell(label: String, value: String, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}
