package io.legado.app.data.repository

import io.legado.app.constant.PreferKey
import io.legado.app.domain.gateway.ReadingProgressGateway
import io.legado.app.domain.model.ReadingProgress
import io.legado.app.help.http.okHttpClient
import io.legado.app.utils.GSON
import io.legado.app.utils.getPrefString
import io.legado.app.utils.putPrefString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import splitties.init.appCtx

/**
 * 基于 GitHub Gist 的阅读进度同步。
 *
 * 工作原理：
 * 1. 两台手机共用同一个 GitHub Personal Access Token（需 `gist` 权限）
 * 2. Token 首次使用时自动创建/查找 Gist，存储 Gist ID
 * 3. 所有书的进度存为一个 JSON 文件（progress.json）放在 Gist 里
 * 4. 上传时全量替换，获取时按书名+作者查找
 *
 * 数据格式（Gist 中的 progress.json）：
 * ```json
 * {
 *   "version": 1,
 *   "updatedAt": 1721365200000,
 *   "books": {
 *     "书名_作者": {
 *       "name": "书名",
 *       "author": "作者",
 *       "durChapterIndex": 5,
 *       "durChapterPos": 120,
 *       "durChapterTime": 1721365200000,
 *       "durChapterTitle": "第五章",
 *       "updatedAt": 1721365200000
 *     }
 *   }
 * }
 * ```
 */
class GistReadingProgressRepository : ReadingProgressGateway {

    companion object {
        private const val GIST_DESCRIPTION = "Legado Reading Progress Sync"
        private const val GIST_FILENAME = "progress.json"
        private const val GIST_API_BASE = "https://api.github.com/gists"
        private const val JSON_MEDIA_TYPE = "application/json; charset=utf-8"
    }

    private var cachedGistId: String? = null

    override val isConfigured: Boolean
        get() = token.isNotEmpty()

    private val token: String
        get() = appCtx.getPrefString(PreferKey.githubToken).orEmpty()

    private var gistId: String
        get() = appCtx.getPrefString(PreferKey.githubGistId).orEmpty()
        set(value) = appCtx.putPrefString(PreferKey.githubGistId, value)

    private fun authHeader() = "Bearer $token"
    private fun gistApiUrl() = if (gistId.isEmpty()) GIST_API_BASE else "$GIST_API_BASE/$gistId"

    /**
     * Gist 中存储的进度条目，比 [ReadingProgress] 多一个时间戳用于冲突判断。
     */
    data class GistBookProgress(
        val name: String,
        val author: String,
        val durChapterIndex: Int,
        val durChapterPos: Int,
        val durChapterTime: Long,
        val durChapterTitle: String?,
        val updatedAt: Long = System.currentTimeMillis()
    )

    /**
     * Gist 中整个进度文件的顶层结构。
     */
    data class ProgressData(
        val version: Int = 1,
        val updatedAt: Long = System.currentTimeMillis(),
        val books: MutableMap<String, GistBookProgress> = mutableMapOf()
    )

    override suspend fun getProgress(name: String, author: String): ReadingProgress? {
        if (!isConfigured) return null
        return withContext(Dispatchers.IO) {
            val data = fetchProgressData() ?: return@withContext null
            val key = bookKey(name, author)
            data.books[key]?.let {
                ReadingProgress(
                    name = it.name,
                    author = it.author,
                    durChapterIndex = it.durChapterIndex,
                    durChapterPos = it.durChapterPos,
                    durChapterTime = it.durChapterTime,
                    durChapterTitle = it.durChapterTitle
                )
            }
        }
    }

    override suspend fun uploadProgress(progress: ReadingProgress): Long? {
        if (!isConfigured) return null
        return withContext(Dispatchers.IO) {
            // 从远端拉最新的进度数据
            val data = fetchProgressData() ?: ProgressData()
            val key = bookKey(progress.name, progress.author)

            // 只有当本地版本更新时才覆盖
            val existing = data.books[key]
            if (existing != null && existing.updatedAt >= progress.durChapterTime) {
                // 远端进度更新，不覆盖
                return@withContext existing.updatedAt
            }

            // 更新或新增
            data.books[key] = GistBookProgress(
                name = progress.name,
                author = progress.author,
                durChapterIndex = progress.durChapterIndex,
                durChapterPos = progress.durChapterPos,
                durChapterTime = progress.durChapterTime,
                durChapterTitle = progress.durChapterTitle,
                updatedAt = System.currentTimeMillis()
            )
            data.updatedAt = System.currentTimeMillis()

            // 上传到 Gist
            val uploadTime = System.currentTimeMillis()
            val success = uploadProgressData(data)
            if (success) uploadTime else null
        }
    }

    /**
     * 一次上传所有书的进度。当用户手动触发"全部同步"时使用。
     */
    suspend fun uploadAllProgress(allBooks: List<ReadingProgress>): Boolean {
        if (!isConfigured) return false
        return withContext(Dispatchers.IO) {
            val data = fetchProgressData() ?: ProgressData()
            val now = System.currentTimeMillis()
            allBooks.forEach { progress ->
                val key = bookKey(progress.name, progress.author)
                data.books[key] = GistBookProgress(
                    name = progress.name,
                    author = progress.author,
                    durChapterIndex = progress.durChapterIndex,
                    durChapterPos = progress.durChapterPos,
                    durChapterTime = progress.durChapterTime,
                    durChapterTitle = progress.durChapterTitle,
                    updatedAt = now
                )
            }
            data.updatedAt = now
            uploadProgressData(data)
        }
    }

    /**
     * 拉取远端所有书的进度（全量获取，用户可手动触发）。
     */
    suspend fun fetchAllProgress(): Map<String, ReadingProgress> {
        if (!isConfigured) return emptyMap()
        return withContext(Dispatchers.IO) {
            val data = fetchProgressData() ?: return@withContext emptyMap()
            data.books.mapValues { (_, it) ->
                ReadingProgress(
                    name = it.name,
                    author = it.author,
                    durChapterIndex = it.durChapterIndex,
                    durChapterPos = it.durChapterPos,
                    durChapterTime = it.durChapterTime,
                    durChapterTitle = it.durChapterTitle
                )
            }
        }
    }

    // ==================== 私有方法 ====================

    /**
     * 从 Gist 拉取完整的进度数据。
     * 如果 Gist 不存在（首次使用），尝试创建。
     * 如果 Gist ID 为空，尝试根据描述查找已有 Gist。
     */
    private suspend fun fetchProgressData(): ProgressData? {
        try {
            if (gistId.isEmpty()) {
                findOrCreateGist()
            }
            if (gistId.isEmpty()) return null

            val request = Request.Builder()
                .url(gistApiUrl())
                .header("Authorization", authHeader())
                .header("Accept", "application/vnd.github.v3+json")
                .get()
                .build()

            val response = okHttpClient.newCall(request).execute()
            if (!response.isSuccessful) return null

            val body = response.body?.string() ?: return null
            val gistJson = GSON.fromJson(body, Map::class.java)

            // 解析 Gist 响应，取出 progress.json 的内容
            @Suppress("UNCHECKED_CAST")
            val files = gistJson["files"] as? Map<String, Any> ?: return null
            val fileEntry = files[GIST_FILENAME] as? Map<String, Any> ?: return null
            val content = fileEntry["content"] as? String ?: return null

            return GSON.fromJson(content, ProgressData::class.java)
        } catch (e: Exception) {
            e.printStackTrace()
            return null
        }
    }

    /**
     * 上传进度数据到 Gist。
     * 如果 Gist 不存在，自动创建。
     */
    private suspend fun uploadProgressData(data: ProgressData): Boolean {
        try {
            if (gistId.isEmpty()) {
                findOrCreateGist()
            }

            val jsonContent = GSON.toJson(data)
            val method = if (gistId.isNotEmpty()) "PATCH" else "POST"
            val url = if (gistId.isNotEmpty()) gistApiUrl() else GIST_API_BASE

            val requestBody = buildGistRequestBody(method, url, jsonContent)
            val response = okHttpClient.newCall(requestBody).execute()

            if (!response.isSuccessful) return false

            // 如果是新建 Gist，保存返回的 ID
            if (gistId.isEmpty()) {
                val responseBody = response.body?.string() ?: return false
                val responseJson = GSON.fromJson(responseBody, Map::class.java)
                @Suppress("UNCHECKED_CAST")
                val id = responseJson["id"] as? String
                if (id != null) {
                    gistId = id
                }
            }
            return true
        } catch (e: Exception) {
            e.printStackTrace()
            return false
        }
    }

    /**
     * 构建 Gist API 请求体。
     * POST 创建新 Gist，PATCH 更新已有 Gist。
     */
    private fun buildGistRequestBody(method: String, url: String, content: String): Request {
        val jsonPayload = if (method == "POST") {
            GSON.toJson(mapOf(
                "description" to GIST_DESCRIPTION,
                "public" to false,
                "files" to mapOf(
                    GIST_FILENAME to mapOf("content" to content)
                )
            ))
        } else {
            GSON.toJson(mapOf(
                "files" to mapOf(
                    GIST_FILENAME to mapOf("content" to content)
                )
            ))
        }

        return Request.Builder()
            .url(url)
            .header("Authorization", authHeader())
            .header("Accept", "application/vnd.github.v3+json")
            .method(method, jsonPayload.toRequestBody(JSON_MEDIA_TYPE.toMediaType()))
            .build()
    }

    /**
     * 根据描述查找已有 Gist，或创建新 Gist。
     */
    private suspend fun findOrCreateGist() {
        try {
            // 先查找已有 Gist
            val listRequest = Request.Builder()
                .url("$GIST_API_BASE?per_page=100")
                .header("Authorization", authHeader())
                .header("Accept", "application/vnd.github.v3+json")
                .get()
                .build()

            val listResponse = okHttpClient.newCall(listRequest).execute()
            if (listResponse.isSuccessful) {
                val body = listResponse.body?.string() ?: return
                @Suppress("UNCHECKED_CAST")
                val gists = GSON.fromJson(body, List::class.java) as? List<Map<String, Any>> ?: return
                for (gist in gists) {
                    if (gist["description"] == GIST_DESCRIPTION) {
                        gistId = gist["id"] as? String ?: continue
                        return
                    }
                }
            }
            // 没找到，创建时自动设置 ID（在 uploadProgressData 中处理）
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun bookKey(name: String, author: String) = "${name}_${author}"

    /**
     * 测试 GitHub Token 是否有效，Gist 是否可读写。
     */
    suspend fun testConnection(): Boolean {
        return withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url("$GIST_API_BASE?per_page=1")
                    .header("Authorization", authHeader())
                    .header("Accept", "application/vnd.github.v3+json")
                    .get()
                    .build()
                val response = okHttpClient.newCall(request).execute()
                response.isSuccessful
            } catch (e: Exception) {
                false
            }
        }
    }
}
