-- The accounting currency an invoice keeps (hub docs/prd/invoicing.md I1). Confirmed invoices take their seller's; drafts stay
-- empty, so one in a foreign currency needs its conversion rate set again before it is confirmed.
alter table invoicing_invoice add column accounting_currency char(3) null;

update invoicing_invoice i
join invoicing_seller s on s.tenant_id = i.tenant_id and s.id = i.seller_id
set i.accounting_currency = s.accounting_currency
where i.status = 'confirmed';
