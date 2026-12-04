alter table if exists contract_result
    add column if not exists error_details text null;
