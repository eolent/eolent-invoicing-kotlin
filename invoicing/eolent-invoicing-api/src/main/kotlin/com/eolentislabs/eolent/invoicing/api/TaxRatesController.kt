package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.application.TaxRateService
import com.eolentislabs.eolent.invoicing.domain.TaxRate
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

/** The tax rate operations of the manifest (`invoicingTaxRates*`). */
@RestController
public class TaxRatesController(
    private val rates: TaxRateService,
) {
    @GetMapping("/api/v1/tax-rates")
    @EolentOperation("invoicingTaxRatesList")
    public fun list(
        @RequestParam(required = false) includeDeactivated: Boolean?,
    ): MasterList<TaxRateResponse> = MasterList(rates.list(includeDeactivated == true).map(::show))

    @PostMapping("/api/v1/tax-rates")
    @EolentOperation("invoicingTaxRatesCreate", idempotent = true)
    @ResponseStatus(HttpStatus.CREATED)
    public fun create(
        @RequestBody body: CreateTaxRateBody,
        response: HttpServletResponse,
    ): TaxRateResponse {
        val rate = rates.create(body.toRequest())
        response.setHeader("Location", "/api/v1/tax-rates/${rate.id}")
        return shown(rate, response)
    }

    @GetMapping("/api/v1/tax-rates/{taxRateId}")
    @EolentOperation("invoicingTaxRatesGet")
    public fun get(
        @PathVariable taxRateId: String,
        response: HttpServletResponse,
    ): TaxRateResponse = shown(rates.getRequired(id(taxRateId)), response)

    @PatchMapping("/api/v1/tax-rates/{taxRateId}", consumes = ["application/merge-patch+json", "application/json"])
    @EolentOperation("invoicingTaxRatesUpdate", ifMatch = true)
    public fun update(
        @PathVariable taxRateId: String,
        @SwaggerRequestBody(content = [Content(schema = Schema(implementation = TaxRatePatchBody::class))])
        @RequestBody patch: JsonNode,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): TaxRateResponse = shown(rates.update(id(taxRateId), patch) { request.requireIfMatch(it.version) }, response)

    @PostMapping("/api/v1/tax-rates/{taxRateId}/deactivate")
    @EolentOperation("invoicingTaxRatesDeactivate", ifMatch = true)
    public fun deactivate(
        @PathVariable taxRateId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): TaxRateResponse = shown(rates.deactivate(id(taxRateId)) { request.requireIfMatch(it.version) }, response)

    @PostMapping("/api/v1/tax-rates/{taxRateId}/reactivate")
    @EolentOperation("invoicingTaxRatesReactivate", ifMatch = true)
    public fun reactivate(
        @PathVariable taxRateId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): TaxRateResponse = shown(rates.reactivate(id(taxRateId)) { request.requireIfMatch(it.version) }, response)

    private fun shown(
        rate: TaxRate,
        response: HttpServletResponse,
    ): TaxRateResponse {
        response.version(rate.version)
        return show(rate)
    }
}
