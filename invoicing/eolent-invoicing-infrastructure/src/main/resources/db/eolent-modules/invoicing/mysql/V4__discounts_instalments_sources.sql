-- Discounts, a customer's payment term and credit limit, instalments, the source of an invoice made for another module and
-- the index of the due date filters (hub docs/erd/invoicing.md: DC1 to DC3, CL1, CL2, IP1, O1 to O5, L1 to L3). Existing
-- rows get a discount of zero and no agreed price, so they keep their figures; every other new column is null on them.
-- MySQL commits each schema statement by itself, so there is one statement per table, each of them applied whole or not at
-- all. CHANGELOG.md says how to recover when one of them fails.

-- 1. The source key is a hash of module, type and id: one invoice per source and tenant, compared exactly (PRD O2).
alter table invoicing_invoice
    add column discount_percent numeric(5,2) not null default 0,
    add column source_module varchar(100) null,
    add column source_type varchar(100) null,
    add column source_id varchar(100) null,
    add column source_label varchar(255) null,
    add column source_key char(64) null,
    add constraint uq_invoicing_invoice_source unique (tenant_id, source_key),
    add index ix_invoicing_invoice_due (tenant_id, due_date);

-- 2.
alter table invoicing_invoice_line
    add column discount_percent numeric(5,2) not null default 0,
    add column agreed_price boolean not null default false;

-- 3.
alter table invoicing_invoice_vat_row add column discount numeric(14,2) not null default 0;

-- 4.
alter table invoicing_customer_settings
    add column payment_term_days int null,
    add column credit_limit numeric(14,2) null,
    add column credit_currency char(3) null;

-- 5.
create table invoicing_invoice_instalment (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    invoice_id binary(16) not null,
    due_date date not null,
    amount numeric(14,2) not null,
    constraint uq_invoicing_instalment unique (tenant_id, invoice_id, due_date),
    constraint ck_invoicing_invoice_instalment_amount check (amount > 0),
    constraint fk_invoicing_instalment_invoice foreign key (tenant_id, invoice_id)
        references invoicing_invoice (tenant_id, id) on delete cascade
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
