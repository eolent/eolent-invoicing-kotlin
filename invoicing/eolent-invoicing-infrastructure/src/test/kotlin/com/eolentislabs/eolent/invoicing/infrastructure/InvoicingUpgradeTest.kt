package com.eolentislabs.eolent.invoicing.infrastructure

import org.flywaydb.core.Flyway
import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.mysql.MySQLContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

/** The upgrade of a database that holds data (PRD I1): its own empty database, migrated to the first version, filled, upgraded. */
class InvoicingUpgradeTest {
    private val vendor = if (InvoicingDatabase.isMySql) "mysql" else "postgresql"

    private fun database(): JdbcDatabaseContainer<*> =
        if (InvoicingDatabase.isMySql) MySQLContainer(InvoicingDatabase.image) else PostgreSQLContainer(InvoicingDatabase.image)

    @Test
    @Trait("requirement", "I1")
    fun `the upgrade gives every confirmed invoice the accounting currency of its seller`() {
        database().use { db ->
            db.start()

            fun flyway(target: String) =
                Flyway
                    .configure()
                    .dataSource(db.jdbcUrl, db.username, db.password)
                    .locations("classpath:db/eolent-modules/invoicing/$vendor")
                    .target(target)
                    .load()
                    .migrate()

            flyway("1")
            DriverManager.getConnection(db.jdbcUrl, db.username, db.password).use { connection ->
                fun run(sql: String) = connection.createStatement().use { it.execute(sql) }

                fun uuid() =
                    UUID.randomUUID().toString().let {
                        if (InvoicingDatabase.isMySql) "unhex('${it.replace("-", "")}')" else "'$it'"
                    }
                val tenant = uuid()
                val now = "current_timestamp"
                for (accounting in listOf("CZK", "EUR")) {
                    val seller = uuid()
                    run(
                        "insert into invoicing_seller (id, tenant_id, company_id, default_currency, accounting_currency, " +
                            "default_payment_term_days, status, etag, created_at, updated_at, lock_version) " +
                            "values ($seller, $tenant, ${uuid()}, 'USD', '$accounting', 0, 'active', 'e', $now, $now, 0)",
                    )
                    val columns =
                        "id, tenant_id, document_type, seller_id, customer_company_id, currency, issue_date, tax_point_date, " +
                            "due_date, payment_term_days, is_reverse_charge, conversion_rate, legacy_number, etag, created_at, " +
                            "updated_at, lock_version, status"

                    fun values() =
                        "${uuid()}, $tenant, 'invoice', $seller, ${uuid()}, 'USD', '2026-01-01', '2026-01-01', '2026-01-01', 0, " +
                            "false, 20, false, 'e', $now, $now, 0"
                    run("insert into invoicing_invoice ($columns) values (${values()}, 'draft')")
                    run(
                        "insert into invoicing_invoice ($columns, document_number, confirmed_at, total_lines, grand_total, " +
                            "total_lines_accounting, grand_total_accounting, snapshot) " +
                            "values (${values()}, 'confirmed', '$accounting-1', $now, 1, 1, 1, 1, '{}')",
                    )
                }
                flyway("latest")
                connection.createStatement().use { statement ->
                    val rows = statement.executeQuery("select status, document_number, accounting_currency from invoicing_invoice")
                    val found = mutableListOf<String>()
                    while (rows.next()) found += "${rows.getString(1)} ${rows.getString(2)} ${rows.getString(3)}"
                    assertEquals(
                        listOf("confirmed CZK-1 CZK", "confirmed EUR-1 EUR", "draft null null", "draft null null"),
                        found.sorted(),
                    )
                }
            }
        }
    }
}
