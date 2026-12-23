-- Serves the REST /balances queries with timestamp and a selective account.balance filter. It is partial so balance
-- snapshot inserts do not pay for it; the threshold in rest/balances.js must not be lower than the predicate here.
-- Creating it on the partitioned table adds it to every existing partition and to the partitions created later.
create index if not exists account_balance__balance_account_id_timestamp
    on account_balance (balance, account_id, consensus_timestamp)
    where balance >= 100000000000000;
