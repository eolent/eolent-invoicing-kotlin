-- Credit notes (hub docs/erd/invoicing.md, ADR 0042): a credit note is a row of invoicing_invoice with the document type
-- 'creditNote', its reason, the invoice it corrects and, on its lines, the invoice lines it credits. Existing rows are
-- invoices (the column has held that since its start) with credited totals of zero.
alter table invoicing_invoice add column reason varchar(1000) null;
alter table invoicing_invoice add column credited_total numeric(14,2) not null default 0;
alter table invoicing_invoice add column credited_total_accounting numeric(14,2) not null default 0;

alter table invoicing_invoice add constraint fk_invoicing_invoice_corrects
    foreign key (tenant_id, corrects_invoice_id) references invoicing_invoice (tenant_id, id);
create index ix_invoicing_invoice_corrects on invoicing_invoice (tenant_id, corrects_invoice_id);
-- MySQL 9.7 does not look for the parent of a new row in a composite foreign key of a table to itself (it does refuse to
-- delete a referenced row), so a second key on the id alone refuses a row that corrects nothing that exists.
alter table invoicing_invoice add constraint fk_invoicing_invoice_corrects_id
    foreign key (corrects_invoice_id) references invoicing_invoice (id);

alter table invoicing_invoice add constraint ck_invoicing_invoice_document_type check (
    (document_type = 'invoice' and corrects_invoice_id is null)
    or (document_type = 'creditNote' and corrects_invoice_id is not null));
-- What confirmed credit notes took from an invoice is never above zero.
alter table invoicing_invoice add constraint ck_invoicing_invoice_credited_total check (
    credited_total <= 0 and credited_total_accounting <= 0);
-- A confirmed credit note has a reason and a total below zero.
alter table invoicing_invoice add constraint ck_invoicing_invoice_credit_note check (
    document_type <> 'creditNote' or status <> 'confirmed' or (reason is not null and grand_total < 0));

alter table invoicing_invoice_line add column corrects_line_id binary(16) null;
alter table invoicing_invoice_line add constraint uq_invoicing_line_key unique (tenant_id, id);
create index ix_invoicing_line_corrects on invoicing_invoice_line (tenant_id, corrects_line_id);
alter table invoicing_invoice_line add constraint fk_invoicing_line_corrects
    foreign key (tenant_id, corrects_line_id) references invoicing_invoice_line (tenant_id, id);
-- The second key, for the same reason as on the invoice.
alter table invoicing_invoice_line add constraint fk_invoicing_line_corrects_id
    foreign key (corrects_line_id) references invoicing_invoice_line (id);
