package com.livteam.jsoninja.services.schema

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.services.JsonHttpConnection
import com.livteam.jsoninja.services.JsonObjectMapperService
import com.livteam.jsoninja.ui.dialog.generateJson.schema.SchemaStoreCatalogItem
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@Service(Service.Level.APP)
class SchemaStoreCatalogService : Disposable {
    private data class CachedCatalog(
        val items: List<SchemaStoreCatalogItem>,
        val loadedAtMillis: Long,
    )

    private val loadMutex = Mutex()
    @Volatile
    private var cachedCatalog: CachedCatalog? = null

    fun getCachedCatalogOrNull(): List<SchemaStoreCatalogItem>? {
        val cached = cachedCatalog ?: return null
        val ageMillis = System.currentTimeMillis() - cached.loadedAtMillis
        return if (ageMillis in 0..CATALOG_TTL_MS && cached.items.isNotEmpty()) cached.items else null
    }

    suspend fun getCatalog(): List<SchemaStoreCatalogItem> {
        getCachedCatalogOrNull()?.let { return it }

        return loadMutex.withLock {
            getCachedCatalogOrNull()?.let { return@withLock it }

            val catalogText = withContext(Dispatchers.IO) {
                val context = currentCoroutineContext()
                JsonHttpConnection.fetchSchema(SCHEMA_STORE_CATALOG_URL) { context.ensureActive() }.text
            }
            val parsedItems = withContext(Dispatchers.Default) {
                val context = currentCoroutineContext()
                parseCatalog(catalogText) { context.ensureActive() }
            }
            if (parsedItems.isEmpty()) {
                throw IOException(LocalizationBundle.message("dialog.generate.json.schema.store.unavailable"))
            }

            cachedCatalog = CachedCatalog(
                items = parsedItems,
                loadedAtMillis = System.currentTimeMillis(),
            )
            parsedItems
        }
    }

    override fun dispose() {
        cachedCatalog = null
    }

    private fun parseCatalog(catalogText: String, checkCancellation: () -> Unit): List<SchemaStoreCatalogItem> {
        val objectMapper = service<JsonObjectMapperService>().objectMapper
        val rootNode = objectMapper.readTree(catalogText)
        val schemasNode = rootNode?.path("schemas") ?: return emptyList()
        if (!schemasNode.isArray) {
            return emptyList()
        }

        val itemsByUrl = linkedMapOf<String, SchemaStoreCatalogItem>()
        for (schemaNode in schemasNode) {
            checkCancellation()
            val schemaName = schemaNode.path("name").asText("").trim()
            val schemaUrl = schemaNode.path("url").asText("").trim()
            if (schemaName.isBlank() || schemaUrl.isBlank()) {
                continue
            }
            if (!itemsByUrl.containsKey(schemaUrl)) {
                itemsByUrl[schemaUrl] = SchemaStoreCatalogItem(
                    name = schemaName,
                    url = schemaUrl,
                )
            }
        }
        return itemsByUrl.values.toList()
    }

    companion object {
        private const val SCHEMA_STORE_CATALOG_URL = "https://www.schemastore.org/api/json/catalog.json"
        private const val CATALOG_TTL_MS = 30L * 60L * 1000L
    }
}
