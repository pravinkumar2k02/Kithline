create table accounts (
    id                 text primary key,
    created_at         bigint  not null,
    -- Keyed hash of the E.164 alias; the number itself is never stored.
    phone_token        bytea,
    phone_verified     boolean not null default false,
    phone_discoverable boolean not null default false,
    show_online        boolean not null default false,
    show_last_seen     boolean not null default false,
    allow_group_add    boolean not null default true,
    next_device_id     integer not null default 1
);
create index accounts_phone on accounts (phone_token) where phone_token is not null;
create unique index accounts_verified_phone on accounts (phone_token) where phone_verified;

create table devices (
    account_id          text    not null references accounts (id) on delete cascade,
    device_id           integer not null,
    name                text    not null,
    platform            text    not null,
    auth_public_key     bytea   not null,
    registration_id     integer not null,
    identity_key        bytea   not null,
    signed_prekey_id    integer not null,
    signed_prekey       bytea   not null,
    signed_prekey_sig   bytea   not null,
    last_kyber_id       integer not null,
    last_kyber          bytea   not null,
    last_kyber_sig      bytea   not null,
    created_at          bigint  not null,
    last_seen_at        bigint  not null,
    primary key (account_id, device_id)
);

create table one_time_prekeys (
    account_id text    not null,
    device_id  integer not null,
    key_id     integer not null,
    public_key bytea   not null,
    primary key (account_id, device_id, key_id),
    foreign key (account_id, device_id) references devices (account_id, device_id) on delete cascade
);

create table one_time_kyber_prekeys (
    account_id text    not null,
    device_id  integer not null,
    key_id     integer not null,
    public_key bytea   not null,
    signature  bytea   not null,
    primary key (account_id, device_id, key_id),
    foreign key (account_id, device_id) references devices (account_id, device_id) on delete cascade
);

create table challenges (
    id         text primary key,
    nonce      bytea  not null,
    expires_at bigint not null
);

create table sessions (
    token_hash bytea primary key,
    account_id text    not null,
    device_id  integer not null,
    expires_at bigint  not null,
    foreign key (account_id, device_id) references devices (account_id, device_id) on delete cascade
);

create table envelopes (
    seq               bigserial primary key,
    id                text    not null unique,
    recipient_account text    not null,
    recipient_device  integer not null,
    sender_account    text    not null,
    sender_device     integer not null,
    type              integer not null,
    suite             integer not null,
    content           bytea   not null,
    client_message_id text    not null,
    group_id          text,
    urgent            boolean not null default false,
    server_timestamp  bigint  not null,
    expires_at        bigint  not null,
    foreign key (recipient_account, recipient_device) references devices (account_id, device_id) on delete cascade
);
create index envelopes_queue on envelopes (recipient_account, recipient_device, seq);
create index envelopes_expiry on envelopes (expires_at);

-- Remembers accepted message ids so that a retried send is not delivered twice, even after the
-- first copy has been acknowledged and deleted.
create table sent_messages (
    sender_account    text    not null,
    sender_device     integer not null,
    client_message_id text    not null,
    recipient         text    not null,
    server_timestamp  bigint  not null,
    primary key (sender_account, sender_device, client_message_id, recipient)
);
create index sent_messages_age on sent_messages (server_timestamp);

create table blocks (
    account_id text   not null references accounts (id) on delete cascade,
    blocked_id text   not null,
    created_at bigint not null,
    primary key (account_id, blocked_id)
);

create table reports (
    id         text primary key,
    reporter   text   not null,
    reported   text   not null,
    reason     text   not null,
    note       text,
    created_at bigint not null
);
