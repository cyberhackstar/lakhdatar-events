package com.neelastack.lakhdatar.service;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class TicketAlertMailer {
    private final ObjectProvider<JavaMailSender> sender;
    @Value("${app.mail.from:}") private String from;
    @Value("${app.public-base-url:}") private String base;

    boolean enabled() { return !from.isBlank() && !base.isBlank() && sender.getIfAvailable()!=null; }

    void send(TicketAlertService.Delivery item) {
        var message = new SimpleMailMessage();
        message.setFrom(from);
        message.setTo(item.email());
        String site = base.replaceAll("/+$","");
        String event = item.event()+" · "+item.section();
        if (item.confirmed()) {
            message.setSubject("Tickets available again · neelaEvents");
            message.setText(event+"\n\nTickets were available when we checked. No seats are held. Book here:\n"
                    +site+"/events/"+item.slug()+"#tickets\n\nThis one-time alert has ended.");
        } else {
            message.setSubject("Confirm your ticket alert · neelaEvents");
            message.setText("Confirm within 24 hours to receive one availability email for "+event
                    +".\n\nConfirm or cancel your alert:\n"+site+"/ticket-alert#"+item.token()
                    +"\n\nKeep this email to cancel later. If you did not request this, ignore this email.");
        }
        sender.getObject().send(message);
    }
}
