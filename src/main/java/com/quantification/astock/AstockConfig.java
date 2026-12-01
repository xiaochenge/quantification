package com.quantification.astock;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * A 股模块的装配：参数绑定 + Mapper 扫描 + 专用执行器。
 *
 * <p><b>为什么要在这里单独 @MapperScan</b>：主启动类的 {@code @MapperScan} 只扫
 * {@code com.quantification.mapper}（交易侧的 Mapper）。A 股的 Mapper 放在
 * {@code com.quantification.astock.mapper}，必须在这里补扫，否则启动时找不到 Bean。
 * 放在本类而不是改主启动类，是为了守住"与交易系统零耦合"：A 股模块整个可以删掉，
 * 交易侧一行代码都不用动。
 *
 * <p><b>为什么要专用执行器</b>（隔离红线，设计 11 章 / project.md 9.4）：
 * 全市场采集要几分钟到十几分钟。如果直接跑在 Spring 的 {@code @Scheduled} 线程池里，
 * 它会长期占住一个线程（池子只有 4 个），把资金费率采集、策略评估一起堵住 ——
 * 那就违反了"A股模块任何异常不影响交易主程序"。
 *
 * <p>所以定时任务只做一件事：把活丢给这条<b>单线程</b>队列，然后立刻返回。
 * 单线程还顺便保证了"上一轮没跑完就不会有下一轮叠加"。
 */
@Configuration
@EnableConfigurationProperties(AstockProperties.class)
@MapperScan("com.quantification.astock.mapper")
public class AstockConfig {

    /**
     * A 股采集/判定的专用执行器（单线程，守护线程）。
     *
     * @return 单线程执行器
     */
    @Bean(destroyMethod = "shutdown")
    public ExecutorService astockExecutor() {
        AtomicInteger seq = new AtomicInteger(1);
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "astock-worker-" + seq.getAndIncrement());
            // 守护线程：即使这里有任务卡住，也不能挡住 JVM 退出
            thread.setDaemon(true);
            return thread;
        };
        return Executors.newSingleThreadExecutor(factory);
    }
}
