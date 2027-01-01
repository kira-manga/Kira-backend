package me.manga.kira.backend.sourceconfig.domain

interface PublishedTierCatalogRepository {
    fun insert(spec: NewPublishedTierCatalog): PublishedTierCatalog

    fun findLatestForTier(engineTier: Int): PublishedTierCatalog?

    fun findByTierAndRevision(engineTier: Int, catalogRevision: Long): PublishedTierCatalog?
}
