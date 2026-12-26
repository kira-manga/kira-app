package me.manga.kira.sources.engine

import me.manga.kira.sources.contracts.StrategyRegistry
import me.manga.kira.source.engine.DefaultStrategyRegistry as SharedStrategyRegistry

/**
 * Thin app adapter over the shared `me.manga.kira.source:source-engine` [SharedStrategyRegistry].
 * Keeps the strategy vocabulary anchored to a single source of truth shared with the backend.
 */
class DefaultStrategyRegistry : StrategyRegistry {
    private val delegate = SharedStrategyRegistry()

    override fun hasTransform(name: String): Boolean = delegate.hasTransform(name)

    override fun hasImageStrategy(name: String): Boolean = delegate.hasImageStrategy(name)

    override fun hasDateStrategy(name: String): Boolean = delegate.hasDateStrategy(name)

    override fun hasPagination(name: String): Boolean = delegate.hasPagination(name)
}
