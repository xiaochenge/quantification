package com.quantification.admin;

import com.quantification.service.LogArchiveService;
import com.quantification.service.LogArchiveService.RotateResult;
import java.io.IOException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 运维类手动入口（模块 10 的调试口）。
 *
 * <p>目前只有一个：手动触发一次日志归档。加这个口子的原因是**验证需要**——
 * 自动归档要等"启动 5 分钟后 + 满 7 天"，不手动触发的话，改完参数只能干等，
 * 没法确认权限、磁盘、压缩是否都正常。
 *
 * <p>与其它调试口一致：只做运维动作，不改配置、不下单、不动资金。
 */
@RestController
@RequestMapping("/api/admin/maintenance")
public class MaintenanceController {

    /** 日志归档服务。 */
    private final LogArchiveService logArchiveService;

    public MaintenanceController(LogArchiveService logArchiveService) {
        this.logArchiveService = logArchiveService;
    }

    /**
     * 立刻执行一次日志归档（判断规则与定时任务完全一致）。
     *
     * @return 归档结果；失败时把原因放进 {@code note}，不抛 500（便于在浏览器里直接看）
     */
    @PostMapping("/log-archive")
    public RotateResult logArchive() {
        try {
            return logArchiveService.rotate();
        } catch (IOException e) {
            return new RotateResult(0, 0, 0, 0, "归档失败：" + e.getMessage());
        }
    }
}
