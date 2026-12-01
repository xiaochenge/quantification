package com.quantification.astock.service;

import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Service;

/**
 * A 股模块的邮件发送器（设计 6.3）。
 *
 * <p><b>为什么不用 {@code MailAlertService}</b>：那个类是交易系统的告警通道，带"同一主题冷却
 * 300 秒"的节流，而且失败只记日志不返回结果。A 股推送需要：
 * <ul>
 *   <li>能知道这次到底发成功没有（要写 {@code astock_push_log.send_status}）；</li>
 *   <li>不能被交易的告警节流逻辑影响，也不能反过来挤占告警的行为；</li>
 *   <li>主题前缀固定 {@code [A股]}，一眼能跟交易告警区分开。</li>
 * </ul>
 * 所以这里独立实现发送器，但<b>复用同一份 SMTP 配置</b>（{@code alert.mail.*}），
 * 不新增密钥、不新增配置文件。
 */
@Service
public class AstockMailSender {

    private static final Logger log = LoggerFactory.getLogger(AstockMailSender.class);

    /** 主题前缀：与交易告警（[quantification]）区分开。 */
    private static final String SUBJECT_PREFIX = "[A股] ";

    /** 收件人列表。 */
    private final List<String> to;

    /** 发件人。 */
    private final String from;

    /** 发送器；未配置完整时为 null（此时只记日志、不算发送成功）。 */
    private final JavaMailSenderImpl sender;

    public AstockMailSender(@Value("${alert.mail.host:}") String host,
                            @Value("${alert.mail.port:465}") int port,
                            @Value("${alert.mail.username:}") String username,
                            @Value("${alert.mail.password:}") String password,
                            @Value("${alert.mail.from:}") String from,
                            @Value("${alert.mail.to:}") String to) {
        this.to = parseToList(to);
        this.from = from == null || from.isBlank() ? username : from;
        if (host == null || host.isBlank() || username == null || username.isBlank()
                || password == null || password.isBlank() || this.to.isEmpty()) {
            this.sender = null;
            log.warn("A股邮件未配置完整（alert.mail.host/username/password/to 有缺失），"
                    + "推送将只记日志、不发信");
        } else {
            this.sender = buildSender(host, port, username, password);
            log.info("A股邮件已就绪：SMTP {}:{}，发件 {}，收件 {} 个", host, port, this.from, this.to.size());
        }
    }

    /**
     * 发送一封邮件并返回结果（不抛异常：推送失败不能反过来把任务搞崩）。
     *
     * @param subject 主题（自动加 [A股] 前缀）
     * @param body    正文
     * @return true = 已交给 SMTP 且未报错
     */
    public boolean send(String subject, String body) {
        if (sender == null) {
            log.warn("A股邮件未启用，跳过发送：[{}]", subject);
            return false;
        }
        try {
            SimpleMailMessage message = new SimpleMailMessage();
            message.setFrom(from);
            message.setTo(to.toArray(new String[0]));
            message.setSubject(SUBJECT_PREFIX + subject);
            message.setText(body);
            sender.send(message);
            log.info("A股邮件已发送：[{}]", subject);
            return true;
        } catch (Exception e) {
            log.error("A股邮件发送失败 [{}]：{}", subject, e.getMessage());
            return false;
        }
    }

    /** 按 host/port/账号构建发送器（超时必须有，否则半开连接会把采集线程挂死）。 */
    private static JavaMailSenderImpl buildSender(String host, int port, String username, String password) {
        JavaMailSenderImpl mailSender = new JavaMailSenderImpl();
        mailSender.setHost(host);
        mailSender.setPort(port);
        mailSender.setUsername(username);
        mailSender.setPassword(password);
        mailSender.setDefaultEncoding("UTF-8");
        Properties props = mailSender.getJavaMailProperties();
        props.put("mail.smtp.auth", "true");
        props.put("mail.smtp.connectiontimeout", "10000");
        props.put("mail.smtp.timeout", "10000");
        props.put("mail.smtp.writetimeout", "10000");
        if (port == 465) {
            props.put("mail.smtp.ssl.enable", "true");
        } else {
            props.put("mail.smtp.starttls.enable", "true");
        }
        return mailSender;
    }

    /** 逗号分隔收件人 → 列表。 */
    private static List<String> parseToList(String to) {
        if (to == null || to.isBlank()) {
            return List.of();
        }
        return Arrays.stream(to.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }
}
