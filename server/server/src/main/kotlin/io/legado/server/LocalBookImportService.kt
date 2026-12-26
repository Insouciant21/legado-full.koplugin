package io.legado.server

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 本地电子书流式落盘、安全校验、并发串行化、原子替换与异步导入服务。
 *
 * 关键保证：
 * 1. 所有上传先流式落盘到 `local_books/.staging/`，边写边算 SHA-256 与魔数校验，按格式限制单文件体积，
 *    且对单次请求限制文件数量与累计字节预算；请求中断时调用方负责清理已暂存文件。
 * 2. 所有写入（同步上传 / 异步导入 / WebDAV 导入 / 重新解析 / 删除）通过共享 `localLock` 串行化，
 *    消除跨入口 SHA 去重竞态与磁盘/数据库双写不一致。
 * 3. 替换流程先完成解析与封面校验，备份旧原件为 `.rollback` 后再落盘与提交数据库；任何异常均回滚原件，
 *    仅在 DB 提交成功后清理 `.rollback` 旧文件。
 * 4. 严格限定 `replaceBookUrl` 仅允许用于 `duplicateAction=replace` 的单文件替换，且不存在时直接报冲突，
 *    绝不静默覆盖其他书架条目或按同名猜测替换无关书籍。
 */
class LocalBookImportService(
    private val localBooksDirectory: Path,
    private val coverCache: CoverCache,
    private val database: Database,
    private val log: (String) -> Unit = { message -> LoggerFactory.getLogger(LocalBookImportService::class.java).info(message) },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, JobEntry>()
    private val localLock = ReentrantLock(true)
    private val started = AtomicBoolean(false)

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

    /** 协调所有本地原件写操作（上传/WebDAV/重解析/删除），保证磁盘与 SQLite 一致。 */
    fun <T> withLocalLock(block: () -> T): T = localLock.withLock(block)

    /** 启动后台维护：清理遗留 `.staging` / `.rollback` 临时文件并异步回填历史本地书元数据（锁外算哈希）。 */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            runCatching { cleanupStaleTempFiles() }
            delay(3_000L)
            runCatching { backfillLegacyLocalMetadata() }
        }
    }

    fun stop() {
        scope.cancel()
        runCatching { cleanupStaleTempFiles() }
    }

    private fun cleanupStaleTempFiles() {
        val cutoff = System.currentTimeMillis() - 10L * 60 * 1000 // 10 分钟前遗留的临时文件
        val stagingDir = localBooksDirectory.resolve(".staging")
        if (Files.isDirectory(stagingDir, LinkOption.NOFOLLOW_LINKS)) {
            runCatching {
                Files.list(stagingDir).use { stream ->
                    stream.forEach { file ->
                        val mtime = runCatching { Files.getLastModifiedTime(file).toMillis() }.getOrDefault(0L)
                        if (mtime <= cutoff) runCatching { Files.deleteIfExists(file) }
                    }
                }
            }
        }
        if (Files.isDirectory(localBooksDirectory, LinkOption.NOFOLLOW_LINKS)) {
            runCatching {
                Files.list(localBooksDirectory).use { stream ->
                    stream.filter { it.fileName.toString().endsWith(".rollback") || it.fileName.toString().endsWith(".tmp") }
                        .forEach { file ->
                            val mtime = runCatching { Files.getLastModifiedTime(file).toMillis() }.getOrDefault(0L)
                            if (mtime <= cutoff) runCatching { Files.deleteIfExists(file) }
                        }
                }
            }
        }
    }

    private fun backfillLegacyLocalMetadata() {
        val candidates = database.listBookshelf().filter { item ->
            item.sourceId == LocalBookParser.LOC_BOOK_SOURCE_ID &&
                item.bookUrl.startsWith("local://") &&
                (item.localFileSha256.isNullOrBlank() || item.localFileExt.isNullOrBlank() || item.localDeliveryMode.isNullOrBlank())
        }
        if (candidates.isEmpty()) return
        var updated = 0
        for (item in candidates) {
            val bookId = LocalBookFormats.extractBookId(item.bookUrl) ?: continue
            val file = LocalBookFormats.findLocalBookFile(localBooksDirectory, bookId, item.localFileExt) ?: continue
            val ext = LocalBookFormats.normalizeExtension(item.localFileExt ?: file.fileName.toString()) ?: continue
            // 哈希计算在 DB 写锁之外执行，避免阻塞书架写操作
            val fileSize = runCatching { Files.size(file) }.getOrNull() ?: continue
            val sha = runCatching { computeFileSha256(file) }.getOrNull() ?: continue
            val ok = withLocalLock {
                // 再次确认磁盘原件未被并发替换
                val currentFile = LocalBookFormats.findLocalBookFile(localBooksDirectory, bookId, ext)
                if (currentFile == null || runCatching { Files.size(currentFile) }.getOrNull() != fileSize) {
                    false
                } else {
                    database.backfillLocalFileMetadata(bookId, sha, ext, fileSize)
                }
            }
            if (ok) updated++
        }
        if (updated > 0) {
            log("backfilled local book metadata for $updated legacy local book(s)")
        }
    }

    /**
     * 将输入流边校验边写入临时文件，返回 SHA-256、真实大小与头部魔数字节。
     * 同时受单文件格式上限与单次请求累计字节预算双重约束。
     */
    fun stageStream(
        originalFilename: String,
        input: InputStream,
        remainingBatchBytes: Long = MAX_BATCH_STAGING_BYTES,
    ): StageResult {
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
        val maxBytes = LocalBookFormats.maxBytesFor(ext).coerceAtMost(remainingBatchBytes.coerceAtLeast(0L))
        if (maxBytes <= 0L) {
            return StageResult.Failed(
                LocalBookImportItem(
                    filename = basename,
                    success = false,
                    status = "failed",
                    fileExt = ext,
                    error = "本次批量上传总大小超过 ${MAX_BATCH_STAGING_BYTES / 1024 / 1024} MiB 限制",
                ),
            )
        }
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
                        val formatLimit = LocalBookFormats.maxBytesFor(ext)
                        if (totalBytes > formatLimit) {
                            error("文件超过 ${formatLimit / 1024 / 1024} MiB 上限（${ext.uppercase()}）")
                        } else {
                            error("本次批量上传总大小超过 ${MAX_BATCH_STAGING_BYTES / 1024 / 1024} MiB 限制")
                        }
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
        } catch (error: Exception) {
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
        } catch (error: Exception) {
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
     * 导入单个已落盘校验的临时文件：
     * 1. 先解析文件内容（在锁外完成耗时 CPU 解析），
     * 2. 进入 `localLock` 做严格目标解析与去重检查，
     * 3. 先落盘/校验封面（超大封面自动回退 SVG 封面，不破坏磁盘原件），
     * 4. 备份旧原件 -> 原子落盘新原件 -> 提交 SQLite 事务；任一步失败完整回滚旧原件，
     * 5. 仅在数据库提交成功后删除旧原件备份。
     */
    fun importStagedFile(
        staged: StagedLocalFile,
        requestedDeliveryMode: String? = null,
        duplicateAction: String = LocalBookFormats.DUPLICATE_SKIP,
        replaceBookUrl: String? = null,
        isSingleFileBatch: Boolean = true,
    ): LocalBookImportItem {
        val action = LocalBookFormats.normalizeDuplicateAction(duplicateAction)
        val deliveryMode = LocalBookFormats.resolveDeliveryMode(staged.ext, requestedDeliveryMode)
        val cleanReplaceUrl = replaceBookUrl?.trim()?.takeIf { it.isNotEmpty() }

        return try {
            // 严格校验 replaceBookUrl：只允许在 replace + 单文件场景使用
            if (cleanReplaceUrl != null) {
                if (action != LocalBookFormats.DUPLICATE_REPLACE) {
                    return failedItem(staged, deliveryMode, "指定替换目标时必须使用 duplicateAction=replace")
                }
                if (!isSingleFileBatch) {
                    return failedItem(staged, deliveryMode, "批量导入不允许指定单个替换目标，请逐个替换")
                }
                if (LocalBookFormats.extractBookId(cleanReplaceUrl) == null) {
                    return failedItem(staged, deliveryMode, "无效的替换目标书籍标识")
                }
            }

            // 快速预检：skip 模式下若已有完全相同 SHA 的书，直接跳过解析省 CPU
            if (cleanReplaceUrl == null && action == LocalBookFormats.DUPLICATE_SKIP) {
                val quickDup = database.findLocalBookBySha256(staged.sha256)
                if (quickDup != null) {
                    return duplicateItem(staged, quickDup, deliveryMode)
                }
            }

            // 在锁外完成耗时解析
            val parsed = LocalBookParser.parseFile(staged.originalFilename, staged.tempFile)

            withLocalLock {
                // 在锁内重新判定目标与去重，彻底消除并发竞争
                val replaceTarget: BookshelfItem? = when {
                    cleanReplaceUrl != null -> {
                        val explicit = database.getBookshelf(LocalBookParser.LOC_BOOK_SOURCE_ID, cleanReplaceUrl)
                            ?: return@withLocalLock failedItem(staged, deliveryMode, "目标本地书籍不存在或已被删除，无法替换")
                        explicit
                    }
                    action == LocalBookFormats.DUPLICATE_SKIP -> {
                        val dup = database.findLocalBookBySha256(staged.sha256)
                        if (dup != null) return@withLocalLock duplicateItem(staged, dup, deliveryMode)
                        null
                    }
                    action == LocalBookFormats.DUPLICATE_REPLACE -> {
                        // 仅按精确 SHA-256 匹配（不再按同名猜测，防止不同作者同名书互相覆盖）
                        database.findLocalBookBySha256(staged.sha256)
                    }
                    else -> null // keep_both
                }

                val replacing = replaceTarget != null
                val bookId = replaceTarget?.let { LocalBookFormats.extractBookId(it.bookUrl) }
                    ?: UUID.randomUUID().toString().replace("-", "")

                // 在移动任何磁盘原件之前先完成封面落盘与校验；若内嵌封面超 5 MiB 或损坏则优雅回退 SVG 封面
                val coverRef = CoverBookRef(parsed.title, LocalBookParser.LOC_BOOK_SOURCE_ID, "local://$bookId")
                val coverKey = saveCoverSafely(parsed, coverRef)

                // 原子落盘 + 完整回滚保护
                Files.createDirectories(localBooksDirectory)
                val targetPath = localBooksDirectory.resolve("$bookId.${staged.ext}")
                val rollbackBackups = mutableListOf<Pair<Path, Path>>() // originalPath -> backupPath
                var movedNewTarget = false

                try {
                    if (replacing) {
                        val existingFiles = Files.list(localBooksDirectory).use { stream ->
                            stream.filter { path ->
                                val name = path.fileName.toString()
                                Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
                                    name.startsWith("$bookId.") &&
                                    !name.endsWith(".rollback") &&
                                    !name.endsWith(".tmp")
                            }.toList()
                        }
                        val suffix = ".${UUID.randomUUID().toString().take(8)}.rollback"
                        for (oldFile in existingFiles) {
                            val backupPath = oldFile.resolveSibling(oldFile.fileName.toString() + suffix)
                            moveAtomicallyOrReplace(oldFile, backupPath)
                            rollbackBackups.add(oldFile to backupPath)
                        }
                    }

                    moveAtomicallyOrReplace(staged.tempFile, targetPath)
                    movedNewTarget = true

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

                    // DB 提交成功后才清理旧原件备份
                    for ((_, backupPath) in rollbackBackups) {
                        runCatching { Files.deleteIfExists(backupPath) }
                    }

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
                } catch (commitError: Throwable) {
                    // 回滚：删除新写入文件并还原所有旧原件备份
                    if (movedNewTarget) {
                        runCatching { Files.deleteIfExists(targetPath) }
                    }
                    for ((originalPath, backupPath) in rollbackBackups) {
                        if (Files.exists(backupPath, LinkOption.NOFOLLOW_LINKS)) {
                            runCatching { moveAtomicallyOrReplace(backupPath, originalPath) }
                        }
                    }
                    throw commitError
                }
            }
        } catch (error: Exception) {
            failedItem(staged, deliveryMode, error.message ?: "解析失败")
        } finally {
            staged.cleanup()
        }
    }

    private fun saveCoverSafely(parsed: ParsedBook, ref: CoverBookRef): String? {
        val rawBytes = parsed.coverBytes?.takeIf { it.isNotEmpty() }
        if (rawBytes != null) {
            val saved = runCatching {
                coverCache.saveCoverBytes(rawBytes, parsed.coverContentType ?: "image/jpeg", ref)
            }.getOrNull()
            if (saved != null) return saved
        }
        // 内嵌封面超过 5 MiB 或无效时回退为轻量 SVG 封面，绝不中断书籍导入或破坏替换
        val fallbackSvg = LocalBookParser.generateSvgCover(parsed.title, parsed.author)
            .toByteArray(StandardCharsets.UTF_8)
        return runCatching {
            coverCache.saveCoverBytes(fallbackSvg, "image/svg+xml", ref)
        }.getOrNull()
    }

    private fun moveAtomicallyOrReplace(source: Path, target: Path) {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun duplicateItem(staged: StagedLocalFile, existing: BookshelfItem, deliveryMode: String): LocalBookImportItem =
        LocalBookImportItem(
            filename = staged.originalFilename,
            success = false,
            status = "duplicate",
            bookUrl = existing.bookUrl,
            name = existing.name,
            author = existing.author,
            totalChapters = existing.totalChapters,
            sha256 = staged.sha256,
            fileExt = staged.ext,
            fileSize = staged.sizeBytes,
            deliveryMode = existing.localDeliveryMode ?: deliveryMode,
            existingBookUrl = existing.bookUrl,
            existingName = existing.name,
            error = "书架中已存在相同文件：《${existing.name}》",
        )

    private fun failedItem(staged: StagedLocalFile, deliveryMode: String, message: String): LocalBookImportItem =
        LocalBookImportItem(
            filename = staged.originalFilename,
            success = false,
            status = "failed",
            sha256 = staged.sha256,
            fileExt = staged.ext,
            fileSize = staged.sizeBytes,
            deliveryMode = deliveryMode,
            error = message,
        )

    /**
     * 提交异步解析任务：文件已在上传请求中流式落盘到 staging，后台串行解析并更新任务状态。
     * 超出活动任务配额时拒绝并清理暂存文件。
     */
    fun startAsyncJob(
        stagedItems: List<StageResult>,
        requestedDeliveryMode: String? = null,
        duplicateAction: String = LocalBookFormats.DUPLICATE_SKIP,
        replaceBookUrl: String? = null,
    ): LocalBookImportJobStatus? {
        pruneOldJobs()
        val activeCount = jobs.values.count { it.status.state == "queued" || it.status.state == "processing" }
        if (activeCount >= MAX_ACTIVE_JOBS) {
            stagedItems.forEach { if (it is StageResult.Ok) it.staged.cleanup() }
            return null
        }

        val jobId = "import_" + UUID.randomUUID().toString().replace("-", "").take(16)
        val initial = LocalBookImportJobStatus(
            jobId = jobId,
            state = if (stagedItems.isEmpty()) "completed" else "queued",
            total = stagedItems.size,
        )
        val entry = JobEntry(System.currentTimeMillis(), initial)
        jobs[jobId] = entry

        if (stagedItems.isNotEmpty()) {
            val isSingleFile = stagedItems.size == 1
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
                                isSingleFileBatch = isSingleFile,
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
                    entry.status = entry.status.copy(state = "failed", error = "任务已取消")
                    throw error
                } catch (error: Exception) {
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
        if (jobs.size > MAX_RETAINED_JOBS) {
            jobs.entries
                .filter { it.value.status.state == "completed" || it.value.status.state == "failed" }
                .sortedBy { it.value.createdAt }
                .take(jobs.size - MAX_RETAINED_JOBS)
                .forEach { jobs.remove(it.key) }
        }
    }

    companion object {
        const val MAX_FILES_PER_REQUEST = 50
        const val MAX_BATCH_STAGING_BYTES = 512L * 1024 * 1024 // 单次请求累计暂存上限 512 MiB
        const val MAX_ACTIVE_JOBS = 16
        const val MAX_RETAINED_JOBS = 64

        fun computeFileSha256(path: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            Files.newInputStream(path).use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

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
