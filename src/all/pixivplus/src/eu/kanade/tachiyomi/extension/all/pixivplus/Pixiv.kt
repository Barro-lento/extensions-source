package eu.kanade.tachiyomi.extension.all.pixivplus

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.parseAs
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class Pixiv : KeiSource() {

    // Las imágenes de i.pximg.net exigen este Referer
    override fun Headers.Builder.configureHeaders() = set("Referer", "https://www.pixiv.net/")

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun buildManga(id: String, name: String?, artist: String?, thumb: String?): SManga = SManga.create().apply {
        url = id
        title = name ?: id
        author = artist
        thumbnailUrl = thumb
    }

    // ---------- Filtros ----------
    private class OrderFilter : Filter.Select<String>("Orden", arrayOf("Más nuevas", "Más antiguas"))

    private class RatingFilter : Filter.Select<String>(
        "Contenido",
        arrayOf("Todo", "Apto para todo público", "Solo R-18"),
    )

    private class TypeFilter : Filter.Select<String>("Tipo", arrayOf("Todo", "Ilustraciones", "Manga"))

    private class TargetFilter : Filter.Select<String>(
        "Buscar en",
        arrayOf("Etiquetas (parcial)", "Etiquetas (exacto)", "Título y descripción"),
    )

    private class UserFavFilter : Filter.Text("Favoritos de usuario (ID o nombre)")

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        OrderFilter(),
        RatingFilter(),
        TypeFilter(),
        TargetFilter(),
        Filter.Separator(),
        Filter.Header("Si rellenas el usuario, se muestran sus favoritos"),
        UserFavFilter(),
    )

    // ---------- Populares: obras con la etiqueta 1000users入り ----------
    override suspend fun getPopularMangaList(page: Int): MangasPage = searchArtworks("1000users入り", page, FilterList())

    // ---------- Últimos: búsqueda por fecha ----------
    override suspend fun getLatestMangaList(page: Int): MangasPage = searchArtworks("漫画", page, FilterList())

    // ---------- Búsqueda ----------
    // Con el filtro de usuario (o "fav:NOMBRE" / "fav:ID" en el buscador) se muestran sus favoritos.
    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val favFilter = filters.filterIsInstance<UserFavFilter>().firstOrNull()?.state?.trim().orEmpty()
        if (favFilter.isNotEmpty()) {
            return bookmarks(favFilter, page)
        }
        if (query.startsWith("fav:", ignoreCase = true)) {
            return bookmarks(query.substring(4).trim(), page)
        }
        return searchArtworks(query.ifBlank { "漫画" }, page, filters)
    }

    private suspend fun searchArtworks(query: String, page: Int, filters: FilterList): MangasPage {
        val order = if (filters.filterIsInstance<OrderFilter>().firstOrNull()?.state == 1) "date" else "date_d"
        val mode = when (filters.filterIsInstance<RatingFilter>().firstOrNull()?.state) {
            1 -> "safe"
            2 -> "r18"
            else -> "all"
        }
        val type = when (filters.filterIsInstance<TypeFilter>().firstOrNull()?.state) {
            1 -> "illust_and_ugoira"
            2 -> "manga"
            else -> "all"
        }
        val target = when (filters.filterIsInstance<TargetFilter>().firstOrNull()?.state) {
            1 -> "s_tag_full"
            2 -> "s_tc"
            else -> "s_tag"
        }

        val word = enc(query)
        val body = client.get(
            "$baseUrl/ajax/search/artworks/$word?word=$word&order=$order&mode=$mode" +
                "&p=$page&s_mode=$target&type=$type",
            Fetch.XHR,
        ).parseAs<JsonObject>()["body"]!!.jsonObject

        val items = body["illustManga"]!!.jsonObject["data"]?.jsonArray.orEmpty()
        val mangas = items.mapNotNull { el -> parseWork(el.jsonObject) }
        // Pixiv devuelve 60 resultados por página
        return MangasPage(mangas, items.size >= 60)
    }

    private suspend fun bookmarks(who: String, page: Int): MangasPage {
        val userId = resolveUserId(who)
        val offset = (page - 1) * BOOKMARK_PAGE
        val body = client.get(
            "$baseUrl/ajax/user/$userId/illusts/bookmarks" +
                "?tag=&offset=$offset&limit=$BOOKMARK_PAGE&rest=show",
            Fetch.XHR,
        ).parseAs<JsonObject>()["body"]!!.jsonObject

        val mangas = body["works"]?.jsonArray.orEmpty().mapNotNull { el -> parseWork(el.jsonObject) }
        val total = body["total"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
        return MangasPage(mangas, offset + BOOKMARK_PAGE < total)
    }

    // Si es un número se usa como ID; si es un nombre se busca al usuario (mejor esfuerzo)
    private suspend fun resolveUserId(who: String): String {
        if (who.isNotEmpty() && who.all { it.isDigit() }) return who
        val w = enc(who)
        val body = client.get(
            "$baseUrl/ajax/search/users/$w?word=$w&p=1",
            Fetch.XHR,
        ).parseAs<JsonObject>()["body"]?.jsonObject
        return body?.get("users")?.jsonArray?.firstOrNull()
            ?.jsonObject?.get("userId")?.jsonPrimitive?.contentOrNull
            ?: throw Exception("No se encontró el usuario \"$who\". Prueba con su ID numérico.")
    }

    // Las obras borradas u ocultas vienen con id "0" o vacío
    private fun parseWork(o: JsonObject): SManga? {
        val id = o["id"]?.jsonPrimitive?.contentOrNull
        if (id == null || id == "0") return null
        return buildManga(
            id,
            o["title"]?.jsonPrimitive?.contentOrNull,
            o["userName"]?.jsonPrimitive?.contentOrNull,
            o["url"]?.jsonPrimitive?.contentOrNull,
        )
    }

    // ---------- Detalles y capítulo (cada obra es un único capítulo) ----------
    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val body = client.get("$baseUrl/ajax/illust/${manga.url}", Fetch.XHR)
            .parseAs<JsonObject>()["body"]!!.jsonObject

        val details = SManga.create().apply {
            url = manga.url
            title = body["title"]!!.jsonPrimitive.content
            author = body["userName"]?.jsonPrimitive?.contentOrNull
            description = body["illustComment"]?.jsonPrimitive?.contentOrNull
                ?.replace(Regex("<br\\s*/?>"), "\n")
                ?.replace(Regex("<[^>]+>"), "")
            genre = body["tags"]?.jsonObject?.get("tags")?.jsonArray.orEmpty()
                .mapNotNull { it.jsonObject["tag"]?.jsonPrimitive?.contentOrNull }
                .joinToString()
            thumbnailUrl = body["urls"]?.jsonObject?.get("regular")?.jsonPrimitive?.contentOrNull
        }

        val date = body["uploadDate"]?.jsonPrimitive?.contentOrNull
        val chapter = SChapter.create().apply {
            url = manga.url
            name = "Obra"
            dateUpload = date?.let { dateFormat.parse(it)?.time } ?: 0L
        }

        return SMangaUpdate(details, listOf(chapter))
    }

    // ---------- Páginas ----------
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val pages: JsonArray = client.get("$baseUrl/ajax/illust/${chapter.url}/pages", Fetch.XHR)
            .parseAs<JsonObject>()["body"]!!.jsonArray
        return pages.mapIndexed { i, el ->
            Page(i, imageUrl = el.jsonObject["urls"]!!.jsonObject["original"]!!.jsonPrimitive.content)
        }
    }

    companion object {
        private const val BOOKMARK_PAGE = 48
        private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.ROOT)
    }
}
