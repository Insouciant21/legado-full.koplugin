# Legado Server for KOReader

将 Legado Server 的书架和阅读记录同步到已越狱的 Kindle，并使用 KOReader 负责最终阅读。

项目主要面向 Kindle Paperwhite 4，当前 Kindle 侧以文本书为主。

## 功能特性

- 通过 WebUI 管理书源、书架和缓存任务。
- 将完整缓存的书籍生成 EPUB 并同步到 Kindle。
- 支持章节目录、断点续读、增量同步和进度冲突处理。
- 清理章节内容后交给 KOReader 排版。
- 漫画阅读暂由 WebUI 提供，当前不发布到 Kindle。

## 构建和安装

在 Linux 或 macOS 环境准备 zip 和 msgfmt，然后执行：

    make plugin-server-zip

构建完成后会生成：

    dist/legado-server.koplugin.zip

将生成的 ZIP 复制到 Kindle 的 /mnt/us/，解压到 KOReader 的插件目录：

    mkdir -p /mnt/us/koreader/plugins
    unzip -o /mnt/us/legado-server.koplugin.zip -d /mnt/us/koreader/plugins

也可以直接将完整的 legado-server.koplugin 目录复制到：

    /mnt/us/koreader/plugins/legado-server.koplugin/

重启 KOReader 后，在 Legado server 菜单中使用插件。

## 开始阅读

1. 在 WebUI 的 Kindle 设备页创建设备配对码。
2. 打开 Kindle 上的 Legado server，完成配对。
3. 在 WebUI 将书加入书架，等待完整缓存和自动上架。
4. Kindle 同步完成后，从我的书架打开书籍。

## 相关项目

- legado-with-MD3：Android 客户端及备份格式参考。
