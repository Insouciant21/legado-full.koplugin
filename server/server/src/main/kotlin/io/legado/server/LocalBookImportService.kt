package io.legado.server

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 本地电子书流式落盘、校验、去重与异步解析导入服务。
 *
 * 设计要点：
 * 1. 所有上传流先边读边写到 `local_books/.staging/` 临时文件，同时计算 SHA-256 与字节数，
 *    超过格式上限立刻中止，不把几十/上百 MB 整文件读入堆内存。
 * 2. 先校验扩展名与文件魔数，再查 SHA-256 去重（支持 skip / replace / keep_both）。
 * 3. `replace` 模式复用既有 `local://<bookId>`，原子替换磁盘原文件并保留书架信息与阅读进度。
 * 4. 异步导入任务在上传阶段完成流式落盘后即返回 `jobId`，解析在后台串行执行，避免 HTTP 超时。
 */
class LocalBookImportService(
    private val localBooksDirectory: Path,
    private val coverCache: CoverCache,
    private val database: Database,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, JobEntry>()

    private data class JobEntry(
        val createdAt: Long,
        @Volatile var status: LocalBookImportJobStatus,
    )

    data class StagedLocalFile(
        val originalFilename: String,
        val ext: String,
        val tempFile: Path,
        val sizeBytes: Long,
        val sha256: String,
        val headerBytes: ByteArray,
    ) {
        fun cleanup() {
            runCatching { Files.deleteIfExists(tempFile) }
        }
    }

    sealed class StageResult {
        data class Ok(val staged: StagedLocalFile) : StageResult()
        data class Failed(val item: LocalBookImportItem) : StageResult()
    }

    /**
     * 将输入流边校验边写入临时文件，返回 SHA-256、真实大小与头部魔数字节。
     */
    fun stageStream(originalFilename: String, input: InputStream): StageResult {
        val basename = originalFilename.replace('\\', '/').substringAfterLast('/').ifBlank { "book.txt" }
        val ext = LocalBookFormats.normalizeExtension(basename)
            ?: return StageResult.Failed(
                LocalBookImportItem(
                    filename = basename,
                    success = false,
                    status = "failed",
                    error = "不支持的格式（仅支持 ${LocalBookFormats.SUPPORTED_FORMATS_LABEL}）：$basename",
                ),
            )
        val maxBytes = LocalBookFormats.maxBytesFor(ext)
        val stagingDir = localBooksDirectory.resolve(".staging")
        Files.createDirectories(stagingDir)
        val tempFile = Files.createTempFile(stagingDir, "upload-", ".$ext.tmp")
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            val headerBuf = ByteArray(4096)
            var headerLen = 0
            var totalBytes = 0L
            val buf = ByteArray(64 * 1024)

            Files.newOutputStream(tempFile).use { out ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    totalBytes += read
                    if (totalBytes > maxBytes) {
                        error("文件超过 ${maxBytes / 1024 / 1024} MiB 上限（${ext.uppercase()}）")
                    }
                    out.write(buf, 0, read)
                    digest.update(buf, 0, read)
                    if (headerLen < headerBuf.size) {
                        val copyLen = read.coerceAtMost(headerBuf.size - headerLen)
                        System.arraycopy(buf, 0, headerBuf, headerLen, copyLen)
                        headerLen += copyLen
                    }
                }
            }

            if (totalBytes == 0L) {
                Files.deleteIfExists(tempFile)
                return StageResult.Failed(
                    LocalBookImportItem(
                        filename = basename,
                        success = false,
                        status = "failed",
                        fileExt = ext,
                        fileSize = 0L,
                        error = "文件内容为空",
                    ),
                )
            }

            val actualHeader = headerBuf.copyOf(headerLen)
            val magicError = LocalBookFormats.validateMagicBytes(ext, actualHeader, totalBytes)
            if (magicError != null) {
                Files.deleteIfExists(tempFile)
                return StageResult.Failed(
                    LocalBookImportItem(
                        filename = basename,
                        success = false,
                        status = "failed",
                        fileExt = ext,
                        fileSize = totalBytes,
                        error = magicError,
                    ),
                )
            }

            val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
            StageResult.Ok(
                StagedLocalFile(
                    originalFilename = basename,
                    ext = ext,
                    tempFile = tempFile,
                    sizeBytes = totalBytes,
                    sha256 = sha256,
                    headerBytes = actualHeader,
                ),
            )
        } catch (error: Throwable) {
            runCatching { Files.deleteIfExists(tempFile) }
            StageResult.Failed(
                LocalBookImportItem(
                    filename = basename,
                    success = false,
                    status = "failed",
                    fileExt = ext,
                    error = error.message ?: "上传接收失败",
                ),
            )
        }
    }

    /**
     * 对磁盘上已有文件（如 WebDAV 目录）执行相同的流式 staging 与校验。
     */
    fun stageExistingFile(filename: String, sourcePath: Path): StageResult {
        return try {
            Files.newInputStream(sourcePath).use { input ->
                stageStream(filename, input)
            }
        } catch (error: Throwable) {
            StageResult.Failed(
                LocalBookImportItem(
                    filename = filename,
                    success = false,
                    status = "failed",
                    error = error.message ?: "读取文件失败",
                ),
            )
        }
    }

    /**
     * 导入单个已落盘校验的临时文件：去重 → 解析 → 原子归档 → 封面落盘 → 入库。
     * 无论成功与否都会确保临时文件被移动或删除。
     */
    fun importStagedFile(
        staged: StagedLocalFile,
        requestedDeliveryMode: String? = null,
        duplicateAction: String = LocalBookFormats.DUPLICATE_SKIP,
        replaceBookUrl: String? = null,
    ): LocalBookImportItem {
        val action = LocalBookFormats.normalizeDuplicateAction(duplicateAction)
        val deliveryMode = LocalBookFormats.resolveDeliveryMode(staged.ext, requestedDeliveryMode)

        return try {
            // 1. 解析前先按显式目标或 SHA-256 判重
            val explicitTarget = replaceBookUrl?.takeIf { it.startsWith("local://") }?.let { url ->
                database.getBookshelf(LocalBookParser.LOC_BOOK_SOURCE_ID, url)
            }
            val shaDuplicate = if (explicitTarget == null) database.findLocalBookBySha256(staged.sha256) else null

            if (shaDuplicate != null && action == LocalBookFormats.DUPLICATE_SKIP) {
                return LocalBookImportItem(
                    filename = staged.originalFilename,
                    success = false,
                    status = "duplicate",
                    bookUrl = shaDuplicate.bookUrl,
                    name = shaDuplicate.name,
                    author = shaDuplicate.author,
                    totalChapters = shaDuplicate.totalChapters,
                    sha256 = staged.sha256,
                    fileExt = staged.ext,
                    fileSize = staged.sizeBytes,
                    deliveryMode = shaDuplicate.localDeliveryMode ?: deliveryMode,
                    existingBookUrl = shaDuplicate.bookUrl,
                    existingName = shaDuplicate.name,
                    error = "书架中已存在相同文件：《${shaDuplicate.name}》",
                )
            }

            // 2. 解析文件
            val parsed = LocalBookParser.parseFile(staged.originalFilename, staged.tempFile)

            // 若是 replace 模式且 SHA-256 未命中（例如用户上传了修订版），再按书名+扩展名匹配同名本地书
            val replaceTarget = explicitTarget
                ?: shaDuplicate?.takeIf { action == LocalBookFormats.DUPLICATE_REPLACE }
                ?: if (action == LocalBookFormats.DUPLICATE_REPLACE) {
                    database.findLocalBookByNameAndExt(parsed.title, staged.ext)
                } else null

            val replacing = replaceTarget != null
            val bookId = replaceTarget?.let { LocalBookFormats.extractBookId(it.bookUrl) }
                ?: UUID.randomUUID().toString().replace("-", "")

            // 3. 原子落盘到 local_books/<bookId>.<ext>（若替换了不同扩展名，删除旧后缀文件）
            Files.createDirectories(localBooksDirectory)
            val targetPath = localBooksDirectory.resolve("$bookId.${staged.ext}")
            if (replacing) {
                runCatching {
                    Files.list(localBooksDirectory).use { stream ->
                        stream.filter {
                            Files.isRegularFile(it) &&
                                it.fileName.toString().startsWith("$bookId.") &&
                                it.fileName.toString() != "$bookId.${staged.ext}"
                        }.forEach { Files.deleteIfExists(it) }
                    }
                }
            }
            try {
                Files.move(staged.tempFile, targetPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Throwable) {
                Files.move(staged.tempFile, targetPath, StandardCopyOption.REPLACE_EXISTING)
            }

            // 4. 保存封面
            val coverKey = if (parsed.coverBytes != null && parsed.coverBytes.isNotEmpty()) {
                coverCache.saveCoverBytes(
                    parsed.coverBytes,
                    parsed.coverContentType ?: "image/jpeg",
                    CoverBookRef(parsed.title, LocalBookParser.LOC_BOOK_SOURCE_ID, "local://$bookId"),
                )
            } else null

            // 5. 入库（替换时保留用户书名/作者/分组/进度）
            val item = database.importLocalBook(
                bookId = bookId,
                parsed = parsed,
                coverKey = coverKey,
                fileSha256 = staged.sha256,
                fileExt = staged.ext,
                fileSize = staged.sizeBytes,
                deliveryMode = deliveryMode,
                preserveUserMetadata = replacing,
            )

            LocalBookImportItem(
                filename = staged.originalFilename,
                success = true,
                status = if (replacing) "replaced" else "imported",
                bookUrl = item.bookUrl,
                name = item.name,
                author = item.author,
                totalChapters = item.totalChapters,
                sha256 = staged.sha256,
                fileExt = staged.ext,
                fileSize = staged.sizeBytes,
                deliveryMode = item.localDeliveryMode ?: deliveryMode,
            )
        } catch (error: Throwable) {
            LocalBookImportItem(
                filename = staged.originalFilename,
                success = false,
                status = "failed",
                sha256 = staged.sha256,
                fileExt = staged.ext,
                fileSize = staged.sizeBytes,
                deliveryMode = deliveryMode,
                error = error.message ?: "解析失败",
            )
        } finally {
            staged.cleanup()
        }
    }

    /**
     * 提交异步解析任务：文件已在上传请求中流式落盘到 staging，后台串行解析并更新任务状态。
     */
    fun startAsyncJob(
        stagedItems: List<StageResult>,
        requestedDeliveryMode: String? = null,
        duplicateAction: String = LocalBookFormats.DUPLICATE_SKIP,
        replaceBookUrl: String? = null,
    ): LocalBookImportJobStatus {
        pruneOldJobs()
        val jobId = "import_" + UUID.randomUUID().toString().replace("-", "").take(16)
        val initial = LocalBookImportJobStatus(
            jobId = jobId,
            state = if (stagedItems.isEmpty()) "completed" else "queued",
            total = stagedItems.size,
        )
        val entry = JobEntry(System.currentTimeMillis(), initial)
        jobs[jobId] = entry

        if (stagedItems.isNotEmpty()) {
            scope.launch {
                val results = mutableListOf<LocalBookImportItem>()
                var imported = 0
                var duplicated = 0
                var replaced = 0
                var failed = 0
                entry.status = entry.status.copy(state = "processing")
                try {
                    for (stageResult in stagedItems) {
                        val item = when (stageResult) {
                            is StageResult.Failed -> stageResult.item
                            is StageResult.Ok -> importStagedFile(
                                staged = stageResult.staged,
                                requestedDeliveryMode = requestedDeliveryMode,
                                duplicateAction = duplicateAction,
                                replaceBookUrl = replaceBookUrl,
                            )
                        }
                        results.add(item)
                        when (item.status) {
                            "imported" -> imported++
                            "replaced" -> replaced++
                            "duplicate" -> duplicated++
                            else -> failed++
                        }
                        entry.status = LocalBookImportJobStatus(
                            jobId = jobId,
                            state = "processing",
                            total = stagedItems.size,
                            processed = results.size,
                            imported = imported,
                            duplicated = duplicated,
                            replaced = replaced,
                            failed = failed,
                            results = results.toList(),
                        )
                    }
                    entry.status = LocalBookImportJobStatus(
                        jobId = jobId,
                        state = "completed",
                        total = stagedItems.size,
                        processed = results.size,
                        imported = imported,
                        duplicated = duplicated,
                        replaced = replaced,
                        failed = failed,
                        results = results.toList(),
                    )
                } catch (error: CancellationException) {
                    stagedItems.forEach { if (it is StageResult.Ok) it.staged.cleanup() }
                    throw error
                } catch (error: Throwable) {
                    stagedItems.forEach { if (it is StageResult.Ok) it.staged.cleanup() }
                    entry.status = entry.status.copy(
                        state = "failed",
                        error = error.message ?: "后台导入任务异常",
                    )
                }
            }
        }
        return initial
    }

    fun jobStatus(jobId: String): LocalBookImportJobStatus? {
        pruneOldJobs()
        return jobs[jobId]?.status
    }

    private fun pruneOldJobs() {
        val cutoff = System.currentTimeMillis() - 60L * 60 * 1000 // 1 小时
        jobs.entries.removeIf { (_, entry) ->
            entry.createdAt < cutoff && (entry.status.state == "completed" || entry.status.state == "failed")
        }
        if (jobs.size > 64) {
            jobs.entries
                .filter { it.value.status.state == "completed" || it.value.status.state == "failed" }
                .sortedBy { it.value.createdAt }
                .take(jobs.size - 64)
                .forEach { jobs.remove(it.key) }
        }
    }

    companion object {
        fun summarize(results: List<LocalBookImportItem>): LocalBookImportResponse {
            val imported = results.count { it.status == "imported" }
            val replaced = results.count { it.status == "replaced" }
            val duplicated = results.count { it.status == "duplicate" }
            val failed = results.count { it.status == "failed" }
            return LocalBookImportResponse(
                total = results.size,
                imported = imported + replaced,
                failed = failed,
                results = results,
                duplicated = duplicated,
                replaced = replaced,
            )
        }
    }
}
