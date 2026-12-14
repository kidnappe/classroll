package com.classroll.photo.scan

import android.app.Application
import android.content.ContentUris
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.classroll.photo.data.ArchiveAddTarget
import com.classroll.photo.data.ArchiveEntry
import com.classroll.photo.data.BuiltinTimetables
import com.classroll.photo.data.ArchiveIndexEntry
import com.classroll.photo.data.ArchiveIndexStore
import com.classroll.photo.data.ArchiveItem
import com.classroll.photo.data.ArchiveLayoutStore
import com.classroll.photo.data.ArchiveResult
import com.classroll.photo.data.CameraExifReader
import com.classroll.photo.data.CourseScheduleJson
import com.classroll.photo.data.CourseScheduleStore
import com.classroll.photo.data.CustomCourse
import com.classroll.photo.data.CustomSession
import com.classroll.photo.data.ImageRow
import com.classroll.photo.data.LibraryLayout
import com.classroll.photo.data.MediaArchiveStore
import com.classroll.photo.data.ScanHistoryStore
import com.classroll.photo.data.MediaStorePhotoRepository
import com.classroll.photo.data.ScanSettingsStore
import com.classroll.photo.data.XlsScheduleParser
import com.classroll.photo.model.AnalysisStatus
import com.classroll.photo.model.CourseSchedule
import com.classroll.photo.model.CourseTimeMatch
import com.classroll.photo.model.PhotoGroup
import com.classroll.photo.model.PhotoItem
import com.classroll.photo.model.ScanProgress
import com.classroll.photo.model.ScanStage
import com.classroll.photo.model.TimeMatchKind
import com.classroll.photo.model.Verdict
import com.classroll.photo.recognition.GroupHashAnalyzer
import com.classroll.photo.recognition.PhotoRecognizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private data class ResolvedImage(
    val id: Long,
    val uri: String,
    val displayName: String,
    val relativePath: String,
    val size: Long = 0L,
)

class ScanViewModel(application: Application) : AndroidViewModel(application) {
    private val scheduleStore = CourseScheduleStore(application)
    private val settingsStore = ScanSettingsStore(application)
    private val mediaRepository = MediaStorePhotoRepository(application)
    private val exifReader = CameraExifReader(application)
    private val archiveStore = MediaArchiveStore(application)
    private val archiveIndexStore = ArchiveIndexStore(application)
    private val layoutStore = ArchiveLayoutStore(application)
    private val historyStore = ScanHistoryStore(application)
    private val mutableState = MutableStateFlow(ScanUiState())
    val state = mutableState.asStateFlow()
    private var scanJob: Job? = null
    private val timeFormat = DateTimeFormatter.ofPattern("MM-dd HH:mm")

    init {
        viewModelScope.launch {
            val loaded = scheduleStore.load()
            val migrated = BuiltinTimetables.migrateLegacyDefault(loaded)
            if (migrated != null) scheduleStore.save(migrated)
            val schedule = migrated ?: loaded
            val includeShared = settingsStore.loadIncludeSharedImages()
            mutableState.update { it.copy(schedule = schedule, includeSharedImages = includeShared) }
        }
        refreshLibrary()
    }

    fun startPicker(uris: List<Uri>) {
        if (uris.isEmpty()) return
        startJob { startedAt ->
            mutableState.update {
                it.copy(
                    source = ScanSource.Picker,
                    groups = mapOf(PICKER_GROUP_ID to pickerGroup()),
                    photos = emptyList(),
                    selectedIds = emptySet(),
                    filter = Verdict.Likely,
                    progress = ScanProgress(ScanStage.Querying, uris.size, 0, "读取所选照片", 0L),
                    notice = null,
                    confirmed = false,
                    archiving = false,
                    archiveDone = 0,
                    archiveTotal = 0,
                    archive = null,
                )
            }
            val selected = mediaRepository.selectedPhotoUris(uris)
            if (selected.isEmpty()) error("没有读取到可用照片，请重新选择")
            val photos = selected.mapIndexed { index, media ->
                PhotoItem(
                    id = "picker-${media.id}-$index",
                    imageUri = media.uri,
                    displayName = media.displayName,
                    mediaStoreId = media.id.takeIf { it >= 0 },
                    groupId = PICKER_GROUP_ID,
                    title = media.displayName.substringBeforeLast('.'),
                    timeLabel = timeFormat.format(media.takenAt ?: media.addedAt),
                    takenAt = media.takenAt ?: media.addedAt,
                    timeSource = media.timeSource,
                )
            }
            recognize(photos, mapOf(PICKER_GROUP_ID to pickerGroup()), startedAt)
        }
    }

    fun startFullScan(includeArchived: Boolean = false, sessionIds: Set<String>? = null) {
        val schedule = mutableState.value.schedule
        if (schedule == null) {
            mutableState.update { it.copy(notice = "请先在设置里导入课程表 JSON") }
            return
        }
        val context = getApplication<Application>()
        if (!MediaPermission.hasFullAccess(context)) {
            mutableState.update { it.copy(notice = "需要“全部照片”权限才能扫描完整相册；也可以手动选择照片识别") }
            return
        }
        startJob { startedAt ->
            mutableState.update {
                it.copy(
                    source = ScanSource.FullAlbum,
                    photos = emptyList(),
                    groups = emptyMap(),
                    selectedIds = emptySet(),
                    filter = Verdict.Likely,
                    progress = ScanProgress(ScanStage.Querying, 0, 0, "读取相册索引", 0L),
                    notice = null,
                    confirmed = false,
                    archiving = false,
                    archiveDone = 0,
                    archiveTotal = 0,
                    archive = null,
                )
            }
            val now = LocalDateTime.now()
            val includeShared = mutableState.value.includeSharedImages
            val archivedEntries = if (includeArchived) emptyList() else archiveIndexStore.load()
            val archivedIds = archivedEntries.mapTo(mutableSetOf()) { it.sourceId }
            val archivedSessionKeys = archivedEntries
                .filter { it.week > 0 && it.date.isNotBlank() }
                .mapTo(mutableSetOf()) { "${it.course}|${it.week}|${it.date}" }
            val ignoredHistory = if (includeArchived) emptySet() else historyStore.ignoredIds()
            val mediaPhotos = mediaRepository.query(schedule, now)
            val allSessions = schedule.sessions(schedule.semesterStart, now.toLocalDate())
            val sessions = if (sessionIds == null) allSessions else allSessions.filter { it.id in sessionIds }
            if (sessions.isEmpty()) {
                mutableState.update { it.copy(notice = "这节课还没有可扫描的时间窗") }
                return@startJob
            }
            val groups = PhotoTimeMatcher.buildGroups(sessions)
            var timeMatched = 0
            var archivedExcluded = 0
            var sessionExcluded = 0
            var historyExcluded = 0
            val photos = withContext(Dispatchers.IO) {
                mediaPhotos.mapNotNull { media ->
                    if (media.id in archivedIds) {
                        archivedExcluded++
                        return@mapNotNull null
                    }
                    if (media.id in ignoredHistory) {
                        historyExcluded++
                        return@mapNotNull null
                    }
                    val time = media.takenAt ?: media.addedAt
                    val match = PhotoTimeMatcher.matchPhoto(time, sessions) ?: return@mapNotNull null
                    val sessionKey = "${match.session.courseName}|${match.session.week}|${match.session.start.toLocalDate()}"
                    if (sessionKey in archivedSessionKeys) {
                        sessionExcluded++
                        return@mapNotNull null
                    }
                    timeMatched++
                    val hasCameraExif = PhotoOrigin.needsExif(media.relativePath, media.displayName, includeShared) &&
                        exifReader.hasCameraExif(media.uri)
                    if (!PhotoOrigin.shouldScan(media.relativePath, media.displayName, hasCameraExif, includeShared)) {
                        return@mapNotNull null
                    }
                    val boundary = match.kind != TimeMatchKind.Core
                    val groupId = if (boundary) "${match.session.id}:boundary" else match.session.id
                    PhotoItem(
                        id = "media-${media.id}",
                        imageUri = media.uri,
                        displayName = media.displayName,
                        mediaStoreId = media.id,
                        groupId = groupId,
                        title = media.displayName.substringBeforeLast('.'),
                        timeLabel = timeFormat.format(time) + if (media.timeSource == com.classroll.photo.model.PhotoTimeSource.Added) "（加入时间）" else "",
                        takenAt = time,
                        timeSource = media.timeSource,
                        verdict = if (boundary) Verdict.Boundary else Verdict.Doubtful,
                        relativePath = media.relativePath,
                    )
                }
            }
            val excluded = timeMatched - photos.size
            mutableState.update {
                it.copy(
                    groups = groups,
                    photos = photos,
                    progress = ScanProgress(
                        ScanStage.Matching,
                        photos.size,
                        photos.size,
                        "课程时间匹配完成：${photos.size} 张相机照片" +
                            (if (excluded > 0) "（排除 $excluded 张截图/非相机图片）" else "") +
                            (if (archivedExcluded > 0) " · 跳过 $archivedExcluded 张已归档原图" else "") +
                            (if (sessionExcluded > 0) " · 跳过 $sessionExcluded 张已扫课程照片" else "") +
                            (if (historyExcluded > 0) " · 跳过 $historyExcluded 张多次未选中照片" else ""),
                        android.os.SystemClock.elapsedRealtime() - startedAt,
                    ),
                )
            }
            recognize(photos, groups, startedAt)
        }
    }

    private fun startJob(block: suspend (Long) -> Unit) {
        scanJob?.cancel()
        val startedAt = android.os.SystemClock.elapsedRealtime()
        scanJob = viewModelScope.launch {
            try {
                block(startedAt)
            } catch (error: CancellationException) {
                mutableState.update { it.copy(progress = it.progress.copy(stage = ScanStage.Cancelled, message = "已取消扫描")) }
                throw error
            } catch (error: Exception) {
                mutableState.update {
                    it.copy(
                        progress = it.progress.copy(stage = ScanStage.Error, message = error.message ?: "扫描失败"),
                        notice = error.message ?: "扫描失败",
                    )
                }
            }
        }
    }

    private suspend fun recognize(initial: List<PhotoItem>, groups: Map<String, PhotoGroup>, elapsed: Long) {
        if (initial.isEmpty()) {
            mutableState.update {
                it.copy(
                    selectedIds = emptySet(),
                    progress = ScanProgress(ScanStage.Done, 0, 0, "没有找到落在课程时间内的照片", elapsed),
                )
            }
            return
        }
        PhotoRecognizer(getApplication()).use { recognizer ->
            val coarse = mutableListOf<PhotoItem>()
            initial.forEachIndexed { index, photo ->
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val boundary = groups[photo.groupId]?.boundary == true
                val analyzed = recognizer.analyzeCoarse(photo, boundary)
                coarse += analyzed
                mutableState.update {
                    it.copy(
                        photos = coarse.toList(),
                        progress = ScanProgress(
                            ScanStage.Coarse,
                            initial.size,
                            index + 1,
                            "粗筛 ${index + 1}/${initial.size}",
                            android.os.SystemClock.elapsedRealtime() - elapsed,
                        ),
                    )
                }
            }
            val enriched = GroupHashAnalyzer.enrich(coarse).sortedBy { it.takenAt }
            mutableState.update { it.copy(photos = enriched) }
            val ocrCandidates = enriched.filter { it.status == AnalysisStatus.CoarseDone }.sortedByDescending { it.coarse.screenScore }
            val afterOcr = enriched.associateBy { it.id }.toMutableMap()
            ocrCandidates.forEachIndexed { index, photo ->
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val boundary = groups[photo.groupId]?.boundary == true
                val analyzed = recognizer.analyzeOcr(photo, boundary)
                afterOcr[photo.id] = analyzed
                val current = afterOcr.values.sortedBy { it.takenAt }
                mutableState.update {
                    it.copy(
                        photos = current,
                        progress = ScanProgress(
                            ScanStage.Ocr,
                            ocrCandidates.size,
                            index + 1,
                            "中文文字识别 ${index + 1}/${ocrCandidates.size}",
                            android.os.SystemClock.elapsedRealtime() - elapsed,
                        ),
                    )
                }
            }
            val finalPhotos = afterOcr.values.sortedBy { it.takenAt }
            val ocrDone = finalPhotos.count { it.status == AnalysisStatus.OcrDone }
            val skipped = finalPhotos.count { it.status == AnalysisStatus.OcrSkipped }
            val failed = finalPhotos.count { it.status == AnalysisStatus.Failed }
            mutableState.update {
                it.copy(
                    photos = finalPhotos,
                    selectedIds = finalPhotos.filter { photo -> photo.verdict == Verdict.Likely }.map { it.id }.toSet(),
                    progress = ScanProgress(
                        ScanStage.Done,
                        finalPhotos.size,
                        finalPhotos.size,
                        "识别完成：${finalPhotos.size} 张 · 文字识别 $ocrDone · 跳过 $skipped · 失败 $failed",
                        android.os.SystemClock.elapsedRealtime() - elapsed,
                    ),
                )
            }
        }
    }

    fun confirmSelection() {
        val snapshot = mutableState.value
        mutableState.update { it.copy(confirmed = true) }
        if (snapshot.source != ScanSource.FullAlbum) return
        val photoIds = snapshot.photos.mapNotNull { it.mediaStoreId }.toSet()
        val selectedMediaIds = snapshot.photos
            .filter { it.id in snapshot.selectedIds }
            .mapNotNull { it.mediaStoreId }
            .toSet()
        viewModelScope.launch { historyStore.recordRound(photoIds, selectedMediaIds) }
    }

    fun cancelScan() {
        scanJob?.cancel()
    }

    fun clearScan() {
        scanJob?.cancel()
        mutableState.update {
            it.copy(
                photos = emptyList(),
                groups = emptyMap(),
                selectedIds = emptySet(),
                source = null,
                progress = ScanProgress(),
                notice = null,
                confirmed = false,
            )
        }
    }

    fun setFilter(filter: Verdict) {
        mutableState.update { it.copy(filter = filter) }
    }

    fun togglePhoto(id: String) {
        mutableState.update {
            it.copy(selectedIds = if (id in it.selectedIds) it.selectedIds - id else it.selectedIds + id)
        }
    }

    fun selectCurrentFilter() {
        val ids = mutableState.value.let { state -> state.photos.filter { it.verdict == state.filter }.map { it.id }.toSet() }
        mutableState.update { state ->
            state.copy(selectedIds = state.selectedIds + ids, notice = "已全选本档照片")
        }
    }

    fun invertCurrentFilter() {
        val ids = mutableState.value.let { state -> state.photos.filter { it.verdict == state.filter }.map { it.id }.toSet() }
        mutableState.update { state ->
            state.copy(
                selectedIds = state.selectedIds.union(ids) - state.selectedIds.intersect(ids),
                notice = "已反选本档照片",
            )
        }
    }

    fun skipGroup(groupId: String) {
        val ids = mutableState.value.let { state ->
            state.photos.filter { it.groupId == groupId && it.verdict == state.filter }.map { it.id }.toSet()
        }
        mutableState.update { state ->
            state.copy(selectedIds = state.selectedIds - ids, notice = "已排除本组当前档照片")
        }
    }

    fun retryPhoto(id: String) {
        val photo = mutableState.value.photos.firstOrNull { it.id == id } ?: return
        val boundary = mutableState.value.groups[photo.groupId]?.boundary == true
        viewModelScope.launch {
            PhotoRecognizer(getApplication()).use { recognizer ->
                val retried = if (photo.status == AnalysisStatus.CoarseDone || photo.status == AnalysisStatus.OcrSkipped) {
                    recognizer.analyzeOcr(photo, boundary, force = photo.status == AnalysisStatus.OcrSkipped)
                } else {
                    recognizer.analyzeCoarse(photo, boundary)
                }
                mutableState.update { state ->
                    state.copy(
                        photos = state.photos.map { if (it.id == id) retried else it },
                        notice = if (retried.error == null) "已重新识别这张照片" else retried.error,
                    )
                }
            }
        }
    }

    fun importSchedule(uri: Uri) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val context = getApplication<Application>()
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalArgumentException("无法读取所选文件")
                    if (bytes.size > 6_000_000) throw IllegalArgumentException("文件超过 6 MB，请检查文件内容")
                    parseScheduleFile(bytes, mutableState.value.schedule)
                }
            }
            result.fold(
                onSuccess = { schedule ->
                    mutableState.update {
                        it.copy(
                            pendingSchedule = schedule,
                            notice = "已读取 ${schedule.courses.size} 条课程，预览确认后保存",
                        )
                    }
                },
                onFailure = { error -> mutableState.update { it.copy(notice = error.message ?: "课程表导入失败") } },
            )
        }
    }

    /** 从设置进入当前课表的预览编辑页；返回放弃，保存才写回。 */
    fun beginScheduleEditing() {
        val schedule = mutableState.value.schedule ?: return
        mutableState.update { it.copy(pendingSchedule = schedule, notice = null) }
    }

    private fun parseScheduleFile(bytes: ByteArray, base: CourseSchedule?): CourseSchedule {
        val isOle = bytes.size >= 4 &&
            bytes[0] == 0xD0.toByte() && bytes[1] == 0xCF.toByte() &&
            bytes[2] == 0x11.toByte() && bytes[3] == 0xE0.toByte()
        val isZip = bytes.size >= 2 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
        return when {
            isOle -> XlsScheduleParser.parse(bytes, base)
            isZip -> throw IllegalArgumentException("暂不支持 .xlsx，请在电脑上另存为 .xls 或 JSON")
            else -> CourseScheduleJson.parseSchedule(bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF"))
        }
    }

    /** 预览页点保存后才真正替换当前课表。 */
    fun savePendingSchedule(schedule: CourseSchedule) {
        viewModelScope.launch {
            scheduleStore.save(schedule)
            mutableState.update {
                it.copy(
                    schedule = schedule,
                    pendingSchedule = null,
                    notice = "课表已保存：${schedule.uniqueCourseCount} 门课程",
                )
            }
        }
    }

    fun discardPendingSchedule() {
        mutableState.update { it.copy(pendingSchedule = null, notice = "已放弃这次导入，原课表不变") }
    }

    fun clearSchedule() {
        viewModelScope.launch {
            scheduleStore.clear()
            mutableState.update {
                it.copy(schedule = null, pendingSchedule = null, notice = "课表配置已删除")
            }
        }
    }

    /** 保存手工编辑过的作息，立即写回 DataStore。 */
    fun updateSchedule(schedule: CourseSchedule) {
        viewModelScope.launch {
            scheduleStore.save(schedule)
            mutableState.update { it.copy(schedule = schedule, notice = "作息已保存") }
        }
    }

    /** 把勾选的照片写入归档索引；不复制、不移动原图。 */
    fun archiveSelection() {
        val snapshot = mutableState.value
        val schedule = snapshot.schedule ?: run {
            mutableState.update { it.copy(notice = "还没有导入课程表，无法归档") }
            return
        }
        if (snapshot.archiving) return
        if (snapshot.source != ScanSource.FullAlbum) {
            mutableState.update { it.copy(notice = "手动选择的照片不归档；请用全相册扫描按课程归档") }
            return
        }
        val selected = snapshot.photos.filter { it.id in snapshot.selectedIds }
        if (selected.isEmpty()) {
            mutableState.update { it.copy(notice = "还没有勾选任何照片") }
            return
        }
        val now = LocalDateTime.now()
        val entries = selected.mapNotNull { photo ->
            val group = snapshot.groups[photo.groupId] ?: return@mapNotNull null
            val sourceId = photo.mediaStoreId ?: return@mapNotNull null
            val taken = photo.takenAt ?: group.date
            ArchiveIndexEntry(
                sourceId = sourceId,
                uri = photo.imageUri,
                displayName = photo.displayName,
                term = schedule.archiveTerm,
                course = group.course,
                week = group.week ?: 0,
                date = taken?.toLocalDate()?.toString() ?: "",
                sessionLabel = group.session,
                addedAt = now.toString(),
                relativePath = photo.relativePath.orEmpty(),
            )
        }
        if (entries.isEmpty()) {
            mutableState.update { it.copy(notice = "选中的照片没有可归档的原图") }
            return
        }
        mutableState.update {
            it.copy(archiving = true, archive = null, archiveDone = 0, archiveTotal = entries.size, notice = null)
        }
        viewModelScope.launch {
            val result = runCatching { archiveIndexStore.addAll(entries) }
            result.fold(
                onSuccess = {
                    val value = ArchiveResult(
                        term = schedule.archiveTerm,
                        copied = entries.size,
                        skipped = 0,
                        failed = selected.size - entries.size,
                        albums = entries.groupingBy { it.course }.eachCount(),
                        entries = entries.map { entry ->
                            ArchiveEntry(
                                course = entry.course,
                                fileName = entry.displayName,
                                sourceName = entry.displayName,
                                copied = true,
                                skipped = false,
                                relativePath = "",
                                sourceId = entry.sourceId,
                            )
                        },
                    )
                    mutableState.update {
                        it.copy(
                            archiving = false,
                            archiveDone = entries.size,
                            archive = value,
                            notice = "已归档 ${entries.size} 张，原图未复制",
                        )
                    }
                    refreshLibrary()
                },
                onFailure = { error ->
                    mutableState.update { it.copy(archiving = false, notice = "归档失败：${error.message ?: "未知错误"}") }
                },
            )
        }
    }

    /** 手动选择图片加入指定归档条目；只登记索引，不复制文件。 */
    fun addArchivedPhotos(target: ArchiveAddTarget, uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val resolved = withContext(Dispatchers.IO) { uris.map { resolveMediaImage(it) } }
            val entries = resolved.map { image ->
                ArchiveIndexEntry(
                    sourceId = image.id,
                    uri = image.uri,
                    displayName = image.displayName,
                    term = target.term,
                    course = target.course,
                    week = target.week,
                    date = target.date.ifBlank { takenDate(image) ?: LocalDate.now().toString() },
                    sessionLabel = target.sessionLabel,
                    addedAt = LocalDateTime.now().toString(),
                    relativePath = image.relativePath,
                )
            }
            archiveIndexStore.addAll(entries)
            refreshLibrary()
            val linked = entries.count { it.sourceId < 0 }
            mutableState.update {
                it.copy(
                    notice = when {
                        linked == 0 -> "已添加 ${entries.size} 张到 ${target.course}"
                        MediaPermission.hasFullAccess(getApplication()) ->
                            "已添加 ${entries.size} 张；其中 $linked 张在相册里找不到对应文件，重新扫描后可能显示失效"
                        else ->
                            "已添加 ${entries.size} 张；没有「全部照片」权限，$linked 张只能按临时链接登记，应用更新或重启后会打不开"
                    },
                )
            }
        }
    }

    /**
     * 选择器返回的 URI 不一定是媒体库行（照片选择器、文件管理器、云盘各不一样），
     * 这里先换算成媒体库里真实存在的图片行；换算不到就按原链接登记。
     */
    private fun resolveMediaImage(uri: Uri): ResolvedImage {
        val context = getApplication<Application>()
        val resolver = context.contentResolver
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI

        fun row(id: Long): ResolvedImage? {
            if (id <= 0) return null
            val media = ContentUris.withAppendedId(collection, id)
            return runCatching {
                resolver.query(
                    media,
                    arrayOf(
                        MediaStore.Images.Media._ID,
                        MediaStore.Images.Media.DISPLAY_NAME,
                        MediaStore.Images.Media.RELATIVE_PATH,
                        MediaStore.Images.Media.SIZE,
                    ),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (!cursor.moveToFirst()) return@use null
                    val nameIndex = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
                    val pathIndex = cursor.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH)
                    val sizeIndex = cursor.getColumnIndex(MediaStore.Images.Media.SIZE)
                    val name = if (nameIndex >= 0) cursor.getString(nameIndex) else null
                    val path = if (pathIndex >= 0) cursor.getString(pathIndex) else null
                    val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex) else 0L
                    ResolvedImage(id, media.toString(), name?.ifBlank { null } ?: "IMG_$id", path.orEmpty(), size)
                }
            }.getOrNull()
        }

        if (uri.authority == MediaStore.AUTHORITY) {
            runCatching { ContentUris.parseId(uri) }.getOrNull()?.let { id -> row(id)?.let { return it } }
        }
        if (DocumentsContract.isDocumentUri(context, uri)) {
            val documentId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
            documentId?.substringAfterLast(':')?.toLongOrNull()?.let { id -> row(id)?.let { return it } }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { MediaStore.getMediaUri(context, uri) }.getOrNull()?.let { media ->
                runCatching { ContentUris.parseId(media) }.getOrNull()?.let { id -> row(id)?.let { return it } }
            }
        }
        runCatching {
            resolver.query(uri, arrayOf(MediaStore.Images.Media._ID), null, null, null)?.use { cursor ->
                val idIndex = cursor.getColumnIndex(MediaStore.Images.Media._ID)
                if (idIndex >= 0 && cursor.moveToFirst()) cursor.getLong(idIndex) else null
            }
        }.getOrNull()?.let { id -> row(id)?.let { return it } }

        val picked = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                val name = if (nameIndex >= 0) cursor.getString(nameIndex) else null
                val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex) else null
                name to size
            }
        }.getOrNull()
        val pickedName = picked?.first
        val pickedSize = picked?.second
        if (!pickedName.isNullOrBlank()) {
            val selection = if (pickedSize != null) {
                "${MediaStore.Images.Media.DISPLAY_NAME} = ? AND ${MediaStore.Images.Media.SIZE} = ?"
            } else {
                "${MediaStore.Images.Media.DISPLAY_NAME} = ?"
            }
            val args = if (pickedSize != null) arrayOf(pickedName, pickedSize.toString()) else arrayOf(pickedName)
            runCatching {
                resolver.query(
                    collection,
                    arrayOf(MediaStore.Images.Media._ID),
                    selection,
                    args,
                    "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media._ID} DESC",
                )?.use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }
            }.getOrNull()?.let { id -> row(id)?.let { return it } }
        }
        // 有些系统相册选择器给的是缓存文件链接（形如 <媒体库id>_1_1_<文件大小>.jpg），文件名里就带着媒体库 id 和大小。
        val stem = pickedName?.substringBeforeLast('.')?.split('_').orEmpty()
        if (stem.size >= 2) {
            val cacheId = stem.first().toLongOrNull()
            val cacheSize = stem.last().toLongOrNull()
            val expectedSize = pickedSize?.takeIf { it > 0L } ?: cacheSize?.takeIf { it > 0L }
            if (cacheId != null && cacheId > 0L) {
                row(cacheId)?.takeIf { expectedSize == null || it.size == expectedSize }?.let { return it }
            }
        }
        if (pickedSize != null && pickedSize > 0L) {
            runCatching {
                resolver.query(
                    collection,
                    arrayOf(MediaStore.Images.Media._ID),
                    "${MediaStore.Images.Media.SIZE} = ?",
                    arrayOf(pickedSize.toString()),
                    null,
                )?.use { cursor -> if (cursor.count == 1 && cursor.moveToFirst()) cursor.getLong(0) else null }
            }.getOrNull()?.let { id -> row(id)?.let { return it } }
        }
        // 兜底：换算不到媒体库行时直接登记选择器给的链接，id 用负数占位，刷新时改用“能不能打开”判断是否失效。
        val fallbackName = pickedName?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment ?: "照片"
        return ResolvedImage(-1L - (uri.toString().hashCode().toLong() and 0xFFFFFFFFL), uri.toString(), fallbackName, "")
    }

    /** 手动加进来的照片没有课表时间：先读 EXIF，再读媒体库，都没有就用加入当天。 */
    private fun takenDate(image: ResolvedImage): String? {
        exifReader.takenDate(image.uri)?.let { return it.toString() }
        if (image.id <= 0) return null
        return runCatching {
            getApplication<Application>().contentResolver.query(
                ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, image.id),
                arrayOf(MediaStore.Images.Media.DATE_TAKEN),
                null,
                null,
                null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val index = cursor.getColumnIndex(MediaStore.Images.Media.DATE_TAKEN)
                if (index < 0 || cursor.isNull(index)) return@use null
                val millis = cursor.getLong(index)
                if (millis <= 0) return@use null
                Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDate().toString()
            }
        }.getOrNull()
    }

    /** 只移除归档记录，不删除系统相册里的原图。 */
    fun deleteArchivedItems(uris: Set<String>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            archiveIndexStore.removeByUris(uris)
            layoutStore.update { layout ->
                layout.copy(
                    photoOrder = layout.photoOrder
                        .mapValues { (_, saved) -> saved.filterNot { it in uris } }
                        .filterValues { it.isNotEmpty() },
                )
            }
            refreshLibrary()
            mutableState.update { it.copy(notice = "已从归档移除 ${uris.size} 张，原图未删除") }
        }
    }

    fun refreshLibrary() {
        viewModelScope.launch {
            val context = getApplication<Application>()
            // 没有“全部照片”权限时媒体库只返回被授权的那几张，看不到不等于原图没了，所以不下“失效”的结论。
            val fullAccess = MediaPermission.hasFullAccess(context)
            val entries = runCatching { archiveIndexStore.load() }.getOrDefault(emptyList())
            val rows = if (fullAccess) runCatching { archiveStore.imageRows() }.getOrDefault(emptyList()) else emptyList()
            val byId = rows.associateBy { it.id }
            val byPath = rows.associateBy { it.relativePath to it.displayName }
            val byName = rows.groupBy { it.displayName }
            val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val layout = runCatching { layoutStore.load() }.getOrDefault(LibraryLayout())
            val remappedUris = mutableMapOf<String, String>()
            fun locate(entry: ArchiveIndexEntry): ImageRow? =
                (if (entry.sourceId > 0) byId[entry.sourceId] else null)
                    ?: entry.relativePath.takeIf { it.isNotBlank() }?.let { byPath[it to entry.displayName] }
                    ?: if (entry.sourceId <= 0 && fullAccess) linkRow(entry, byId, byName) else null
            val items = withContext(Dispatchers.IO) {
                entries.map { entry ->
                    val row = locate(entry)
                    val uri = if (row != null && row.id != entry.sourceId) {
                        ContentUris.withAppendedId(collection, row.id).toString().also { remappedUris[entry.uri] = it }
                    } else {
                        entry.uri
                    }
                    ArchiveItem(
                        term = entry.term,
                        course = entry.course,
                        week = entry.week,
                        date = entry.date.takeIf { it.isNotBlank() }?.let { value ->
                            runCatching { LocalDate.parse(value) }.getOrNull()
                        },
                        uri = uri,
                        fileName = row?.displayName?.takeIf { entry.sourceId <= 0 && it.isNotBlank() } ?: entry.displayName,
                        available = when {
                            entry.sourceId > 0 -> !fullAccess || row != null
                            row != null -> true
                            else -> isReadable(entry.uri)
                        },
                        sessionLabel = entry.sessionLabel,
                    )
                }
            }
            val updated = entries.map { entry ->
                val row = locate(entry)
                when {
                    row == null -> entry
                    row.id != entry.sourceId -> entry.copy(
                        sourceId = row.id,
                        uri = remappedUris.getValue(entry.uri),
                        displayName = row.displayName.takeIf { entry.sourceId <= 0 && it.isNotBlank() } ?: entry.displayName,
                        relativePath = row.relativePath,
                    )
                    entry.relativePath.isBlank() && row.relativePath.isNotBlank() ->
                        entry.copy(relativePath = row.relativePath)
                    else -> entry
                }
            }
            if (updated != entries) {
                archiveIndexStore.rewrite(updated)
                if (remappedUris.isNotEmpty()) {
                    layoutStore.update { current ->
                        current.copy(
                            photoOrder = current.photoOrder.mapValues { (_, saved) ->
                                saved.map { remappedUris[it] ?: it }
                            },
                        )
                    }
                }
            }
            val albums = items
                .groupBy { it.term to it.course }
                .map { (key, list) ->
                    com.classroll.photo.data.ArchiveAlbum(
                        term = key.first,
                        course = key.second,
                        count = list.size,
                        coverUri = list.firstOrNull { it.available }?.uri ?: list.firstOrNull()?.uri,
                        relativePath = "",
                    )
                }
                .sortedWith(compareByDescending<com.classroll.photo.data.ArchiveAlbum> { it.term }.thenBy { it.course })
            mutableState.update { it.copy(archiveItems = items, libraryAlbums = albums, libraryLayout = layout) }
        }
    }

    /** 按链接登记的照片没有媒体库 id，只能看还能不能打开。 */
    private fun isReadable(uri: String): Boolean = runCatching {
        getApplication<Application>().contentResolver.openInputStream(Uri.parse(uri))?.use { true } ?: false
    }.getOrDefault(false)

    /**
     * 手动添加时只拿到选择器缓存链接的照片：缓存文件名形如 <媒体库id>_1_1_<文件大小>.jpg，
     * id 和大小都能对上才算数；对不上就只在媒体库里有唯一同名行时换算，避免登记成别的照片。
     */
    private fun linkRow(
        entry: ArchiveIndexEntry,
        byId: Map<Long, ImageRow>,
        byName: Map<String, List<ImageRow>>,
    ): ImageRow? {
        val stem = entry.displayName.substringBeforeLast('.').split('_')
        if (stem.size >= 2) {
            val cacheId = stem.first().toLongOrNull()
            val cacheSize = stem.last().toLongOrNull()
            if (cacheId != null && cacheId > 0L && cacheSize != null && cacheSize > 0L) {
                byId[cacheId]?.takeIf { it.size == cacheSize }?.let { return it }
            }
        }
        return byName[entry.displayName]?.singleOrNull()
    }

    /** 手工添加一门还没有照片的课程；学期和课程名都由用户填写。 */
    fun addCustomCourse(term: String, course: String) {
        val cleanTerm = term.trim().ifBlank { "未命名学期" }
        val cleanCourse = course.trim()
        if (cleanCourse.isBlank()) {
            mutableState.update { it.copy(notice = "请填写课程名") }
            return
        }
        viewModelScope.launch {
            val exists = archiveIndexStore.load().any { it.term == cleanTerm && it.course == cleanCourse } ||
                layoutStore.load().customCourses.any { it.term == cleanTerm && it.course == cleanCourse }
            if (exists) {
                mutableState.update { it.copy(notice = "「$cleanCourse」已经在 $cleanTerm 学期里了") }
                return@launch
            }
            layoutStore.update { it.copy(customCourses = it.customCourses + CustomCourse(cleanTerm, cleanCourse)) }
            mutableState.update { it.copy(libraryLayout = layoutStore.load(), notice = "已添加课程「$cleanCourse」") }
        }
    }

    /** 在某门课下手工添加一个子条目，例如“实验报告”。 */
    fun addCustomSession(term: String, course: String, name: String) {
        val cleanName = name.trim()
        if (cleanName.isBlank()) {
            mutableState.update { it.copy(notice = "请填写子条目名称") }
            return
        }
        viewModelScope.launch {
            val exists = archiveIndexStore.load().any {
                it.term == term && it.course == course && it.sessionLabel == cleanName
            } || layoutStore.load().customSessions.any {
                it.term == term && it.course == course && it.name == cleanName
            }
            if (exists) {
                mutableState.update { it.copy(notice = "「$course」下已经有子条目「$cleanName」") }
                return@launch
            }
            layoutStore.update { it.copy(customSessions = it.customSessions + CustomSession(term, course, cleanName)) }
            mutableState.update {
                it.copy(libraryLayout = layoutStore.load(), notice = "已在「$course」下添加子条目「$cleanName」")
            }
        }
    }

    /** 删除整个子条目：只清索引和顺序，原图不动。 */
    fun removeCustomSession(term: String, course: String, name: String) {
        viewModelScope.launch {
            archiveIndexStore.removeSession(term, course, name)
            val subKey = LibraryLayout.subKey(term, course, name)
            layoutStore.update { layout ->
                layout.copy(
                    customSessions = layout.customSessions.filterNot {
                        it.term == term && it.course == course && it.name == name
                    },
                    photoOrder = layout.photoOrder - subKey,
                )
            }
            refreshLibrary()
            mutableState.update { it.copy(notice = "已删除子条目「$name」，原图未删除") }
        }
    }

    /** 删除某次课条目：只清索引和顺序，原图不动；手工子条目里的照片不跟着删。 */
    fun removeArchivedSession(term: String, course: String, week: Int, date: String) {
        viewModelScope.launch {
            val subNames = layoutStore.load().customSessions
                .filter { it.term == term && it.course == course }
                .mapTo(mutableSetOf()) { it.name }
            val removed = archiveIndexStore.load()
                .filter {
                    it.term == term && it.course == course && it.week == week && it.date == date &&
                        it.sessionLabel !in subNames
                }
                .mapTo(mutableSetOf()) { it.uri }
            archiveIndexStore.removeByUris(removed)
            val key = LibraryLayout.sessionKey(term, course, week, date)
            layoutStore.update { it.copy(photoOrder = it.photoOrder - key) }
            refreshLibrary()
            mutableState.update { it.copy(notice = "已删除「$course」的这次课，原图未删除") }
        }
    }

    /** 删除某一周的全部归档条目：只清索引和顺序，原图不动；手工子条目里的照片不跟着删。 */
    fun removeArchivedWeek(term: String, week: Int) {
        viewModelScope.launch {
            val subNames = layoutStore.load().customSessions
                .filter { it.term == term }
                .mapTo(mutableSetOf()) { it.name }
            val removed = archiveIndexStore.load()
                .filter { it.term == term && it.week == week && it.sessionLabel !in subNames }
                .mapTo(mutableSetOf()) { it.uri }
            archiveIndexStore.removeByUris(removed)
            layoutStore.update { layout ->
                layout.copy(photoOrder = layout.photoOrder.filterKeys { !LibraryLayout.isSessionKeyOf(it, term, week) })
            }
            refreshLibrary()
            val label = if (week > 0) "第 $week 周" else "未识别周次"
            mutableState.update { it.copy(notice = "已删除 $label 的归档记录，原图未删除") }
        }
    }

    fun setCourseOrder(keys: List<String>) {
        viewModelScope.launch {
            layoutStore.update { it.copy(courseOrder = keys) }
            mutableState.update { it.copy(libraryLayout = layoutStore.load()) }
        }
    }

    fun setPhotoOrder(sessionKey: String, uris: List<String>) {
        viewModelScope.launch {
            layoutStore.update { it.copy(photoOrder = it.photoOrder + (sessionKey to uris)) }
            mutableState.update { it.copy(libraryLayout = layoutStore.load()) }
        }
    }

    /** 只从索引里移除某门课，原图不动；这些原图会在下一次扫描重新出现。 */
    fun deleteArchiveCourse(term: String, course: String) {
        viewModelScope.launch {
            archiveIndexStore.removeCourse(term, course)
            val courseKey = LibraryLayout.courseKey(term, course)
            layoutStore.update { layout ->
                layout.copy(
                    customCourses = layout.customCourses.filterNot { it.term == term && it.course == course },
                    customSessions = layout.customSessions.filterNot { it.term == term && it.course == course },
                    courseOrder = layout.courseOrder.filterNot { it == courseKey },
                    photoOrder = layout.photoOrder.filterKeys { !it.startsWith("$courseKey\u0001") },
                )
            }
            refreshLibrary()
            mutableState.update { it.copy(notice = "已从归档移除「$course」，原图不受影响") }
        }
    }

    fun exportIndex(uri: Uri) {
        viewModelScope.launch {
            val result = runCatching {
                val json = archiveIndexStore.exportJson()
                getApplication<Application>().contentResolver.openOutputStream(uri)?.use {
                    it.write(json.toByteArray(Charsets.UTF_8))
                } ?: throw IllegalStateException("无法写入文件")
            }
            result.fold(
                onSuccess = { mutableState.update { it.copy(notice = "索引已导出") } },
                onFailure = { error -> mutableState.update { it.copy(notice = "导出失败：${error.message ?: "未知错误"}") } },
            )
        }
    }

    fun openArchiveAlbum(term: String, course: String) {
        mutableState.update { it.copy(openAlbum = term to course, albumPhotos = emptyList()) }
        viewModelScope.launch {
            val photos = runCatching { archiveStore.loadAlbumPhotos(term, course) }.getOrDefault(emptyList())
            mutableState.update { it.copy(albumPhotos = photos) }
        }
    }

    fun closeArchiveAlbum() {
        mutableState.update { it.copy(openAlbum = null, albumPhotos = emptyList()) }
    }

    fun consumeNotice() {
        mutableState.update { it.copy(notice = null) }
    }

    /** 只影响下一次全相册扫描；选图流程始终按用户明确选择的照片处理。 */
    fun setIncludeSharedImages(enabled: Boolean) {
        mutableState.update {
            it.copy(
                includeSharedImages = enabled,
                notice = if (enabled) {
                    "下次扫描会包含微信/QQ/分享图片"
                } else {
                    "下次扫描只扫描相机照片"
                },
            )
        }
        viewModelScope.launch { settingsStore.saveIncludeSharedImages(enabled) }
    }

    private fun pickerGroup() = PhotoGroup(
        id = PICKER_GROUP_ID,
        course = "手动选择的照片",
        session = "手动选择",
        meta = "不参与课程时间匹配 · 全部在本机识别",
        week = null,
        date = null,
    )

    private companion object {
        const val PICKER_GROUP_ID = "picker-manual"
    }
}
