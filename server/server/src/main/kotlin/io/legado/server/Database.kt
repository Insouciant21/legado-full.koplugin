package io.legado.server

import java.net.URI

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.sqlite.SQLiteConfig
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Connection
import java.sql.ResultSet
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlin.concurrent.withLock

class Database(private val path: String) : Closeable, AutoCloseable {
    private val random = SecureRandom()
    private val writeLock = ReentrantLock()
    private val readPool = ConcurrentLinkedQueue<Connection>()
    private val maxPoolSize = 16
    @Volatile private var isClosed = false
    private var _writeConnection: Connection? = null
    @Volatile private var kindleChangeListener: ((Set<KindleChangeSignal>) -> Unit)? = null
    private val pendingKindleSignalFrames = ArrayDeque<MutableSet<KindleChangeSignal>>()
    private val sourceKvEpochs = ConcurrentHashMap<String, AtomicLong>()
    private val pendingKvInvalidationFrames = ArrayDeque<MutableSet<Pair<SourceStateKind, String>>>()

    internal fun sourceKvEpoch(sourceId: String, kind: SourceStateKind): Long =
        sourceKvEpochs["${kind.name}:$sourceId"]?.get() ?: 0L

    internal fun recordSourceKvInvalidation(kind: SourceStateKind, sourceId: String) {
        if (sourceId.isBlank()) return
        val key = kind to sourceId
        if (writeLock.isHeldByCurrentThread && pendingKvInvalidationFrames.isNotEmpty()) {
            pendingKvInvalidationFrames.last().add(key)
        } else {
            sourceKvEpochs.computeIfAbsent("${kind.name}:$sourceId") { AtomicLong(0) }.incrementAndGet()
        }
    }

    fun setKindleChangeListener(listener: ((Set<KindleChangeSignal>) -> Unit)?) {
        kindleChangeListener = listener
    }

    internal fun recordKindleChange(signal: KindleChangeSignal) {
        if (writeLock.isHeldByCurrentThread && pendingKindleSignalFrames.isNotEmpty()) {
            pendingKindleSignalFrames.last().add(signal)
        } else {
            runCatching { kindleChangeListener?.invoke(setOf(signal)) }
        }
    }

    private val sqliteConfig = SQLiteConfig().apply {
        setJournalMode(SQLiteConfig.JournalMode.WAL)
        setSynchronous(SQLiteConfig.SynchronousMode.NORMAL)
        setBusyTimeout(10000)
        enforceForeignKeys(true)
    }

    init { Files.createDirectories(Path.of(path).toAbsolutePath().parent) }

    private fun createConnection(): Connection = sqliteConfig.createConnection("jdbc:sqlite:$path")

    private fun getWriteConnection(): Connection {
        var conn = _writeConnection
        if (conn == null || conn.isClosed) {
            conn = createConnection()
            _writeConnection = conn
        }
        return conn
    }

    internal fun <T> connect(block: (Connection) -> T): T {
        check(!isClosed) { "Database is closed" }
        var connection = readPool.poll()?.takeIf { !it.isClosed } ?: createConnection()
        return try {
            val result = block(connection)
            if (!isClosed && !connection.isClosed && readPool.size < maxPoolSize) {
                readPool.offer(connection)
            } else {
                runCatching { connection.close() }
            }
            result
        } catch (error: Throwable) {
            runCatching { connection.close() }
            if (error is java.sql.SQLException && !isClosed) {
                val fresh = createConnection()
                try {
                    val result = block(fresh)
                    if (!isClosed && !fresh.isClosed && readPool.size < maxPoolSize) {
                        readPool.offer(fresh)
                    } else {
                        runCatching { fresh.close() }
                    }
                    result
                } catch (retryError: Throwable) {
                    runCatching { fresh.close() }
                    throw retryError
                }
            } else {
                throw error
            }
        }
    }

    internal fun <T> write(block: (Connection) -> T): T {
        var signalsToEmit: Set<KindleChangeSignal> = emptySet()
        val result = writeLock.withLock {
            check(!isClosed) { "Database is closed" }
            val frame = mutableSetOf<KindleChangeSignal>()
            val kvFrame = mutableSetOf<Pair<SourceStateKind, String>>()
            pendingKindleSignalFrames.addLast(frame)
            pendingKvInvalidationFrames.addLast(kvFrame)
            var succeeded = false
            try {
                val value = block(getWriteConnection())
                succeeded = true
                value
            } finally {
                val finished = pendingKindleSignalFrames.removeLast()
                val finishedKv = pendingKvInvalidationFrames.removeLast()
                if (succeeded) {
                    if (finished.isNotEmpty()) {
                        if (pendingKindleSignalFrames.isEmpty()) {
                            signalsToEmit = finished
                        } else {
                            pendingKindleSignalFrames.last().addAll(finished)
                        }
                    }
                    if (finishedKv.isNotEmpty()) {
                        if (pendingKvInvalidationFrames.isEmpty()) {
                            // 仍在 writeLock 内立即递增 epoch，确保阻塞等待 writeLock 的旧 KV 写入一进锁即看到新 epoch
                            finishedKv.forEach { (kind, sourceId) ->
                                sourceKvEpochs.computeIfAbsent("${kind.name}:$sourceId") { AtomicLong(0) }.incrementAndGet()
                            }
                        } else {
                            pendingKvInvalidationFrames.last().addAll(finishedKv)
                        }
                    }
                }
            }
        }
        if (signalsToEmit.isNotEmpty()) {
            runCatching { kindleChangeListener?.invoke(signalsToEmit) }
        }
        return result
    }

    /** Keep publication, cursors and progress events atomic with bookshelf mutations. */
    internal fun <T> kindleTransaction(block: (Connection) -> T): T = writeTransaction(block)

    internal fun <T> writeTransaction(block: (Connection) -> T): T = write { connection ->
        check(connection.autoCommit) { "Nested database transaction" }
        connection.autoCommit = false
        try {
            block(connection).also { connection.commit() }
        } catch (error: Throwable) {
            connection.rollback()
            throw error
        } finally {
            connection.autoCommit = true
        }
    }

    override fun close() {
        if (isClosed) return
        isClosed = true
        writeLock.withLock {
            _writeConnection?.let { conn -> runCatching { conn.close() } }
            _writeConnection = null
        }
        while (true) {
            val conn = readPool.poll() ?: break
            runCatching { conn.close() }
        }
    }

    fun initialize(initialPassword: String?) = write { db ->
        db.createStatement().use { statement ->
            statement.execute("pragma journal_mode = wal")
            statement.executeUpdate("""
                create table if not exists app_user (
                  id integer primary key check (id = 1), password_hash text not null
                );
                create table if not exists session (
                  id text primary key, csrf_token text not null, expires_at integer not null
                );
                create table if not exists source (
                  id text primary key, name text not null, source_url text not null,
                  source_group text, enabled integer not null, is_js integer not null,
                  payload text not null, version integer not null, updated_at integer not null
                );
                create index if not exists source_name_idx on source(name);
                create index if not exists idx_source_name_nocase on source(name collate nocase);
                create table if not exists reading_progress (
                  source_id text not null, book_url text not null, chapter_url text not null,
                  chapter_index integer not null, position_started integer not null default 0,
                  updated_at integer not null,
                  primary key (source_id, book_url)
                );
                create table if not exists cover_cache (
                  cache_key text primary key, content_type text not null,
                  file_path text not null default ''
                );
                create table if not exists app_setting (
                  key text primary key, value text not null, updated_at integer not null
                );
                create table if not exists book_group (
                  id integer primary key autoincrement,
                  name text not null unique collate nocase,
                  sort_order integer not null default 0,
                  created_at integer not null
                );
                create index if not exists idx_book_group_sort on book_group(sort_order asc, id asc);
                create table if not exists bookmark (
                  id integer primary key autoincrement,
                  book_name text not null,
                  book_author text,
                  chapter_index integer not null default 0,
                  chapter_name text,
                  chapter_pos integer not null default 0,
                  book_text text,
                  content text,
                  created_at integer not null,
                  unique(book_name, book_author, chapter_index, chapter_pos)
                );
                create index if not exists idx_bookmark_book on bookmark(book_name, book_author);
                create table if not exists book_shelf (
                  source_id text not null, book_url text not null, name text not null,
                  author text, toc_url text not null, cover_url text, cover_key text,
                  last_read_at integer not null, completed integer not null default 0,
                  catalog_chapters integer not null default 0,
                  latest_chapter_title text, latest_chapter_time integer not null default 0,
                  last_check_time integer not null default 0, last_check_count integer not null default 0,
                  can_update integer not null default 1, update_error integer not null default 0,
                  alternate_sources text, group_name text,
                  book_kind text, variable text,
                  local_file_sha256 text, local_file_ext text,
                  local_file_size integer, local_delivery_mode text,
                  local_page_count integer,
                  primary key (source_id, book_url)
                );
                create index if not exists book_shelf_last_read_idx on book_shelf(last_read_at desc);
                create table if not exists book_content_cache (
                  source_id text not null, book_url text not null, chapter_url text not null,
                  title text, content text not null, cached_at integer not null,
                  raw_title text, raw_content text,
                  primary key (source_id, book_url, chapter_url)
                );
                create index if not exists book_content_cache_book_idx on book_content_cache(source_id, book_url);
                create table if not exists book_cache_status (
                  source_id text not null, book_url text not null, total_chapters integer not null default 0,
                  cached_chapters integer not null default 0, state text not null default 'idle',
                  last_error text, updated_at integer not null,
                  request_start_index integer, request_end_index integer, request_count integer,
                  chapter_concurrency integer not null default 9, automatic integer not null default 0,
                  primary key (source_id, book_url)
                );
                create table if not exists book_ignored_chapter (
                  source_id text not null,
                  book_url text not null,
                  chapter_url text not null,
                  title text,
                  reason text not null,
                  created_at integer not null,
                  primary key (source_id, book_url, chapter_url)
                );
                create table if not exists source_subscription (
                  id integer primary key autoincrement, url text not null unique,
                  enabled integer not null, created_at integer not null, updated_at integer not null,
                  last_success_at integer, last_attempt_at integer, last_error text,
                  last_imported integer not null default 0, content_hash text
                );
                create index if not exists source_subscription_enabled_idx on source_subscription(enabled);
                create table if not exists book_toc_cache (
                  source_id text not null, toc_url text not null, chapters_json text not null, updated_at integer not null,
                  primary key (source_id, toc_url)
                );
                create table if not exists book_toc_revision (
                  revision integer primary key autoincrement,
                  source_id text not null, toc_url text not null, unique(source_id, toc_url)
                );
                create trigger if not exists toc_revision_insert after insert on book_toc_cache begin
                  insert or replace into book_toc_revision(source_id, toc_url) values(new.source_id, new.toc_url);
                end;
                create trigger if not exists toc_revision_update after update on book_toc_cache begin
                  delete from book_toc_revision where source_id=old.source_id and toc_url=old.toc_url;
                  insert into book_toc_revision(source_id, toc_url) values(new.source_id, new.toc_url);
                end;
                create trigger if not exists toc_revision_delete after delete on book_toc_cache begin
                  delete from book_toc_revision where source_id=old.source_id and toc_url=old.toc_url;
                end;
                create table if not exists js_cache (
                  key text primary key,
                  value text not null,
                  deadline integer not null default 0
                );
                create table if not exists source_login_state (
                  source_id text primary key,
                  login_info text,
                  login_header text,
                  source_variable text,
                  source_kv text,
                  cookie_jar text,
                  updated_at integer not null
                );
                create table if not exists source_explore_state (
                  source_id text primary key,
                  info_map text not null default '{}',
                  updated_at integer not null
                );
                create table if not exists source_explore_cache (
                  source_id text primary key,
                  cache_key text not null,
                  kinds_json text not null,
                  updated_at integer not null
                );
                create table if not exists replace_rule (
                  id text primary key,
                  name text not null,
                  group_name text,
                  pattern text not null,
                  replacement text not null default '',
                  is_regex integer not null default 1,
                  scope text,
                  exclude_scope text,
                  scope_title integer not null default 0,
                  scope_content integer not null default 1,
                  is_enabled integer not null default 1,
                  sort_order integer not null default 0,
                  timeout_ms integer not null default 3000,
                  created_at integer not null,
                  updated_at integer not null
                );
                create index if not exists idx_replace_rule_enabled on replace_rule(is_enabled, sort_order asc);
                create index if not exists idx_replace_rule_group on replace_rule(group_name);
                -- ------------------------------------------------------------------
                -- 漫画链路（方案 E）：
                --   manga_chapter_cache = 章节图片清单 + 整章就绪度（L2 视图层）
                --   manga_image_cache   = 图片字节索引（L1 唯一副本 + GC 依据）
                -- 具体行为由漫画缓存实现统一维护。
                -- ------------------------------------------------------------------
                create table if not exists manga_chapter_cache (
                  source_id     text not null,
                  book_url      text not null,
                  chapter_url   text not null,
                  chapter_index integer not null default 0,
                  pinned        integer not null default 0,
                  images_json   text not null,
                  total         integer not null default 0,
                  ready         integer not null default 0,
                  skipped       integer not null default 0,
                  state         text not null default 'pending',
                  last_error    text,
                  created_at    integer not null,
                  updated_at    integer not null,
                  primary key (source_id, book_url, chapter_url)
                );
                create index if not exists idx_manga_chapter_state on manga_chapter_cache(source_id, book_url, state);
                create index if not exists idx_manga_chapter_pinned on manga_chapter_cache(pinned);
                create table if not exists manga_image_cache (
                  url_hash       text primary key,
                  cache_key      text not null default '',
                  source_id      text not null,
                  book_url       text not null,
                  chapter_url    text not null,
                  chapter_index  integer not null default 0,
                  segment_index  integer not null default 0,
                  upstream_url   text not null,
                  content_type   text not null default '',
                  byte_size      integer not null default 0,
                  width          integer,
                  height         integer,
                  state          text not null default 'pending',
                  last_error     text,
                  created_at     integer not null,
                  last_access_at integer not null,
                  file_path      text not null default ''
                );
                create index if not exists idx_manga_image_key on manga_image_cache(cache_key);
                create index if not exists idx_manga_image_book on manga_image_cache(source_id, book_url);
                create index if not exists idx_manga_image_chapter on manga_image_cache(source_id, book_url, chapter_url, segment_index);
                create index if not exists idx_manga_image_access on manga_image_cache(last_access_at asc);
                -- ------------------------------------------------------------------
                -- 有声书链路（方案 G2）：
                --   audio_cache = 音频字节索引（**URL 寻址**：key 可预测 ⇒ 前端直接拼 src，
                --                 不做内容寻址去重，按 URL 生成稳定 key）
                -- 没有"音频章节清单表"：整章就绪度由本表按 chapter_url 聚合即得（少一张表少一处漂移）。
                -- 具体行为由音频缓存实现统一维护。
                -- ------------------------------------------------------------------
                create table if not exists audio_cache (
                  cache_key      text primary key,
                  source_id      text not null,
                  book_url       text not null,
                  chapter_url    text not null,
                  chapter_index  integer not null default 0,
                  segment_index  integer not null default 0,
                  upstream_url   text not null,
                  headers_json   text,
                  content_type   text not null default '',
                  byte_size      integer not null default 0,
                  duration_ms    integer not null default 0,
                  state          text not null default 'pending',
                  last_error     text,
                  pinned         integer not null default 0,
                  listened       integer not null default 0,
                  created_at     integer not null,
                  last_access_at integer not null,
                  file_path      text not null default ''
                );
                -- 刻意**不是**唯一索引：书源换了某一段的地址时，新 key 会挂在同一个 segment_index 上，
                -- 唯一索引会让那次 upsert 直接抛异常（一次书源变更 ⇒ 整章打不开）。
                -- 排序/拼装只需要索引能加速，不需要唯一性。
                create index if not exists idx_audio_cache_segment on audio_cache(source_id, book_url, chapter_url, segment_index);
                create index if not exists idx_audio_cache_book on audio_cache(source_id, book_url);
                create index if not exists idx_audio_cache_state on audio_cache(state);
                create index if not exists idx_audio_cache_access on audio_cache(last_access_at asc);
                create index if not exists idx_audio_cache_pinned on audio_cache(pinned);
                -- ------------------------------------------------------------------
                -- 小说正文插图链路：
                --   illustration_cache = 插图字节索引（URL 寻址 + 章节内序号 + 落盘相对路径）
                -- 落盘在 <data>/images/（与漫画 <data>/comic/ 分开）。
                -- 序号来自**正文里的出现顺序**，首次登记后不再改写（保证「序号 ↔ 文件」单射）。
                -- 具体行为由插图缓存实现统一维护。
                -- ------------------------------------------------------------------
                create table if not exists illustration_cache (
                  url_hash       text primary key,
                  source_id      text not null,
                  book_url       text not null default '',
                  chapter_url    text not null default '',
                  chapter_index  integer not null default 0,
                  segment_index  integer not null default 0,
                  upstream_url   text not null,
                  content_type   text not null default '',
                  byte_size      integer not null default 0,
                  cache_key      text not null default '',
                  state          text not null default 'pending',
                  created_at     integer not null,
                  last_access_at integer not null,
                  file_path      text not null default ''
                );
                create index if not exists idx_illustration_chapter on illustration_cache(source_id, book_url, chapter_url, segment_index);
                create index if not exists idx_illustration_book on illustration_cache(source_id, book_url);
                -- ------------------------------------------------------------------
                -- RSS 订阅源体系（独立于 source / source_subscription）
                -- ------------------------------------------------------------------
                create table if not exists rss_source (
                  id text primary key,
                  source_url text not null unique,
                  source_name text not null,
                  source_group text,
                  source_icon text,
                  enabled integer not null default 1,
                  single_url integer not null default 0,
                  source_type integer not null default 0,
                  article_style integer not null default 0,
                  has_login integer not null default 0,
                  has_search integer not null default 0,
                  custom_order integer not null default 0,
                  last_update_time integer not null default 0,
                  payload text not null,
                  version integer not null default 1,
                  updated_at integer not null
                );
                create index if not exists idx_rss_source_order on rss_source(custom_order asc, source_name collate nocase asc);
                create index if not exists idx_rss_source_enabled on rss_source(enabled, custom_order asc);
                create table if not exists rss_source_login_state (
                  source_url text primary key,
                  login_info text,
                  login_header text,
                  source_variable text,
                  source_kv text,
                  cookie_jar text,
                  updated_at integer not null
                );
                create table if not exists rss_source_sort_cache (
                  source_url text primary key,
                  cache_key text not null,
                  sorts_json text not null,
                  updated_at integer not null
                );
                create table if not exists rss_article (
                  id text not null unique,
                  origin text not null,
                  link text not null,
                  sort text not null default '',
                  title text not null,
                  article_order integer not null default 0,
                  pub_date text,
                  description text,
                  content text,
                  image text,
                  group_name text not null default '默认分组',
                  variable text,
                  article_type integer not null default 0,
                  dur_pos integer not null default 0,
                  updated_at integer not null,
                  primary key (origin, link, sort)
                );
                create index if not exists idx_rss_article_feed on rss_article(origin, sort, article_order desc);
                create table if not exists rss_star (
                  id text not null unique,
                  origin text not null,
                  link text not null,
                  sort text not null default '',
                  title text not null,
                  star_time integer not null default 0,
                  pub_date text,
                  description text,
                  content text,
                  image text,
                  group_name text not null default '默认分组',
                  variable text,
                  article_type integer not null default 0,
                  dur_pos integer not null default 0,
                  primary key (origin, link)
                );
                create index if not exists idx_rss_star_group on rss_star(group_name collate nocase, star_time desc);
                create table if not exists rss_read_record (
                  id text not null unique,
                  record text primary key,
                  title text,
                  read_time integer,
                  read_flag integer not null default 1,
                  origin text not null default '',
                  sort text not null default '',
                  image text,
                  article_type integer not null default 0,
                  dur_pos integer not null default 0,
                  pub_date text
                );
                create index if not exists idx_rss_read_record_origin on rss_read_record(origin, read_time desc);
                create table if not exists rss_image_cache (
                  cache_key text primary key,
                  source_url text not null,
                  image_url text not null,
                  content_type text not null,
                  file_path text not null,
                  byte_size integer not null default 0,
                  etag text,
                  updated_at integer not null,
                  last_accessed_at integer not null
                );
                create index if not exists idx_rss_image_accessed on rss_image_cache(last_accessed_at asc);
            """.trimIndent())
        }
        migrateReadingProgress(db)
        migrateBookshelf(db)
        migrateSourceTable(db)
        migrateBookContentCache(db)
        migrateBookCacheStatus(db)
        migrateMangaImageCache(db)
        migrateCacheFilePaths(db)
        migrateRssTables(db)
        healLocalBookCacheStatus(db)
        val userExists = db.prepareStatement("select 1 from app_user where id = 1").use { it.executeQuery().next() }
        if (!userExists) {
            require(!initialPassword.isNullOrBlank()) { "首次启动必须提供 ADMIN_PASSWORD" }
            db.prepareStatement("insert into app_user(id, password_hash) values(1, ?)").use {
                it.setString(1, passwordHash(initialPassword))
                it.executeUpdate()
            }
        }
    }

    fun hasPassword(): Boolean = connect { db ->
        db.prepareStatement("select 1 from app_user where id = 1").use { it.executeQuery().next() }
    }

    fun verifyPassword(password: String): Boolean = connect { db ->
        db.prepareStatement("select password_hash from app_user where id = 1").use { query ->
            query.executeQuery().use { result -> result.next() && verifyPassword(result.getString(1), password) }
        }
    }

    fun resetPassword(password: String) = write { db ->
        db.prepareStatement("update app_user set password_hash = ? where id = 1").use {
            it.setString(1, passwordHash(password))
            it.executeUpdate()
        }
        db.createStatement().use { it.executeUpdate("delete from session") }
    }

    fun createSession(now: Long = System.currentTimeMillis()): UserSession {
        val id = secret(); val csrf = secret()
        write { db -> db.prepareStatement("insert into session(id, csrf_token, expires_at) values(?, ?, ?)").use {
            it.setString(1, id); it.setString(2, csrf); it.setLong(3, now + SESSION_TTL); it.executeUpdate()
        } }
        return UserSession(id)
    }

    fun csrfFor(session: UserSession, now: Long = System.currentTimeMillis()): String? = connect { db ->
        db.prepareStatement("select csrf_token from session where id = ? and expires_at > ?").use {
            it.setString(1, session.id); it.setLong(2, now); it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    fun hasValidCsrfToken(csrfToken: String, now: Long = System.currentTimeMillis()): Boolean = connect { db ->
        db.prepareStatement("select 1 from session where csrf_token = ? and expires_at > ?").use { stmt ->
            stmt.setString(1, csrfToken)
            stmt.setLong(2, now)
            stmt.executeQuery().use { rs -> rs.next() }
        }
    }

    fun deleteSession(session: UserSession) = write { db -> db.prepareStatement("delete from session where id = ?").use { it.setString(1, session.id); it.executeUpdate() } }


    fun getSetting(key: String): String? = connect { db ->
        db.prepareStatement("select value from app_setting where key=?").use {
            it.setString(1, key); it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    fun setSetting(key: String, value: String) = write { db ->
        db.prepareStatement("""insert into app_setting(key,value,updated_at) values(?,?,?)
            on conflict(key) do update set value=excluded.value,updated_at=excluded.updated_at""").use {
            it.setString(1, key); it.setString(2, value); it.setLong(3, System.currentTimeMillis()); it.executeUpdate()
        }
    }

    internal fun java.sql.ResultSet.readPositionMs(column: Int): Long? =
        (getObject(column) as? Number)?.toLong()

    // ------------------------------------------------------------------
    // 漫画链路 · 章节清单（L2）
    // ------------------------------------------------------------------


    internal fun java.sql.ResultSet.toSummary() = SourceSummary(
        id = getString(1),
        name = getString(2),
        url = getString(3),
        group = getString(4),
        enabled = getInt(5) == 1,
        isJsSource = getInt(6) == 1,
        hasLogin = getInt(9) == 1,
        updatedAt = getLong(7),
        version = getLong(8),
    )
    internal fun java.sql.ResultSet.toSubscription() = SourceSubscription(getLong("id"), getString("url"), getInt("enabled") == 1, getLong("created_at"), getLong("updated_at"), getLong("last_success_at").takeIf { !wasNull() }, getLong("last_attempt_at").takeIf { !wasNull() }, getString("last_error"), getInt("last_imported"), getString("content_hash"))
    internal fun java.sql.ResultSet.toReadingProgress(): ReadingProgress {
        val scrollPosition = getDouble(5)
        val positionMs = readPositionMs(7)
        return ReadingProgress(
            sourceId = getString(1),
            bookUrl = getString(2),
            chapterUrl = getString(3),
            chapterIndex = getInt(4),
            scrollPosition = scrollPosition,
            positionStarted = getInt(8) != 0 || scrollPosition > 0.0 || (positionMs ?: 0L) > 0L,
            updatedAt = getLong(6),
            positionMs = positionMs,
        )
    }

    // Android 的三个智能分组独立判断。单章书可以同时属于未读和已读。
    internal fun shelfReadingGroups(index: Int, positionStarted: Boolean, catalogChapters: Int) = ShelfReadingGroups(
        unread = index == 0 && !positionStarted,
        reading = catalogChapters > 0 && index > 0 && index < catalogChapters - 1,
        read = catalogChapters > 0 && index >= catalogChapters - 1,
    )

    internal fun java.sql.ResultSet.toShelf(): BookshelfItem {
        val altJson = getString(15)
        val altSources = if (!altJson.isNullOrBlank()) {
            runCatching { Json.decodeFromString<List<SearchResult>>(altJson) }.getOrDefault(emptyList())
        } else emptyList()
        val sourceId = getString(1)
        val bookUrl = getString(2)
        val rawState = getString(12)
        val rawError = getString(13)
        val isLocal = sourceId == LocalBookParser.LOC_BOOK_SOURCE_ID || bookUrl.startsWith("local://")
        val state = if (isLocal && rawState == "failed") "ready" else rawState
        val error = if (isLocal && rawState == "failed") null else rawError
        val chapterIndex = (getObject(7) as? Number)?.toInt()
        val scrollPosition = (getObject(8) as? Number)?.toDouble()
        val positionMs = (getObject(20) as? Number)?.toLong()
        val catalogChapters = getInt(21).coerceAtLeast(0)
        val positionStarted = getInt(22) != 0 || (scrollPosition ?: 0.0) > 0.0 || (positionMs ?: 0L) > 0L
        val readingGroups = shelfReadingGroups(chapterIndex ?: 0, positionStarted, catalogChapters)
        return BookshelfItem(
            sourceId = sourceId,
            bookUrl = bookUrl,
            name = getString(3),
            author = getString(4),
            tocUrl = getString(5),
            coverKey = getString(6),
            chapterIndex = chapterIndex,
            scrollPosition = scrollPosition,
            lastReadAt = getLong(9),
            cachedChapters = getInt(10),
            totalChapters = getInt(11),
            catalogChapters = catalogChapters,
            latestChapterTitle = getString(23)?.trim()?.takeIf { it.isNotEmpty() },
            latestChapterTime = getLong(24),
            lastCheckTime = getLong(25),
            lastCheckCount = getInt(26).coerceAtLeast(0),
            canUpdate = getInt(27) != 0,
            updateError = getInt(28) != 0,
            cacheState = state,
            cacheError = error,
            completed = getInt(14) != 0,
            isUnread = readingGroups.unread,
            isReading = readingGroups.reading,
            isReadFinished = readingGroups.read,
            alternateSources = altSources,
            groupName = runCatching { getString(16) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() },
            coverUrl = runCatching { getString(17) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() },
            // 本地书（issue #66）：列若为空（极老的数据、或迁移中途）仍按身份兜底成 `local`，
            // 保证前端四类角标与备份导出 `type=264` 不会因为"列没写"而退化成小说。
            bookKind = runCatching { getString(18) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                ?: if (isLocal) BookKind.LOCAL.wire else BookKind.NOVEL.wire,
            // 有声书的毫秒位置（文本/漫画恒为 null，语义不可混用）；导出行回、进度同步都用它
            positionMs = positionMs,
            variable = runCatching { getString(19) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() },
            localFileSha256 = runCatching { getString(29) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() },
            localFileExt = runCatching { getString(30) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() },
            localFileSize = runCatching { (getObject(31) as? Number)?.toLong() }.getOrNull(),
            localDeliveryMode = runCatching { getString(32) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() },
            localPageCount = runCatching { (getObject(33) as? Number)?.toInt() }.getOrNull()?.takeIf { it > 0 },
        )
    }

    // ------------------------------------------------------------------
    // 书籍变量（Legado `Book.variable` / `book.getVariable()`）
    //
    // 存储形态**逐字对齐开源阅读**（`legado-with-MD3` 的 `BaseBook`）：
    //   `variable` 列 = `GSON.toJson(variableMap)` ⇒ 一个 JSON 对象字符串，键值都是字符串。
    // 读取语义也对齐 `RuleDataInterface.getVariable()`：**键不存在返回空串**（不是 "null"）。
    // ------------------------------------------------------------------

    /** 原始 JSON（前端编辑弹窗与备份导出用）。行不存在 / 从未设置过 ⇒ null。 */

    private fun secret(): String = ByteArray(32).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
    private fun passwordHash(password: String): String {
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val digest = derive(password, salt, PBKDF2_ITERATIONS)
        return "pbkdf2-sha256$${PBKDF2_ITERATIONS}$${Base64.getEncoder().encodeToString(salt)}$${Base64.getEncoder().encodeToString(digest)}"
    }
    private fun verifyPassword(stored: String, password: String): Boolean {
        val parts = stored.split('$')
        if (parts.size != 4 || parts[0] != "pbkdf2-sha256") return false
        val iterations = parts[1].toIntOrNull() ?: return false
        return runCatching { MessageDigest.isEqual(derive(password, Base64.getDecoder().decode(parts[2]), iterations), Base64.getDecoder().decode(parts[3])) }.getOrDefault(false)
    }
    private fun derive(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, HASH_BITS)
        return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded } finally { spec.clearPassword() }
    }
    companion object {
        /**
         * 书籍变量里承载"自定义值"的键名。
         *
         * **对齐开源阅读**（`legado-with-MD3` 的 `BaseBook.putCustomVariable()`/`getCustomVariable()`）：
         * 那里把它做成一等公民，编辑 UI 也只编辑它。实测最常见的用途就是听书音色/朗读者
         * （`🍅大灰狼聚合` 源：`book.getVariable('custom')` 取音色编号）。
         */
        const val CUSTOM_VARIABLE_KEY = "custom"

        private const val SESSION_TTL = 30L * 24 * 60 * 60 * 1000
        /** 漫画章节清单的列顺序必须与 `toMangaChapter()` 的取值下标逐一对齐。 */
        private const val PBKDF2_ITERATIONS = 600_000
        private const val SALT_BYTES = 16
        private const val HASH_BITS = 256
    }
}

class VersionConflict : RuntimeException()

