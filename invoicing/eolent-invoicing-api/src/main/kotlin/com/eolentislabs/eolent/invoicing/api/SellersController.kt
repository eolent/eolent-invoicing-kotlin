package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.application.CreateSeller
import com.eolentislabs.eolent.invoicing.application.CreateSeries
import com.eolentislabs.eolent.invoicing.application.SellerService
import com.eolentislabs.eolent.invoicing.domain.Seller
import com.eolentislabs.eolent.web.security.EolentOperation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import io.swagger.v3.oas.annotations.parameters.RequestBody as SwaggerRequestBody

/** The seller operations of the manifest (`invoicingSeller*`). */
@RestController
public class SellersController(
    private val sellers: SellerService,
) {
    @GetMapping("/api/v1/sellers")
    @EolentOperation("invoicingSellersList")
    public fun list(
        @RequestParam(required = false) includeDeactivated: Boolean?,
    ): MasterList<SellerResponse> = MasterList(sellers.list(includeDeactivated == true).map(::show))

    @PostMapping("/api/v1/sellers")
    @EolentOperation("invoicingSellersCreate", idempotent = true)
    @ResponseStatus(HttpStatus.CREATED)
    public fun create(
        @RequestBody body: CreateSeller,
        response: HttpServletResponse,
    ): SellerResponse {
        val seller = sellers.create(body)
        response.setHeader("Location", "/api/v1/sellers/${seller.id}")
        return shown(seller, response)
    }

    @GetMapping("/api/v1/sellers/{sellerId}")
    @EolentOperation("invoicingSellersGet")
    public fun get(
        @PathVariable sellerId: String,
        response: HttpServletResponse,
    ): SellerResponse = shown(sellers.getRequired(id(sellerId)), response)

    @PatchMapping("/api/v1/sellers/{sellerId}", consumes = ["application/merge-patch+json", "application/json"])
    @EolentOperation("invoicingSellersUpdate", ifMatch = true)
    public fun update(
        @PathVariable sellerId: String,
        @SwaggerRequestBody(content = [Content(schema = Schema(implementation = SellerPatchBody::class))])
        @RequestBody patch: JsonNode,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): SellerResponse = shown(sellers.update(id(sellerId), patch) { request.requireIfMatch(it.version) }, response)

    @PostMapping("/api/v1/sellers/{sellerId}/deactivate")
    @EolentOperation("invoicingSellersDeactivate", ifMatch = true)
    public fun deactivate(
        @PathVariable sellerId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): SellerResponse = shown(sellers.deactivate(id(sellerId)) { request.requireIfMatch(it.version) }, response)

    @PostMapping("/api/v1/sellers/{sellerId}/reactivate")
    @EolentOperation("invoicingSellersReactivate", ifMatch = true)
    public fun reactivate(
        @PathVariable sellerId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): SellerResponse = shown(sellers.reactivate(id(sellerId)) { request.requireIfMatch(it.version) }, response)

    @PostMapping("/api/v1/sellers/{sellerId}/bank-accounts")
    @EolentOperation("invoicingSellerBankAccountsCreate", idempotent = true, ifMatch = true)
    @ResponseStatus(HttpStatus.CREATED)
    public fun addBankAccount(
        @PathVariable sellerId: String,
        @RequestBody body: CreateBankAccountBody,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): SellerResponse {
        val seller = sellers.addBankAccount(id(sellerId), body.toRequest()) { request.requireIfMatch(it.version) }
        response.setHeader("Location", "/api/v1/sellers/${seller.id}")
        return shown(seller, response)
    }

    @PostMapping("/api/v1/sellers/{sellerId}/bank-accounts/{accountId}/make-default")
    @EolentOperation("invoicingSellerBankAccountsMakeDefault", ifMatch = true)
    public fun makeDefault(
        @PathVariable sellerId: String,
        @PathVariable accountId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): SellerResponse = shown(sellers.makeDefault(id(sellerId), id(accountId)) { request.requireIfMatch(it.version) }, response)

    @PostMapping("/api/v1/sellers/{sellerId}/series")
    @EolentOperation("invoicingSellerSeriesCreate", idempotent = true, ifMatch = true)
    @ResponseStatus(HttpStatus.CREATED)
    public fun addSeries(
        @PathVariable sellerId: String,
        @RequestBody body: CreateSeries,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): SellerResponse {
        val seller = sellers.addSeries(id(sellerId), body) { request.requireIfMatch(it.version) }
        response.setHeader("Location", "/api/v1/sellers/${seller.id}")
        return shown(seller, response)
    }

    private fun shown(
        seller: Seller,
        response: HttpServletResponse,
    ): SellerResponse {
        response.version(seller.version)
        return show(seller)
    }
}
