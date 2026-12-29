package com.neelastack.lakhdatar.service;

import com.neelastack.lakhdatar.domain.Enums;
import com.neelastack.lakhdatar.domain.Event;
import com.neelastack.lakhdatar.exception.ApiException;
import com.neelastack.lakhdatar.repository.EventRepository;
import com.neelastack.lakhdatar.security.UserPrincipal;
import jakarta.validation.constraints.*;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ArtistService {
    private final JdbcTemplate db;
    private final EventRepository events;
    private final EventAccessService access;
    private final AuditService audit;

    public record Artist(UUID id,String name,String genre,String bio,String photoUrl) {}
    public record Details(@NotBlank @Size(max=120) @Pattern(regexp="[^\\p{Cntrl}]+") String name,
                          @NotBlank @Size(max=80) String genre,@NotBlank @Size(max=1200) String bio,
                          @Size(max=1000) String photoUrl) {}
    public record Show(String slug,String name,Instant startsAt,String timezone,String venue,String city) {}
    public record Profile(Artist artist,String organizer,List<Show> shows) {}
    public record Option(Artist artist,boolean selected,long followers) {}
    private static final RowMapper<Artist> ARTIST = (r,n) -> new Artist(r.getObject("id",UUID.class),
            r.getString("name"),r.getString("genre"),r.getString("bio"),r.getString("photo_url"));
    private static ApiException missing() {
        return new ApiException(HttpStatus.NOT_FOUND,"ARTIST_NOT_FOUND","Artist profile not found.");
    }

    public List<Artist> lineup(long eventId) {
        return db.query("""
            select a.* from artists a join event_artists l on l.artist_id=a.id
            join events e on e.id=l.event_id and e.organizer_id=a.organizer_id
            where e.id=? and e.status in ('PUBLISHED','COMPLETED') order by l.added_at,a.name
            """,ARTIST,eventId);
    }

    @Transactional(readOnly=true)
    public Profile profile(UUID id) {
        Profile header = db.query("""
            select a.*,o.name as organizer from artists a join organizers o on o.id=a.organizer_id
            where a.id=? and exists(select 1 from event_artists l join events e on e.id=l.event_id
            where l.artist_id=a.id and e.organizer_id=a.organizer_id and e.status in ('PUBLISHED','COMPLETED'))
            """,(r,n)->new Profile(ARTIST.mapRow(r,n),r.getString("organizer"),List.of()),id)
            .stream().findFirst().orElseThrow(ArtistService::missing);
        var shows = db.query("""
            select e.slug,e.name,e.starts_at,e.timezone,v.name,v.city from event_artists l
            join artists a on a.id=l.artist_id join events e on l.event_id=e.id and e.organizer_id=a.organizer_id
            left join venues v on v.id=e.venue_id
            where l.artist_id=? and e.status='PUBLISHED' and coalesce(e.ends_at,e.starts_at)>now()
            order by e.starts_at,e.id limit 50
            """,(r,n)->new Show(r.getString(1),r.getString(2),r.getTimestamp(3).toInstant(),
                r.getString(4),r.getString(5),r.getString(6)),id);
        return new Profile(header.artist(),header.organizer(),shows);
    }

    private Event managed(UUID id,UserPrincipal user,boolean write) {
        if (!"ADMIN".equals(user.role()) && !"ORGANIZER".equals(user.role()))
            throw new ApiException(HttpStatus.FORBIDDEN,"FORBIDDEN","Only organizers can manage artists.");
        Event event = (write ? events.findByPublicIdForUpdate(id) : events.findByPublicId(id))
                .orElseThrow(ArtistService::missing);
        if (!access.canManageEvent(user,event.getId()))
            throw new ApiException(HttpStatus.FORBIDDEN,"FORBIDDEN","You cannot manage this lineup.");
        if (write && !List.of(Enums.EventStatus.DRAFT,Enums.EventStatus.PUBLISHED,Enums.EventStatus.UNPUBLISHED).contains(event.getStatus()))
            throw new ApiException(HttpStatus.CONFLICT,"EVENT_CLOSED","This lineup is read-only.");
        return event;
    }

    public List<Option> options(UUID id,UserPrincipal user) {
        Event e = managed(id,user,false);
        return db.query("""
            select a.*,l.event_id is not null as selected,
              (select count(*) from artist_followers f where f.artist_id=a.id and f.confirmed_at is not null) as followers
            from artists a left join event_artists l on l.artist_id=a.id and l.event_id=?
            where a.organizer_id=? order by selected desc,l.added_at,a.name
            """,(r,n)->new Option(ARTIST.mapRow(r,n),r.getBoolean("selected"),r.getLong("followers")),
                e.getId(),e.getOrganizerId());
    }

    @Transactional
    public UUID save(UUID eventId,UUID existing,Details d,UserPrincipal user) {
        Event e = managed(eventId,user,true);
        String photo = d.photoUrl()==null || d.photoUrl().isBlank() ? null : d.photoUrl().trim();
        if (photo!=null) {
            try {
                URI uri = URI.create(photo);
                if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost()==null || uri.getUserInfo()!=null)
                    throw new IllegalArgumentException();
            } catch (IllegalArgumentException bad) {
                throw new ApiException(HttpStatus.BAD_REQUEST,"INVALID_IMAGE","Enter an HTTPS photo URL.");
            }
        }
        UUID id = existing==null ? UUID.randomUUID() : existing;
        if (existing==null) {
            if (db.update("""
                insert into artists(id,organizer_id,name,genre,bio,photo_url) values (?,?,?,?,?,?)
                on conflict do nothing
                """,id,e.getOrganizerId(),d.name().trim(),d.genre().trim(),d.bio().trim(),photo)==0)
                throw new ApiException(HttpStatus.CONFLICT,"ARTIST_EXISTS","This artist already exists. Add the existing profile.");
            attach(e,id);
        } else if (db.update("""
            update artists set genre=?,bio=?,photo_url=? where id=? and organizer_id=? and name=?
            """,d.genre().trim(),d.bio().trim(),photo,id,e.getOrganizerId(),d.name().trim())==0) throw missing();
        audit.log(user.userId(),existing==null?"ARTIST_CREATED":"ARTIST_UPDATED","EVENT",eventId.toString(),id.toString());
        return id;
    }

    @Transactional
    public void change(UUID eventId,UUID artist,boolean add,UserPrincipal user) {
        Event e = managed(eventId,user,true);
        if (add) attach(e,artist);
        else db.update("delete from event_artists where event_id=? and artist_id=?",e.getId(),artist);
        audit.log(user.userId(),add?"ARTIST_ADDED":"ARTIST_REMOVED","EVENT",eventId.toString(),artist.toString());
    }

    private void attach(Event event,UUID id) {
        if (!Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from artists where id=? and organizer_id=?)",
                Boolean.class,id,event.getOrganizerId()))) throw missing();
        int added = db.update("insert into event_artists(event_id,artist_id) values (?,?) on conflict do nothing",event.getId(),id);
        if (added>0 && event.getStatus()==Enums.EventStatus.PUBLISHED)
            queue(db,event.getId(),id);
    }

    static void queue(JdbcTemplate db,long eventId,UUID artist) {
        db.update("""
            insert into artist_messages(follower_id,event_id)
            select f.id,l.event_id from artist_followers f join event_artists l on l.artist_id=f.artist_id
            where l.event_id=? and f.confirmed_at is not null and l.artist_id=coalesce(cast(? as uuid),l.artist_id)
            on conflict(follower_id,event_id) do nothing
            """,eventId,artist);
    }
}
