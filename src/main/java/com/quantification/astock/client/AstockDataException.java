package com.quantification.astock.client;

/**
 * A 股数据获取失败。
 *
 * <p>这是<b>可恢复</b>的业务异常：上游限流、超时、字段变化都会走到这里。
 * 调用方（每日任务）按"单只股票失败 → 跳过并记数据异常"处理，
 * 绝不允许它冒泡成整个任务失败，更不允许它影响交易主程序。
 */
public class AstockDataException extends RuntimeException {

    /**
     * @param message 失败原因（人读）
     */
    public AstockDataException(String message) {
        super(message);
    }

    /**
     * @param message 失败原因（人读）
     * @param cause   原始异常
     */
    public AstockDataException(String message, Throwable cause) {
        super(message, cause);
    }
}
