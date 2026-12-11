package com.quantification.astock.service;

import com.quantification.astock.mapper.AstockHoldingMapper;
import com.quantification.astock.mapper.AstockHoldingMapper.HoldingRow;
import com.quantification.astock.mapper.AstockPoolEventMapper;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 持仓管理（表 {@code astock_holding}）。
 *
 * <p><b>为什么需要它</b>（2026-12-11 按用户要求改的产品语义）：
 * 后台点「已接收」只代表"我看过了"，过一段时间还要重新提醒；
 * 只有<b>真正买入并持有</b>的股票才不需要再推。所以把"持仓"独立成一栏：
 * <ul>
 *   <li>加入持仓 → 从推送列表里剔除（但仍在池子里，后台照常显示）；</li>
 *   <li>移出持仓 → 把最新一条事件重置为未确认，下一次运行自动回到推送队列。</li>
 * </ul>
 */
@Service
public class AstockHoldingService {

    private static final Logger log = LoggerFactory.getLogger(AstockHoldingService.class);

    private final AstockHoldingMapper holdingMapper;

    private final AstockPoolEventMapper eventMapper;

    public AstockHoldingService(AstockHoldingMapper holdingMapper, AstockPoolEventMapper eventMapper) {
        this.holdingMapper = holdingMapper;
        this.eventMapper = eventMapper;
    }

    /**
     * 全部持仓（后台列表）。
     *
     * @return 持仓列表（新加入的在前）
     */
    public List<HoldingRow> list() {
        return holdingMapper.findAll();
    }

    /**
     * 持仓代码集合（推送时用来剔除）。
     *
     * @return 股票代码集合
     */
    public Set<String> codes() {
        Set<String> codes = new HashSet<>();
        for (HoldingRow row : holdingMapper.findAll()) {
            codes.add(row.stockCode());
        }
        return codes;
    }

    /**
     * 加入持仓。
     *
     * @param stockCode 6 位代码
     * @param stockName 简称（可空）
     * @param note      备注（可空）
     * @return 是否为新增（false = 已在持仓，仅更新备注）
     */
    public boolean add(String stockCode, String stockName, String note) {
        boolean existed = holdingMapper.exists(stockCode) > 0;
        holdingMapper.upsert(stockCode, stockName, note);
        log.info("A股持仓：{} {} 加入持仓（{}）", stockCode, stockName == null ? "" : stockName,
                existed ? "已存在，更新备注" : "新增");
        return !existed;
    }

    /**
     * 移出持仓，并让它回到推送队列。
     *
     * @param stockCode 6 位代码
     * @return true = 确实移出了一条持仓
     */
    public boolean remove(String stockCode) {
        int deleted = holdingMapper.delete(stockCode);
        if (deleted > 0) {
            // 关键：把最新一条事件重置为未确认，下一次运行就会重新推送（否则要等复推周期）
            eventMapper.reopen(stockCode);
            log.info("A股持仓：{} 移出持仓，已重新加入推送队列（{}）",
                    stockCode, LocalDateTime.now());
            return true;
        }
        return false;
    }
}
