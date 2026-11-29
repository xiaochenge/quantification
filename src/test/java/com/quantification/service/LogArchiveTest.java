package com.quantification.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link LogArchiveService} 的单元测试。
 *
 * <p><b>为什么重要</b>：日志归档会**截断一个正在被写入的文件**，写错就是丢日志或者丢整个文件：
 * <ul>
 *   <li>判断条件错 → 该归档的时候不归档（文件涨到几个 GB 把磁盘写满），
 *       或每轮都归档（产生一堆碎档）；</li>
 *   <li>顺序错（先截断后复制）→ 日志直接消失；</li>
 *   <li>清理条件错 → 把还在保留期内的归档删掉，或者永远不删。</li>
 * </ul>
 * 所以把"是否该归档""压缩后内容是否完整""过期判定"都钉死测出来。
 */
class LogArchiveTest {

    /** 与生产一致的时区，避免宿主机默认时区不同导致边界用例飘。 */
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static final long MB = 1024L * 1024L;

    @TempDir
    Path temp;

    @Test
    @DisplayName("第一次运行（还没有任何归档）且文件够大 → 归档")
    void firstRunArchives() {
        assertTrue(LogArchiveService.shouldArchive(
                LocalDateTime.now(ZONE), null, 10 * MB, 7, 5 * MB, 200 * MB));
    }

    @Test
    @DisplayName("距上次归档不足 7 天 → 不归档")
    void withinIntervalSkips() {
        LocalDateTime now = LocalDateTime.now(ZONE);
        assertFalse(LogArchiveService.shouldArchive(
                now, now.minusDays(2), 10 * MB, 7, 5 * MB, 200 * MB));
    }

    @Test
    @DisplayName("满 7 天 → 归档")
    void intervalReachedArchives() {
        LocalDateTime now = LocalDateTime.now(ZONE);
        assertTrue(LogArchiveService.shouldArchive(
                now, now.minusDays(7), 10 * MB, 7, 5 * MB, 200 * MB));
    }

    @Test
    @DisplayName("文件小于最小体积 → 不归档（即使早就到期）")
    void tooSmallSkips() {
        LocalDateTime now = LocalDateTime.now(ZONE);
        assertFalse(LogArchiveService.shouldArchive(
                now, now.minusDays(30), 1 * MB, 7, 5 * MB, 200 * MB));
    }

    @Test
    @DisplayName("超过尺寸上限 → 立即归档，不等间隔")
    void oversizedArchivesImmediately() {
        LocalDateTime now = LocalDateTime.now(ZONE);
        assertTrue(LogArchiveService.shouldArchive(
                now, now.minusHours(1), 250 * MB, 7, 5 * MB, 200 * MB));
    }

    @Test
    @DisplayName("空文件 → 不归档")
    void emptyFileSkips() {
        assertFalse(LogArchiveService.shouldArchive(
                LocalDateTime.now(ZONE), null, 0L, 7, 5 * MB, 200 * MB));
    }

    @Test
    @DisplayName("归档 = 内容完整压进 gz + 原文件被截断为 0")
    void archiveGzipsAndTruncates() throws IOException {
        Path log = temp.resolve("app.out.log");
        String content = "第一行日志\nsecond line\n";
        Files.writeString(log, content, StandardCharsets.UTF_8);
        Path archiveDir = temp.resolve("archive");
        Files.createDirectories(archiveDir);

        long copied = LogArchiveService.archiveFile(log, archiveDir,
                LocalDateTime.of(2026, 11, 29, 19, 30));

        assertEquals(content.getBytes(StandardCharsets.UTF_8).length, copied, "复制的字节数应等于原文件大小");
        assertEquals(0L, Files.size(log), "归档后原文件必须被截断为 0，否则会一直变大");
        Path gz = archiveDir.resolve("app.out.log.20261129-193000.gz");
        assertTrue(Files.exists(gz), "归档文件应按 原文件名.时间戳.gz 命名");
        assertEquals(content, gunzip(gz), "归档内容必须与原文件逐字节一致");
        assertFalse(Files.exists(archiveDir.resolve("app.out.log.20261129-193000.gz.tmp")),
                "临时文件必须被改名掉，不能残留");
    }

    @Test
    @DisplayName("清理：过期归档删除，未过期保留，非归档文件不碰")
    void pruneRemovesOnlyExpiredArchives() throws IOException {
        Path archiveDir = temp.resolve("archive");
        Files.createDirectories(archiveDir);
        LocalDateTime now = LocalDateTime.now(ZONE);

        Path expired = archiveDir.resolve("app.out.log.20260101-000000.gz");
        Files.writeString(expired, "old");
        Files.setLastModifiedTime(expired,
                FileTime.from(Instant.now().minus(100, ChronoUnit.DAYS)));

        Path fresh = archiveDir.resolve("app.out.log.20261128-000000.gz");
        Files.writeString(fresh, "new");
        Files.setLastModifiedTime(fresh,
                FileTime.from(Instant.now().minus(1, ChronoUnit.DAYS)));

        Path unrelated = archiveDir.resolve("说明.txt");
        Files.writeString(unrelated, "别删我");

        int removed = LogArchiveService.prune(archiveDir, now, 90);

        assertEquals(1, removed);
        assertFalse(Files.exists(expired), "超过 90 天的归档应被删除");
        assertTrue(Files.exists(fresh), "保留期内的归档必须留着");
        assertTrue(Files.exists(unrelated), "归档目录里的其它文件不能被误删");
    }

    @Test
    @DisplayName("最新归档时间取归档文件里最新的那个（跨重启判断间隔靠它）")
    void latestArchiveTimePicksNewest() throws IOException {
        Path archiveDir = temp.resolve("archive");
        Files.createDirectories(archiveDir);

        Path older = archiveDir.resolve("app.out.log.20261120-000000.gz");
        Files.writeString(older, "a");
        Files.setLastModifiedTime(older, FileTime.from(Instant.now().minus(9, ChronoUnit.DAYS)));

        Path newer = archiveDir.resolve("app.out.log.20261128-000000.gz");
        Files.writeString(newer, "b");
        Files.setLastModifiedTime(newer, FileTime.from(Instant.now().minus(1, ChronoUnit.DAYS)));

        LocalDateTime latest = LogArchiveService.latestArchiveTime(archiveDir);

        assertTrue(latest != null && latest.isAfter(LocalDateTime.now(ZONE).minusDays(3)),
                "应取到最近一条归档的时间");
    }

    @Test
    @DisplayName("目录还不存在时取最新归档时间 → null（不抛异常）")
    void latestArchiveTimeOnMissingDir() {
        assertNull(LogArchiveService.latestArchiveTime(temp.resolve("nope")));
    }

    /** 解压 gz 为文本，用于校验归档内容。 */
    private static String gunzip(Path gz) throws IOException {
        try (InputStream in = new GZIPInputStream(Files.newInputStream(gz))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
