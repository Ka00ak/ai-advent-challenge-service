package com.secondbrain.server

import com.secondbrain.server.demo.DemoSeeder
import com.secondbrain.server.domain.DEFAULT_USER_ID
import com.secondbrain.server.graph.GraphService
import com.secondbrain.shared.ApiRoutes
import com.secondbrain.shared.DemoSeedResponse
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post

fun Route.graphRoutes(
    graph: GraphService,
    seeder: DemoSeeder,
) {
    get(ApiRoutes.GRAPH) {
        val tag = call.request.queryParameters["tag"]
        val includeArchived = call.request.queryParameters["includeArchived"]
            ?.lowercase()
            ?.let { it == "true" || it == "1" }
            ?: false
        call.respond(graph.graph(DEFAULT_USER_ID, tag, includeArchived))
    }

    get("/api/notes/{id}/links") {
        val id = call.parameters["id"].orEmpty()
        val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 8
        call.respond(graph.links(id, DEFAULT_USER_ID, limit))
    }

    post(ApiRoutes.DEMO_SEED) {
        val added = seeder.seedIfMissing(DEFAULT_USER_ID)
        val total = graph.graph(DEFAULT_USER_ID).nodes.size
        call.respond(DemoSeedResponse(added = added, total = total))
    }
}
