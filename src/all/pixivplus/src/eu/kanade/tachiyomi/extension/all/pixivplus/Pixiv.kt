package eu.kanade.tachiyomi.extension.all.pixivplus

import android.app.Application
import android.content.SharedPreferences
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale

class Pixiv : HttpSource(), ConfigurableSource {

    override val name = "Pixiv"
    override val baseUrl = "https://www.pixiv.net"
    override val lang = "all"
    override val supportsLatest = true

    private val json: Json by injectLazy()

    private val preferences: SharedPreferences by lazy {
        Injekt.get<Application>().getSharedPreferences("source_$id", 0x0000)
    }

    private val session: String get() = preferences.getString(PREF_SESSION, "").orEmpty().trim()
    private val r18Ranking: Boolean get() = preferences.getBoolean(PREF_R18_RANKING, false)

    // La cookie de sesión solo se envía a pixiv.net, nunca a las imágenes
    override val client: OkHttpClient = network.client.newBuilder()
        .addInterceptor { chain ->
            val request = chain.request()
            val builder = request.newBuilder()
            if (session.isNotEmpty() && request.url.host.endsWith("pixiv.net")) {
                builder.header("Cookie", "PHPSESSID=$session")
            }
            chain.proceed(builder.build())
        }
        .build()

    // Las imágenes de i.pximg.net exigen este Referer
    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    private fun Response.asJson(): JsonObject =
        json.parseToJsonElement(body.string()).jsonObject

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    // ---------- Populares: ranking diario (normal o R-18 según ajuste) ----------
    override fun popularMangaRequest(page: Int): Request {
        val mode = if (r18Ranking) "daily_r18" else "daily"
        return GET("$baseUrl/ranking.php?mode=$mode&content=illust&p=$page&format=json", headers)
    }

    override fun popularMangaParse(response: Response): MangasPage {
        val root = response.asJson()
        val mangas = root["contents"]?.jsonArray.orEmpty().mapNotNull { el ->
            val o = el.jsonObject
            val id = o["illust_id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            SManga.create().apply {
                url = id
                title = o["title"]?.jsonPrimitive?.contentOrNull ?: id
                author = o["user_name"]?.jsonPrimitive?.contentOrNull
                thumbnail_url = o["url"]?.jsonPrimitive?.contentOrNull
            }
        }
        // "next" es un número si hay más páginas y false si no
        val hasNext = root["next"]?.jsonPrimitive?.let { !it.isString && it.content != "false" } ?: false
        return MangasPage(mangas, hasNext)
    }

    // ---------- Últimos ----------
    override fun latestUpdatesRequest(page: Int): Request =
        searchMangaRequest(page, "漫画", FilterList())

    override fun latestUpdatesParse(response: Response): MangasPage =
        searchMangaParse(response)

    // ---------- Búsqueda ----------
    // "fav:NOMBRE" o "fav:ID" muestra los favoritos de ese usuario.
    // Cualquier otro texto busca por etiqueta (modo "all").
    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        if (query.startsWith("fav:", ignoreCase = true)) {
            val who = query.substring(4).trim()
            val userId = resolveUserId(who)
            val offset = (page - 1) * BOOKMARK_PAGE
            return GET(
                "$baseUrl/ajax/user/$userId/illusts/bookmarks" +
                    "?tag=&offset=$offset&limit=$BOOKMARK_PAGE&rest=show",
                headers,
            )
        }
        val word = enc(query)
        return GET(
            "$baseUrl/ajax/search/artworks/$word?word=$word&order=date_d&mode=all" +
                "&p=$page&s_mode=s_tag&type=all",
            headers,
        )
    }

    // Si es un número, se usa como ID. Si es un nombre, se busca el usuario (mejor esfuerzo).
    private fun resolveUserId(who: String): String {
        if (who.isNotEmpty() && who.all { it.isDigit() }) return who
        val w = enc(who)
        val req = GET("$baseUrl/ajax/search/users/$w?word=$w&p=1", headers)
        return client.newCall(req).execute().use { res ->
            res.asJson()["body"]?.jsonObject?.get("users")?.jsonArray
                ?.firstOrNull()?.jsonObject?.get("userId")?.jsonPrimitive?.contentOrNull
                ?: throw Exception("No se encontró el usuario \"$who\". Prueba con su ID numérico.")
        }
    }

    override fun searchMangaParse(response: Response): MangasPage {
        val isBookmarks = response.request.url.encodedPath.contains("/bookmarks")
        val body = response.asJson()["body"]!!.jsonObject

        val items = if (isBookmarks) {
            body["works"]?.jsonArray.orEmpty()
        } else {
            body["illustManga"]!!.jsonObject["data"]?.jsonArray.orEmpty()
        }

        val mangas = items.mapNotNull { el ->
            val o = el.jsonObject
            val id = o["id"]?.jsonPrimitive?.contentOrNull
            // Las obras borradas u ocultas vienen con id "0" o vacío
            if (id == null || id == "0") return@mapNotNull null
            SManga.create().apply {
                url = id
                title = o["title"]?.jsonPrimitive?.contentOrNull ?: id
                author = o["userName"]?.jsonPrimitive?.contentOrNull
                thumbnail_url = o["url"]?.jsonPrimitive?.contentOrNull
            }
        }

        val hasNext = if (isBookmarks) {
            val total = body["total"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
            val offset = response.request.url.queryParameter("offset")?.toIntOrNull() ?: 0
            offset + BOOKMARK_PAGE < total
        } else {
            items.size >= 60
        }
        return MangasPage(mangas, hasNext)
    }

    // ---------- Detalles ----------
    override fun mangaDetailsRequest(manga: SManga): Request =
        GET("$baseUrl/ajax/illust/${manga.url}", headers)

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/en/artworks/${manga.url}"

    override fun mangaDetailsParse(response: Response): SManga {
        val body = response.asJson()["body"]!!.jsonObject
        return SManga.create().apply {
            title = body["title"]!!.jsonPrimitive.content
            author = body["userName"]?.jsonPrimitive?.contentOrNull
            description = body["illustComment"]?.jsonPrimitive?.contentOrNull
                ?.replace(Regex("<br\\s*/?>"), "\n")
                ?.replace(Regex("<[^>]+>"), "")
            genre = body["tags"]?.jsonObject?.get("tags")?.jsonArray.orEmpty()
                .mapNotNull { it.jsonObject["tag"]?.jsonPrimitive?.contentOrNull }
                .joinToString()
            thumbnail_url = body["urls"]?.jsonObject?.get("regular")?.jsonPrimitive?.contentOrNull
            status = SManga.COMPLETED
        }
    }

    // ---------- Capítulos: cada obra es un único capítulo ----------
    override fun chapterListRequest(manga: SManga): Request = mangaDetailsRequest(manga)

    override fun chapterListParse(response: Response): List<SChapter> {
        val body = response.asJson()["body"]!!.jsonObject
        val id = body["id"]!!.jsonPrimitive.content
        val date = body["uploadDate"]?.jsonPrimitive?.contentOrNull
        return listOf(
            SChapter.create().apply {
                url = id
                name = "Obra"
                date_upload = date?.let { dateFormat.parse(it)?.time } ?: 0L
            },
        )
    }

    // ---------- Páginas ----------
    override fun pageListRequest(chapter: SChapter): Request =
        GET("$baseUrl/ajax/illust/${chapter.url}/pages", headers)

    override fun pageListParse(response: Response): List<Page> {
        val pages = response.asJson()["body"]!!.jsonArray
        return pages.mapIndexed { i, el ->
            val urls = el.jsonObject["urls"]!!.jsonObject
            Page(i, imageUrl = urls["original"]!!.jsonPrimitive.content)
        }
    }

    override fun imageUrlParse(response: Response): String =
        throw UnsupportedOperationException()

    // ---------- Ajustes ----------
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        EditTextPreference(screen.context).apply {
            key = PREF_SESSION
            title = "Cookie de sesión (PHPSESSID)"
            summary = "Necesaria para contenido R-18 y favoritos privados. Se guarda solo en tu dispositivo."
            dialogTitle = "PHPSESSID"
            setDefaultValue("")
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_R18_RANKING
            title = "Ranking R-18"
            summary = "Usa el ranking diario R-18 en Populares (requiere sesión)."
            setDefaultValue(false)
        }.also(screen::addPreference)
    }

    companion object {
        private const val PREF_SESSION = "pixiv_session"
        private const val PREF_R18_RANKING = "pixiv_r18_ranking"
        private const val BOOKMARK_PAGE = 48
        private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.ROOT)
    }
}
