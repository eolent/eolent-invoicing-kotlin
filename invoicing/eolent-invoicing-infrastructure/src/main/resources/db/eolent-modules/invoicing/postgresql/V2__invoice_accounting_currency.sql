-- The accounting currency an invoice keeps (hub docs/prd/invoicing.md I1). Confirmed invoices take their seller's; drafts stay
-- empty, so one in a foreign currency needs its conversion rate set again before it is confirmed.
alter table invoicing_invoice add column accounting_currency char(3) null;

update invoicing_invoice i set accounting_currency = s.accounting_currency
from invoicing_seller s
where s.tenant_id = i.tenant_id and s.id = i.seller_id and i.status = 'confirmed';
