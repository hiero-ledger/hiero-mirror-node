-- Serves the REST /balances queries with timestamp and account.balance filters. Creating it on the partitioned table
-- adds it to every existing partition and to the partitions created later.
create index if not exists account_balance__balance_account_id_timestamp
    on account_balance (balance, account_id, consensus_timestamp);
