package com.eolentislabs.eolent.invoicing.api

/**
 * The words of the printed invoice in the twelve languages of the platform (the languages plan, step L6). English and
 * Czech are the texts that have always been in use. The other ten are machine drafts by Claude that no native speaker or
 * accountant has read yet: the invoice carries tax terms with a legal meaning (the date of the taxable supply, the
 * reverse charge, the number of the tax register), so a language is **held** until its table has been read, and a held
 * language prints in English ([RELEASED_CULTURES]).
 *
 * A correction by a native speaker is one pull request that changes the table, adds the language to [RELEASED_CULTURES]
 * and changes the column "Invoice print" of `docs/languages.md` of the hub from *held* to *reviewed*; the CI of this
 * repository compares the list with that column.
 */
internal object InvoicePrintLabels {
    /**
     * The languages whose table has been read and that print in their own words; every other language prints in
     * English. Keep it on one line: the hub's check reads it.
     */
    val RELEASED_CULTURES: Set<String> = setOf("en", "cs")

    /**
     * The language of the print and its words for a language tag of the invoice (`cs-CZ`, `pt`, `zh-Hans`): the tag is
     * matched to the twelve like a browser language, and a held or unknown one gets English.
     */
    fun forTag(tag: String?): Pair<String, Map<String, String>> {
        val code = supported(tag)
        val used = if (code != null && code in RELEASED_CULTURES) code else "en"
        return used to tables.getValue(used)
    }

    /**
     * The language of the list that [tag] names, or null: the part before a dash, `pt` and every `pt-*` is `pt-BR`,
     * `zh` and `zh-CN`, `zh-SG`, `zh-Hans` are `zh-Hans`, Traditional Chinese (`zh-TW`, `zh-HK`, `zh-MO`, `zh-Hant`)
     * is none, and a script wins over a region (`zh-Hans-HK` is `zh-Hans`).
     */
    fun supported(tag: String?): String? {
        val parts =
            tag
                .orEmpty()
                .trim()
                .replace('_', '-')
                .lowercase()
                .split('-')
        val language = parts.first()
        return when (language) {
            "zh" -> if ("hans" in parts || parts.none { it in TRADITIONAL }) "zh-Hans" else null
            "pt" -> "pt-BR"
            else -> tables.keys.firstOrNull { it == language }
        }
    }

    private val TRADITIONAL = setOf("hant", "tw", "hk", "mo")

    val tables: Map<String, Map<String, String>> =
        mapOf(
            "en" to
                mapOf(
                    "title" to "Invoice",
                    "seller" to "Seller",
                    "customer" to "Customer",
                    "regno" to "Registration no.",
                    "taxno" to "Tax no.",
                    "issued" to "Issued",
                    "taxpoint" to "Tax point",
                    "due" to "Due",
                    "vs" to "Variable symbol",
                    "bank" to "Bank account",
                    "narration" to "Description",
                    "qty" to "Quantity",
                    "price" to "Unit price",
                    "rate" to "VAT %",
                    "total" to "Total",
                    "base" to "Base",
                    "vat" to "VAT",
                    "grand" to "Total to pay",
                    "reverse" to "Reverse charge: the customer accounts for the VAT.",
                    "note" to "Note",
                    "accounting" to "In the accounting currency",
                ),
            "cs" to
                mapOf(
                    "title" to "Faktura",
                    "seller" to "Dodavatel",
                    "customer" to "Odběratel",
                    "regno" to "IČO",
                    "taxno" to "DIČ",
                    "issued" to "Datum vystavení",
                    "taxpoint" to "Datum zdanitelného plnění",
                    "due" to "Splatnost",
                    "vs" to "Variabilní symbol",
                    "bank" to "Bankovní účet",
                    "narration" to "Popis",
                    "qty" to "Množství",
                    "price" to "Cena za jednotku",
                    "rate" to "DPH %",
                    "total" to "Celkem",
                    "base" to "Základ",
                    "vat" to "DPH",
                    "grand" to "Celkem k úhradě",
                    "reverse" to "Daň odvede zákazník (přenesená daňová povinnost).",
                    "note" to "Poznámka",
                    "accounting" to "V účetní měně",
                ),
            "de" to
                mapOf(
                    "title" to "Rechnung",
                    "seller" to "Verkäufer",
                    "customer" to "Kunde",
                    "regno" to "Registernr.",
                    "taxno" to "Steuernr.",
                    "issued" to "Rechnungsdatum",
                    "taxpoint" to "Leistungsdatum",
                    "due" to "Fällig am",
                    "vs" to "Variabler Verweis",
                    "bank" to "Bankkonto",
                    "narration" to "Beschreibung",
                    "qty" to "Menge",
                    "price" to "Einzelpreis",
                    "rate" to "MwSt. %",
                    "total" to "Gesamt",
                    "base" to "Bemessungsgrundlage",
                    "vat" to "MwSt.",
                    "grand" to "Zu zahlender Betrag",
                    "reverse" to "Steuerschuldnerschaft des Leistungsempfängers (Reverse Charge): Der Kunde schuldet die MwSt.",
                    "note" to "Anmerkung",
                    "accounting" to "In der Buchhaltungswährung",
                ),
            "es" to
                mapOf(
                    "title" to "Factura",
                    "seller" to "Vendedor",
                    "customer" to "Cliente",
                    "regno" to "N.º de registro",
                    "taxno" to "N.º fiscal",
                    "issued" to "Fecha de emisión",
                    "taxpoint" to "Fecha de operación",
                    "due" to "Vencimiento",
                    "vs" to "Símbolo variable",
                    "bank" to "Cuenta bancaria",
                    "narration" to "Descripción",
                    "qty" to "Cantidad",
                    "price" to "Precio unitario",
                    "rate" to "IVA %",
                    "total" to "Total",
                    "base" to "Base imponible",
                    "vat" to "IVA",
                    "grand" to "Total a pagar",
                    "reverse" to "Inversión del sujeto pasivo: el cliente liquida el IVA.",
                    "note" to "Nota",
                    "accounting" to "En la moneda contable",
                ),
            "fr" to
                mapOf(
                    "title" to "Facture",
                    "seller" to "Vendeur",
                    "customer" to "Client",
                    "regno" to "N° d'immatriculation",
                    "taxno" to "N° fiscal",
                    "issued" to "Date d'émission",
                    "taxpoint" to "Date de la prestation",
                    "due" to "Échéance",
                    "vs" to "Symbole variable",
                    "bank" to "Compte bancaire",
                    "narration" to "Description",
                    "qty" to "Quantité",
                    "price" to "Prix unitaire",
                    "rate" to "TVA %",
                    "total" to "Total",
                    "base" to "Base",
                    "vat" to "TVA",
                    "grand" to "Total à payer",
                    "reverse" to "Autoliquidation : le client doit la TVA.",
                    "note" to "Remarque",
                    "accounting" to "Dans la devise comptable",
                ),
            "it" to
                mapOf(
                    "title" to "Fattura",
                    "seller" to "Venditore",
                    "customer" to "Cliente",
                    "regno" to "N. di registrazione",
                    "taxno" to "N. fiscale",
                    "issued" to "Data di emissione",
                    "taxpoint" to "Data dell'operazione",
                    "due" to "Scadenza",
                    "vs" to "Simbolo variabile",
                    "bank" to "Conto bancario",
                    "narration" to "Descrizione",
                    "qty" to "Quantità",
                    "price" to "Prezzo unitario",
                    "rate" to "IVA %",
                    "total" to "Totale",
                    "base" to "Imponibile",
                    "vat" to "IVA",
                    "grand" to "Totale da pagare",
                    "reverse" to "Inversione contabile: l'IVA è dovuta dal cliente.",
                    "note" to "Nota",
                    "accounting" to "Nella valuta contabile",
                ),
            "pt-BR" to
                mapOf(
                    "title" to "Fatura",
                    "seller" to "Vendedor",
                    "customer" to "Cliente",
                    "regno" to "N.º de registro",
                    "taxno" to "N.º fiscal",
                    "issued" to "Data de emissão",
                    "taxpoint" to "Data da operação",
                    "due" to "Vencimento",
                    "vs" to "Símbolo variável",
                    "bank" to "Conta bancária",
                    "narration" to "Descrição",
                    "qty" to "Quantidade",
                    "price" to "Preço unitário",
                    "rate" to "IVA %",
                    "total" to "Total",
                    "base" to "Base",
                    "vat" to "IVA",
                    "grand" to "Total a pagar",
                    "reverse" to "Autoliquidação: o cliente recolhe o IVA.",
                    "note" to "Observação",
                    "accounting" to "Na moeda contábil",
                ),
            "pl" to
                mapOf(
                    "title" to "Faktura",
                    "seller" to "Sprzedawca",
                    "customer" to "Nabywca",
                    "regno" to "Numer rejestrowy",
                    "taxno" to "NIP",
                    "issued" to "Data wystawienia",
                    "taxpoint" to "Data dokonania dostawy",
                    "due" to "Termin płatności",
                    "vs" to "Symbol zmienny",
                    "bank" to "Rachunek bankowy",
                    "narration" to "Opis",
                    "qty" to "Ilość",
                    "price" to "Cena jednostkowa",
                    "rate" to "VAT %",
                    "total" to "Razem",
                    "base" to "Podstawa",
                    "vat" to "VAT",
                    "grand" to "Razem do zapłaty",
                    "reverse" to "Odwrotne obciążenie: podatek rozlicza nabywca.",
                    "note" to "Uwagi",
                    "accounting" to "W walucie księgowej",
                ),
            "nl" to
                mapOf(
                    "title" to "Factuur",
                    "seller" to "Verkoper",
                    "customer" to "Klant",
                    "regno" to "Registratienr.",
                    "taxno" to "Belastingnr.",
                    "issued" to "Factuurdatum",
                    "taxpoint" to "Datum van de levering",
                    "due" to "Vervaldatum",
                    "vs" to "Variabel symbool",
                    "bank" to "Bankrekening",
                    "narration" to "Omschrijving",
                    "qty" to "Aantal",
                    "price" to "Eenheidsprijs",
                    "rate" to "btw %",
                    "total" to "Totaal",
                    "base" to "Grondslag",
                    "vat" to "btw",
                    "grand" to "Totaal te betalen",
                    "reverse" to "Btw verlegd: de klant is de btw verschuldigd.",
                    "note" to "Opmerking",
                    "accounting" to "In de boekhoudvaluta",
                ),
            "sk" to
                mapOf(
                    "title" to "Faktúra",
                    "seller" to "Predávajúci",
                    "customer" to "Odberateľ",
                    "regno" to "IČO",
                    "taxno" to "DIČ",
                    "issued" to "Dátum vystavenia",
                    "taxpoint" to "Dátum dodania",
                    "due" to "Splatnosť",
                    "vs" to "Variabilný symbol",
                    "bank" to "Bankový účet",
                    "narration" to "Popis",
                    "qty" to "Množstvo",
                    "price" to "Cena za jednotku",
                    "rate" to "DPH %",
                    "total" to "Spolu",
                    "base" to "Základ",
                    "vat" to "DPH",
                    "grand" to "Spolu na úhradu",
                    "reverse" to "Prenesenie daňovej povinnosti: daň odvedie zákazník.",
                    "note" to "Poznámka",
                    "accounting" to "V účtovnej mene",
                ),
            "ja" to
                mapOf(
                    "title" to "請求書",
                    "seller" to "販売者",
                    "customer" to "顧客",
                    "regno" to "登録番号",
                    "taxno" to "税番号",
                    "issued" to "発行日",
                    "taxpoint" to "課税時点",
                    "due" to "支払期日",
                    "vs" to "可変シンボル",
                    "bank" to "銀行口座",
                    "narration" to "内容",
                    "qty" to "数量",
                    "price" to "単価",
                    "rate" to "付加価値税 %",
                    "total" to "合計",
                    "base" to "課税標準",
                    "vat" to "付加価値税",
                    "grand" to "お支払い合計",
                    "reverse" to "リバースチャージ：付加価値税は顧客が申告・納付します。",
                    "note" to "備考",
                    "accounting" to "会計通貨",
                ),
            "zh-Hans" to
                mapOf(
                    "title" to "发票",
                    "seller" to "卖方",
                    "customer" to "客户",
                    "regno" to "注册号",
                    "taxno" to "税号",
                    "issued" to "开票日期",
                    "taxpoint" to "纳税义务发生日期",
                    "due" to "到期日",
                    "vs" to "可变符号",
                    "bank" to "银行账户",
                    "narration" to "说明",
                    "qty" to "数量",
                    "price" to "单价",
                    "rate" to "增值税 %",
                    "total" to "合计",
                    "base" to "税基",
                    "vat" to "增值税",
                    "grand" to "应付总额",
                    "reverse" to "逆向征税：由客户申报增值税。",
                    "note" to "备注",
                    "accounting" to "记账货币",
                ),
        )
}
