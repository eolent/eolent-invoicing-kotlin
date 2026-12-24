package com.eolentislabs.eolent.invoicing.api

import com.eolentislabs.eolent.invoicing.application.CatalogService
import com.eolentislabs.eolent.invoicing.domain.CustomerGroup
import com.eolentislabs.eolent.invoicing.domain.MeasurementUnit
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
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import io.swagger.v3.oas.annotations.parameters.RequestBody as SwaggerRequestBody

/** The units operations of the manifest (`invoicingUnits*`). */
@RestController
public class UnitsController(
    private val catalog: CatalogService,
) {
    @GetMapping("/api/v1/units")
    @EolentOperation("invoicingUnitsList")
    public fun list(
        @RequestParam(required = false) includeDeactivated: Boolean?,
    ): MasterList<NamedResponse> = MasterList(catalog.listUnits(includeDeactivated == true).map(::show))

    @PostMapping("/api/v1/units")
    @EolentOperation("invoicingUnitsCreate", idempotent = true)
    @ResponseStatus(HttpStatus.CREATED)
    public fun create(
        @RequestBody body: NameBody,
        response: HttpServletResponse,
    ): NamedResponse {
        val created = catalog.createUnit(body.name)
        response.setHeader("Location", "/api/v1/units/${created.id}")
        return shown(created, response)
    }

    @GetMapping("/api/v1/units/{unitId}")
    @EolentOperation("invoicingUnitsGet")
    public fun get(
        @PathVariable unitId: String,
        response: HttpServletResponse,
    ): NamedResponse = shown(catalog.getUnit(id(unitId)), response)

    @PatchMapping("/api/v1/units/{unitId}", consumes = ["application/merge-patch+json", "application/json"])
    @EolentOperation("invoicingUnitsUpdate", ifMatch = true)
    public fun update(
        @PathVariable unitId: String,
        @SwaggerRequestBody(content = [Content(schema = Schema(implementation = NamePatchBody::class))])
        @RequestBody patch: JsonNode,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): NamedResponse = shown(catalog.renameUnit(id(unitId), patch) { request.requireIfMatch(it.version) }, response)

    @PostMapping("/api/v1/units/{unitId}/deactivate")
    @EolentOperation("invoicingUnitsDeactivate", ifMatch = true)
    public fun deactivate(
        @PathVariable unitId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): NamedResponse = shown(catalog.setUnitActive(id(unitId), false) { request.requireIfMatch(it.version) }, response)

    @PostMapping("/api/v1/units/{unitId}/reactivate")
    @EolentOperation("invoicingUnitsReactivate", ifMatch = true)
    public fun reactivate(
        @PathVariable unitId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): NamedResponse = shown(catalog.setUnitActive(id(unitId), true) { request.requireIfMatch(it.version) }, response)

    private fun shown(
        record: MeasurementUnit,
        response: HttpServletResponse,
    ): NamedResponse {
        response.version(record.version)
        return show(record)
    }
}

/** The customer-groups operations of the manifest (`invoicingCustomerGroups*`). */
@RestController
public class CustomerGroupsController(
    private val catalog: CatalogService,
) {
    @GetMapping("/api/v1/customer-groups")
    @EolentOperation("invoicingCustomerGroupsList")
    public fun list(
        @RequestParam(required = false) includeDeactivated: Boolean?,
    ): MasterList<NamedResponse> = MasterList(catalog.listGroups(includeDeactivated == true).map(::show))

    @PostMapping("/api/v1/customer-groups")
    @EolentOperation("invoicingCustomerGroupsCreate", idempotent = true)
    @ResponseStatus(HttpStatus.CREATED)
    public fun create(
        @RequestBody body: NameBody,
        response: HttpServletResponse,
    ): NamedResponse {
        val created = catalog.createGroup(body.name)
        response.setHeader("Location", "/api/v1/customer-groups/${created.id}")
        return shown(created, response)
    }

    @GetMapping("/api/v1/customer-groups/{customerGroupId}")
    @EolentOperation("invoicingCustomerGroupsGet")
    public fun get(
        @PathVariable customerGroupId: String,
        response: HttpServletResponse,
    ): NamedResponse = shown(catalog.getGroup(id(customerGroupId)), response)

    @PatchMapping("/api/v1/customer-groups/{customerGroupId}", consumes = ["application/merge-patch+json", "application/json"])
    @EolentOperation("invoicingCustomerGroupsUpdate", ifMatch = true)
    public fun update(
        @PathVariable customerGroupId: String,
        @SwaggerRequestBody(content = [Content(schema = Schema(implementation = NamePatchBody::class))])
        @RequestBody patch: JsonNode,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): NamedResponse = shown(catalog.renameGroup(id(customerGroupId), patch) { request.requireIfMatch(it.version) }, response)

    @PostMapping("/api/v1/customer-groups/{customerGroupId}/deactivate")
    @EolentOperation("invoicingCustomerGroupsDeactivate", ifMatch = true)
    public fun deactivate(
        @PathVariable customerGroupId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): NamedResponse = shown(catalog.setGroupActive(id(customerGroupId), false) { request.requireIfMatch(it.version) }, response)

    @PostMapping("/api/v1/customer-groups/{customerGroupId}/reactivate")
    @EolentOperation("invoicingCustomerGroupsReactivate", ifMatch = true)
    public fun reactivate(
        @PathVariable customerGroupId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): NamedResponse = shown(catalog.setGroupActive(id(customerGroupId), true) { request.requireIfMatch(it.version) }, response)

    private fun shown(
        record: CustomerGroup,
        response: HttpServletResponse,
    ): NamedResponse {
        response.version(record.version)
        return show(record)
    }
}
