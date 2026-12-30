package com.neelastack.lakhdatar.service;

import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;

/** Inline styles and a text alternative keep ticket actions usable without remote assets. */
final class PassEmail {
    private PassEmail() {}

    static String esc(String value) {
        return value == null ? "" : value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    static String open(String label, String title, String subtitle) {
        return """
                <div style="background:#f3f1ec;padding:16px 6px;font:16px/1.5 Arial,sans-serif;color:#201d4c">
                <table role="presentation" align="center" width="100%%" cellpadding="0" cellspacing="0"
                  style="max-width:560px;table-layout:fixed;background:#fff;border-radius:20px;word-break:break-word;overflow-wrap:anywhere">
                <tr><td bgcolor="#201d4c" style="padding:26px 22px;color:white;border-radius:20px 20px 0 0;border-bottom:5px solid #ffab7c">
                <b style="font-size:21px;letter-spacing:-1px">neela<span style="color:#ffbd94">Events</span></b>
                <div style="margin-top:24px;color:#ffbd94;font-size:12px;font-weight:bold;letter-spacing:2px">%s</div>
                <h1 style="margin:6px 0;font:bold 28px/1.15 Arial,sans-serif;color:white">%s</h1>%s
                </td></tr><tr><td style="padding:8px 20px 24px">
                """.formatted(esc(label), esc(title), esc(subtitle));
    }

    static String button(String url, String label) {
        return "<a style=\"display:inline-block;padding:13px 22px;border-radius:12px;background:#332967;color:white;"
                + "font-weight:bold;text-decoration:none\" href=\"" + esc(url) + "\">" + esc(label) + "</a>";
    }

    static String close() {
        return "</td></tr></table></div>";
    }

    static void send(JavaMailSender sender, String from, String to, String subject, String title, String copy,
                     String url, String action, String note) {
        sender.send(message -> {
            var helper = new MimeMessageHelper(message, true, "UTF-8");
            helper.setFrom(from);
            helper.setTo(to);
            helper.setSubject(subject);
            String plain = title + "\n\n" + copy + "\n" + url + "\n\n" + note;
            helper.setText(plain, open(action, title, "") + "<p>" + esc(copy) + "</p>"
                    + button(url, action) + "<p style=\"font-size:14px;color:#58566b\">" + esc(note) + "</p>" + close());
        });
    }
}
