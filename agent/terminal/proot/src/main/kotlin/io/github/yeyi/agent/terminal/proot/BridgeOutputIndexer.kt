package io.github.yeyi.agent.terminal.proot

import android.content.Context
import android.media.MediaScannerConnection
import android.os.FileObserver
import io.github.yeyi.agent.log.LoggingTagged
import java.io.File

/**
 * 桥接产物索引器：让命令在 proot guest 内写入桥接目录的产物进入 MediaStore，
 * 从而在系统文件管理器 / 分享面板可见。
 *
 * 背景：proot guest 内进程写文件不经过任何 Android API，不会触发 MediaScanner；
 * bind 落盘的文件物理存在但可能不被文件管理器索引。
 *
 * 策略：
 * - 主路径：常驻 [FileObserver] 递归监听桥接目录的 CREATE|CLOSE_WRITE，写入即 scan（事件驱动）。
 * - 校验路径：每次 exec 返回后 [rescanIncremental] 对比快照，补扫遗漏事件（应对 inotify 溢出）。
 *
 * @param outDirProvider 桥接产物目录（宿主真实路径），null 表示存储不可用（无权限）。
 */
public class BridgeOutputIndexer(
    private val context: Context,
    private val outDirProvider: () -> File?,
) {
    private val log = LoggingTagged("agent.terminal.proot.BridgeOutputIndexer")

    private val observers = HashMap<String, FileObserver>()

    /** 桥接目录内已知文件的相对路径 → lastModified 快照，用于增量补扫。 */
    private val snapshot = HashMap<String, Long>()
    private val snapshotLock = Any()

    /** 确保常驻 observer 已启动（幂等）。桥接目录须已存在。 */
    @Synchronized
    public fun ensureWatching() {
        if (observers.isNotEmpty()) return
        val outDir = outDirProvider() ?: return
        if (!outDir.isDirectory) return
        watchDirectoryTree(outDir)
        // 启动时先扫描已有产物，覆盖 app 重启前已落盘但尚未进入 MediaStore 的文件。
        scanFiles(collectFiles(outDir))
        refreshSnapshot(outDir)
    }

    /**
     * exec 返回后调用：对比快照，只对新增 / mtime 变更的文件补扫。
     * 绝大多数无产物的 exec，快照不变，零 scan。
     *
     * @return 新增/变更文件的宿主绝对路径列表，供调用方附加到执行结果。
     */
    public fun rescanIncremental(): List<String> {
        val outDir = outDirProvider() ?: return emptyList()
        if (!outDir.isDirectory) return emptyList()
        val changed = mutableListOf<File>()
        val current = collectFiles(outDir)
        synchronized(snapshotLock) {
            for (f in current) {
                val key = relativeKey(outDir, f)
                val prev = snapshot[key]
                if (prev == null || prev != f.lastModified()) {
                    changed.add(f)
                    snapshot[key] = f.lastModified()
                }
            }
        }
        if (changed.isNotEmpty()) {
            log.info("bridge out incremental rescan: ${changed.size} file(s)")
            scanFiles(changed)
        }
        return changed.map { it.absolutePath }
    }

    /** 对已交付的确定路径做 MediaStore 扫描。 */
    public fun scanDelivered(paths: List<String>) {
        scanFiles(paths.map(::File).filter { it.isFile })
    }

    @Synchronized
    private fun watchDirectoryTree(root: File) {
        for (dir in collectDirectories(root)) {
            watchDirectory(dir)
        }
    }

    private fun watchDirectory(dir: File) {
        val key = dir.absolutePath
        if (observers.containsKey(key)) return
        val mask = FileObserver.CREATE or FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO
        val observer = object : FileObserver(dir, mask) {
            override fun onEvent(event: Int, path: String?) {
                if (path != null) {
                    val f = File(dir, path)
                    if (f.isDirectory) watchDirectoryTree(f)
                    scanFiles(collectFiles(f))
                }
            }
        }
        observer.startWatching()
        observers[key] = observer
        log.info("bridge out observer started: $key")
    }

    private fun refreshSnapshot(outDir: File) {
        val current = collectFiles(outDir)
        synchronized(snapshotLock) {
            snapshot.clear()
            for (f in current) snapshot[relativeKey(outDir, f)] = f.lastModified()
        }
    }

    /** 触发 MediaStore 索引。scan 失败不伪造成功，仅记 warn（文件已物理落盘，不影响功能）。 */
    private fun scanFiles(files: List<File>) {
        if (files.isEmpty()) return
        val paths = files.map { it.absolutePath }.toTypedArray()
        try {
            MediaScannerConnection.scanFile(context, paths, null) { path, uri ->
                log.info("scanned into MediaStore: $path -> $uri")
            }
        } catch (e: Exception) {
            log.warn("MediaScanner scanFile failed (${paths.size} files): ${e.message}")
        }
    }

    public companion object {
        /** 递归收集 file 下所有目录；传入普通文件时返回空列表。 */
        public fun collectDirectories(file: File): List<File> {
            if (!file.isDirectory) return emptyList()
            return file.walkTopDown()
                .filter { it.isDirectory }
                .toList()
        }

        /** 递归收集 file 下所有普通文件；传入普通文件时返回单元素列表。 */
        public fun collectFiles(file: File): List<File> {
            if (file.isFile) return listOf(file)
            if (!file.isDirectory) return emptyList()
            return file.walkTopDown()
                .filter { it.isFile }
                .toList()
        }

        public fun relativeKey(root: File, file: File): String =
            root.toPath().relativize(file.toPath()).toString()
    }
}
