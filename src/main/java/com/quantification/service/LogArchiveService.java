package com.quantification.service;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.zip.GZIPOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 日志归档（运维）：把 {@code logs/app.out.log} / {@code app.err.log} 定期压缩归档，并清理过期归档。
 *
 * <p><b>为什么需要它</b>：这两个文件不是 logback 写的，而是 launchd 把进程的 stdout / stderr
 * 直接重定向过去的（见 {@code deploy/com.quantification.app.plist}）。launchd 只负责"打开并追加"，
 * 没有任何滚动策略——所以文件会一直变大，长期运行几个月后单文件能到几个 GB，
 * 既占磁盘也拖慢 {@code tail -f} 和日志排查。
 *
 * <p><b>为什么必须"复制 + 原地截断"，不能"改名"</b>：文件被 launchd 以追加方式持有打开状态，
 * 改名只是把目录项换掉，进程的 fd 仍然指向**同一个 inode**——于是后续所有日志会继续写进
 * 那个"已经改名为归档"的文件，新的 {@code app.out.log} 反而永远不会出现。
 * 所以正确做法是：把内容复制进 gz → 再把原文件截断为 0（追加模式的文件句柄会从新的文件末尾继续写）。
 *
 * <p><b>为什么节奏是"每小时检查、每 7 天真正归档"</b>：只靠 {@code fixedDelay=7天} 不够可靠——
 * 程序每次重启都会重置计时，而重启是这个项目的常态（改配置就要重启）。
 * 所以改成每小时醒一次，用"归档目录里最新文件的修改时间"判断距上次归档多久，
 * 这个判断**跨重启依然有效**（不依赖内存状态）。
 *
 * <p><b>已知代价</b>：复制与截断之间有一个毫秒级窗口，这期间写入的日志会随截断一起丢失。
 * 这是 copytruncate 方式的固有代价，换来的是"不需要重启程序就能回收日志"。
 * 另外还有尺寸兜底（{@code max-size-mb}）：单个文件超过上限会立即归档，不用等满 7 天。
 *
 * <p>配置见 {@code application.yml} 的 {@code log-archive} 段。
 */
@Service
public class LogArchiveService {

    private static final Logger log = LoggerFactory.getLogger(LogArchiveService.class);

    /** 全项目统一时区。 */
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    /** 归档文件名里的时间戳格式：{@code 20261129-193000}。 */
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    /** 归档文件后缀。 */
    private static final String ARCHIVE_SUFFIX = ".gz";

    /** 未写完的归档（崩溃残留）后缀，超过 1 天就删掉。 */
    private static final String TEMP_SUFFIX = ".gz.tmp";

    /** 复制用的缓冲区大小（64KB）：流式处理，内存占用与文件大小无关。 */
    private static final int BUFFER_SIZE = 64 * 1024;

    /** 是否启用。 */
    private final boolean enabled;

    /** 日志所在目录（相对工作目录，launchd 的 WorkingDirectory 就是仓库根）。 */
    private final String logDir;

    /** 要归档的文件名（逗号分隔）。 */
    private final String files;

    /** 归档目录。 */
    private final String archiveDir;

    /** 常规归档间隔（天）。 */
    private final int intervalDays;

    /** 归档保留天数。 */
    private final int retentionDays;

    /** 小于这个大小的文件不归档（避免产生一堆毫无意义的空档）。 */
    private final long minBytes;

    /** 超过这个大小的文件立即归档，不等间隔。 */
    private final long maxBytes;

    public LogArchiveService(@Value("${log-archive.enabled:true}") boolean enabled,
                             @Value("${log-archive.log-dir:logs}") String logDir,
                             @Value("${log-archive.files:app.out.log,app.err.log}") String files,
                             @Value("${log-archive.archive-dir:logs/archive}") String archiveDir,
                             @Value("${log-archive.interval-days:7}") int intervalDays,
                             @Value("${log-archive.retention-days:90}") int retentionDays,
                             @Value("${log-archive.min-size-mb:5}") long minSizeMb,
                             @Value("${log-archive.max-size-mb:200}") long maxSizeMb) {
        this.enabled = enabled;
        this.logDir = logDir;
        this.files = files;
        this.archiveDir = archiveDir;
        this.intervalDays = intervalDays;
        this.retentionDays = retentionDays;
        this.minBytes = minSizeMb * 1024L * 1024L;
        this.maxBytes = maxSizeMb * 1024L * 1024L;
    }

    /**
     * 定期检查一次（默认启动 5 分钟后，之后每小时一次）。
     *
     * <p>是否真的归档由 {@link #shouldArchive} 决定，所以"每小时跑"不会变成"每小时归档"。
     * 任何异常都只记日志、下个周期继续——归档失败绝不能影响交易主流程。
     */
    @Scheduled(initialDelayString = "${log-archive.initial-delay-ms:300000}",
               fixedDelayString = "${log-archive.check-interval-ms:3600000}")
    public void scheduledRotate() {
        if (!enabled) {
            return;
        }
        try {
            RotateResult result = rotate();
            if (result.archived() > 0 || result.pruned() > 0) {
                log.info("日志归档完成：归档 {} 个文件（回收 {} 字节），清理过期归档 {} 个",
                        result.archived(), result.reclaimedBytes(), result.pruned());
            }
        } catch (Exception e) {
            // 归档失败（权限、磁盘满、文件被占用）不能让定时任务链路挂掉
            log.warn("日志归档失败（忽略，下个周期继续）：{}", e.getMessage());
        }
    }

    /**
     * 执行一次归档：逐个文件判断是否需要归档，最后清理过期归档。
     *
     * @return 本次结果（归档数 / 跳过数 / 清理数 / 回收字节数）
     * @throws IOException 目录或文件读写失败（由调用方兜住）
     */
    public RotateResult rotate() throws IOException {
        Path dir = Path.of(logDir);
        if (!Files.isDirectory(dir)) {
            return new RotateResult(0, 0, 0, 0, "日志目录不存在：" + dir.toAbsolutePath());
        }
        Path archive = Path.of(archiveDir);
        Files.createDirectories(archive);

        LocalDateTime now = LocalDateTime.now(ZONE);
        // 上一轮归档时间从归档文件的修改时间推断，跨重启依然有效
        LocalDateTime lastArchive = latestArchiveTime(archive);

        int archived = 0;
        int skipped = 0;
        long reclaimed = 0;
        for (String name : fileNames()) {
            Path file = dir.resolve(name);
            if (!Files.isRegularFile(file)) {
                skipped++;
                continue;
            }
            long size = Files.size(file);
            if (!shouldArchive(now, lastArchive, size, intervalDays, minBytes, maxBytes)) {
                skipped++;
                continue;
            }
            long copied = archiveFile(file, archive, now);
            archived++;
            reclaimed += copied;
            // 同一轮里多个文件共用一个"最近归档时间"，避免第二个文件因为时间戳相同被反复判断
            lastArchive = now;
            log.info("已归档 {}（{} 字节 → {}）", file, copied, archive);
        }

        int pruned = prune(archive, now, retentionDays);
        return new RotateResult(archived, skipped, pruned, reclaimed, "");
    }

    /**
     * 判断某个日志文件此刻是否该归档（纯函数，便于单测）。
     *
     * <p>三种触发条件，命中任一即归档：
     * <ol>
     *   <li><b>尺寸兜底</b>：文件已达到 {@code maxBytes}，不等间隔（防止单个文件失控）；</li>
     *   <li><b>首次运行</b>：归档目录里还没有任何归档，且文件已达到最小体积；</li>
     *   <li><b>到期</b>：距上次归档已满 {@code intervalDays} 天。</li>
     * </ol>
     * 文件为空、或小于最小体积且未超上限时，一律不归档。
     *
     * @param now        当前时间
     * @param lastArchive 上次归档时间；null 表示还没有任何归档
     * @param sizeBytes  文件当前字节数
     * @param intervalDays 常规归档间隔（天）；&le;0 表示每次都归档
     * @param minBytes   触发归档的最小文件体积（字节）
     * @param maxBytes   尺寸兜底阈值（字节）；&le;0 表示不启用
     * @return true = 应该归档
     */
    static boolean shouldArchive(LocalDateTime now, LocalDateTime lastArchive, long sizeBytes,
                                 int intervalDays, long minBytes, long maxBytes) {
        if (sizeBytes <= 0) {
            return false;   // 空文件没有归档价值
        }
        if (maxBytes > 0 && sizeBytes >= maxBytes) {
            return true;    // 尺寸兜底优先于间隔
        }
        if (sizeBytes < minBytes) {
            return false;   // 太小，攒着
        }
        if (intervalDays <= 0) {
            return true;
        }
        if (lastArchive == null) {
            return true;    // 第一次运行
        }
        return !now.isBefore(lastArchive.plusDays(intervalDays));
    }

    /**
     * 把日志文件压缩进归档目录，随后把原文件截断为 0。
     *
     * <p>顺序必须是"先复制、后截断"：反过来会丢掉复制期间新写入的内容。
     * 先写到 {@code .gz.tmp}，成功后改名，避免中途崩溃留下一个坏掉的归档（会被当成正常归档）。
     *
     * @param file       日志文件
     * @param archiveDir 归档目录
     * @param now        归档时间（用于文件名）
     * @return 实际复制并打包的字节数
     * @throws IOException 读写失败
     */
    static long archiveFile(Path file, Path archiveDir, LocalDateTime now) throws IOException {
        String base = file.getFileName().toString();
        String stamp = now.format(STAMP);
        Path target = archiveDir.resolve(base + "." + stamp + ARCHIVE_SUFFIX);
        Path temp = archiveDir.resolve(base + "." + stamp + ARCHIVE_SUFFIX + ".tmp");

        long copied = 0;
        try (FileChannel in = FileChannel.open(file, StandardOpenOption.READ);
             OutputStream raw = Files.newOutputStream(temp,
                     StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                     StandardOpenOption.WRITE);
             GZIPOutputStream gzip = new GZIPOutputStream(raw, BUFFER_SIZE)) {
            ByteBuffer buffer = ByteBuffer.allocate(BUFFER_SIZE);
            int read;
            while ((read = in.read(buffer)) > 0) {
                // 直接写底层数组的 [0, read)：省一次数组拷贝，内存占用恒定
                gzip.write(buffer.array(), 0, read);
                buffer.clear();
                copied += read;
            }
            gzip.finish();
        }
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);

        // 关键：原地截断。不能改名——launchd 持有的 fd 跟着 inode 走，改名会让日志写进归档文件
        try (FileChannel out = FileChannel.open(file, StandardOpenOption.WRITE)) {
            out.truncate(0);
        }
        return copied;
    }

    /**
     * 清理过期归档（以及超过 1 天的半成品）。
     *
     * @param archiveDir   归档目录
     * @param now          当前时间
     * @param retentionDays 保留天数
     * @return 删除的文件数
     * @throws IOException 目录读取失败
     */
    static int prune(Path archiveDir, LocalDateTime now, int retentionDays) throws IOException {
        if (!Files.isDirectory(archiveDir)) {
            return 0;
        }
        List<Path> entries;
        try (var stream = Files.list(archiveDir)) {
            entries = stream.toList();
        }
        int removed = 0;
        for (Path entry : entries) {
            String name = entry.getFileName().toString();
            boolean isArchive = name.endsWith(ARCHIVE_SUFFIX);
            boolean isTemp = name.endsWith(TEMP_SUFFIX);
            if (!isArchive && !isTemp) {
                continue;
            }
            // 半成品只留 1 天（正常情况下一轮内就会被改名或清理）
            int keepDays = isTemp ? 1 : retentionDays;
            FileTime modified = modifiedTime(entry);
            if (modified != null && expired(now, modified, keepDays)) {
                if (Files.deleteIfExists(entry)) {
                    removed++;
                    log.info("删除过期日志归档 {}（保留 {} 天）", entry.getFileName(), keepDays);
                }
            }
        }
        return removed;
    }

    /**
     * 判断某个文件的修改时间是否已超过保留期（纯函数，便于单测）。
     *
     * @param now           当前时间
     * @param modified      文件修改时间
     * @param retentionDays 保留天数
     * @return true = 已过期，应删除
     */
    static boolean expired(LocalDateTime now, FileTime modified, int retentionDays) {
        if (modified == null) {
            return false;
        }
        LocalDateTime time = LocalDateTime.ofInstant(modified.toInstant(), ZONE);
        return !now.isBefore(time.plusDays(retentionDays));
    }

    /**
     * 取归档目录里最新一个归档的时间（按修改时间），用于判断"距上次归档多久"。
     *
     * @param archiveDir 归档目录
     * @return 最新归档时间；没有归档时返回 null
     */
    static LocalDateTime latestArchiveTime(Path archiveDir) {
        if (!Files.isDirectory(archiveDir)) {
            return null;
        }
        try (var stream = Files.list(archiveDir)) {
            return stream.filter(p -> p.getFileName().toString().endsWith(ARCHIVE_SUFFIX))
                    .map(LogArchiveService::modifiedTime)
                    .filter(java.util.Objects::nonNull)
                    .map(time -> LocalDateTime.ofInstant(time.toInstant(), ZONE))
                    .max(Comparator.naturalOrder())
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    /** @return 文件修改时间；取不到返回 null（不让单个坏文件打断整轮归档） */
    private static FileTime modifiedTime(Path path) {
        try {
            return Files.getLastModifiedTime(path);
        } catch (IOException e) {
            return null;
        }
    }

    /** @return 配置里要归档的文件名列表（去掉空白项） */
    private List<String> fileNames() {
        return java.util.Arrays.stream(files.split(","))
                .map(String::trim)
                .filter(name -> !name.isEmpty())
                .toList();
    }

    /**
     * 一次归档的执行结果。
     *
     * @param archived        归档的文件数
     * @param skipped         跳过的文件数（不存在、太小、未到期）
     * @param pruned          清理的过期归档数
     * @param reclaimedBytes  本次归档回收的字节数（原文件被截断掉的部分）
     * @param note            备注（比如目录不存在）
     */
    public record RotateResult(int archived, int skipped, int pruned, long reclaimedBytes, String note) {
    }
}
