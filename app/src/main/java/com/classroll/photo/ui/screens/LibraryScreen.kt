package com.classroll.photo.ui.screens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import coil.compose.AsyncImage
import com.classroll.photo.data.ArchiveAddTarget
import com.classroll.photo.data.ArchiveItem
import com.classroll.photo.data.LibraryLayout
import com.classroll.photo.ui.ClassrollCard
import com.classroll.photo.ui.ClassrollIcons
import com.classroll.photo.ui.PaperTape
import com.classroll.photo.ui.ScreenTitle
import com.classroll.photo.ui.VerticalDashedDivider
import com.classroll.photo.ui.formatCount
import com.classroll.photo.ui.theme.LocalSkin
import com.classroll.photo.ui.theme.PaperInk
import com.classroll.photo.ui.theme.PaperTerracotta
import com.classroll.photo.ui.theme.corner
import kotlinx.coroutines.launch
import java.time.LocalDate

private enum class LibraryMode(val label: String) { Week("按周"), Course("按课程") }

private data class CourseEntry(val term: String, val course: String, val photos: List<ArchiveItem>)

@Composable
fun LibraryScreen(
    items: List<ArchiveItem>,
    added: Int,
    layout: LibraryLayout,
    onScan: () -> Unit,
    onOpenPhotos: (List<ArchiveItem>, Int) -> Unit,
    onRemovePhotos: (Set<String>) -> Unit,
    onAddPhotos: (ArchiveAddTarget) -> Unit,
    onAddCourse: (String, String) -> Unit,
    onAddSession: (String, String, String) -> Unit,
    onRemoveSession: (String, String, String) -> Unit,
    onRemoveWeekSession: (String, String, Int, String) -> Unit,
    onReorderCourses: (List<String>) -> Unit,
    onReorderPhotos: (String, List<String>) -> Unit,
    onDeleteCourse: (String, String) -> Unit,
    onDeleteWeek: (String, Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    var mode by remember { mutableStateOf(LibraryMode.Week) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val expanded = remember { mutableStateMapOf<String, Boolean>() }
    var selectMode by remember { mutableStateOf(false) }
    var selectedUris by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showRemoveConfirm by remember { mutableStateOf(false) }
    var showAddCourse by remember { mutableStateOf(false) }
    /** 正在给哪门课（学期、课程名）添加子条目。 */
    var subTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    /** 长按选中的条目：课程模式是子条目，按周模式是某次课。 */
    var selectedBlock by remember { mutableStateOf<String?>(null) }
    /** 左滑后点了删除、正在等确认的课程。 */
    var deleteCourseTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    /** 左滑后点了删除、正在等确认的周（学期、周次）。 */
    var deleteWeekTarget by remember { mutableStateOf<Pair<String, Int>?>(null) }
    fun exitSelect() {
        selectMode = false
        selectedUris = emptySet()
    }
    val weekGroups = remember(items, layout) {
        // 手工添加的课程没有周次，不进“按周”。
        val customKeys = layout.customCourses.map { LibraryLayout.courseKey(it.term, it.course) }.toSet()
        items.filterNot { LibraryLayout.courseKey(it.term, it.course) in customKeys }
            .groupBy { it.term to it.week }
            .toList()
            .sortedWith(
                compareByDescending<Pair<Pair<String, Int>, List<ArchiveItem>>> { it.first.first }
                    .thenByDescending { it.first.second },
            )
    }
    val courseEntries = remember(items, layout) { buildCourseEntries(items, layout) }
    val entriesByKey = remember(courseEntries) { courseEntries.associateBy { LibraryLayout.courseKey(it.term, it.course) } }
    val baseKeys = remember(courseEntries) { courseEntries.map { LibraryLayout.courseKey(it.term, it.course) } }
    var courseOrderOverride by remember { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(baseKeys) { courseOrderOverride = null }
    val orderedKeys = courseOrderOverride?.filter { it in entriesByKey } ?: baseKeys
    val latestKeys = rememberUpdatedState(orderedKeys)
    val currentOnReorderCourses = rememberUpdatedState(onReorderCourses)
    var draggingCourse by remember { mutableStateOf<String?>(null) }
    var armedCourse by remember { mutableStateOf<String?>(null) }
    /** 拖拽中的课程卡片想停在视口里的顶边；条目自己换算成偏移，换位或滚动时不会跳。 */
    var courseDragTop by remember { mutableFloatStateOf(0f) }
    /** 有手指正按在照片上；这时课程卡片不抢拖拽。 */
    var photoPressed by remember { mutableStateOf(false) }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 18.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            if (selectMode) {
                ScreenTitle(
                    title = "已选择 ${selectedUris.size} 张",
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { exitSelect() }) {
                                Text("取消", style = MaterialTheme.typography.labelLarge)
                            }
                            TextButton(
                                onClick = { if (selectedUris.isNotEmpty()) showRemoveConfirm = true },
                                enabled = selectedUris.isNotEmpty(),
                            ) {
                                Text("移除", style = MaterialTheme.typography.labelLarge, color = PaperTerracotta)
                            }
                        }
                    },
                )
            } else {
                ScreenTitle(title = "归档相册")
            }
        }
        item {
            LibrarySummary(total = items.size, albumCount = courseEntries.size, added = added)
        }
        item {
            LibraryModeTabs(
                selected = mode,
                onSelect = { mode = it },
                onAddCourse = {
                    mode = LibraryMode.Course
                    showAddCourse = true
                },
            )
        }
        if (items.isEmpty() && courseEntries.isEmpty()) {
            item {
                ClassrollCard {
                    Text("还没有归档过照片", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = onScan) {
                        Text("去扫描", style = MaterialTheme.typography.labelMedium)
                        Icon(ClassrollIcons.ChevronRight, contentDescription = null, modifier = Modifier.size(15.dp))
                    }
                }
            }
        } else if (mode == LibraryMode.Week) {
            if (weekGroups.isEmpty()) {
                item {
                    ClassrollCard {
                        Text("按周只显示扫描归档的照片", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            weekGroups.forEach { (key, list) ->
                val week = key.second
                val keyStr = "week-${key.first}-$week"
                val dates = list.mapNotNull { it.date }
                val courses = list.map { it.course }.distinct().size
                item(key = keyStr) {
                    SwipeRevealDelete(
                        onDelete = { deleteWeekTarget = key.first to week },
                        modifier = Modifier.fillMaxWidth(),
                    ) { reveal, closeReveal ->
                    GroupCard(
                        modifier = Modifier.fillMaxWidth().graphicsLayer { translationX = reveal },
                        title = if (week > 0) "第 $week 周" else "未识别周次",
                        subtitle = listOfNotNull(rangeLabel(dates).ifBlank { null }, "${list.size} 张").joinToString(" · "),
                        badge = "$courses 门课",
                        expanded = expanded[keyStr] == true,
                        onToggle = { if (reveal < 0f) closeReveal() else expanded[keyStr] = !(expanded[keyStr] ?: false) },
                    ) {
                        val sessions = list.groupBy { it.course to it.date }.toList()
                            .sortedWith(compareBy({ it.first.second ?: LocalDate.MAX }, { it.first.first }))
                        sessions.forEachIndexed { index, (session, photos) ->
                            if (index > 0) {
                                HorizontalDivider(
                                    color = MaterialTheme.colorScheme.outline,
                                    modifier = Modifier.padding(vertical = 4.dp),
                                )
                            }
                            val orderKey = LibraryLayout.sessionKey(
                                term = key.first,
                                course = session.first,
                                week = week,
                                date = session.second?.toString().orEmpty(),
                            )
                            SessionBlock(
                                title = session.first,
                                subtitle = dateLabel(session.second),
                                photos = photos,
                                photoOrder = layout.photoOrder[orderKey].orEmpty(),
                                selectMode = selectMode,
                                selectedUris = selectedUris,
                                onOpen = { list, index -> onOpenPhotos(list, index) },
                                onToggleSelect = { item ->
                                    selectedUris = if (item.uri in selectedUris) selectedUris - item.uri else selectedUris + item.uri
                                },
                                onEnterSelect = { item ->
                                    selectMode = true
                                    selectedUris = selectedUris + item.uri
                                },
                                onAdd = {
                                    onAddPhotos(
                                        ArchiveAddTarget(
                                            term = key.first,
                                            course = session.first,
                                            week = week,
                                            date = session.second?.toString().orEmpty(),
                                            sessionLabel = "",
                                        ),
                                    )
                                },
                                onReorder = { uris -> onReorderPhotos(orderKey, uris) },
                                onPhotoPressChange = { photoPressed = it },
                                selected = selectedBlock == "week:$orderKey",
                                onLongPressTitle = {
                                    selectedBlock = "week:$orderKey"
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                },
                                onDelete = {
                                    selectedBlock = null
                                    onRemoveWeekSession(
                                        key.first,
                                        session.first,
                                        week,
                                        session.second?.toString().orEmpty(),
                                    )
                                },
                                onCancelSelect = {
                                    selectedBlock = null
                                    exitSelect()
                                },
                            )
                        }
                    }
                    }
                }
            }
        } else {
            orderedKeys.forEach { key ->
                val entry = entriesByKey[key] ?: return@forEach
                val itemKey = "course-$key"
                val subNames = layout.customSessions
                    .filter { it.term == entry.term && it.course == entry.course }
                    .map { it.name }
                // 只有手工建的子条目才单独成块；扫描带回来的标签（“第 N 次课”“边界 · 课间缓冲”）仍按周次和日期归到同一次课里。
                val subPhotos = entry.photos.filter { it.sessionLabel in subNames }
                val sessionPhotos = entry.photos.filterNot { it.sessionLabel in subNames }
                val sessionCount = sessionPhotos.map { it.week to it.date }.distinct().size
                item(key = itemKey) {
                    val dragging = draggingCourse == key
                    val lifted = dragging || armedCourse == key
                    val slotOffset = if (dragging) {
                        listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == itemKey }?.offset ?: 0
                    } else {
                        0
                    }
                    val offsetY by animateFloatAsState(
                        targetValue = if (dragging) courseDragTop - slotOffset else 0f,
                        animationSpec = if (dragging) snap() else tween(220),
                        label = "courseDragOffset",
                    )
                    val lift by animateFloatAsState(
                        targetValue = if (lifted) 1f else 0f,
                        animationSpec = tween(160),
                        label = "courseLift",
                    )
                    SwipeRevealDelete(
                        onDelete = { deleteCourseTarget = entry.term to entry.course },
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(if (lifted) Modifier.zIndex(1f) else Modifier.animateItem())
                            .pointerInput(itemKey) {
                                var grabY = 0f
                                var autoScrolling = false
                                detectLongPressDrag(
                                    enabled = { !photoPressed },
                                    onLongPress = null,
                                    onLongPressReady = {
                                        armedCourse = key
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    },
                                    onPressedChange = { if (!it) armedCourse = null },
                                    onDragStart = { offset ->
                                        grabY = offset.y
                                        draggingCourse = key
                                        courseDragTop = listState.layoutInfo.visibleItemsInfo
                                            .firstOrNull { it.key == itemKey }?.offset?.toFloat() ?: 0f
                                    },
                                    onDrag = { change ->
                                        val info = listState.layoutInfo
                                        val current = info.visibleItemsInfo.firstOrNull { it.key == itemKey }
                                        if (current != null) {
                                            val fingerY = current.offset + change.position.y
                                            courseDragTop = fingerY - grabY
                                            // 用被拖条目的中心判断换位：换位后它落在自己的新位置里，不会来回抖。
                                            val center = courseDragTop + current.size / 2f
                                            val target = info.visibleItemsInfo.firstOrNull { item ->
                                                item.key != itemKey &&
                                                    center >= item.offset && center <= item.offset + item.size
                                            }
                                            val targetKey = target?.key as? String
                                            if (targetKey != null) {
                                                val from = latestKeys.value.indexOf(key)
                                                val to = latestKeys.value.indexOfFirst { "course-$it" == targetKey }
                                                if (from >= 0 && to >= 0 && from != to) {
                                                    courseOrderOverride = latestKeys.value.toMutableList()
                                                        .apply { add(to, removeAt(from)) }
                                                }
                                            }
                                            val edge = 72.dp.toPx()
                                            if (!autoScrolling) {
                                                val delta = when {
                                                    fingerY < edge -> -24f
                                                    fingerY > info.viewportEndOffset - edge -> 24f
                                                    else -> 0f
                                                }
                                                if (delta != 0f) {
                                                    autoScrolling = true
                                                    scope.launch {
                                                        listState.scrollBy(delta)
                                                        autoScrolling = false
                                                    }
                                                }
                                            }
                                        }
                                    },
                                    onDragEnd = {
                                        draggingCourse = null
                                        courseOrderOverride?.let { currentOnReorderCourses.value(it) }
                                    },
                                    onDragCancel = { draggingCourse = null },
                                )
                            },
                    ) { reveal, closeReveal ->
                        GroupCard(
                            modifier = Modifier
                                .fillMaxWidth()
                                .graphicsLayer {
                                    translationX = reveal
                                    translationY = offsetY
                                    val scale = 1f + 0.03f * lift
                                    scaleX = scale
                                    scaleY = scale
                                }
                                .shadow(elevation = (lift * 14).dp, shape = MaterialTheme.shapes.medium),
                            title = entry.course,
                            subtitle = if (entry.photos.isEmpty()) {
                                "还没有照片"
                            } else {
                                buildList {
                                    add("${entry.photos.size} 张")
                                    if (sessionCount > 0) add("$sessionCount 次课")
                                }.joinToString(" · ")
                            },
                            badge = entry.term,
                            expanded = expanded[itemKey] == true,
                            onToggle = {
                                if (reveal < 0f) closeReveal() else expanded[itemKey] = !(expanded[itemKey] ?: false)
                            },
                            onAddSub = { subTarget = entry.term to entry.course },
                        ) {
                            var blockCount = 0
                            subNames.forEach { name ->
                                if (blockCount++ > 0) {
                                    HorizontalDivider(
                                        color = MaterialTheme.colorScheme.outline,
                                        modifier = Modifier.padding(vertical = 4.dp),
                                    )
                                }
                                val subKey = LibraryLayout.subKey(entry.term, entry.course, name)
                                val photosOfSub = subPhotos.filter { it.sessionLabel == name }
                                SessionBlock(
                                    title = name,
                                    subtitle = "",
                                    timestamp = dateLabel(photosOfSub.mapNotNull { it.date }.maxOrNull()),
                                    photos = photosOfSub,
                                    photoOrder = layout.photoOrder[subKey].orEmpty(),
                                    selectMode = selectMode,
                                    selectedUris = selectedUris,
                                    onOpen = { list, index -> onOpenPhotos(list, index) },
                                    onToggleSelect = { item ->
                                        selectedUris = if (item.uri in selectedUris) selectedUris - item.uri else selectedUris + item.uri
                                    },
                                    onEnterSelect = { item ->
                                        selectMode = true
                                        selectedUris = selectedUris + item.uri
                                    },
                                    onAdd = {
                                        onAddPhotos(ArchiveAddTarget(entry.term, entry.course, 0, "", name))
                                    },
                                    onReorder = { uris -> onReorderPhotos(subKey, uris) },
                                    onPhotoPressChange = { photoPressed = it },
                                    selected = selectedBlock == subKey,
                                    onLongPressTitle = {
                                        selectedBlock = subKey
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    },
                                    onDelete = {
                                        selectedBlock = null
                                        onRemoveSession(entry.term, entry.course, name)
                                    },
                                    onCancelSelect = {
                                        selectedBlock = null
                                        exitSelect()
                                    },
                                )
                            }
                            if (sessionPhotos.isEmpty()) {
                                if (blockCount++ > 0) {
                                    HorizontalDivider(
                                        color = MaterialTheme.colorScheme.outline,
                                        modifier = Modifier.padding(vertical = 4.dp),
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        "给这门课添加照片",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                    AddPhotoButton(
                                        onClick = {
                                            onAddPhotos(ArchiveAddTarget(entry.term, entry.course, 0, "", ""))
                                        },
                                    )
                                }
                            } else {
                                val sessions = sessionPhotos.groupBy { it.week to it.date }.toList()
                                    .sortedWith(compareBy({ it.first.first }, { it.first.second ?: LocalDate.MAX }))
                                sessions.forEach { (session, photos) ->
                                    if (blockCount++ > 0) {
                                        HorizontalDivider(
                                            color = MaterialTheme.colorScheme.outline,
                                            modifier = Modifier.padding(vertical = 4.dp),
                                        )
                                    }
                                    val orderKey = LibraryLayout.sessionKey(
                                        term = entry.term,
                                        course = entry.course,
                                        week = session.first,
                                        date = session.second?.toString().orEmpty(),
                                    )
                                    val scanLabel = photos
                                        .mapNotNull { it.sessionLabel.takeIf(String::isNotBlank) }
                                        .groupingBy { it }
                                        .eachCount()
                                        .maxByOrNull { it.value }
                                        ?.key
                                    SessionBlock(
                                        title = scanLabel
                                            ?: if (session.first > 0) "第 ${session.first} 周" else "未识别周次",
                                        subtitle = "",
                                        timestamp = dateLabel(session.second),
                                        photos = photos,
                                        photoOrder = layout.photoOrder[orderKey].orEmpty(),
                                        selectMode = selectMode,
                                        selectedUris = selectedUris,
                                        onOpen = { list, index -> onOpenPhotos(list, index) },
                                        onToggleSelect = { item ->
                                            selectedUris = if (item.uri in selectedUris) selectedUris - item.uri else selectedUris + item.uri
                                        },
                                        onEnterSelect = { item ->
                                            selectMode = true
                                            selectedUris = selectedUris + item.uri
                                        },
                                        onAdd = {
                                            onAddPhotos(
                                                ArchiveAddTarget(
                                                    term = entry.term,
                                                    course = entry.course,
                                                    week = session.first,
                                                    date = session.second?.toString().orEmpty(),
                                                    sessionLabel = "",
                                                ),
                                            )
                                        },
                                        onReorder = { uris -> onReorderPhotos(orderKey, uris) },
                                        onPhotoPressChange = { photoPressed = it },
                                        selected = selectedBlock == "course:$orderKey",
                                        onLongPressTitle = {
                                            selectedBlock = "course:$orderKey"
                                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        },
                                        onDelete = {
                                            selectedBlock = null
                                            onRemoveWeekSession(
                                                entry.term,
                                                entry.course,
                                                session.first,
                                                session.second?.toString().orEmpty(),
                                            )
                                        },
                                        onCancelSelect = {
                                            selectedBlock = null
                                            exitSelect()
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAddCourse) {
        AddCourseDialog(
            onDismiss = { showAddCourse = false },
            onConfirm = { term, course ->
                showAddCourse = false
                onAddCourse(term, course)
            },
        )
    }

    subTarget?.let { (term, course) ->
        AddSubEntryDialog(
            onDismiss = { subTarget = null },
            onConfirm = { name ->
                subTarget = null
                expanded["course-${LibraryLayout.courseKey(term, course)}"] = true
                onAddSession(term, course, name)
            },
        )
    }

    deleteCourseTarget?.let { (term, course) ->
        AlertDialog(
            onDismissRequest = { deleteCourseTarget = null },
            title = { Text("从归档移除课程") },
            text = { Text("移除「$course」的归档记录和它的子条目？系统相册里的原图不会被删除。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteCourse(term, course)
                        deleteCourseTarget = null
                    },
                ) {
                    Text("移除", color = PaperTerracotta)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteCourseTarget = null }) { Text("取消") }
            },
        )
    }

    deleteWeekTarget?.let { (term, week) ->
        AlertDialog(
            onDismissRequest = { deleteWeekTarget = null },
            title = { Text("从归档移除这一周") },
            text = {
                Text(
                    if (week > 0) "移除第 $week 周的归档记录？系统相册里的原图不会被删除。"
                    else "移除「未识别周次」的归档记录？系统相册里的原图不会被删除。",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteWeek(term, week)
                        deleteWeekTarget = null
                    },
                ) {
                    Text("移除", color = PaperTerracotta)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteWeekTarget = null }) { Text("取消") }
            },
        )
    }

    if (showRemoveConfirm) {
        AlertDialog(
            onDismissRequest = { showRemoveConfirm = false },
            title = { Text("从归档移除") },
            text = { Text("移除 ${selectedUris.size} 张照片的归档记录？系统相册里的原图不会被删除。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        onRemovePhotos(selectedUris)
                        showRemoveConfirm = false
                        exitSelect()
                    },
                ) {
                    Text("移除", color = PaperTerracotta)
                }
            },
            dismissButton = {
                TextButton(onClick = { showRemoveConfirm = false }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun AddCourseDialog(
    onDismiss: () -> Unit,
    onConfirm: (String, String) -> Unit,
) {
    var term by remember { mutableStateOf("") }
    var course by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加课程") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = term,
                    onValueChange = { term = it },
                    label = { Text("学期") },
                    placeholder = { Text("例如 2026-2027-1") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = course,
                    onValueChange = { course = it },
                    label = { Text("课程名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(term, course) },
                enabled = course.isNotBlank(),
            ) {
                Text("添加")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun AddSubEntryDialog(
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加子条目") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("子条目名称") },
                placeholder = { Text("例如 实验报告") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(name) },
                enabled = name.isNotBlank(),
            ) {
                Text("添加")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun LibrarySummary(total: Int, albumCount: Int, added: Int) {
    Box(modifier = Modifier.fillMaxWidth()) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .shadow(
                    elevation = 8.dp,
                    shape = MaterialTheme.shapes.medium,
                    ambientColor = PaperInk.copy(alpha = .08f),
                    spotColor = PaperInk.copy(alpha = .18f),
                ),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surface,
            border = LocalSkin.current.cardBorder,
        ) {
            Row(modifier = Modifier.padding(vertical = 16.dp)) {
                listOf(
                    formatCount(total) to "已归档照片",
                    albumCount.toString() to "课程相册",
                    formatCount(added) to "本次新增",
                ).forEachIndexed { index, (value, label) ->
                    if (index > 0) VerticalDashedDivider(height = 38.dp)
                    Column(modifier = Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(value, style = MaterialTheme.typography.titleLarge, color = if (index == 0) PaperTerracotta else MaterialTheme.colorScheme.onSurface)
                        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
                    }
                }
            }
        }
        PaperTape(Modifier.align(Alignment.TopCenter))
        Text(
            "本周",
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
            color = PaperTerracotta,
            modifier = Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = 14.dp).rotate(5f),
        )
    }
}

@Composable
private fun LibraryModeTabs(
    selected: LibraryMode,
    onSelect: (LibraryMode) -> Unit,
    onAddCourse: () -> Unit,
) {
    val skin = LocalSkin.current
    val shell = RoundedCornerShape(LocalSkin.current.corner(14.dp))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant, shell)
            .then(if (skin.hardShadow != null) Modifier.border(skin.hairline, shell) else Modifier)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        LibraryMode.entries.forEach { mode ->
            val active = mode == selected
            Surface(
                modifier = Modifier.weight(1f).height(40.dp),
                shape = RoundedCornerShape(LocalSkin.current.corner(11.dp)),
                color = if (active) MaterialTheme.colorScheme.primary else Color.Transparent,
                onClick = { onSelect(mode) },
            ) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        mode.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (mode == LibraryMode.Course) {
                        IconButton(
                            onClick = onAddCourse,
                            modifier = Modifier.align(Alignment.CenterEnd).padding(end = 2.dp).size(30.dp),
                        ) {
                            Icon(
                                ClassrollIcons.Plus,
                                contentDescription = "添加课程",
                                modifier = Modifier.size(18.dp),
                                tint = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 左滑露出删除区并停住；内容收到当前左移量（px，负数）和收起动作。 */
@Composable
private fun SwipeRevealDelete(
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (reveal: Float, closeReveal: () -> Unit) -> Unit,
) {
    val revealPx = with(LocalDensity.current) { 96.dp.toPx() }
    val haptics = LocalHapticFeedback.current
    var reveal by remember { mutableFloatStateOf(0f) }
    /** 已经滑过一半、松手会停在删除区；跨过这条线的瞬间震一下。 */
    var armed by remember { mutableStateOf(false) }
    Box(
        modifier = modifier.pointerInput(Unit) {
            detectHorizontalDragGestures(
                onDragEnd = {
                    reveal = if (reveal < -revealPx / 2f) -revealPx else 0f
                    armed = false
                },
                onDragCancel = {
                    reveal = if (reveal < -revealPx / 2f) -revealPx else 0f
                    armed = false
                },
                onHorizontalDrag = { change, dragAmount ->
                    change.consume()
                    reveal = (reveal + dragAmount).coerceIn(-revealPx, 0f)
                    val nowArmed = reveal < -revealPx / 2f
                    if (nowArmed && !armed) haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    armed = nowArmed
                },
            )
        },
    ) {
        if (reveal < 0f) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(PaperTerracotta)
                    .clickable(onClick = onDelete),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Text(
                    "删除",
                    color = Color.White,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 28.dp),
                )
            }
        }
        content(reveal) { reveal = 0f }
    }
}

@Composable
private fun GroupCard(
    title: String,
    subtitle: String,
    badge: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    onAddSub: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = LocalSkin.current.cardBorder,
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
                }
                if (onAddSub != null) {
                    IconButton(onClick = onAddSub, modifier = Modifier.size(30.dp)) {
                        Icon(
                            ClassrollIcons.Plus,
                            contentDescription = "添加子条目",
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Text(badge, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(4.dp))
                Icon(
                    if (expanded) ClassrollIcons.ChevronDown else ClassrollIcons.ChevronRight,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (expanded) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp), content = content)
            }
        }
    }
}

@Composable
private fun AddPhotoButton(onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.size(30.dp)) {
        Icon(
            ClassrollIcons.AddPhoto,
            contentDescription = "添加照片",
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SessionBlock(
    title: String,
    subtitle: String,
    photos: List<ArchiveItem>,
    photoOrder: List<String>,
    selectMode: Boolean,
    selectedUris: Set<String>,
    onOpen: (List<ArchiveItem>, Int) -> Unit,
    onToggleSelect: (ArchiveItem) -> Unit,
    onEnterSelect: (ArchiveItem) -> Unit,
    onAdd: () -> Unit,
    onReorder: (List<String>) -> Unit,
    onPhotoPressChange: (Boolean) -> Unit,
    timestamp: String = "",
    selected: Boolean = false,
    onLongPressTitle: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    onCancelSelect: (() -> Unit)? = null,
) {
    val missing = photos.count { !it.available }
    val skin = LocalSkin.current
    val haptics = LocalHapticFeedback.current
    val rowState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val checkShape = if (skin.hardShadow != null) RoundedCornerShape(0.dp) else CircleShape
    val baseUris = remember(photos, photoOrder) { applyOrder(photos.map { it.uri }, photoOrder) }
    var orderOverride by remember { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(baseUris) { orderOverride = null }
    val knownUris = remember(baseUris) { baseUris.toSet() }
    val orderedUris = orderOverride?.filter { it in knownUris } ?: baseUris
    val latestUris = rememberUpdatedState(orderedUris)
    val currentOnReorder = rememberUpdatedState(onReorder)
    val currentOnEnterSelect = rememberUpdatedState(onEnterSelect)
    val currentOnToggleSelect = rememberUpdatedState(onToggleSelect)
    val currentSelectMode = rememberUpdatedState(selectMode)
    val currentOnPhotoPress = rememberUpdatedState(onPhotoPressChange)
    val currentOnLongPressTitle = rememberUpdatedState(onLongPressTitle)
    var draggingUri by remember { mutableStateOf<String?>(null) }
    var armedUri by remember { mutableStateOf<String?>(null) }
    /** 拖拽中的照片想停在行里的左边位置；瓦片自己换算成偏移，换位或滚动时不会跳。 */
    var photoDragLeft by remember { mutableFloatStateOf(0f) }
    val orderedPhotos = remember(orderedUris, photos) {
        val byUri = photos.associateBy { it.uri }
        orderedUris.mapNotNull { byUri[it] }
    }
    val selectLift by animateFloatAsState(
        targetValue = if (selected) 1f else 0f,
        animationSpec = tween(160),
        label = "blockSelectLift",
    )
    val blockShape = RoundedCornerShape(skin.corner(8.dp))

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .background(skin.accent.copy(alpha = 0.08f * selectLift), blockShape)
            .border((selectLift * 2).dp, skin.accent.copy(alpha = selectLift), blockShape),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .weight(1f)
                    .then(
                        // 选中后不再监听长按：否则在「取消/删除」上长按，抬手时会被当成点击。
                        if (onLongPressTitle != null && !selected) {
                            Modifier.pointerInput(title, selected) {
                                detectLongPressDrag(
                                    enabled = { false },
                                    onLongPress = { currentOnLongPressTitle.value?.invoke() },
                                    onDragStart = {},
                                    onDrag = {},
                                    onDragEnd = {},
                                    onDragCancel = {},
                                    onPressedChange = { currentOnPhotoPress.value(it) },
                                )
                            }
                        } else {
                            Modifier
                        },
                    ),
            ) {
                BasicText(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f, fill = false),
                    maxLines = 1,
                    softWrap = false,
                    autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(
                        minFontSize = 11.sp,
                        maxFontSize = 16.sp,
                    ),
                )
                if (timestamp.isNotBlank()) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        timestamp,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                if (selected && onDelete != null && onCancelSelect != null) {
                    Text(
                        "取消",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.clickable(onClick = onCancelSelect).padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                    Text(
                        "删除",
                        style = MaterialTheme.typography.labelMedium,
                        color = PaperTerracotta,
                        modifier = Modifier.clickable(onClick = onDelete).padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }
            AddPhotoButton(onClick = onAdd)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Text("${photos.size} 张", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (missing > 0) {
            Text(
                "$missing 张原图已失效",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Spacer(Modifier.height(8.dp))
        LazyRow(
            state = rowState,
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            itemsIndexed(orderedPhotos, key = { _, photo -> photo.uri }) { index, photo ->
                val dragging = draggingUri == photo.uri
                val lifted = dragging || armedUri == photo.uri
                val slotOffset = if (dragging) {
                    rowState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == photo.uri }?.offset ?: 0
                } else {
                    0
                }
                val offsetX by animateFloatAsState(
                    targetValue = if (dragging) photoDragLeft - slotOffset else 0f,
                    animationSpec = if (dragging) snap() else tween(220),
                    label = "photoDragOffset",
                )
                val lift by animateFloatAsState(
                    targetValue = if (lifted) 1f else 0f,
                    animationSpec = tween(160),
                    label = "photoLift",
                )
                val tileShape = RoundedCornerShape(skin.corner(8.dp))
                // 长按确认后抬手仍会被 clickable 当成一次点击，这里记下来把那次点击吞掉。
                var suppressClick by remember { mutableStateOf(false) }
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .then(if (lifted) Modifier.zIndex(1f) else Modifier.animateItem())
                        .pointerInput(photo.uri) {
                            var grabX = 0f
                            var autoScrolling = false
                            detectLongPressDrag(
                                enabled = { true },
                                onLongPress = {
                                    if (currentSelectMode.value) {
                                        currentOnToggleSelect.value(photo)
                                    } else {
                                        currentOnEnterSelect.value(photo)
                                    }
                                },
                                onLongPressReady = {
                                    suppressClick = true
                                    armedUri = photo.uri
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                },
                                onDragStart = { offset ->
                                    grabX = offset.x
                                    draggingUri = photo.uri
                                    photoDragLeft = rowState.layoutInfo.visibleItemsInfo
                                        .firstOrNull { it.key == photo.uri }?.offset?.toFloat() ?: 0f
                                },
                                onPressedChange = {
                                    if (it) suppressClick = false
                                    currentOnPhotoPress.value(it)
                                    if (!it) armedUri = null
                                },
                                onDrag = { change ->
                                    val info = rowState.layoutInfo
                                    val current = info.visibleItemsInfo.firstOrNull { it.key == photo.uri }
                                    if (current != null) {
                                        val fingerX = current.offset + change.position.x
                                        photoDragLeft = fingerX - grabX
                                        // 用被拖瓦片的中心判断换位：换位后它落在自己的新位置里，不会来回抖。
                                        val center = photoDragLeft + current.size / 2f
                                        val target = info.visibleItemsInfo.firstOrNull { item ->
                                            item.key != photo.uri &&
                                                center >= item.offset && center <= item.offset + item.size
                                        }
                                        val targetKey = target?.key as? String
                                        if (targetKey != null) {
                                            val from = latestUris.value.indexOf(photo.uri)
                                            val to = latestUris.value.indexOf(targetKey)
                                            if (from >= 0 && to >= 0 && from != to) {
                                                orderOverride = latestUris.value.toMutableList()
                                                    .apply { add(to, removeAt(from)) }
                                            }
                                        }
                                        val edge = 64.dp.toPx()
                                        if (!autoScrolling) {
                                            val delta = when {
                                                fingerX < edge -> -20f
                                                fingerX > info.viewportEndOffset - edge -> 20f
                                                else -> 0f
                                            }
                                            if (delta != 0f) {
                                                autoScrolling = true
                                                scope.launch {
                                                    rowState.scrollBy(delta)
                                                    autoScrolling = false
                                                }
                                            }
                                        }
                                    }
                                },
                                onDragEnd = {
                                    draggingUri = null
                                    orderOverride?.let { currentOnReorder.value(it) }
                                },
                                onDragCancel = { draggingUri = null },
                            )
                        }
                        .clickable {
                            if (suppressClick) {
                                suppressClick = false
                            } else if (selectMode) {
                                onToggleSelect(photo)
                            } else {
                                onOpen(orderedPhotos, index)
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                translationX = offsetX
                                val scale = 1f + 0.14f * lift
                                scaleX = scale
                                scaleY = scale
                            }
                            .shadow(elevation = (lift * 12).dp, shape = tileShape)
                            .clip(tileShape)
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .border((lift * 2).dp, skin.accent.copy(alpha = lift), tileShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (photo.available) {
                            AsyncImage(
                                model = photo.uri,
                                contentDescription = photo.fileName,
                                modifier = Modifier.fillMaxSize(),
                                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                            )
                        } else {
                            Icon(
                                ClassrollIcons.Alert,
                                contentDescription = "原图已失效",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        if (selectMode) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(3.dp)
                                    .size(18.dp)
                                    .clip(checkShape)
                                    .background(if (photo.uri in selectedUris) skin.accent else Color.Black.copy(alpha = .45f))
                                    .border(1.dp, Color.White, checkShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (photo.uri in selectedUris) {
                                    Icon(ClassrollIcons.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(12.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 长按后的两种结果：手指不动就抬手触发 [onLongPress]，拖动超过阈值则开始拖拽。
 * 拖拽期间吃掉事件，父级列表不会跟着滚动。
 * [onLongPressReady] 在长按确认、可以开始拖拽的那一刻触发，用来提前给出震动和抬起反馈。
 * [onLongPress] 为 null 表示长按本身不做任何事，禁用时直接放弃，不干扰子组件。
 */
private suspend fun PointerInputScope.detectLongPressDrag(
    enabled: () -> Boolean,
    onLongPress: (() -> Unit)?,
    onLongPressReady: () -> Unit = {},
    onDragStart: (Offset) -> Unit,
    onDrag: (PointerInputChange) -> Unit,
    onDragEnd: () -> Unit,
    onDragCancel: () -> Unit,
    onPressedChange: (Boolean) -> Unit = {},
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        onPressedChange(true)
        try {
            val slop = viewConfiguration.touchSlop
            var longPressed = false
            try {
                withTimeout(viewConfiguration.longPressTimeoutMillis) {
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed || change.isConsumed) break
                        if ((change.position - down.position).getDistance() > slop) break
                    }
                }
            } catch (_: PointerEventTimeoutCancellationException) {
                longPressed = true
            }
            if (!longPressed) return@awaitEachGesture
            if (!enabled()) {
                val action = onLongPress ?: return@awaitEachGesture
                action()
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (!change.pressed) {
                        change.consume()
                        break
                    }
                    change.consume()
                }
                return@awaitEachGesture
            }
            onLongPressReady()
            var dragging = false
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == down.id }
                if (change == null) {
                    if (dragging) onDragCancel()
                    break
                }
                if (!change.pressed) {
                    change.consume()
                    if (dragging) onDragEnd() else onLongPress?.invoke()
                    break
                }
                if (change.isConsumed) {
                    if (dragging) onDragCancel()
                    break
                }
                if (!dragging) {
                    if ((change.position - down.position).getDistance() > slop) {
                        dragging = true
                        onDragStart(change.position)
                    }
                } else {
                    onDrag(change)
                }
                change.consume()
            }
        } finally {
            onPressedChange(false)
        }
    }
}

private fun buildCourseEntries(items: List<ArchiveItem>, layout: LibraryLayout): List<CourseEntry> {
    val grouped = items.groupBy { LibraryLayout.courseKey(it.term, it.course) }
    val meta = LinkedHashMap<String, Pair<String, String>>()
    items.forEach { meta[LibraryLayout.courseKey(it.term, it.course)] = it.term to it.course }
    layout.customCourses.forEach { custom ->
        meta.putIfAbsent(LibraryLayout.courseKey(custom.term, custom.course), custom.term to custom.course)
    }
    val defaults = meta.map { (key, value) -> CourseEntry(value.first, value.second, grouped[key].orEmpty()) }
        .sortedWith(compareByDescending<CourseEntry> { it.term }.thenBy { it.course })
    val byKey = defaults.associateBy { LibraryLayout.courseKey(it.term, it.course) }
    val remaining = defaults.toMutableList()
    val ordered = mutableListOf<CourseEntry>()
    layout.courseOrder.forEach { key ->
        val entry = byKey[key] ?: return@forEach
        if (remaining.remove(entry)) ordered += entry
    }
    return ordered + remaining
}

/** 先按已保存的顺序排，没记录在顺序表里的按原顺序补在后面。 */
private fun applyOrder(defaultUris: List<String>, order: List<String>): List<String> {
    val remaining = defaultUris.toMutableList()
    val ordered = mutableListOf<String>()
    order.forEach { uri -> if (remaining.remove(uri)) ordered += uri }
    return ordered + remaining
}

private fun weekdayLabel(value: Int): String = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")[value - 1]

private fun dateLabel(date: LocalDate?): String = date?.let {
    "${it.monthValue}月${it.dayOfMonth}日 ${weekdayLabel(it.dayOfWeek.value)}"
}.orEmpty()

private fun rangeLabel(dates: List<LocalDate>): String {
    if (dates.isEmpty()) return ""
    val min = dates.min()
    val max = dates.max()
    return if (min == max) {
        "${min.monthValue}月${min.dayOfMonth}日"
    } else {
        "${min.monthValue}月${min.dayOfMonth}日–${max.monthValue}月${max.dayOfMonth}日"
    }
}
