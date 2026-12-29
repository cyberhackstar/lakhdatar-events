package com.neelastack.lakhdatar.service;

import com.neelastack.lakhdatar.exception.ApiException;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
@RequiredArgsConstructor
public class TransferMailer {
    private final ObjectProvider<JavaMailSender> sender;
    @Value("${app.mail.from:}") private String from;
    @Value("${app.public-base-url:}") private String base;

    void send(String to, String number, UUID secret, boolean buyer) {
        JavaMailSender smtp = sender.getIfAvailable();
        if (smtp == null || base.isBlank() || from.isBlank())
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"NO_MAIL","Ticket transfers require email delivery.");
        SimpleMailMessage message = new SimpleMailMessage();
        message.setTo(to);
        message.setFrom(from);
        message.setSubject(buyer ? "Review a ticket transfer · neelaEvents" : "Your ticket invitation · neelaEvents");
        String link = base.replaceAll("/+$","")+"/transfer#"+(buyer?"buyer":"guest")+"="+secret;
        String instructions = buyer
                ? "Use this private link to choose the recipient or cancel. If you did not request a transfer, ignore this message."
                : "Accept this ticket in your own name. Keep this private link to reopen the pass until the event ends.";
        message.setText("Ticket "+number+"\n\n"+instructions+"\n"+link+
                "\n\nComplete the transfer within 24 hours of the request and before the event starts. The original QR stops working on acceptance. Do not forward this email.");
        smtp.send(message);
    }
}
