package com.mdwiki.rag

import com.mdwiki.config.WikiProperties
import com.mdwiki.model.Page
import com.mdwiki.model.PageChunk
import com.mdwiki.repository.PageChunkRepository
import com.mdwiki.repository.PageRepository
import com.mdwiki.service.GraphService
import com.mdwiki.util.LikePattern
import com.mdwiki.util.PageSlugNormalizer
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID
import kotlin.math.max

@Service
class RagService(
    private val pageChunkRepository: PageChunkRepository,
    private val pageRepository: PageRepository,
    private val embeddingProvider: EmbeddingProvider,
    private val chunkingService: ChunkingService,
    private val reranker: Reranker,
    private val wikiProperties: WikiProperties,
    private val graphService: GraphService
) {

    private val log = LoggerFactory.getLogger(RagService::class.java)

    enum class CandidateSource { TITLE, FTS, VECTOR, GRAPH }

    data class ChunkCandidate(
        val chunkId: UUID, val pageId: UUID, val chunkText: String,
        val sectionHeading: String?, val pageTitle: String, val pageSlug: String, val score: Double,
        val source: CandidateSource = CandidateSource.VECTOR
    )

    data class SearchResult(
        val chunkText: String, val sectionHeading: String?,
        val pageTitle: String, val pageSlug: String, val score: Double
    )

    companion object {
        /** Базовый score для title-match: после rerank поднимаем не ниже этого пола. */
        const val TITLE_MATCH_FLOOR = 0.95
        private const val FTS_BASE_SCORE = 0.55
        private const val GRAPH_BASE_SCORE = 0.3
        /** Сколько чанков на FTS/title-страницу — иначе cap забивается телом одной страницы. */
        private const val CHUNKS_PER_PAGE = 2
    }

    @Transactional
    fun indexPage(page: Page) {
        val startedAt = System.nanoTime()
        val pageId = page.id ?: return
        val content = page.contentMd ?: ""
        pageChunkRepository.deleteByPageId(pageId)
        val chunks = chunkingService.chunk(content)
        if (chunks.isEmpty()) return

        val savedChunks = pageChunkRepository.saveAll(
            chunks.map { chunk ->
                PageChunk(
                    page = page, chunkIndex = chunk.index,
                    chunkText = chunk.text, sectionHeading = chunk.sectionHeading
                )
            }
        )

        val texts = savedChunks.map { chunk ->
            RagDocumentText.forIndexOrRerank(page.title, chunk.sectionHeading, chunk.chunkText)
        }
        val embeddings = embedForIndexWithRetry(texts, page.slug)
            ?: throw IllegalStateException("Embedding failed for page '${page.slug}'")
        if (embeddings.size != savedChunks.size) {
            log.error(
                "Embedding size mismatch for page '{}': chunks={}, embeddings={}, elapsedMs={}",
                page.slug,
                savedChunks.size,
                embeddings.size,
                elapsedMs(startedAt)
            )
            throw IllegalStateException("Embedding count mismatch for page '${page.slug}'")
        }

        for (i in savedChunks.indices) {
            val embeddingStr = "[${embeddings[i].joinToString(",")}]"
            pageChunkRepository.updateEmbedding(savedChunks[i].id!!, embeddingStr)
        }
        log.info(
            "Indexed {} chunks for page '{}' in {} ms",
            savedChunks.size,
            page.slug,
            elapsedMs(startedAt)
        )
    }

    @Transactional
    fun deletePageChunks(pageId: UUID) {
        pageChunkRepository.deleteByPageId(pageId)
    }

    fun search(query: String, topK: Int = 10, tags: List<String> = emptyList()): List<SearchResult> {
        if (query.isBlank()) return emptyList()
        if (topK <= 0) return emptyList()
        val startedAt = System.nanoTime()
        val configuredVectorLimit = wikiProperties.rag.vectorSearchLimit
        val vectorSearchLimit = configuredVectorLimit.coerceAtLeast(1)
        if (configuredVectorLimit <= 0) {
            log.warn(
                "Invalid mdwiki.rag.vectorSearchLimit={} in config; using {}",
                configuredVectorLimit,
                vectorSearchLimit
            )
        }

        val normalizedTags = tags.map(String::lowercase).distinct()
        // Title + FTS раньше vector: иначе cap съедает текстовые попадания шумом эмбеддингов.
        val titleCandidates = fetchTitleCandidates(query, vectorSearchLimit, normalizedTags)
        val ftsCandidates = fetchFtsCandidates(query, vectorSearchLimit, normalizedTags)
        val vectorCandidates = fetchVectorCandidates(query, vectorSearchLimit, normalizedTags)
        var allCandidates = (titleCandidates + ftsCandidates + vectorCandidates).distinctBy { it.chunkId }

        if (allCandidates.isEmpty()) {
            log.info("RAG search returned no candidates for query='{}' (elapsedMs={})", query, elapsedMs(startedAt))
            return emptyList()
        }
        if (normalizedTags.isEmpty()) {
            allCandidates = (allCandidates + fetchGraphCandidates(allCandidates)).distinctBy { it.chunkId }
        }

        val cappedCandidates = allCandidates.take(minOf(topK * 3, allCandidates.size))
        val scores = rerankOrFallback(query, cappedCandidates)
        val scored = cappedCandidates.indices.map { index ->
            val candidate = cappedCandidates[index]
            ScoredCandidate(candidate, combineScore(candidate, scores[index]))
        }
        // Title-match всегда выше прочего; внутри групп — по score.
        val results = scored
            .sortedWith(
                compareByDescending<ScoredCandidate> { it.candidate.source == CandidateSource.TITLE }
                    .thenByDescending { it.score }
            )
            .take(topK)
            .map { scoredCandidate ->
                SearchResult(
                    chunkText = scoredCandidate.candidate.chunkText,
                    sectionHeading = scoredCandidate.candidate.sectionHeading,
                    pageTitle = scoredCandidate.candidate.pageTitle,
                    pageSlug = scoredCandidate.candidate.pageSlug,
                    score = scoredCandidate.score
                )
            }

        log.info(
            "RAG search query='{}' completed in {} ms (title={}, vector={}, fts={}, totalDistinct={}, reranked={}, returned={})",
            query,
            elapsedMs(startedAt),
            titleCandidates.size,
            vectorCandidates.size,
            ftsCandidates.size,
            allCandidates.size,
            cappedCandidates.size,
            results.size
        )
        return results
    }

    private data class ScoredCandidate(val candidate: ChunkCandidate, val score: Double)

    private fun combineScore(candidate: ChunkCandidate, rerankScore: Double): Double {
        return when (candidate.source) {
            CandidateSource.TITLE -> max(rerankScore, TITLE_MATCH_FLOOR)
            CandidateSource.FTS -> max(rerankScore, candidate.score)
            else -> rerankScore
        }
    }

    private fun fetchTitleCandidates(query: String, limit: Int, tags: List<String>): List<ChunkCandidate> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val pattern = LikePattern.contains(trimmed)
        val normalized = PageSlugNormalizer.normalize(trimmed)
        val normalizedPattern = if (normalized.isEmpty()) pattern else LikePattern.contains(normalized)
        val prefixPattern = LikePattern.prefix(trimmed)
        val pages = try {
            pageRepository.searchByTitle(pattern, normalizedPattern, prefixPattern, trimmed, limit)
        } catch (e: Exception) {
            log.warn("Title search failed for query '{}': {}", query, e.message)
            return emptyList()
        }
        val filtered = if (tags.isEmpty()) pages else pages.filter { page ->
            val pageTags = page.tags.map { it.name.lowercase() }.toSet()
            tags.all { it in pageTags }
        }
        return chunksForPages(filtered, CandidateSource.TITLE, TITLE_MATCH_FLOOR)
    }

    private fun fetchVectorCandidates(query: String, vectorSearchLimit: Int, tags: List<String>): List<ChunkCandidate> {
        return try {
            val queryEmbedding = embeddingProvider.embed(query)
            val embeddingStr = "[${queryEmbedding.joinToString(",")}]"
            val rawResults = if (tags.isEmpty()) {
                pageChunkRepository.findByVectorSimilarity(embeddingStr, vectorSearchLimit)
            } else {
                pageChunkRepository.findByVectorSimilarityWithTags(embeddingStr, tags, tags.size, vectorSearchLimit)
            }
            val pageIds = rawResults.mapNotNull { row -> row.getOrNull(1) as? UUID }.distinct()
            val pagesMap = pageRepository.findAllById(pageIds).mapNotNull { page ->
                page.id?.let { id -> id to page }
            }.toMap()
            rawResults.mapNotNull { row -> rowToCandidate(row, pagesMap) }
        } catch (e: Exception) {
            log.error("Vector search failed for query '{}': {}", query, e.message)
            emptyList()
        }
    }

    private fun fetchFtsCandidates(query: String, limit: Int, tags: List<String>): List<ChunkCandidate> {
        val ftsPages = if (tags.isEmpty()) pageRepository.fullTextSearch(query, limit)
        else pageRepository.fullTextSearchWithTags(query, tags, tags.size, limit)
        return chunksForPages(ftsPages, CandidateSource.FTS, FTS_BASE_SCORE)
    }

    private fun chunksForPages(
        pages: List<Page>,
        source: CandidateSource,
        baseScore: Double
    ): List<ChunkCandidate> {
        if (pages.isEmpty()) return emptyList()
        val pagesById = pages.mapNotNull { page -> page.id?.let { id -> id to page } }.toMap()
        if (pagesById.isEmpty()) return emptyList()
        val chunksByPageId = pageChunkRepository.findByPageIdIn(pagesById.keys.toList())
            .groupBy { it.page.id }
        return pagesById.keys.flatMap { pageId ->
            val page = pagesById[pageId] ?: return@flatMap emptyList()
            val pageChunks = chunksByPageId[pageId].orEmpty().sortedBy { it.chunkIndex }.take(CHUNKS_PER_PAGE)
            if (pageChunks.isEmpty()) {
                // Страница ещё без чанков (не проиндексирована) — синтетический кандидат по title.
                val syntheticId = pageId // стабильный UUID страницы как chunkId-заглушка недопустим для distinct с реальными;
                // используем name-based UUID от pageId+source
                val synthChunkId = UUID.nameUUIDFromBytes("title:$pageId".toByteArray())
                listOf(
                    ChunkCandidate(
                        chunkId = synthChunkId,
                        pageId = pageId,
                        chunkText = page.title,
                        sectionHeading = null,
                        pageTitle = page.title,
                        pageSlug = page.slug,
                        score = baseScore,
                        source = source
                    )
                )
            } else {
                pageChunks.mapNotNull { chunk ->
                    val chunkId = chunk.id ?: return@mapNotNull null
                    ChunkCandidate(
                        chunkId = chunkId,
                        pageId = pageId,
                        chunkText = chunk.chunkText,
                        sectionHeading = chunk.sectionHeading,
                        pageTitle = page.title,
                        pageSlug = page.slug,
                        score = baseScore,
                        source = source
                    )
                }
            }
        }
    }

    private fun fetchGraphCandidates(seedCandidates: List<ChunkCandidate>): List<ChunkCandidate> {
        if (seedCandidates.isEmpty()) return emptyList()
        return try {
            val hitPageSlugs = seedCandidates.map { it.pageSlug }.distinct()
            val neighborSlugs = mutableSetOf<String>()
            for (slug in hitPageSlugs.take(5)) {
                neighborSlugs.addAll(graphService.getNeighborSlugs(slug, 1))
            }
            neighborSlugs.removeAll(hitPageSlugs.toSet())
            if (neighborSlugs.isEmpty()) return emptyList()

            val neighborPages = pageRepository.findAllBySlugIn(neighborSlugs.toList())
            chunksForPages(neighborPages, CandidateSource.GRAPH, GRAPH_BASE_SCORE)
        } catch (e: Exception) {
            log.warn("Graph expansion failed: {}", e.message)
            emptyList()
        }
    }

    private fun rerankOrFallback(query: String, candidates: List<ChunkCandidate>): List<Double> {
        if (candidates.isEmpty()) return emptyList()
        val fallback = candidates.map { it.score }
        return try {
            val documents = candidates.map { c ->
                RagDocumentText.forIndexOrRerank(c.pageTitle, c.sectionHeading, c.chunkText)
            }
            val scores = reranker.score(query, documents)
            if (scores.size != candidates.size) {
                log.warn(
                    "Reranker size mismatch for query '{}': candidates={}, scores={}, fallback=base-score",
                    query,
                    candidates.size,
                    scores.size
                )
                return fallback
            }
            scores.mapIndexed { index, score ->
                val scoreDouble = score.toDouble()
                if (scoreDouble.isFinite()) scoreDouble else fallback[index]
            }
        } catch (e: Exception) {
            log.warn("Reranker failed for query '{}': {}. Using base-score fallback.", query, e.message)
            fallback
        }
    }

    private fun rowToCandidate(row: Array<Any>, pagesMap: Map<UUID, Page>): ChunkCandidate? {
        return try {
            val chunkId = row[0] as UUID
            val pageId = row[1] as UUID
            val chunkText = row[3] as String
            val sectionHeading = row[4] as? String
            val score = (row[5] as Number).toDouble()
            val page = pagesMap[pageId]?.takeIf { it.deletedAt == null } ?: return null
            ChunkCandidate(
                chunkId = chunkId, pageId = pageId, chunkText = chunkText,
                sectionHeading = sectionHeading, pageTitle = page.title, pageSlug = page.slug,
                score = score, source = CandidateSource.VECTOR
            )
        } catch (e: Exception) {
            log.error("Failed to parse vector search row: ${e.message}")
            null
        }
    }

    private fun embedForIndexWithRetry(texts: List<String>, pageSlug: String): List<FloatArray>? {
        val attempts = wikiProperties.rag.embeddingIndexAttempts.coerceAtLeast(1)
        repeat(attempts) { attemptIndex ->
            val attempt = attemptIndex + 1
            try {
                return embeddingProvider.embed(texts)
            } catch (e: Exception) {
                if (attempt == attempts) {
                    log.error(
                        "Failed to generate embeddings for page '{}' after {} attempts: {}",
                        pageSlug,
                        attempts,
                        e.message
                    )
                    return null
                }
                log.warn(
                    "Embedding attempt {}/{} failed for page '{}': {}",
                    attempt,
                    attempts,
                    pageSlug,
                    e.message
                )
            }
        }
        return null
    }

    private fun elapsedMs(startedAtNanos: Long): Long {
        return (System.nanoTime() - startedAtNanos) / 1_000_000
    }
}
