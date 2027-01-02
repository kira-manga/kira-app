package me.manga.kira.data.complaint.di

import me.manga.kira.data.complaint.DisabledComplaintRepository
import me.manga.kira.presentation.features.complaint.repository.ComplaintFirestoreRestConfig
import me.manga.kira.presentation.features.complaint.repository.ComplaintFirestoreRestDataSource
import me.manga.kira.presentation.features.complaint.repository.ComplaintRepository
import org.koin.core.module.Module
import org.koin.dsl.module

// Desktop complaint impl: uses Ktor Firestore REST datasource when Firebase env vars are configured,
// or fails closed via DisabledComplaintRepository when unconfigured.
actual fun complaintRepositoryModule(): Module =
    module {
        single<ComplaintRepository> {
            val projectId = System.getenv("KIRA_FIREBASE_PROJECT_ID").orEmpty().trim()
            val apiKey = System.getenv("KIRA_FIREBASE_API_KEY").orEmpty().trim()
            if (projectId.isBlank() || apiKey.isBlank()) {
                DisabledComplaintRepository
            } else {
                ComplaintFirestoreRestDataSource(
                    httpClient = get(),
                    config = ComplaintFirestoreRestConfig(projectId = projectId, apiKey = apiKey),
                )
            }
        }
    }
