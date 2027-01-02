-- The stored PDF of a confirmed invoice or credit note (PRD IS3): written once and never changed.
create table invoicing_issued_file (
    tenant_id binary(16) not null,
    document_id binary(16) not null,
    file_id binary(16) not null,
    sha256 varbinary(32) not null,
    origin varchar(20) not null,
    created_at datetime(6) not null,
    constraint pk_invoicing_issued_file primary key (tenant_id, document_id),
    constraint ck_invoicing_issued_file_origin check (origin in ('issued', 'completedLater', 'oldSystem')),
    constraint fk_invoicing_issued_file_document foreign key (tenant_id, document_id) references invoicing_invoice (tenant_id, id)
) engine=InnoDB default charset=utf8mb4 collate=utf8mb4_0900_bin;
