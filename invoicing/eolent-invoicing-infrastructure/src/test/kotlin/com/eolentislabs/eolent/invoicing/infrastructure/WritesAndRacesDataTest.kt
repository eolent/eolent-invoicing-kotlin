package com.eolentislabs.eolent.invoicing.infrastructure

import com.eolentislabs.eolent.invoicing.application.CatalogService
import com.eolentislabs.eolent.invoicing.application.CatalogStore
import com.eolentislabs.eolent.invoicing.application.CreateBankAccount
import com.eolentislabs.eolent.invoicing.application.CreateSeller
import com.eolentislabs.eolent.invoicing.application.CreateSeries
import com.eolentislabs.eolent.invoicing.application.SellerService
import com.eolentislabs.eolent.invoicing.application.SellerStore
import com.eolentislabs.eolent.invoicing.domain.CustomerSetting
import com.eolentislabs.eolent.invoicing.domain.Seller
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import jakarta.persistence.EntityManager
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** PRD S3 (a write of two parts happens whole) and X4 (a race past a uniqueness check is a conflict) on a real database. */
class WritesAndRacesDataTest
    @Autowired
    constructor(
        stores: InvoicingStores,
        unit: UnitOfWork,
        private val ids: IdGenerator,
        sequences: SequenceAdmin,
        jdbc: JdbcTemplate,
        private val em: EntityManager,
    ) : RulesDataShop(stores, unit, ids, sequences, jdbc) {
        /** The seller store whose [at]th save does [then] after (or instead of) writing. */
        private inner class Interrupted(
            private val at: Int,
            private val write: Boolean = true,
            private val then: () -> Unit,
        ) : SellerStore by stores.sellers {
            private var saves = 0

            override fun save(seller: Seller) {
                saves++
                if (saves == at && !write) then()
                stores.sellers.save(seller)
                stores.sellers.flush()
                if (saves == at && write) then()
            }
        }

        private fun sellers(store: SellerStore) = SellerService(store, stores.invoices, companies, InvoicingUnitOfWork(unit), ids, clock)

        private fun failing(at: Int = 1) = sellers(Interrupted(at) { error("The write failed.") })

        private fun seller() = s.sellers.getRequired(sellerId)

        private fun accounts() =
            seller()
                .bankAccounts
                .sortedBy { it.name }
                .joinToString { it.name + if (it.isDefault) "*" else "" }

        private fun add(
            name: String,
            isDefault: Boolean,
            service: SellerService = s.sellers,
        ) = service.addBankAccount(sellerId, CreateBankAccount(name, null, null, "1/0100", isDefault)) { }

        private fun account(name: String) = seller().bankAccounts.single { it.name == name }.id

        @Test
        @Trait("requirement", "S3")
        fun `a series is replaced whole or not at all`(): Unit =
            inTenant {
                val next = CreateSeries("B{counter:000}", 1)
                assertFailsWith<IllegalStateException> { failing().addSeries(sellerId, next) { } }
                assertTrue(seller().series.single().isActive)

                s.sellers.addSeries(sellerId, next) { }
                assertEquals(2, seller().series.size)
                assertEquals("B{counter:000}", seller().series.single { it.isActive }.format)
            }

        @Test
        @Trait("requirement", "S3")
        fun `the default bank account is added, chosen and removed whole or not at all`(): Unit =
            inTenant {
                add("A", false)
                assertFailsWith<IllegalStateException> { add("B", true, failing()) }
                assertEquals("A*", accounts())
                add("B", true)
                assertEquals("A, B*", accounts())

                val first = account("A")
                assertFailsWith<IllegalStateException> { failing().makeDefault(sellerId, first) { } }
                assertEquals("A, B*", accounts())
                s.sellers.makeDefault(sellerId, first) { }
                assertEquals("A*, B", accounts())

                // The removal is saved before the next account is promoted: a failure between the two keeps both.
                assertFailsWith<IllegalStateException> { failing().removeBankAccount(sellerId, first) { } }
                assertEquals("A*, B", accounts())
                assertFailsWith<IllegalStateException> { failing(2).removeBankAccount(sellerId, first) { } }
                assertEquals("A*, B", accounts())
                s.sellers.removeBankAccount(sellerId, first) { }
                assertEquals("B*", accounts())
            }

        @Test
        @Trait("requirement", "S3")
        fun `a dropped connection in a write asks the client to try again and nothing is saved`(): Unit =
            inTenant {
                val drop = {
                    val own =
                        if (InvoicingDatabase.isMySql) "select connection_id()" else "select pg_backend_pid()"
                    val session = (em.createNativeQuery(own).singleResult as Number).toLong()
                    // Another thread has a connection of its own to end this one with.
                    val pool = Executors.newSingleThreadExecutor()
                    try {
                        pool
                            .submit {
                                jdbc.execute(
                                    if (InvoicingDatabase.isMySql) "kill $session" else "select pg_terminate_backend($session, 5000)",
                                )
                            }.get(30, TimeUnit.SECONDS)
                    } finally {
                        pool.shutdownNow()
                    }
                    Unit
                }
                val service = sellers(Interrupted(1, write = false, then = drop))
                val refused = assertFailsWith<PlatformException> { service.addSeries(sellerId, CreateSeries("B{counter:000}", 1)) { } }
                assertEquals(503, refused.type.status)
                assertEquals("Eolent.Unavailable", refused.type.code.value)
                assertNotNull(refused.cause)
                assertTrue(seller().series.single().isActive)
            }

        @Test
        @Trait("requirement", "X4")
        fun `a write that loses a race past a uniqueness check without a message of its own is a conflict`(): Unit =
            inTenant {
                s.catalog.setSettings(customer, null, "first@example.com")
                // A store that never sees the row of the winner: the unique index is what refuses.
                val blind =
                    object : CatalogStore by stores.catalog {
                        override fun findSettings(customerCompanyId: UUID): CustomerSetting? = null
                    }
                val catalog = CatalogService(blind, companies, unit, ids, clock, stores.sends)
                val refused = assertFailsWith<ModuleException> { catalog.setSettings(customer, null, "second@example.com") }
                assertEquals("Invoicing.Request.Conflict", refused.type.code.value)
                assertEquals(409, refused.type.status)
                assertEquals("first@example.com", s.catalog.getSettings(customer)?.invoicingEmail)
            }

        @Test
        @Trait("requirement", "X4")
        fun `many registrations of one seller at once give one seller and expected errors`() {
            val company = companies.put("Registered at once")
            val pool = Executors.newFixedThreadPool(8)
            val results =
                try {
                    pool
                        .invokeAll(
                            List(8) {
                                Callable {
                                    inTenant {
                                        try {
                                            s.sellers.create(CreateSeller(company, "CZK"))
                                            "created"
                                        } catch (e: ValidationException) {
                                            e.items
                                                .single()
                                                .code.value
                                        } catch (e: ModuleException) {
                                            e.type.code.value
                                        } catch (e: PlatformException) {
                                            e.type.code.value
                                        } catch (e: com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException) {
                                            "conflict ${e.javaClass.simpleName}"
                                        }
                                    }
                                }
                            },
                            60,
                            TimeUnit.SECONDS,
                        ).map { it.get() }
                } finally {
                    pool.shutdownNow()
                }
            assertEquals(1, results.count { it == "created" }, "$results")
            assertTrue(
                results.all {
                    it in listOf("created", "Invoicing.Seller.AlreadyRegistered", "Invoicing.Request.Conflict") ||
                        it.startsWith("conflict")
                },
                "$results",
            )
        }
    }
