-- Discounts, a customer's payment term and credit limit, instalments, the source of an invoice made for another module and
-- the index of the due date filters (hub docs/erd/invoicing.md: DC1 to DC3, CL1, CL2, IP1, O1 to O5, L1 to L3). Existing
-- rows get a discount of zero and no agreed price, so they keep their figures; every other new column is null on them.
-- PostgreSQL runs the file in one transaction.
alter table invoicing_invoice add column discount_percent numeric(5,2) not null default 0;
alter table invoicing_invoice add column source_module varchar(100) null;
alter table invoicing_invoice add column source_type varchar(100) null;
alter table invoicing_invoice add column source_id varchar(100) null;
alter table invoicing_invoice add column source_label varchar(255) null;
-- A hash of module, type and id: one invoice per source and tenant, compared exactly (PRD O2). Nulls are distinct.
alter table invoicing_invoice add column source_key char(64) null;
alter table invoicing_invoice add constraint uq_invoicing_invoice_source unique (tenant_id, source_key);
create index ix_invoicing_invoice_due on invoicing_invoice (tenant_id, due_date) where status = 'confirmed';

alter table invoicing_invoice_line add column discount_percent numeric(5,2) not null default 0;
alter table invoicing_invoice_line add column agreed_price boolean not null default false;

alter table invoicing_invoice_vat_row add column discount numeric(14,2) not null default 0;

alter table invoicing_customer_settings add column payment_term_days int null;
alter table invoicing_customer_settings add column credit_limit numeric(14,2) null;
alter table invoicing_customer_settings add column credit_currency char(3) null;

create table invoicing_invoice_instalment (
    id uuid not null primary key,
    tenant_id uuid not null,
    invoice_id uuid not null,
    due_date date not null,
    amount numeric(14,2) not null,
    constraint uq_invoicing_instalment unique (tenant_id, invoice_id, due_date),
    constraint ck_invoicing_invoice_instalment_amount check (amount > 0),
    constraint fk_invoicing_instalment_invoice foreign key (tenant_id, invoice_id)
        references invoicing_invoice (tenant_id, id) on delete cascade
);
