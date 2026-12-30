package io.github.gbkorr.carapace

import io.github.gbkorr.carapace.core.PathError
import io.github.gbkorr.carapace.core.Sites
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

const val SITE_NOT_PAIRED = "This browser isn't paired with ${BuildConfig.APP_NAME}, so it can't open this site. " +
    "Open it from the file view of the ${BuildConfig.APP_NAME} page on the device that made it."
const val SITE_NONE = "No such site: its session has been deleted (sessions are deleted after they sit idle), " +
    "or it belongs to another device. Sites open only on the browser that owns the session."
const val SITE_HOME = "${BuildConfig.APP_NAME} serves your sessions' web pages here. Open one from the file view: an HTML file's \"Open in new tab\"."

/**
 * Every request that came in on the site port (core/Sites.kt). Nothing else is
 * reachable there: not the API, the web UI or the admin page. GET only.
 */
suspend fun serveSite(api: Api, call: ApplicationCall) {
    for ((k, v) in Sites.HEADERS) call.response.header(k, v)
    call.response.header("Content-Security-Policy", Sites.frameAncestors(call.request.headers[HttpHeaders.Host], BuildConfig.PORT,
        http = api.settings.get().plainHttp || !api.peerOf(call).https))
    if (call.request.httpMethod != HttpMethod.Get) {
        call.response.header(HttpHeaders.Allow, "GET")
        return call.respondText("Only GET here.", status = HttpStatusCode.MethodNotAllowed)
    }
    val uri = call.request.uri
    val rawPath = uri.substringBefore('?')
    val rawQuery = if ('?' in uri) uri.substringAfter('?') else null
    when (val t = Sites.parse(rawPath, rawQuery)) {
        Sites.Target.Bad -> call.respondText("Bad path.", status = HttpStatusCode.BadRequest)
        Sites.Target.Home -> call.respondText(SITE_HOME, status = HttpStatusCode.NotFound)
        is Sites.Target.AddSlash -> call.respondRedirect(t.location)
        is Sites.Target.Path -> {
            val client = siteClient(call, api.tokens)
                ?: return call.respondText(SITE_NOT_PAIRED, status = HttpStatusCode.Unauthorized)
            val s = api.manager.bySiteKey(t.key, client)
                ?: return call.respondText(SITE_NONE, status = HttpStatusCode.NotFound)
            try {
                val r = withContext(Dispatchers.IO) { api.workTree(s).use { Sites.resolve(it, t, rawPath, rawQuery) } }
                when (r) {
                    is Sites.Resolved.AddSlash -> call.respondRedirect(r.location)
                    is Sites.Resolved.Serve -> {
                        // Looking at a page is activity (pushes back idle deletion); its assets aren't counted.
                        if (r.file.name.endsWith(".html", true) || r.file.name.endsWith(".htm", true)) api.manager.touch(s)
                        respondOpened(call, r.file)
                    }
                }
            } catch (e: PathError) {
                if (!call.response.isCommitted) call.respondText((e.message ?: "not found").replaceFirstChar { it.uppercase() } + ".",
                    ContentType.Text.Plain, HttpStatusCode.fromValue(e.status))
            } catch (e: java.nio.file.AccessDeniedException) {
                if (!call.response.isCommitted) call.respondText("Permission denied.", status = HttpStatusCode.Forbidden)
            }
        }
    }
}
