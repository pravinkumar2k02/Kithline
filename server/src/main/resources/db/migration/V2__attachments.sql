create table attachments (
    id            text primary key,
    owner_account text    not null references accounts (id) on delete cascade,
    size          bigint  not null,
    part_bytes    integer not null,
    complete      boolean not null default false,
    created_at    bigint  not null,
    expires_at    bigint  not null
);
create index attachments_owner on attachments (owner_account);
create index attachments_expiry on attachments (expires_at);

create table attachment_parts (
    attachment_id text    not null references attachments (id) on delete cascade,
    part_number   integer not null,
    size          integer not null,
    sha256        bytea   not null,
    primary key (attachment_id, part_number)
);
