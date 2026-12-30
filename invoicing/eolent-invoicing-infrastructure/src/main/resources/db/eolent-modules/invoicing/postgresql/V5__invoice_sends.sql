-- What was sent by e-mail (PRD PD4). The addresses are one text, each between line feeds, and are nulled when removed.
create table invoicing_invoice_send (
    id uuid not null primary key,
    tenant_id uuid not null,
    invoice_id uuid not null,
    recipients varchar(3000) null,
    reply_to varchar(320) null,
    pdf_sha256 bytea not null,
    status varchar(10) not null,
    failure_reason varchar(50) null,
    sent_by uuid not null,
    created_at timestamp(6) with time zone not null,
    constraint ck_invoicing_invoice_send_status check (status in ('queued', 'sent', 'failed')),
    constraint fk_invoicing_invoice_send_invoice foreign key (tenant_id, invoice_id) references invoicing_invoice (tenant_id, id)
);
create index ix_invoicing_invoice_send_invoice on invoicing_invoice_send (tenant_id, invoice_id);
