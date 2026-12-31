package me.manga.kira.data.repository

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import me.manga.kira.core.error.AppError
import me.manga.kira.core.result.AppResult
import me.manga.kira.data.identity.AcceptedCatalogToken
import me.manga.kira.data.identity.AcceptedSourceAliasRule
import me.manga.kira.data.identity.SourceAliasSnapshot
import me.manga.kira.domain.model.identity.WorkLocator
import me.manga.kira.sources.contracts.PreviousHostAuthority
import me.manga.kira.sources.contracts.SelectedCatalogIdentity
import me.manga.kira.sources.contracts.SelectedCatalogKind
import me.manga.kira.sources.contracts.SelectedPreviousHost
import me.manga.kira.sources.contracts.SourceSelectionProofRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TeamXDomainIdentityRuntimeTest {
    @Test
    fun teamXDomainUpdateSupportsNewAndPreviouslySavedEntriesAndTagsUndeclaredHost() =
        runTest {
            LibraryIdentityFixture().use { fixture ->
                fixture.snapshots.accept(
                    teamXPolicy(
                        revision = 2L,
                        baseUrl = "https://olympustaff.com",
                        previousHosts = emptyList(),
                    ),
                )
                val newWork =
                    WorkLocator("Team X", "https://fareeqx.com/series/the-last-place-heros-return")
                val preUpdate =
                    assertIs<AppResult.Failure>(fixture.savedDetails.observeSavedDetails(newWork).first())
                val preError = assertIs<AppError.Storage.Constraint>(preUpdate.error)
                assertEquals("UNDECLARED_PAGE_HOST", preError.description)

                val savedOld =
                    fixture.parent(
                        libraryParent("https://olympustaff.com/series/old-work", api = "Team X"),
                    )
                fixture.snapshots.accept(
                    teamXPolicy(
                        revision = 3L,
                        baseUrl = "https://fareeqx.com",
                        previousHosts = listOf("olympustaff.com"),
                    ),
                )
                assertEquals(
                    AppResult.Success(null),
                    fixture.savedDetails.observeSavedDetails(newWork).first(),
                )
                val added =
                    fixture.repository.addToLibrary(
                        libraryFetched(
                            parent = libraryParent(newWork.url, api = "Team X"),
                            chapters = listOf(libraryChapter("${newWork.url}/1")),
                        ),
                    )
                assertTrue(added.isSuccess)
                assertEquals(
                    savedOld.id,
                    fixture.savedDetails
                        .observeSavedDetails(WorkLocator("Team X", "https://olympustaff.com/series/old-work"))
                        .first()
                        .getOrNull()
                        ?.owner
                        ?.id,
                )
                assertEquals(
                    savedOld.id,
                    fixture.savedDetails
                        .observeSavedDetails(WorkLocator("Team X", "https://fareeqx.com/series/old-work"))
                        .first()
                        .getOrNull()
                        ?.owner
                        ?.id,
                )
            }
        }

    private fun teamXPolicy(
        revision: Long,
        baseUrl: String,
        previousHosts: List<String>,
    ): SourceAliasSnapshot {
        val identity = SelectedCatalogIdentity(SelectedCatalogKind.SIGNED, revision, "a".repeat(DIGEST_LEN))
        val token = AcceptedCatalogToken(revision, identity, revision.toString(HEX_RADIX).padStart(DIGEST_LEN, '0'))
        val proof =
            SourceSelectionProofRef(
                SelectedCatalogIdentity(SelectedCatalogKind.BUNDLED, 0, "b".repeat(DIGEST_LEN)),
                "Team X",
                null,
            )
        val hosts =
            previousHosts.map { host ->
                SelectedPreviousHost(host, PreviousHostAuthority.PROVEN_COMPATIBLE_ROOT, proof)
            }
        return SourceAliasSnapshot(
            token = token,
            rules = listOf(AcceptedSourceAliasRule("Team X", baseUrl, hosts)),
        )
    }

    private companion object {
        const val DIGEST_LEN = 64
        const val HEX_RADIX = 16
    }
}
