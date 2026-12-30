package com.neelastack.lakhdatar.service;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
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
        String site = base.replaceAll("/+$","");
        String event = item.event()+" · "+item.section();
        if (item.confirmed()) {
            PassEmail.send(sender.getObject(), from, item.email(), "Tickets available again · neelaEvents", event,
                    "Tickets were available when we checked. No seats are held.", site+"/events/"+item.slug()+"#tickets",
                    "Check availability", "This one-time alert has ended.");
        } else {
            PassEmail.send(sender.getObject(), from, item.email(), "Confirm your ticket alert · neelaEvents", event,
                    "Confirm within 24 hours to receive one email when tickets become available.", site+"/ticket-alert#"+item.token(),
                    "Confirm or cancel alert", "Keep this email to cancel later. If you did not request this, ignore this email.");
        }
    }

    void sendArtist(ArtistFollowService.Delivery item) {
        String site = base.replaceAll("/+$","");
        String manage = site+"/artist-follow#"+item.token();
        String profile = item.artist()+" ("+item.organizer()+")";
        if (item.slug()==null) {
            PassEmail.send(sender.getObject(), from, item.email(), "Confirm your artist follow · neelaEvents", profile,
                    "Receive an email for each new show. Confirm within 24 hours.", manage, "Confirm or cancel",
                    "If you did not request this, ignore this email.");
        } else {
            var smtp = sender.getObject();
            String link = site+"/events/"+item.slug();
            smtp.send(message -> {
                var helper = new org.springframework.mail.javamail.MimeMessageHelper(message, true, "UTF-8");
                helper.setFrom(from);
                helper.setTo(item.email());
                helper.setSubject("A new show from an artist you follow · neelaEvents");
                helper.setText(profile+" is on the lineup for "+item.event()+".\n"+link+"\n\nUnsubscribe from this artist:\n"+manage,
                        PassEmail.open("NEW SHOW", item.event(), profile) + "<p>" + PassEmail.button(link, "View event")
                                + "</p><a href=\"" + PassEmail.esc(manage) + "\">Unsubscribe from this artist</a>" + PassEmail.close());
            });
        }
    }
}
