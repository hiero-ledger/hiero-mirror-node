alter table if exists contract_state_change
    add column if not exists nested boolean not null default false;
