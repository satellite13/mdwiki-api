package com.mdwiki.repository

import com.mdwiki.model.Page
import jakarta.persistence.LockModeType
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.EntityGraph
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.util.UUID

interface PageRepository : JpaRepository<Page, UUID> {
    @Query(
        value = "SELECT 1 FROM (SELECT pg_advisory_xact_lock(:lockKey)) AS acquired",
        nativeQuery = true
    )
    fun acquireTransactionAdvisoryLock(@Param("lockKey") lockKey: Long): Int

    fun findBySlug(slug: String): Page?
    fun findBySlugAndDeletedAtIsNull(slug: String): Page?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Page p where p.id = :id and p.deletedAt is null")
    fun findActiveByIdForUpdate(@Param("id") id: UUID): Page?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Page p where p.slug = :slug and p.deletedAt is null")
    fun findActiveBySlugForUpdate(@Param("slug") slug: String): Page?

    @Query("select p.id from Page p where p.slug = :slug and p.deletedAt is null")
    fun findActiveIdBySlug(@Param("slug") slug: String): UUID?

    @Query("select p.id from Page p where p.deletedAt is null")
    fun findAllActiveIds(): List<UUID>

    /**
     * Slug и путь файла активных страниц (проекция): full-sync job считает орфанов без загрузки тел
     * страниц; путь нужен, чтобы исключить PKM-страницы (файл под `.pkm/` скан не видит — не орфан).
     */
    @Query("select p.slug as slug, p.filePath as filePath from Page p where p.deletedAt is null")
    fun findAllActiveRefs(): List<ActivePageRef>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Page p where p.slug = :slug")
    fun findBySlugForUpdate(@Param("slug") slug: String): Page?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Page p where p.id in :ids and p.deletedAt is null order by p.id")
    fun findAllActiveByIdInForUpdate(@Param("ids") ids: Collection<UUID>): List<Page>

    @EntityGraph(attributePaths = ["tags"])
    fun findByDeletedAtIsNotNullOrderByDeletedAtDesc(): List<Page>

    @EntityGraph(attributePaths = ["tags"])
    fun findAllByDeletedAtIsNull(): List<Page>

    // Без EntityGraph: join fetch коллекции сломал бы пагинацию; N+1 по tags закрыт @BatchSize на Page.tags.
    fun findAllByDeletedAtIsNull(pageable: Pageable): org.springframework.data.domain.Page<Page>

    /** Число активных страниц — total для reindex-job'а (фиксируется до цикла курсорной итерации). */
    fun countByDeletedAtIsNull(): Long

    /**
     * Курсорная итерация reindex-job'а ([com.mdwiki.service.jobs.ReindexAllJobHandler]): порции
     * активных страниц в порядке id PostgreSQL — том же, по которому сравнивается курсор `id > :cursor`.
     */
    fun findAllByDeletedAtIsNullOrderById(pageable: Pageable): List<Page>
    fun findAllByDeletedAtIsNullAndIdGreaterThanOrderById(idGreaterThan: UUID, pageable: Pageable): List<Page>
    fun existsBySlug(slug: String): Boolean
    fun findByFolderId(folderId: UUID?): List<Page>

    @EntityGraph(attributePaths = ["tags"])
    fun findAllBySlugIn(slugs: Collection<String>): List<Page>

    /**
     * Страница по нормализованному title (колонка normalized_title: @PrePersist/@PreUpdate в [Page]
     * + backfill миграцией 002). Soft-delete намеренно не фильтруется — как в прежнем regexp-запросе
     * с LIMIT 1; callers сами проверяют deletedAt, когда это нужно.
     */
    fun findFirstByNormalizedTitle(normalizedTitle: String): Page?

    /**
     * Подстрочный поиск по title/slug (и normalized_title) для запросов «по имени страницы».
     * LIKE-метасимволы в query экранируются в сервисе; сюда передаётся уже безопасный pattern.
     */
    @Query(
        value = """
            SELECT p.* FROM pages p
            WHERE p.deleted_at IS NULL
              AND (
                lower(p.title) LIKE lower(:pattern) ESCAPE '\'
                OR lower(p.slug) LIKE lower(:pattern) ESCAPE '\'
                OR coalesce(p.normalized_title, '') LIKE lower(:normalizedPattern) ESCAPE '\'
              )
            ORDER BY
              CASE
                WHEN lower(p.title) = lower(:rawQuery) THEN 0
                WHEN lower(p.title) LIKE lower(:prefixPattern) ESCAPE '\' THEN 1
                WHEN lower(p.slug) = lower(:rawQuery) THEN 2
                ELSE 3
              END,
              length(p.title),
              p.title
            LIMIT :limit
        """,
        nativeQuery = true
    )
    fun searchByTitle(
        @Param("pattern") pattern: String,
        @Param("normalizedPattern") normalizedPattern: String,
        @Param("prefixPattern") prefixPattern: String,
        @Param("rawQuery") rawQuery: String,
        @Param("limit") limit: Int
    ): List<Page>

    @Query(
        value = """
            SELECT p.* FROM pages p
            WHERE p.deleted_at IS NULL
              AND p.content_tsv @@ plainto_tsquery('russian', :query)
            ORDER BY
              (lower(p.title) LIKE lower('%' || :query || '%')) DESC,
              ts_rank(p.content_tsv, plainto_tsquery('russian', :query)) DESC
            LIMIT :limit
        """,
        nativeQuery = true
    )
    fun fullTextSearch(query: String, limit: Int = 20): List<Page>

    @Query(
        value = """
            SELECT p.* FROM pages p
            WHERE p.deleted_at IS NULL
              AND p.content_tsv @@ plainto_tsquery('russian', :query)
              AND (SELECT count(DISTINCT lower(t.name)) FROM page_tags pt
                   JOIN tags t ON t.id = pt.tag_id
                   WHERE pt.page_id = p.id AND lower(t.name) IN (:tags)) = :tagCount
            ORDER BY
              (lower(p.title) LIKE lower('%' || :query || '%')) DESC,
              ts_rank(p.content_tsv, plainto_tsquery('russian', :query)) DESC
            LIMIT :limit
        """,
        nativeQuery = true
    )
    fun fullTextSearchWithTags(query: String, tags: Collection<String>, tagCount: Int, limit: Int): List<Page>

    @Query(
        value = """
            SELECT
                p.id AS id,
                p.slug AS slug,
                p.title AS title,
                p.updated_at AS "updatedAt",
                ts_headline(
                    'russian',
                    coalesce(p.title, '') || E'\n\n' || coalesce(p.content_md, ''),
                    plainto_tsquery('russian', :query),
                    'StartSel=【, StopSel=】, MaxWords=55, MinWords=18, MaxFragments=2, ShortWord=3, FragmentDelimiter= … '
                ) AS headline
            FROM pages p
            WHERE p.deleted_at IS NULL
              AND p.content_tsv @@ plainto_tsquery('russian', :query)
            ORDER BY
              (lower(p.title) LIKE lower('%' || :query || '%')) DESC,
              ts_rank(p.content_tsv, plainto_tsquery('russian', :query)) DESC
            LIMIT :limit
        """,
        nativeQuery = true
    )
    fun searchWithHeadline(@Param("query") query: String, @Param("limit") limit: Int): List<PageSearchHit>

    @Query(
        value = """
            SELECT p.id AS id, p.slug AS slug, p.title AS title, p.updated_at AS "updatedAt",
              ts_headline('russian', coalesce(p.title, '') || E'\n\n' || coalesce(p.content_md, ''),
                plainto_tsquery('russian', :query),
                'StartSel=【, StopSel=】, MaxWords=55, MinWords=18, MaxFragments=2, ShortWord=3, FragmentDelimiter= … ') AS headline
            FROM pages p
            WHERE p.deleted_at IS NULL
              AND p.content_tsv @@ plainto_tsquery('russian', :query)
              AND (SELECT count(DISTINCT lower(t.name)) FROM page_tags pt
                   JOIN tags t ON t.id = pt.tag_id
                   WHERE pt.page_id = p.id AND lower(t.name) IN (:tags)) = :tagCount
            ORDER BY
              (lower(p.title) LIKE lower('%' || :query || '%')) DESC,
              ts_rank(p.content_tsv, plainto_tsquery('russian', :query)) DESC
            LIMIT :limit
        """,
        nativeQuery = true
    )
    fun searchWithHeadlineAndTags(
        @Param("query") query: String,
        @Param("tags") tags: Collection<String>,
        @Param("tagCount") tagCount: Int,
        @Param("limit") limit: Int
    ): List<PageSearchHit>
}
