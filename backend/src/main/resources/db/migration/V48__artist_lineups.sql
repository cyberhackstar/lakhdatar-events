CREATE TABLE artists (
    id uuid PRIMARY KEY,
    organizer_id bigint NOT NULL REFERENCES organizers(id),
    name varchar(120) NOT NULL,
    genre varchar(80) NOT NULL,
    bio varchar(1200) NOT NULL,
    photo_url varchar(1000)
);
CREATE UNIQUE INDEX artist_name_per_organizer ON artists(organizer_id, lower(name));
CREATE TABLE event_artists (
    event_id bigint NOT NULL REFERENCES events(id) ON DELETE CASCADE,
    artist_id uuid NOT NULL REFERENCES artists(id),
    added_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(event_id,artist_id)
);
CREATE INDEX artist_shows ON event_artists(artist_id,event_id);
CREATE TABLE artist_followers (
    id bigserial PRIMARY KEY,
    artist_id uuid NOT NULL REFERENCES artists(id) ON DELETE CASCADE,
    email varchar(254) NOT NULL,
    token uuid NOT NULL UNIQUE,
    created_at timestamptz NOT NULL DEFAULT now(),
    confirmed_at timestamptz,
    UNIQUE(artist_id,email)
);
CREATE TABLE artist_messages (
    id bigserial PRIMARY KEY,
    follower_id bigint NOT NULL REFERENCES artist_followers(id) ON DELETE CASCADE,
    event_id bigint REFERENCES events(id) ON DELETE CASCADE,
    next_attempt timestamptz DEFAULT now(),
    attempts int NOT NULL DEFAULT 0,
    sent_at timestamptz,
    UNIQUE(follower_id,event_id)
);
CREATE INDEX artist_message_queue ON artist_messages(next_attempt) WHERE next_attempt IS NOT NULL;
CREATE UNIQUE INDEX artist_confirmation ON artist_messages(follower_id) WHERE event_id IS NULL;
