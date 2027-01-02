-- The stored PDF of a confirmed invoice or credit note (PRD IS3): written once and never changed.
create table invoicing_issued_file (
    tenant_id uuid not null,
    document_id uuid not null,
    file_id uuid not null,
    sha256 bytea not null,
    origin varchar(20) not null,
    created_at timestamp(6) with time zone not null,
    constraint pk_invoicing_issued_file primary key (tenant_id, document_id),
    constraint ck_invoicing_issued_file_origin check (origin in ('issued', 'completedLater', 'oldSystem')),
    constraint fk_invoicing_issued_file_document foreign key (tenant_id, document_id) references invoicing_invoice (tenant_id, id)
);
