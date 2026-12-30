package com.eolentislabs.eolent.invoicing.infrastructure

/** Names the PRD requirement a test proves; read by the hub's requirements check from the source. */
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS)
@Retention(AnnotationRetention.SOURCE)
@Repeatable
internal annotation class Trait(
    val name: String,
    val value: String,
)
