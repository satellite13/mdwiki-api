package com.mdwiki.dto

import com.fasterxml.jackson.annotation.JsonProperty

data class GraphNode(
    val slug: String,
    val title: String,
    val tags: List<String>,
    // Прежний HTTP-контракт: Jackson 2 отдавал Kotlin `isCurrent` как `current`.
    @get:JsonProperty("current")
    @param:JsonProperty("current")
    val isCurrent: Boolean,
    val exists: Boolean = true
)

data class GraphEdge(
    val source: String,
    val target: String
)

data class GraphResponse(
    val nodes: List<GraphNode>,
    val edges: List<GraphEdge>
)
