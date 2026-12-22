package shared

class Request(val method: String, val path: String, val body: Map<String, Any> = emptyMap(), val key: String? = null)
data class Response(val status: Int, val body: Any? = null)

/** What a handler sees: the segments that `{name}` in the path matched, the fields of the body, and the request key. */
class Args(private val path: Map<String, String>, private val request: Request) {
    val key get() = request.key
    fun text(name: String): String = path[name] ?: request.body[name] as? String ?: throw BadRequest(name)
    fun number(name: String): Long = path[name]?.toLongOrNull() ?: (request.body[name] as? Number)?.toLong() ?: throw BadRequest(name)
}

class BadRequest(field: String) : RuntimeException("missing or malformed: $field", null, false, false)

class Route(private val method: String, path: String, val handle: (Args) -> Response) {
    private val parts = path.split('/')

    fun match(method: String, path: List<String>): Map<String, String>? {
        if (method != this.method || path.size != parts.size) return null
        var found = emptyMap<String, String>()
        for ((part, given) in parts.zip(path)) if (part.startsWith("{")) found = found + (part.trim('{', '}') to given) else if (part != given) return null
        return found
    }
}

fun router(routes: List<Route>): (Request) -> Response = { request ->
    val path = request.path.split('/')
    routes.firstNotNullOfOrNull { route -> route.match(request.method, path)?.let { route to it } }
        ?.let { (route, found) -> try { route.handle(Args(found, request)) } catch (e: BadRequest) { Response(400, e.message) } }
        ?: Response(404, "no such path")
}
