-- The tables of the Invoicing module (hub docs/erd/invoicing.md). Every table except the print links is tenant-scoped:
-- every row carries its tenant, and every foreign key names the tenant too, so a reference can never cross tenants.
create table invoicing_seller (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    company_id binary(16) not null,
    default_currency char(3) not null,
    accounting_currency char(3) not null,
    default_payment_term_days int not null,
    default_print_language varchar(10) null,
    default_payment_method varchar(20) not null default 'bankTransfer',
    status varchar(20) not null,
    legacy_id varchar(100) null,
    etag varchar(64) not null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    lock_version bigint not null,
    constraint uq_invoicing_seller_key unique (tenant_id, id),
    constraint uq_invoicing_seller_company unique (tenant_id, company_id),
    constraint uq_invoicing_seller_legacy unique (tenant_id, legacy_id),
    constraint ck_invoicing_seller_term check (default_payment_term_days >= 0)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

create table invoicing_seller_bank_account (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    seller_id binary(16) not null,
    name varchar(100) not null,
    iban varchar(34) null,
    swift varchar(11) null,
    account_number varchar(50) null,
    is_default boolean not null,
    -- true for the default account and null for every other: at most one default per seller (nulls are distinct in a unique index).
    default_marker boolean null,
    created_at datetime(6) not null,
    -- The key an invoice's composite foreign key references, so an invoice can only point at an account of its own seller.
    constraint uq_invoicing_bank_account_key unique (tenant_id, seller_id, id),
    constraint uq_invoicing_bank_account_default unique (tenant_id, seller_id, default_marker),
    constraint ck_invoicing_bank_account_number check (iban is not null or account_number is not null),
    constraint fk_invoicing_bank_account_seller foreign key (tenant_id, seller_id) references invoicing_seller (tenant_id, id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

create table invoicing_number_series (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    seller_id binary(16) not null,
    document_type varchar(20) not null,
    format varchar(100) not null,
    first_counter bigint not null,
    status varchar(20) not null,
    -- true while active and null once retired: one active series per seller and type, any number of retired ones.
    active_marker boolean null,
    created_at datetime(6) not null,
    constraint uq_invoicing_series_active unique (tenant_id, seller_id, document_type, active_marker),
    constraint ck_invoicing_series_first_counter check (first_counter >= 1),
    constraint fk_invoicing_series_seller foreign key (tenant_id, seller_id) references invoicing_seller (tenant_id, id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

create table invoicing_tax_rate (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    name varchar(100) not null,
    rate_percent numeric(5,2) not null,
    valid_from date null,
    valid_to date null,
    is_standard boolean not null,
    status varchar(20) not null,
    legacy_id varchar(100) null,
    etag varchar(64) not null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    lock_version bigint not null,
    constraint uq_invoicing_taxrate_key unique (tenant_id, id),
    constraint uq_invoicing_taxrate_name unique (tenant_id, name),
    constraint uq_invoicing_taxrate_legacy unique (tenant_id, legacy_id),
    constraint ck_invoicing_tax_rate_range check (rate_percent >= 0 and rate_percent <= 100),
    constraint ck_invoicing_tax_rate_period check (valid_to is null or valid_from is null or valid_to >= valid_from)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

create table invoicing_unit (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    name varchar(100) not null,
    status varchar(20) not null,
    legacy_id varchar(100) null,
    etag varchar(64) not null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    lock_version bigint not null,
    constraint uq_invoicing_unit_key unique (tenant_id, id),
    constraint uq_invoicing_unit_name unique (tenant_id, name),
    constraint uq_invoicing_unit_legacy unique (tenant_id, legacy_id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

create table invoicing_product (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    name varchar(255) not null,
    sku varchar(100) null,
    unit_id binary(16) not null,
    status varchar(20) not null,
    legacy_id varchar(100) null,
    etag varchar(64) not null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    lock_version bigint not null,
    constraint uq_invoicing_product_key unique (tenant_id, id),
    constraint uq_invoicing_product_sku unique (tenant_id, sku),
    constraint uq_invoicing_product_legacy unique (tenant_id, legacy_id),
    constraint fk_invoicing_product_unit foreign key (tenant_id, unit_id) references invoicing_unit (tenant_id, id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create index ix_invoicing_product_name on invoicing_product (tenant_id, name);

create table invoicing_customer_group (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    name varchar(255) not null,
    status varchar(20) not null,
    legacy_id varchar(100) null,
    etag varchar(64) not null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    lock_version bigint not null,
    constraint uq_invoicing_group_key unique (tenant_id, id),
    constraint uq_invoicing_group_name unique (tenant_id, name),
    constraint uq_invoicing_group_legacy unique (tenant_id, legacy_id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

create table invoicing_customer_settings (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    customer_company_id binary(16) not null,
    customer_group_id binary(16) null,
    invoicing_email varchar(320) null,
    etag varchar(64) not null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    lock_version bigint not null,
    constraint uq_invoicing_settings_customer unique (tenant_id, customer_company_id),
    constraint fk_invoicing_settings_group foreign key (tenant_id, customer_group_id) references invoicing_customer_group (tenant_id, id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

create table invoicing_price_list (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    name varchar(255) not null,
    customer_group_id binary(16) not null,
    valid_from date null,
    valid_to date null,
    status varchar(20) not null,
    legacy_id varchar(100) null,
    etag varchar(64) not null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    lock_version bigint not null,
    constraint uq_invoicing_pricelist_key unique (tenant_id, id),
    constraint uq_invoicing_pricelist_legacy unique (tenant_id, legacy_id),
    constraint ck_invoicing_price_list_period check (valid_to is null or valid_from is null or valid_to >= valid_from),
    constraint fk_invoicing_pricelist_group foreign key (tenant_id, customer_group_id) references invoicing_customer_group (tenant_id, id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create index ix_invoicing_pricelist_group on invoicing_price_list (tenant_id, customer_group_id);

create table invoicing_product_price (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    price_list_id binary(16) not null,
    product_id binary(16) not null,
    currency char(3) null,
    -- The code, or * for any currency: the unique index is over this column because a null would not be unique on both databases.
    currency_key char(3) not null,
    unit_price numeric(14,2) not null,
    legacy_id varchar(100) null,
    etag varchar(64) not null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    lock_version bigint not null,
    constraint uq_invoicing_price unique (tenant_id, price_list_id, product_id, currency_key),
    constraint uq_invoicing_price_legacy unique (tenant_id, legacy_id),
    constraint ck_invoicing_product_price_not_negative check (unit_price >= 0),
    constraint fk_invoicing_price_list foreign key (tenant_id, price_list_id) references invoicing_price_list (tenant_id, id),
    constraint fk_invoicing_price_product foreign key (tenant_id, product_id) references invoicing_product (tenant_id, id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create index ix_invoicing_price_product on invoicing_product_price (tenant_id, product_id);

create table invoicing_invoice (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    document_type varchar(20) not null,
    corrects_invoice_id binary(16) null,
    seller_id binary(16) not null,
    customer_company_id binary(16) not null,
    currency char(3) not null,
    issue_date date not null,
    tax_point_date date not null,
    due_date date not null,
    payment_term_days int not null,
    print_language varchar(10) null,
    is_reverse_charge boolean not null,
    bank_account_id binary(16) null,
    payment_method varchar(20) not null default 'bankTransfer',
    paid_at_confirmation boolean not null default false,
    payment_state varchar(20) null,
    paid_amount numeric(14,2) null,
    payment_state_version bigint null,
    payment_state_as_of datetime(6) null,
    note varchar(2000) null,
    conversion_rate numeric(18,6) not null,
    status varchar(20) not null,
    document_number varchar(255) null,
    confirmed_at datetime(6) null,
    total_lines numeric(14,2) null,
    grand_total numeric(14,2) null,
    total_lines_accounting numeric(14,2) null,
    grand_total_accounting numeric(14,2) null,
    snapshot json null,
    snapshot_source varchar(20) null,
    legacy_number boolean not null,
    legacy_id varchar(100) null,
    etag varchar(64) not null,
    created_at datetime(6) not null,
    updated_at datetime(6) not null,
    lock_version bigint not null,
    constraint uq_invoicing_invoice_key unique (tenant_id, id),
    constraint uq_invoicing_invoice_number unique (tenant_id, seller_id, document_number),
    constraint uq_invoicing_invoice_legacy unique (tenant_id, legacy_id),
    constraint ck_invoicing_invoice_rate check (conversion_rate > 0),
    constraint ck_invoicing_invoice_status check (
        (status = 'draft' and document_number is null and confirmed_at is null and grand_total is null and snapshot is null)
        or (status = 'confirmed' and document_number is not null and confirmed_at is not null and total_lines is not null
            and grand_total is not null and total_lines_accounting is not null and grand_total_accounting is not null
            and snapshot is not null)),
    constraint fk_invoicing_invoice_seller foreign key (tenant_id, seller_id) references invoicing_seller (tenant_id, id),
    -- The account must belong to the seller of the invoice; a null account skips the check.
    constraint fk_invoicing_invoice_account foreign key (tenant_id, seller_id, bank_account_id)
        references invoicing_seller_bank_account (tenant_id, seller_id, id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create index ix_invoicing_invoice_issue on invoicing_invoice (tenant_id, seller_id, issue_date);
create index ix_invoicing_invoice_customer on invoicing_invoice (tenant_id, customer_company_id);
create index ix_invoicing_invoice_taxpoint on invoicing_invoice (tenant_id, tax_point_date);
create index ix_invoicing_invoice_number on invoicing_invoice (tenant_id, document_number);
create index ix_invoicing_invoice_created on invoicing_invoice (tenant_id, created_at, id);

create table invoicing_invoice_line (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    invoice_id binary(16) not null,
    position int not null,
    product_id binary(16) null,
    narration varchar(1000) not null,
    quantity numeric(14,4) not null,
    unit_price numeric(14,2) null,
    tax_rate_id binary(16) not null,
    tax_rate_percent numeric(5,2) not null,
    line_total numeric(14,2) not null,
    created_at datetime(6) not null,
    constraint uq_invoicing_line_position unique (tenant_id, invoice_id, position),
    constraint fk_invoicing_line_invoice foreign key (tenant_id, invoice_id) references invoicing_invoice (tenant_id, id) on delete cascade,
    constraint fk_invoicing_line_product foreign key (tenant_id, product_id) references invoicing_product (tenant_id, id),
    constraint fk_invoicing_line_taxrate foreign key (tenant_id, tax_rate_id) references invoicing_tax_rate (tenant_id, id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

create table invoicing_invoice_vat_row (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    invoice_id binary(16) not null,
    rate_percent numeric(5,2) not null,
    base numeric(14,2) not null,
    vat numeric(14,2) not null,
    total numeric(14,2) not null,
    base_accounting numeric(14,2) not null,
    vat_accounting numeric(14,2) not null,
    total_accounting numeric(14,2) not null,
    constraint uq_invoicing_vat_row_rate unique (tenant_id, invoice_id, rate_percent),
    constraint fk_invoicing_vat_row_invoice foreign key (tenant_id, invoice_id) references invoicing_invoice (tenant_id, id) on delete cascade
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;

-- The print link of a confirmed invoice (PRD I12): a credential's trace, found by the hash of its secret without a tenant filter.
create table invoicing_print_link (
    id binary(16) not null primary key,
    tenant_id binary(16) not null,
    invoice_id binary(16) not null,
    token_hash varbinary(32) not null,
    created_at datetime(6) not null,
    expires_at datetime(6) not null,
    used_at datetime(6) null,
    constraint uq_invoicing_print_link_hash unique (token_hash),
    constraint fk_invoicing_print_link_invoice foreign key (tenant_id, invoice_id) references invoicing_invoice (tenant_id, id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
create index ix_invoicing_print_link_expires on invoicing_print_link (expires_at);
