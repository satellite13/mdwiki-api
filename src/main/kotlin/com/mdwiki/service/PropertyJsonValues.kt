package com.mdwiki.service

import tools.jackson.databind.JsonNode

/** Converts Jackson tree nodes into plain JSON-compatible values for HTTP responses. */
object PropertyJsonValues {
    fun toWire(node: JsonNode?): Any? = when {
        node == null || node.isNull || node.isMissingNode -> null
        node.isBoolean -> node.booleanValue()
        node.isNumber -> if (node.isIntegralNumber) node.longValue() else node.decimalValue()
        node.isTextual -> node.asText()
        node.isArray -> node.values().map { toWire(it) }
        node.isObject -> node.properties().associate { it.key to toWire(it.value) }
        else -> node.asText()
    }
}
