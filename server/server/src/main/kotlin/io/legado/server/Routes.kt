package io.legado.server

import io.ktor.server.application.log
import io.ktor.server.routing.Route
import io.ktor.server.routing.application
import io.ktor.server.routing.route
import java.nio.file.Path

internal class ApiRouteContext(
    val database: Database,
    val auth: AuthService,
    val runner: RuleRunner,
    val coverCache: CoverCache,
    val subscriptions: SubscriptionService,
    val bookCache: BookCacheService,
    val localBooksDirectory: Path,
    val localBookImport: LocalBookImportService,
    val progressSync: BookProgressSync,
    val webDavStorage: WebDavStorage,
    val imageCache: ImageCache,
    val mangaImageFetcher: MangaImageFetcher,
    val mangaPrefetch: MangaPrefetchService?,
    val audioCache: AudioCache,
    val audioFetcher: AudioFetcher,
    val audioPrefetch: AudioPrefetchService?,
    val illustrationCache: IllustrationCache?,
    val bookExport: BookExportService,
    val coverSelfHeal: CoverSelfHeal?,
    val kindleSync: KindleSyncService?,
    val browserRuntime: BrowserRuntime?,
    val bookshelfRefresh: BookshelfRefreshService,
    val webView: WebViewProxy,
    val networkImport: NetworkSourceImport,
    val rssFeed: RssFeedService,
)

fun Route.apiRoutes(
    database: Database,
    auth: AuthService,
    runner: RuleRunner,
    coverCache: CoverCache,
    subscriptions: SubscriptionService,
    bookCache: BookCacheService,
    localBooksDirectory: Path = Path.of(".data/local_books"),
    progressSync: BookProgressSync = BookProgressSync(Path.of(".data/webdav"), database),
    /**
     * WebDAV 存储区，用于「从 WebDAV 导入书籍」。
     *
     * 默认从 [progressSync] 所在的 webdav 根推导，保持与 WebDAV 服务端同一目录。
     */
    webDavStorage: WebDavStorage = WebDavStorage(Path.of(".data/webdav")),
    /** 漫画图片的 L1 字节缓存（方案 E · P1）。 */
    imageCache: ImageCache,
    /** 漫画图片抓取收口（全局限流 + 书源头 + Referer/Cookie + SSRF）。 */
    mangaImageFetcher: MangaImageFetcher,
    /** 漫画图片后台预取（方案 E · P2）。可为 null ⇒ 视为关闭。 */
    mangaPrefetch: MangaPrefetchService? = null,
    /** 有声书音频的 L1 字节缓存（方案 G2 ·  / ）。 */
    audioCache: AudioCache,
    /** 有声书音频抓取收口（全局 Semaphore(3) + 单 host 1 + 流式落盘 + SSRF）。 */
    audioFetcher: AudioFetcher,
    /** 音频后台批量缓存（方案 G2 · G5）。可为 null ⇒ 视为关闭。 */
    audioPrefetch: AudioPrefetchService? = null,
    /**
     * 小说正文插图的落盘缓存（`<data>/images/`，）。
     *
     * 可为 null ⇒ 插图代理路由关闭。
     */
    illustrationCache: IllustrationCache? = null,
    /** 书架 TXT/EPUB 导出任务（异步补齐正文并按需写入最终文件）。 */
    bookExport: BookExportService,
    /**
     * 封面常驻自愈（[CoverSelfHeal]）。可为 null ⇒ 手动触发路由关闭
     * 定时巡检在 `Application` 里另有一份接线。
     */
    coverSelfHeal: CoverSelfHeal? = null,
    kindleSync: KindleSyncService? = null,
    browserRuntime: BrowserRuntime? = null,
    bookshelfRefresh: BookshelfRefreshService,
    rssFeed: RssFeedService? = null,
    localBookImport: LocalBookImportService? = null,
) {
    val effectiveLocalBookImport = localBookImport ?: LocalBookImportService(localBooksDirectory, coverCache, database)
    val effectiveRssFeed = rssFeed ?: RssFeedService(
        database = database,
        runner = runner,
        imageCache = RssImageCache(coverCache.let { localBooksDirectory.resolveSibling("rss_images") }, database, runner),
    )
    val ctx = ApiRouteContext(
        database = database,
        auth = auth,
        runner = runner,
        coverCache = coverCache,
        subscriptions = subscriptions,
        bookCache = bookCache,
        localBooksDirectory = localBooksDirectory,
        localBookImport = effectiveLocalBookImport,
        progressSync = progressSync,
        webDavStorage = webDavStorage,
        imageCache = imageCache,
        mangaImageFetcher = mangaImageFetcher,
        mangaPrefetch = mangaPrefetch,
        audioCache = audioCache,
        audioFetcher = audioFetcher,
        audioPrefetch = audioPrefetch,
        illustrationCache = illustrationCache,
        bookExport = bookExport,
        coverSelfHeal = coverSelfHeal,
        kindleSync = kindleSync,
        browserRuntime = browserRuntime,
        bookshelfRefresh = bookshelfRefresh,
        webView = WebViewProxy(database),
        networkImport = NetworkSourceImport(database, log = { message -> application.log.info(message) }),
        rssFeed = effectiveRssFeed,
    )
    route("/api") {
        registerSourceRoutes(ctx)
        registerExploreRoutes(ctx)
        registerRssRoutes(ctx)
        registerMediaRoutes(ctx)
        registerBookshelfRoutes(ctx)
        registerVerificationRoutes(ctx)
    }
}
