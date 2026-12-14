package com.classroll.photo.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 手工添加、暂时还没有照片的课程。 */
data class CustomCourse(val term: String, val course: String)

/** 课程下手工添加的子条目，例如“实验报告”“期末复习”。 */
data class CustomSession(val term: String, val course: String, val name: String)

/** 归档页的展示顺序：课程条目顺序，以及每次课里照片的顺序。 */
data class LibraryLayout(
    val customCourses: List<CustomCourse> = emptyList(),
    val customSessions: List<CustomSession> = emptyList(),
    /** 课程条目的顺序表，元素是 [courseKey]；没记录在表里的条目按默认排序补在后面。 */
    val courseOrder: List<String> = emptyList(),
    /** [sessionKey] / [subKey] -> 照片 uri 顺序。 */
    val photoOrder: Map<String, List<String>> = emptyMap(),
) {
    companion object {
        private const val SEP = "\u0001"

        fun courseKey(term: String, course: String): String = "$term$SEP$course"

        fun sessionKey(term: String, course: String, week: Int, date: String): String =
            "$term$SEP$course$SEP$week$SEP$date"

        fun subKey(term: String, course: String, name: String): String = "$term$SEP$course$SEP$name"

        /** 这个照片顺序键是不是某学期某一周那次课的（子条目的键不受影响）。 */
        fun isSessionKeyOf(key: String, term: String, week: Int): Boolean {
            val parts = key.split(SEP)
            return parts.size == 4 && parts[0] == term && parts[2] == week.toString()
        }
    }
}

class ArchiveLayoutStore(context: Context) {
    private val file = File(context.applicationContext.filesDir, "archive-layout.json")

    suspend fun load(): LibraryLayout = withContext(Dispatchers.IO) { read() }

    suspend fun update(block: (LibraryLayout) -> LibraryLayout) = withContext(Dispatchers.IO) {
        write(block(read()))
    }

    private fun read(): LibraryLayout {
        if (!file.exists()) return LibraryLayout()
        return runCatching {
            val root = JSONObject(file.readText())
            val customCourses = root.optJSONArray("customCourses")?.let { array ->
                (0 until array.length()).mapNotNull { index ->
                    val item = array.optJSONObject(index) ?: return@mapNotNull null
                    val course = item.optString("course")
                    if (course.isBlank()) return@mapNotNull null
                    CustomCourse(item.optString("term"), course)
                }
            }.orEmpty()
            val courseOrder = root.optJSONArray("courseOrder")?.let { array ->
                (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }
            }.orEmpty()
            val customSessions = root.optJSONArray("customSessions")?.let { array ->
                (0 until array.length()).mapNotNull { index ->
                    val item = array.optJSONObject(index) ?: return@mapNotNull null
                    val name = item.optString("name")
                    if (name.isBlank()) return@mapNotNull null
                    CustomSession(item.optString("term"), item.optString("course"), name)
                }
            }.orEmpty()
            val photoOrder = root.optJSONObject("photoOrder")?.let { obj ->
                obj.keys().asSequence().associateWith { key ->
                    val array = obj.optJSONArray(key) ?: JSONArray()
                    (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }
                }
            }.orEmpty()
            LibraryLayout(customCourses, customSessions, courseOrder, photoOrder)
        }.getOrDefault(LibraryLayout())
    }

    private fun write(layout: LibraryLayout) {
        runCatching {
            val root = JSONObject()
                .put("version", 1)
                .put(
                    "customCourses",
                    JSONArray().apply {
                        layout.customCourses.forEach { put(JSONObject().put("term", it.term).put("course", it.course)) }
                    },
                )
                .put("courseOrder", JSONArray(layout.courseOrder))
                .put(
                    "customSessions",
                    JSONArray().apply {
                        layout.customSessions.forEach {
                            put(JSONObject().put("term", it.term).put("course", it.course).put("name", it.name))
                        }
                    },
                )
                .put(
                    "photoOrder",
                    JSONObject().apply {
                        layout.photoOrder.forEach { (key, uris) -> put(key, JSONArray(uris)) }
                    },
                )
            val temp = File(file.parentFile, "${file.name}.tmp")
            temp.writeText(root.toString())
            if (!temp.renameTo(file)) {
                file.writeText(root.toString())
                temp.delete()
            }
        }
    }
}
